package dev.soven.prismllm.requestlog.infra

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RequestBodyCodecTest {
    @Test
    fun `round trips unicode nul and large repetitive bodies`() {
        val body = "{\"model\":\"vision\",\"messages\":\"中文\u0000😀\"}" + "x".repeat(64 * 1024)

        val compressed = RequestBodyCodec.compress(body)

        assertTrue(compressed.size < body.toByteArray(Charsets.UTF_8).size)
        assertEquals(body, RequestBodyCodec.decompress(compressed))
    }

    @Test
    fun `round trips empty body`() {
        val compressed = RequestBodyCodec.compress("")

        assertEquals("", RequestBodyCodec.decompress(compressed))
    }
}
