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
    private val data = SseEventBuffer(eventLimit)
    private var pendingLines: Iterator<String>? = null

    class Frame(val raw: String, val event: SseEvent?, val separator: Boolean = true)

    suspend fun next(idleTimeoutMs: Long? = null): Frame? {
        val first = readLine(idleTimeoutMs) ?: return null
        // 独立心跳立即转发，空行仍计入首数据前的字节预算。
        if (first.isEmpty() || first.startsWith(':')) return Frame(first, null, separator = false)
        try {
            var line = first
            var multiline: StringBuilder? = null
            var rawBytes = first.utf8Size()
            var lastDataEnd = 0
            while (true) {
                val event = data.feed(line)
                if (event != null) return Frame(multiline?.toString() ?: first, event)
                if (line.startsWith("data:")) lastDataEnd = multiline?.length ?: first.length
                val next = readLine(idleTimeoutMs)
                if (next == null || next.isEmpty()) {
                    val raw = multiline?.toString() ?: first
                    val complete = data.finish()
                    return Frame(raw, complete, separator = next != null || complete != null)
                }
                // 只有出现下一条独立 data 才补分隔。正常带空行的帧允许 event 和 id 写在 data 后面。
                data.finishBefore(next)?.let { complete ->
                    val raw = multiline?.toString() ?: first
                    pendingLines = if (lastDataEnd < raw.length) {
                        (raw.substring(lastDataEnd + 1).lineSequence() + next).iterator()
                    } else sequenceOf(next).iterator()
                    return Frame(raw.substring(0, lastDataEnd), complete)
                }
                // 限制正文以外的注释、字段与 data 前缀，避免无分隔符的上游持续占用内存。
                rawBytes += next.utf8Size() + 1L
                if (rawBytes > eventLimit + lineLimit.toLong()) throw eventTooLarge()
                val raw = multiline ?: StringBuilder(first).also { multiline = it }
                raw.append('\n').append(next)
                line = next
            }
        } catch (_: SseEventTooLargeException) {
            throw eventTooLarge()
        }
    }

    private suspend fun readLine(idleTimeoutMs: Long?): String? {
        pendingLines?.let { lines ->
            if (lines.hasNext()) return lines.next()
            pendingLines = null
        }
        return if (idleTimeoutMs == null) readProtocolLine(upstream, lineLimit)
        else withTimeout(idleTimeoutMs) { readProtocolLine(upstream, lineLimit) }
    }
}
