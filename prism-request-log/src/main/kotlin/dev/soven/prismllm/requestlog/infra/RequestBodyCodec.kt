package dev.soven.prismllm.requestlog.infra

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** 请求正文入库前的压缩编解码；压缩后再写入 bytea，避免 Base64 额外占用空间。 */
object RequestBodyCodec {
    private const val BUFFER_SIZE = 8 * 1024

    fun compress(body: String): ByteArray {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val output = ByteArrayOutputStream(maxOf(64, minOf(bytes.size / 4, BUFFER_SIZE)))
        GZIPOutputStream(output, BUFFER_SIZE).use { it.write(bytes) }
        return output.toByteArray()
    }

    fun decompress(bytes: ByteArray): String {
        val output = ByteArrayOutputStream()
        GZIPInputStream(bytes.inputStream(), BUFFER_SIZE).use { it.copyTo(output) }
        return output.toByteArray().toString(Charsets.UTF_8)
    }
}
