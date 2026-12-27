package dev.soven.prismllm.api

import okhttp3.Interceptor
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Socket
import okio.buffer
import java.net.ProtocolException

internal class UpstreamEventTooLarge : ProtocolException("Upstream WebSocket message too large")

/** 在 OkHttp 组装消息前检查长度。禁止压缩，保证帧负载字节数等于解码前的文本字节数。 */
internal fun limitUpstreamWebSocketFrames(limit: Int) = Interceptor { chain ->
    val request = chain.request().newBuilder().removeHeader("Sec-WebSocket-Extensions").build()
    val response = chain.proceed(request)
    val socket = response.socket ?: return@Interceptor response
    if (response.header("Sec-WebSocket-Extensions") != null) {
        socket.cancel()
        response.close()
        throw ProtocolException("Unexpected WebSocket extension")
    }
    val bounded = object : Socket by socket {
        override val source = UpstreamFrameSource(socket.source.buffer(), limit)
    }
    response.newBuilder().socket(bounded).build()
}

/** 只检查服务端帧头，原样交给 OkHttp 处理分片、控制帧和关闭握手。每次读取最多到当前帧末尾。 */
internal class UpstreamFrameSource(
    private val input: BufferedSource,
    private val limit: Int,
) : ForwardingSource(input) {
    private var remaining = 0L
    private var fragmentedBytes: Long? = null

    override fun read(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0)
        if (byteCount == 0L) return 0L
        if (remaining == 0L) {
            if (input.exhausted()) return -1L
            remaining = checkedFrameSize()
        }
        val read = input.read(sink, minOf(remaining, byteCount))
        if (read > 0) remaining -= read
        return read
    }

    private fun checkedFrameSize(): Long {
        input.require(2)
        val first = input.buffer[0].toInt() and 0xff
        val lengthCode = input.buffer[1].toInt() and 0xff
        if (first and 0x70 != 0 || lengthCode >= 128) throw ProtocolException("Reserved bits or masked server frame")
        val final = first and 0x80 != 0
        val opcode = first and 0x0f
        if (opcode in 8..10) {
            if (!final || lengthCode > 125) throw ProtocolException("Invalid control frame")
            return 2L + lengthCode
        }
        val previous = when (opcode) {
            0 -> fragmentedBytes ?: throw ProtocolException("Unexpected continuation")
            1 -> if (fragmentedBytes == null) 0L else throw ProtocolException("Missing continuation")
            else -> throw ProtocolException("Expected text message")
        }
        val extended = when (lengthCode) {
            126 -> 2
            127 -> 8
            else -> 0
        }
        input.require(2L + extended)
        var length = if (extended == 0) lengthCode.toLong() else 0L
        repeat(extended) { length = (length shl 8) or (input.buffer[2L + it].toLong() and 0xff) }
        if (length < 0 || length > limit - previous) throw UpstreamEventTooLarge()
        fragmentedBytes = if (final) null else previous + length
        return 2L + extended + length
    }
}
