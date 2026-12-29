package dev.soven.prismllm.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** 一次 SSE 事件。转换与用量统计共用同一次 JSON 解析。 */
class SseEvent internal constructor(
    val payload: String,
    internal val sizeBytes: Int,
    parsed: JsonObject?,
) {
    val json: JsonObject? = parsed ?: if (payload == "[DONE]") null else try {
        Json.parseToJsonElement(payload) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal const val SSE_EVENT_TOO_LARGE = "上游流单个事件超过大小上限"
class SseEventTooLargeException : IllegalArgumentException(SSE_EVENT_TOO_LARGE)

/** 按空行分隔事件，保留多行 data 间的换行。单行事件不复制正文。 */
class SseEventBuffer(private val limit: Int) {
    private var first: String? = null
    private var multiline: StringBuilder? = null
    private var singleLineJson: JsonObject? = null
    private var sizeBytes = 0
    val pending: Boolean get() = first != null

    internal fun clear() {
        first = null
        multiline = null
        singleLineJson = null
        sizeBytes = 0
    }

    fun feed(line: String, parsed: JsonObject? = null): SseEvent? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return finish()
        if (!trimmed.startsWith("data:")) return null
        val data = trimmed.removePrefix("data:").trimStart()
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

    fun finish(): SseEvent? {
        val payload = multiline?.toString() ?: first ?: return null
        val event = SseEvent(payload, sizeBytes, singleLineJson)
        clear()
        return event
    }
}
