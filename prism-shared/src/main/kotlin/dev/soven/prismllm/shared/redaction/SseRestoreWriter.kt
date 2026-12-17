package dev.soven.prismllm.shared.redaction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * SSE 响应的占位符回填器。
 *
 * 每个事件先按 SSE 规则拼接所有 data 行，再按 JSON 字符串字段回填占位符；
 * 如果某个文本字段以半个占位符结尾，就把整个事件暂存一帧，等下一个事件
 * 确认是否接续同一文本流。接续时只转移真正从上一事件移除的尾段。
 */
class SseRestoreWriter(private val session: RedactionSession) {
    private val currentLines = ArrayList<String>()
    private var pending: PendingEvent? = null

    fun accept(line: String): List<String> {
        if (line.startsWith(":")) return listOf(line)
        if (line.isBlank()) {
            if (currentLines.isEmpty()) return listOf(line)
            val event = currentLines.toList() + line
            currentLines.clear()
            return processEvent(event)
        }
        currentLines += line
        return emptyList()
    }

    fun finish(): List<String> {
        val output = ArrayList<String>()
        if (currentLines.isNotEmpty()) {
            output += processEvent(currentLines.toList())
            currentLines.clear()
        }
        pending?.let {
            output += it.lines
            pending = null
        }
        return output
    }

    private fun processEvent(lines: List<String>): List<String> {
        val parsed = parseEvent(lines)
        if (parsed == null) {
            val output = ArrayList<String>()
            pending?.let {
                output += it.lines
                pending = null
            }
            output += restorePlainLines(lines)
            return output
        }
        val output = ArrayList<String>()
        var element = parsed.element
        val previous = pending
        if (previous != null) {
            val currentNodes = collectNodes(parsed.element, parsed.eventName, parsed.contextKey)
            val matched = previous.tails.filterKeys { key -> currentNodes.any { it.streamKey == key } }
            if (matched.isNotEmpty()) {
                val cutValues = HashMap<List<NodeSegment>, String>()
                val cutStreamKeys = HashSet<StreamKey>()
                for ((streamKey, tail) in matched) {
                    val current = previous.element.stringAt(tail.path) ?: continue
                    if (current.endsWith(tail.tail)) {
                        cutValues[tail.path] = current.dropLast(tail.tail.length)
                        cutStreamKeys += streamKey
                    }
                }
                val cutElement = transformStrings(previous.element) { path, _, value -> cutValues[path] ?: value }
                output += rebuildLines(previous.lines, previous.dataLineIndex, previous.dataPrefix, cutElement)

                val carryByPath = HashMap<List<NodeSegment>, String>()
                for ((streamKey, tail) in matched) {
                    if (streamKey !in cutStreamKeys) continue
                    val node = currentNodes.firstOrNull { it.streamKey == streamKey } ?: continue
                    carryByPath[node.path] = tail.tail
                }
                element = transformStrings(element) { path, _, value ->
                    carryByPath[path]?.let { it + value } ?: value
                }
                pending = null
            } else {
                output += previous.lines
                pending = null
            }
        }

        val nodes = collectNodes(element, parsed.eventName, parsed.contextKey)
        val restored = HashMap<List<NodeSegment>, String>(nodes.size)
        val tails = LinkedHashMap<StreamKey, Tail>()
        for (node in nodes) {
            val tail = session.partialPlaceholderTail(node.value)
            restored[node.path] = session.restoreText(node.value, escaped = node.escaped)
            if (tail != null) {
                tails[node.streamKey] = Tail(node.path, tail)
            }
        }
        val restoredElement = transformStrings(element) { path, _, value -> restored[path] ?: value }
        val dataLineIndex = parsed.dataLineIndices.first()
        val restoredLines = rebuildLines(parsed.lines, dataLineIndex, parsed.dataPrefix, restoredElement)
        if (tails.isNotEmpty()) {
            pending = PendingEvent(
                lines = restoredLines,
                dataLineIndex = dataLineIndex,
                dataPrefix = parsed.dataPrefix,
                element = restoredElement,
                tails = tails,
                eventName = parsed.eventName,
                contextKey = parsed.contextKey,
            )
            return output
        }
        output += restoredLines
        return output
    }

