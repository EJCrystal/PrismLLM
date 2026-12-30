package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.SseEvent
import dev.soven.prismllm.protocol.SseEventBuffer
import dev.soven.prismllm.protocol.SseEventTooLargeException
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.charsets.TooLongLineException
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.withTimeout
import kotlinx.io.readString
import okio.utf8Size

/** 在 preparePost.execute 中多读一个字节，区分刚好达到限制和溢出。 */
internal suspend fun readBoundedBody(upstream: ByteReadChannel, limit: Int): String {
    val buffer = upstream.readBuffer(limit.toLong() + 1)
    if (buffer.size > limit) {
        upstream.cancel()
        throw GatewayError(
            HttpStatusCode.BadGateway,
            "upstream_response_too_large",
            "上游响应超过 $limit 字节上限", "api_error", retryable = false,
        )
    }
    upstream.closedCause?.let { throw it }
    return buffer.readString()
}

/** 只暂存首数据前的 SSE 行。每行计入换行符，空行也消耗预算。 */
internal class SsePrefix(private val limit: Int) {
    private var used = 0L
    // 连续心跳和空行也可能达到数百万行，避免为每行永久持有独立对象。
    private var buffer = StringBuilder()
    private var count = 0
    val lines: Sequence<String> get() = buffer.lineSequence().take(count)

    fun add(line: String) {
        used += line.utf8Size() + 1L
        if (used > limit) throw GatewayError(
            HttpStatusCode.BadGateway, "upstream_prefix_too_large",
            "上游首数据前的缓冲超过大小上限", "upstream_error", retryable = false,
        )
        buffer.append(line).append('\n')
        count++
    }

    fun clear() {
        buffer = StringBuilder()
        count = 0
        used = 0
    }
}

/** 按字节限制行长，同时接受 CR、LF、CRLF 和没有换行符的最后一行。 */
@Suppress("DEPRECATION") // readLineStrict 不接受最后一行没有换行符，readLine 不限制字节数。
internal suspend fun readProtocolLine(
    upstream: ByteReadChannel,
    maxLineBytes: Int,
): String? = try {
    upstream.readUTF8Line(max = maxLineBytes)
} catch (_: TooLongLineException) {
    throw eventTooLarge()
}

private fun eventTooLarge() = GatewayError(
    HttpStatusCode.BadGateway, "upstream_event_too_large", "上游流单个事件超过大小上限", "upstream_error",
)

/** 原生转发保留 event、id、注释与 data 的原文。每个完整事件只消费一个空行分隔符。 */
internal class UpstreamSseReader(
    private val upstream: ByteReadChannel,
    private val lineLimit: Int,
    private val eventLimit: Int,
) {
    private val rawLimit = eventLimit.toLong() + lineLimit
    private val data = SseEventBuffer(eventLimit, rawLimit)
    private var pendingDataLine: String? = null
    private var pendingFields: RawLines? = null

    class Frame(val raw: String, val event: SseEvent?, val separator: Boolean = true)

    suspend fun next(idleTimeoutMs: Long? = null): Frame? {
        val first = pendingDataLine ?: readLine(idleTimeoutMs) ?: return null
        // 独立心跳立即转发，空行仍计入首数据前的字节预算。
        if (first.isEmpty() || first.startsWith(':')) return Frame(first, null, separator = false)
        val raw = pendingFields ?: RawLines()
        pendingFields = null
        pendingDataLine = null
        var fields: RawLines? = null
        var line: String? = first
        try {
            while (!line.isNullOrEmpty()) {
                if (line.startsWith("data:")) {
                    // 预读行归下一帧，帧间字段跟随解析后的事件名归属。
                    val previous = data.finishBefore(line)
                    if (previous != null) {
                        if (previous.usesTrailingName && fields != null) {
                            raw.add(fields.toString())
                        } else {
                            pendingFields = fields
                        }
                        pendingDataLine = line
                        return Frame(raw.toString(), previous)
                    }
                    if (fields != null) {
                        raw.add(fields.toString())
                        fields = null
                    }
                    raw.add(line)
                    val event = data.feed(line)
                    if (event != null) return Frame(raw.toString(), event)
                } else {
                    data.feed(line)
                    if (data.pending) {
                        // data 后的 id、event 和注释可能属于下一帧，暂按独立的字节上限缓冲。
                        if (fields == null) fields = RawLines()
                        fields.add(line)
                    } else {
                        raw.add(line)
                    }
                }
                line = readLine(idleTimeoutMs)
            }
            if (fields != null) raw.add(fields.toString())
            val complete = data.finish()
            return Frame(raw.toString(), complete, separator = line != null || complete != null)
        } catch (_: SseEventTooLargeException) {
            throw eventTooLarge()
        }
    }

    /** 单行事件复用原字符串，多行事件按 UTF-8 字节计入字段名与换行。 */
    private inner class RawLines {
        private var first: String? = null
        private var multiline: StringBuilder? = null
        private var bytes = 0L

        fun add(line: String) {
            val initial = first
            bytes += line.utf8Size() + if (initial == null) 0 else 1
            if (bytes > rawLimit) throw eventTooLarge()
            if (initial == null) {
                first = line
            } else {
                val buffer = multiline ?: StringBuilder(initial).also { multiline = it }
                buffer.append('\n').append(line)
            }
        }

        override fun toString(): String = multiline?.toString() ?: first.orEmpty()
    }

    private suspend fun readLine(idleTimeoutMs: Long?): String? = if (idleTimeoutMs == null) {
        readProtocolLine(upstream, lineLimit)
    } else {
        withTimeout(idleTimeoutMs) { readProtocolLine(upstream, lineLimit) }
    }
}
