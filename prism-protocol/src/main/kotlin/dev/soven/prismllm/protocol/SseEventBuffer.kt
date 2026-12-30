package dev.soven.prismllm.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 一次 SSE 事件。转换与用量统计共用同一次 JSON 解析。 */
class SseEvent internal constructor(
    val payload: String,
    internal val sizeBytes: Int,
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

/** 按空行分隔事件，保留多行 data 间的换行。单行事件不复制正文。 */
class SseEventBuffer(private val limit: Int) {
    private var first: String? = null
    private var multiline: StringBuilder? = null
    private var singleLineJson: JsonObject? = null
    private var eventName: String? = null
    private var nameAfterData: String? = null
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
        sizeBytes = 0
        endsWithBrace = false
        invalidBoundary = false
    }

    fun feed(line: String, parsed: JsonObject? = null): SseEvent? {
        // 只有原始空行分隔事件，纯空白行和带缩进的字段名都应忽略。
        if (line.isEmpty()) return finish()
        if (line.startsWith("event:") || line == "event") {
            val name = line.substringAfter(':', "").trim()
            // 缺少帧间空行时，data 后的名字可能属于下一帧，直到看到下一行 data 才能确定。
            if (pending) nameAfterData = name else eventName = name
            return null
        }
        if (!line.startsWith("data:")) return null
        nameAfterData?.let { eventName = it }
        nameAfterData = null
        val data = line.removePrefix("data:").trim()
        if (data.isNotEmpty()) endsWithBrace = data.endsWith('}')
        val separator = if (pending) 1 else 0
        val remaining = limit - sizeBytes - separator
        if (data.length > remaining) throw SseEventTooLargeException()
        val bytes = data.toByteArray(Charsets.UTF_8).size
        if (bytes > remaining) throw SseEventTooLargeException()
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

    /** 兼容省略空行的上游。仅在上一段已是完整 JSON 对象时补分隔，调用方仍需处理新行。 */
    fun finishBefore(line: String): SseEvent? {
        if (!endsWithBrace || invalidBoundary || !line.startsWith("data:")) return null
        val value = line.removePrefix("data:").trim()
        if (!value.startsWith('{') && value != "[DONE]") return null
        // [DONE] 是独立结束标记，前面的后置 event 属于已读完的 JSON 帧。
        val trailingName = nameAfterData.takeIf { value == "[DONE]" }
        val event = pendingEvent(trailingName) ?: return null
        if (event.json == null) {
            // 畸形帧只尝试一次，避免每行重新解析不断增长的缓冲区。
            invalidBoundary = true
            return null
        }
        val nextName = if (event.usesTrailingName) null else nameAfterData
        clear()
        eventName = nextName
        return event
    }

    private fun pendingEvent(trailingName: String?): SseEvent? {
        val payload = multiline?.toString() ?: first ?: return null
        return SseEvent(payload, sizeBytes, singleLineJson, trailingName ?: eventName, trailingName != null)
    }

    fun finish(): SseEvent? {
        val event = pendingEvent(nameAfterData)
        clear()
        return event
    }
}