    private fun restorePlainLines(lines: List<String>): List<String> {
        val dataLineIndices = lines.indices.filter { lines[it].startsWith("data:") }
        if (dataLineIndices.isEmpty()) return lines
        val joined = dataLineIndices.joinToString("\n") { dataPayload(lines[it]) }
        if (joined.trim() == "[DONE]") return lines
        val restored = session.restoreText(joined)
        val prefix = dataPrefix(lines[dataLineIndices.first()])
        val replacement = restored.split('\n').map { prefix + it }
        val result = ArrayList<String>(lines.size)
        val firstDataIndex = dataLineIndices.first()
        for ((index, line) in lines.withIndex()) {
            if (index == firstDataIndex) {
                result += replacement
            } else if (!line.startsWith("data:")) {
                result += line
            }
        }
        return result
    }

    private fun parseEvent(lines: List<String>): ParsedEvent? {
        val dataLineIndices = lines.indices.filter { lines[it].startsWith("data:") }
        if (dataLineIndices.isEmpty()) return null
        val joined = dataLineIndices.joinToString("\n") { dataPayload(lines[it]) }
        if (joined.trim() == "[DONE]") return null
        val element = runCatching { Json.parseToJsonElement(joined) }.getOrNull() ?: return null
        val root = element as? JsonObject
        val eventName = lines.firstOrNull { it.startsWith("event:") }
            ?.removePrefix("event:")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: (root?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
        val contextKey = if (root == null) "" else CONTEXT_KEYS.mapNotNull { key ->
            (root[key] as? JsonPrimitive)?.contentOrNull?.let { "$key=$it" }
        }.joinToString("&")
        return ParsedEvent(
            lines = lines,
            dataLineIndices = dataLineIndices,
            dataPrefix = dataPrefix(lines[dataLineIndices.first()]),
            element = element,
            eventName = eventName,
            contextKey = contextKey,
        )
    }

    private fun collectNodes(element: JsonElement, eventName: String, contextKey: String): List<StringNode> {
        val nodes = ArrayList<StringNode>()
        fun visit(
            value: JsonElement,
            path: List<NodeSegment>,
            key: String?,
            context: String,
            inArgs: Boolean,
        ) {
            when (value) {
                is JsonObject -> {
                    if (isSealed(value)) return
                    val type = (value["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.lowercase()
                    val local = localContext(value)
                    val nextContext = when {
                        local.isEmpty() -> context
                        context.isEmpty() -> local
                        else -> context + "&" + local
                    }
                    for ((childKey, child) in value) {
                        val childInArgs = inArgs || isRedactionToolArgsKey(type, key, childKey)
                        visit(child, path + NodeSegment.Key(childKey), childKey, nextContext, childInArgs)
                    }
                }
                is JsonArray -> value.forEachIndexed { index, child ->
                    visit(child, path + NodeSegment.Index(index), key, context, inArgs)
                }
                is JsonPrimitive -> {
                    if (!value.isString) return
                    val text = value.content
                    if (isRedactionMediaDataField(key, text)) return
                    if (!inArgs && key != null && (key in RESPONSE_KEPT_KEYS || isIdKey(key))) return
                    val escaped = key in JSON_TEXT_KEYS || eventName.contains("function_call_arguments") || eventName.contains("input_json_delta")
                    nodes += StringNode(
                        path = path,
                        key = key,
                        value = text,
                        escaped = escaped,
                        streamKey = StreamKey(eventName, context, path),
                    )
                }
            }
        }
        visit(element, emptyList(), null, contextKey, inArgs = false)
        return nodes
    }

    private fun localContext(obj: JsonObject): String = NODE_CONTEXT_KEYS.mapNotNull { key ->
        (obj[key] as? JsonPrimitive)?.contentOrNull?.let { "$key=$it" }
    }.joinToString("&")

    private fun transformStrings(
        element: JsonElement,
        transform: (List<NodeSegment>, String?, String) -> String,
    ): JsonElement {
        fun visit(value: JsonElement, path: List<NodeSegment>, key: String?): JsonElement {
            return when (value) {
                is JsonObject -> {
                    if (isSealed(value)) return value
                    JsonObject(value.mapValues { (childKey, child) ->
                        visit(child, path + NodeSegment.Key(childKey), childKey)
                    })
                }
                is JsonArray -> JsonArray(value.mapIndexed { index, child ->
                    visit(child, path + NodeSegment.Index(index), key)
                })
                is JsonPrimitive -> {
                    if (!value.isString) value else JsonPrimitive(transform(path, key, value.content))
                }
            }
        }
        return visit(element, emptyList(), null)
    }

    private fun rebuildLines(
        lines: List<String>,
        dataLineIndex: Int,
        prefix: String,
        element: JsonElement,
    ): List<String> {
        val result = ArrayList<String>(lines.size)
        for ((index, line) in lines.withIndex()) {
            when {
                index == dataLineIndex -> result += prefix + element.toString()
                line.startsWith("data:") -> Unit
                else -> result += line
            }
        }
        return result
    }

    private fun dataPayload(line: String): String {
        val raw = line.removePrefix("data:")
        return if (raw.startsWith(" ")) raw.substring(1) else raw
    }

    private fun dataPrefix(line: String): String = if (line.removePrefix("data:").startsWith(" ")) "data: " else "data:"

    private fun isSealed(obj: JsonObject): Boolean {
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.lowercase()
        val hasSignature = SIGNATURE_KEYS.any { key ->
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.isNotBlank() == true
        }
        if (!hasSignature) return false
        return type == "thinking" || type == "reasoning" || type?.startsWith("reasoning.") == true ||
            obj.containsKey("thoughtSignature") || obj.containsKey("thought_signature")
    }

    private fun JsonElement.stringAt(path: List<NodeSegment>): String? {
        var current: JsonElement = this
        for (segment in path) {
            current = when (segment) {
                is NodeSegment.Key -> (current as? JsonObject)?.get(segment.name) ?: return null
                is NodeSegment.Index -> (current as? JsonArray)?.getOrNull(segment.index) ?: return null
            }
        }
        return (current as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun isIdKey(key: String): Boolean =
        key == "id" || key == "ids" || key.endsWith("_id") || key.endsWith("_ids") || key.endsWith("Id") || key.endsWith("Ids")

    private sealed interface NodeSegment {
        data class Key(val name: String) : NodeSegment
        data class Index(val index: Int) : NodeSegment
    }

    private data class StreamKey(
        val eventName: String,
        val context: String,
        val path: List<NodeSegment>,
    )

    private data class StringNode(
        val path: List<NodeSegment>,
        val key: String?,
        val value: String,
        val escaped: Boolean,
        val streamKey: StreamKey,
    )

    private data class Tail(val path: List<NodeSegment>, val tail: String)

    private data class ParsedEvent(
        val lines: List<String>,
        val dataLineIndices: List<Int>,
        val dataPrefix: String,
        val element: JsonElement,
        val eventName: String,
        val contextKey: String,
    )

    private data class PendingEvent(
        val lines: List<String>,
        val dataLineIndex: Int,
        val dataPrefix: String,
        val element: JsonElement,
        val tails: Map<StreamKey, Tail>,
        val eventName: String,
        val contextKey: String,
    )

    private companion object {
        val RESPONSE_KEPT_KEYS = setOf(
            "signature", "encrypted_content", "data", "thoughtSignature", "thought_signature", "model", "id", "tool_use_id",
            "call_id", "item_id", "type", "role", "name", "namespace", "server_label", "server_name", "previous_response_id",
            "prompt_cache_key", "media_type", "mime_type", "mimeType", "url", "image_url", "file_id", "reasoning_effort",
            "effort", "stop_reason", "finish_reason", "status", "object", "event", "obfuscation", "sequence_number",
            "created_at", "created", "service_tier", "logprobs", "approval_request_id",
        )
        val JSON_TEXT_KEYS = setOf("arguments", "partial_json")
        val SIGNATURE_KEYS = listOf("signature", "encrypted_content", "thoughtSignature", "thought_signature")
        val CONTEXT_KEYS = listOf("item_id", "output_index", "content_index", "index", "call_id")
        val NODE_CONTEXT_KEYS = listOf("index", "item_id", "output_index", "content_index", "call_id")
    }
}
