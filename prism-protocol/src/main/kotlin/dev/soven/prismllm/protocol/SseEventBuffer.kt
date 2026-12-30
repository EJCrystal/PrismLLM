package dev.soven.prismllm.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 一次 SSE 事件。转换与用量统计共用同一次 JSON 解析。 */
class SseEvent internal constructor(
    val payload: String,
    internal val sizeBytes: Long,
    parsed: JsonObject?,
    eventName: String?,
    /** 原生转发时，data 后的字段是否已用于当前事件。 */
    val usesTrailingName: Boolean,
) {
    val json: JsonObject? = parsed ?: if (payload == "[DONE]") null else try {
        Json.parseToJsonElement(payload) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    /** 探测、协议转换和计费共用的事件视图。显式 JSON 类型优先，原文与原始 JSON 保持可用。 */
    val typedJson: JsonObject? = if (json != null && !eventName.isNullOrEmpty() && json.string("type").isNullOrBlank()) {
        JsonObject(json + ("type" to JsonPrimitive(eventName)))
    } else json
}

internal const val SSE_EVENT_TOO_LARGE = "上游流单个事件超过大小上限"
class SseEventTooLargeException : IllegalArgumentException(SSE_EVENT_TOO_LARGE)

/** data 正文保留行间换行。事件上限还包含字段行，原生透传可单独指定含字段的原文预算。 */
class SseEventBuffer(private val limit: Int, private val eventLimit: Long = limit.toLong()) {
    private var first: String? = null
    private var multiline: StringBuilder? = null
    private var singleLineJson: JsonObject? = null
    private var eventName: String? = null
    private var nameAfterData: String? = null
    private var fieldBytes = 0L
    private var fieldsAfterDataBytes = 0L
    private var sizeBytes = 0
    private var endsWithBrace = false
    private var invalidBoundary = false
    val pending: Boolean get() = first != null

    internal fun clear() {
        first = null
        multiline = null
        singleLineJson = null
        eventName = null
        nameAfterData = null
        fieldBytes = 0L
        fieldsAfterDataBytes = 0L
        sizeBytes = 0
        endsWithBrace = false
        invalidBoundary = false
    }

    fun feed(line: String, parsed: JsonObject? = null): SseEvent? {
        // 只有原始空行分隔事件，纯空白行和带缩进的字段名都应忽略。
        if (line.isEmpty()) return finish()
        if (!line.startsWith("data:")) {
            // 字段及其换行逐行累计，覆盖 event 名称也不退还字节。帧间字段先独立限额，归属确定后合并。
            val used = if (pending) fieldsAfterDataBytes else fieldBytes
            val bytes = utf8Bytes(line, eventLimit - used - 1) + 1L
            if (pending) fieldsAfterDataBytes += bytes else fieldBytes += bytes
            if (line.startsWith("event:") || line == "event") {
                val name = line.substringAfter(':', "").trim()
                if (pending) nameAfterData = name else eventName = name
            }
            return null
        }
        fieldBytes += fieldsAfterDataBytes
        fieldsAfterDataBytes = 0L
        nameAfterData?.let { eventName = it }
        nameAfterData = null
        val data = line.removePrefix("data:").trim()
        if (data.isNotEmpty()) endsWithBrace = data.endsWith('}')
        val separator = if (pending) 1 else 0
        val remaining = minOf(limit.toLong(), eventLimit - fieldBytes) - sizeBytes - separator
        val bytes = utf8Bytes(data, remaining)
        sizeBytes += separator + bytes
        val previous = first
        if (previous == null) {
            first = data
            singleLineJson = parsed
            if (data == "[DONE]") return finish()
        } else {
            singleLineJson = null
            val buffer = multiline ?: StringBuilder(previous).also { multiline = it }
            buffer.append('\n').append(data)
        }
        return null
    }

    private fun utf8Bytes(value: String, remaining: Long): Int {
        if (value.length > remaining) throw SseEventTooLargeException()
        val bytes = value.toByteArray(Charsets.UTF_8).size
        if (bytes > remaining) throw SseEventTooLargeException()
        return bytes
    }

    /** 兼容省略空行的上游。仅在上一段已是完整 JSON 对象时补分隔，调用方仍需处理新行。 */
    fun finishBefore(line: String): SseEvent? {
        if (!endsWithBrace || invalidBoundary || !line.startsWith("data:")) return null
        val value = line.removePrefix("data:").trim()
        val adjacentObject = value.startsWith('{')
        if (!adjacentObject && value != "[DONE]") return null
        // 仅两个 JSON 对象之间省略空行时，把夹在中间的 event 留给下一帧。[DONE] 本身不需要事件名。
        val carryFields = adjacentObject || nameAfterData == null
        val event = pendingEvent(useTrailingFields = !carryFields) ?: return null
        if (event.json == null) {
            // 畸形帧只尝试一次，避免每行重新解析不断增长的缓冲区。
            invalidBoundary = true
            return null
        }
        val nextName = if (carryFields) nameAfterData else null
        val nextBytes = if (carryFields) fieldsAfterDataBytes else 0L
        clear()
        eventName = nextName
        fieldBytes = nextBytes
        return event
    }

    private fun pendingEvent(useTrailingFields: Boolean = true): SseEvent? {
        val totalBytes = sizeBytes + fieldBytes + if (useTrailingFields) fieldsAfterDataBytes else 0L
        if (totalBytes > eventLimit) throw SseEventTooLargeException()
        val payload = multiline?.toString() ?: first ?: return null
        val trailingName = nameAfterData.takeIf { useTrailingFields }
        return SseEvent(payload, totalBytes, singleLineJson, trailingName ?: eventName, trailingName != null)
    }

    /** SSE 以空行分发事件，块内最后一个 event 生效，随后清空名称。网关也兼容在 EOF 直接结束的末帧。 */
    fun finish(): SseEvent? {
        val event = pendingEvent()
        clear()
        return event
    }
}
