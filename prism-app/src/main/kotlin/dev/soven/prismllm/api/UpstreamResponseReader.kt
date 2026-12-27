package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.charsets.TooLongLineException
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readUTF8Line
import kotlinx.io.readString

/** 搜索会话原有的单轮模型响应上限。 */
internal const val SEARCH_BODY_LIMIT_BYTES = 8 * 1024 * 1024

/** 在 preparePost.execute 中多读一个字节，区分刚好达到限制和溢出。 */
internal suspend fun readBoundedBody(upstream: ByteReadChannel, limit: Int, search: Boolean = false): String {
    val buffer = upstream.readBuffer(limit.toLong() + 1)
    if (buffer.size > limit) {
        upstream.cancel()
        throw GatewayError(
            HttpStatusCode.BadGateway,
            if (search) "upstream_invalid_response" else "upstream_response_too_large",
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
        used += line.toByteArray(Charsets.UTF_8).size + 1L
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
    throw GatewayError(
        HttpStatusCode.BadGateway,
        "upstream_event_too_large",
        "上游流单个事件超过大小上限",
        "upstream_error",
        retryable = false,
    )
}
