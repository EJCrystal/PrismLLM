package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.MAX_PROTOCOL_EVENT_BYTES
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

@Tag("unit")
class ProtocolLineReadTest {
    @Test
    fun whitespaceAndIndentedFieldsStayInTheRawEventWithoutSplittingItsData() = runBlocking {
        val raw = listOf(
            "  ", "event: response.completed", "data: {\"a\":", " ", "\t",
            " data: [DONE]", "\tdata: 1", "data: 2}",
        ).joinToString("\n")
        val reader = UpstreamSseReader(ByteReadChannel(raw + "\n\ndata: {}\n\n"), 64, 64)
        val first = checkNotNull(reader.next())
        assertEquals(raw, first.raw)
        assertEquals("{\"a\":\n2}", first.event?.payload)
        assertEquals("{\"a\":2}", first.event?.json.toString())
        assertEquals("{}", reader.next()?.event?.payload)
        assertNull(reader.next())
    }

    @Test
    fun multilineEventUsesUtf8PayloadLimitAndFlushesOnceAtEof() = runBlocking {
        val raw = "event: response.completed\ndata: {\"a\":\n: ping\ndata: \"中\"}"
        val limit = "{\"a\":\n\"中\"}".toByteArray().size
        val reader = UpstreamSseReader(ByteReadChannel(raw), 64, limit)
        val frame = checkNotNull(reader.next())
        assertEquals(raw, frame.raw)
        assertEquals("{\"a\":\"中\"}", frame.event?.json.toString())
        assertNull(reader.next())
        val tooLarge = UpstreamSseReader(ByteReadChannel(raw), 64, limit - 1)
        assertEquals("upstream_event_too_large", assertFailsWith<GatewayError> { tooLarge.next() }.code)
    }

    @Test
    fun lineLimitChecksUtf8BytesAndAllowsExactBoundaryWithOrWithoutDelimiter() = runBlocking {
        for (delimiter in listOf("\n", "\r\n", "")) {
            val line = "中🙂"
            assertEquals(line, readProtocolLine(ByteReadChannel(line + delimiter), 7))
            val error = assertFailsWith<GatewayError> { readProtocolLine(ByteReadChannel(line + delimiter), 6) }
            assertEquals("upstream_event_too_large", error.code)
        }
    }

    @Test
    fun prefixAndBodiesCountUtf8BytesIncludingEmptyLines() = runBlocking {
        val prefix = SsePrefix(5)
        prefix.add("中")
        prefix.add("")
        assertEquals(listOf("中", ""), prefix.lines.toList())
        assertEquals("upstream_prefix_too_large", assertFailsWith<GatewayError> { prefix.add("") }.code)
        prefix.clear()
        assertEquals(emptyList(), prefix.lines.toList())
        repeat(5) { prefix.add("") }
        assertEquals(List(5) { "" }, prefix.lines.toList())
        assertEquals("中", readBoundedBody(ByteReadChannel("中"), 3))
        val error = assertFailsWith<GatewayError> { readBoundedBody(ByteReadChannel("中x"), 3) }
        assertEquals("upstream_response_too_large", error.code)
        assertFalse(error.retryable)
    }

    @Test
    fun boundedReadsClassifyOversizedLinesWithoutLeakingTheirContents() = runBlocking {
        val data = "data: private-upstream-payload-" + "x".repeat(MAX_PROTOCOL_EVENT_BYTES)
        val error = assertFailsWith<GatewayError> {
            readProtocolLine(ByteReadChannel(data + "\n"), MAX_PROTOCOL_EVENT_BYTES + 6)
        }
        assertEquals(HttpStatusCode.BadGateway, error.status)
        assertEquals("upstream_event_too_large", error.code)
        assertEquals("upstream_error", error.type)
        assertFalse(error.retryable)
        assertFalse(error.message.contains("private-upstream-payload"))
    }

    @Test
    fun boundedNativeReadsStillAcceptLinesLargerThanProtocolLimit() = runBlocking {
        val data = "data: " + "x".repeat(MAX_PROTOCOL_EVENT_BYTES + 32)
        val upstream = ByteReadChannel(data + "\n")
        assertEquals(data, readProtocolLine(upstream, 4 * MAX_PROTOCOL_EVENT_BYTES))
        assertNull(readProtocolLine(upstream, 4 * MAX_PROTOCOL_EVENT_BYTES))
    }
}
