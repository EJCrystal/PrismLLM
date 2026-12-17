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
 * 每个事件先按 JSON 字符串字段回填占位符；如果某个文本字段以半个占位符结尾，
 * 就把整个事件暂存一帧，等下一个事件确认是否接续同一文本流。接续时把尾巴
 * 从上一帧移到下一帧，保证流式拼接后的文本与原文一致。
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
                val cutValues = HashMap<String, String>()
                for ((streamKey, tail) in matched) {
                    val nodeId = previous.tails[streamKey]?.nodeId ?: continue
                    val current = previous.element.stringAt(nodeId) ?: continue
                    if (current.endsWith(tail.tail)) {
                        cutValues[nodeId] = current.dropLast(tail.tail.length)
                    }
                }
                val cutElement = transformStrings(previous.element) { nodeId, _, value -> cutValues[nodeId] ?: value }
                output += rebuildLines(previous.lines, previous.dataLineIndex, previous.dataPrefix, cutElement)

                val carryByNode = HashMap<String, String>()
                for ((streamKey, tail) in matched) {
                    val node = currentNodes.firstOrNull { it.streamKey == streamKey } ?: continue
                    carryByNode[node.nodeId] = tail.tail
                }
                element = transformStrings(element) { nodeId, _, value ->
                    carryByNode[nodeId]?.let { it + value } ?: value
                }
                pending = null
            } else {
                output += previous.lines
                pending = null
            }
        }

        val nodes = collectNodes(element, parsed.eventName, parsed.contextKey)
        val restored = HashMap<String, String>(nodes.size)
        val tails = LinkedHashMap<String, Tail>()
        for (node in nodes) {
            val tail = session.partialPlaceholderTail(node.value)
            restored[node.nodeId] = session.restoreText(node.value, escaped = node.escaped)
            if (tail != null) {
                tails[node.streamKey] = Tail(node.nodeId, tail)
            }
        }
        val restoredElement = transformStrings(element) { nodeId, _, value -> restored[nodeId] ?: value }
        val restoredLines = rebuildLines(parsed.lines, parsed.dataLineIndex, parsed.dataPrefix, restoredElement)
        if (tails.isNotEmpty()) {
            pending = PendingEvent(
                lines = restoredLines,
                dataLineIndex = parsed.dataLineIndex,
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

    private fun restorePlainLines(lines: List<String>): List<String> = lines.map { line ->
        if (!line.startsWith("data:")) return@map line
        val payload = line.removePrefix("data:")
        val prefix = if (payload.startsWith(" ")) "data: " else "data:"
        val raw = if (payload.startsWith(" ")) payload.substring(1) else payload
        if (raw.trim() == "[DONE]") line else prefix + session.restoreText(raw)
    }

    private fun parseEvent(lines: List<String>): ParsedEvent? {
        val dataLineIndex = lines.indexOfFirst { it.startsWith("data:") }
        if (dataLineIndex < 0) return null
        val line = lines[dataLineIndex]
        val payload = line.removePrefix("data:")
        val prefix = if (payload.startsWith(" ")) "data: " else "data:"
        val raw = if (payload.startsWith(" ")) payload.substring(1) else payload
        if (raw.trim() == "[DONE]") return null
        val element = runCatching { Json.parseToJsonElement(raw) }.getOrNull() ?: return null
        val root = element as? JsonObject
        val eventName = lines.firstOrNull { it.startsWith("event:") }
            ?.removePrefix("event:")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: (root?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
        val contextKey = if (root == null) "" else CONTEXT_KEYS.mapNotNull { key ->
            (root[key] as? JsonPrimitive)?.contentOrNull?.let { "$key=$it" }
        }.joinToString("&")
        return ParsedEvent(lines, dataLineIndex, prefix, element, eventName, contextKey)
    }

    private fun collectNodes(element: JsonElement, eventName: String, contextKey: String): List<StringNode> {
        val nodes = ArrayList<StringNode>()
        fun visit(value: JsonElement, nodeId: String, key: String?, context: String) {
            when (value) {
                is JsonObject -> {
                    if (isSealed(value)) return
                    val local = localContext(value)
                    val nextContext = when {
                        local.isEmpty() -> context
                        context.isEmpty() -> local
                        else -> context + "&" + local
                    }
                    for ((childKey, child) in value) {
                        visit(child, appendKey(nodeId, childKey), childKey, nextContext)
                    }
                }
                is JsonArray -> value.forEachIndexed { index, child -> visit(child, "$nodeId[$index]", key, context) }
                is JsonPrimitive -> {
                    if (!value.isString) return
                    val text = value.content
                    if (text.startsWith("data:")) return
                    if (key != null && (key in RESPONSE_KEPT_KEYS || isIdKey(key))) return
                    val escaped = key in JSON_TEXT_KEYS || eventName.contains("function_call_arguments") || eventName.contains("input_json_delta")
                    nodes += StringNode(
                        nodeId = nodeId,
                        key = key,
                        value = text,
                        escaped = escaped,
                        streamKey = eventName + "|" + context + "|" + nodeId,
                    )
                }
            }
        }
        visit(element, "$", null, contextKey)
        return nodes
    }

    private fun localContext(obj: JsonObject): String = NODE_CONTEXT_KEYS.mapNotNull { key ->
        (obj[key] as? JsonPrimitive)?.contentOrNull?.let { "$key=$it" }
    }.joinToString("&")

    private fun transformStrings(element: JsonElement, transform: (String, String?, String) -> String): JsonElement {
        fun visit(value: JsonElement, nodeId: String, key: String?): JsonElement = when (value) {
            is JsonObject -> {
                if (isSealed(value)) return value
                JsonObject(value.mapValues { (childKey, child) ->
                    visit(child, appendKey(nodeId, childKey), childKey)
                })
            }
            is JsonArray -> JsonArray(value.mapIndexed { index, child -> visit(child, "$nodeId[$index]", key) })
            is JsonPrimitive -> {
                if (!value.isString) value else JsonPrimitive(transform(nodeId, key, value.content))
            }
        }
        return visit(element, "$", null)
    }

    private fun rebuildLines(lines: List<String>, dataLineIndex: Int, prefix: String, element: JsonElement): List<String> {
        val result = lines.toMutableList()
        result[dataLineIndex] = prefix + element.toString()
        return result
    }

    private fun isSealed(obj: JsonObject): Boolean {
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.lowercase()
        val hasSignature = SIGNATURE_KEYS.any { key ->
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.isNotBlank() == true
        }
        if (!hasSignature) return false
        return type == "thinking" || type == "reasoning" || type?.startsWith("reasoning.") == true ||
            obj.containsKey("thoughtSignature") || obj.containsKey("thought_signature")
    }

    private fun JsonElement.stringAt(nodeId: String): String? {
        var current: JsonElement = this
        for (segment in parseNodeId(nodeId)) {
            current = when (segment) {
                is NodeSegment.Key -> (current as? JsonObject)?.get(segment.name) ?: return null
                is NodeSegment.Index -> (current as? JsonArray)?.getOrNull(segment.index) ?: return null
            }
        }
        return (current as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun parseNodeId(nodeId: String): List<NodeSegment> {
        val result = ArrayList<NodeSegment>()
        var index = 1 // skip leading $
        while (index < nodeId.length) {
            when (nodeId[index]) {
                '.' -> {
                    index += 1
                    val start = index
                    while (index < nodeId.length && nodeId[index] != '.' && nodeId[index] != '[') index += 1
                    result += NodeSegment.Key(nodeId.substring(start, index))
                }
                '[' -> {
                    val end = nodeId.indexOf(']', index)
                    if (end < 0) return emptyList()
                    result += NodeSegment.Index(nodeId.substring(index + 1, end).toIntOrNull() ?: return emptyList())
                    index = end + 1
                }
                else -> index += 1
            }
        }
        return result
    }

    private fun appendKey(nodeId: String, key: String): String = if (nodeId == "$") "$.$key" else "$nodeId.$key"

    private fun isIdKey(key: String): Boolean =
        key == "id" || key == "ids" || key.endsWith("_id") || key.endsWith("_ids") || key.endsWith("Id") || key.endsWith("Ids")

    private sealed interface NodeSegment {
        data class Key(val name: String) : NodeSegment
        data class Index(val index: Int) : NodeSegment
    }

    private data class StringNode(
        val nodeId: String,
        val key: String?,
        val value: String,
        val escaped: Boolean,
        val streamKey: String,
    )

    private data class Tail(val nodeId: String, val tail: String)

    private data class ParsedEvent(
        val lines: List<String>,
        val dataLineIndex: Int,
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
        val tails: Map<String, Tail>,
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
