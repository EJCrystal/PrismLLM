package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.MAX_PROTOCOL_EVENT_BYTES
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.ResponsesOutcome
import dev.soven.prismllm.protocol.UsageParser
import dev.soven.prismllm.proxy.parseResponsesStreamText
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class ProtocolLineReadTest {
    @Test
    fun trailingEventNameSurvivesEofAndAdjacentDoneAcrossProxyProbeAndConverter() = runBlocking {
        val delta = """data: {"type":"response.output_text.delta","delta":"partial"}"""
        val failure = """data: {"response":{"error":{"message":"failed"},"usage":{"total_tokens":9}}}""" + "\nevent: response.failed"
        for (separator in listOf("\n\n", "\n")) for (ending in listOf("", "\n\ndata: [DONE]", "\ndata: [DONE]")) {
            val stream = delta + separator + failure + ending
            val reader = UpstreamSseReader(ByteReadChannel(stream), 256, 256)
            assertEquals(delta, reader.next()?.raw)
            val terminal = assertNotNull(reader.next())
            assertEquals(failure, terminal.raw)
            val event = assertNotNull(terminal.event?.typedJson)
            assertEquals(ResponsesOutcome.FAILED, ResponsesOutcome.fromEvent(event))
            assertEquals(9L, UsageParser.fromResponsesJson(event)?.total)
            if (ending.isNotEmpty()) assertEquals("data: [DONE]", reader.next()?.raw)
            assertNull(reader.next())

            val probe = assertNotNull(parseResponsesStreamText(stream))
            assertNull(probe["stream_truncated"])
            assertNotNull(probe["error"])
            val converter = ProtocolConversion.streamConverter(GatewayProtocol.MESSAGES, GatewayProtocol.RESPONSES, "m")!!
            val output = stream.lines().flatMap { converter.feed(it) } + converter.finish()
            assertTrue(converter.failed)
            assertEquals(1, output.count { it == "event: error" })
            assertFalse(output.contains("event: message_stop"))
        }
    }

    @Test
    fun namedAdjacentEventsKeepIndependentTypesAndRawData() = runBlocking {
        val first = "event: response.output_text.delta\ndata: {\"delta\":\"Hi\"}"
        val second = "event: response.failed\ndata: {\"response\":\ndata: {\"status\":\"failed\"}}"
        val explicit = "event: error\ndata: {\"type\":\"response.completed\"}"
        val stream = "$first\n$second\n\n$explicit\n\nevent: response.failed\n\ndata: {}"
        val reader = UpstreamSseReader(ByteReadChannel(stream), 128, 128)
        val delta = assertNotNull(reader.next())
        assertEquals(first, delta.raw)
        assertNull(delta.event?.json?.get("type"))
        assertEquals(JsonPrimitive("response.output_text.delta"), delta.event?.typedJson?.get("type"))
        val failed = assertNotNull(reader.next())
        assertEquals(second, failed.raw)
        assertEquals(ResponsesOutcome.FAILED, ResponsesOutcome.fromEvent(assertNotNull(failed.event?.typedJson)))
        assertEquals(ResponsesOutcome.COMPLETED, ResponsesOutcome.fromEvent(assertNotNull(reader.next()?.event?.typedJson)))
        val metadataOnly = assertNotNull(reader.next())
        assertEquals("event: response.failed", metadataOnly.raw)
        assertNull(metadataOnly.event)
        assertNull(assertNotNull(reader.next()?.event?.typedJson)["type"])
        assertNull(reader.next())
    }

    @Test
    fun metadataBeforeAnAdjacentEventConsumesOnlyItsOwnByteBudget() = runBlocking {
        val first = "data: {\"x\":\"" + "x".repeat(50) + "\"}"
        val id = "id: " + "界".repeat(20)
        val second = "$id\nevent: update\ndata: {}"
        for (separator in listOf("\n", "\n\n")) {
            val reader = UpstreamSseReader(ByteReadChannel(first + separator + second), 64, 64)
            assertEquals(first, reader.next()?.raw)
            assertEquals(second, reader.next()?.raw)
            assertNull(reader.next())
        }

        // 没有下一条数据时，字段仍属于原事件，不能绕开该事件的原文上限。
        val oversized = UpstreamSseReader(ByteReadChannel("$first\n$id\n\n"), 64, 64)
        assertEquals("upstream_event_too_large", assertFailsWith<GatewayError> { oversized.next() }.code)
    }

    @Test
    fun lastEventFieldAppliesToCurrentBlockAndResetsAtBlankLine() = runBlocking {
        val block = "event: response.completed\ndata: {}\nevent: response.failed"
        val reader = UpstreamSseReader(ByteReadChannel("$block\n\ndata: {}\n\n"), 128, 128)
        val failed = assertNotNull(reader.next())
        assertEquals(block, failed.raw)
        assertEquals(ResponsesOutcome.FAILED, ResponsesOutcome.fromEvent(assertNotNull(failed.event?.typedJson)))
        assertNull(assertNotNull(reader.next()?.event?.typedJson)["type"])
        assertNull(reader.next())
    }

    @Test
    fun onlyAdjacentObjectsWithoutABlankLineTransferMetadataToTheNextFrame() = runBlocking {
        val data = "data: {}"
        val fields = "id: 8\nevent: update"
        for (end in listOf("\n\n", "")) {
            val reader = UpstreamSseReader(ByteReadChannel("$data\n$fields$end"), 64, 64)
            val complete = assertNotNull(reader.next())
            assertEquals("$data\n$fields", complete.raw)
            assertEquals(JsonPrimitive("update"), complete.event?.typedJson?.get("type"))
            assertNull(reader.next())
        }
        val missing = UpstreamSseReader(ByteReadChannel("$data\n$fields\n$data\n$data"), 64, 64)
        val first = assertNotNull(missing.next())
        assertEquals(data, first.raw)
        assertNull(assertNotNull(first.event?.typedJson)["type"])
        val second = assertNotNull(missing.next())
        assertEquals("$fields\n$data", second.raw)
        assertEquals(JsonPrimitive("update"), second.event?.typedJson?.get("type"))
        assertNull(assertNotNull(missing.next()?.event?.typedJson)["type"])
        assertNull(missing.next())
    }

    @Test
    fun consecutiveChatDataLinesKeepSeparateUsageAndDoneFramesAtEof() = runBlocking {
        val delta = """{"choices":[{"delta":{"content":"hello"}}]}"""
        val usage = """{"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}"""
        val stream = "data: $delta\ndata:$usage\ndata: [DONE]"
        val reader = UpstreamSseReader(ByteReadChannel(stream), 128, usage.toByteArray().size)

        val first = assertNotNull(reader.next())
        assertEquals("data: $delta", first.raw)
        assertEquals(delta, first.event?.payload)
        assertTrue(first.separator)
        val measured = assertNotNull(reader.next())
        assertEquals("data:$usage", measured.raw)
        assertEquals(6L, UsageParser.fromJson(assertNotNull(measured.event?.json))?.total)
        assertTrue(measured.separator)
        val done = assertNotNull(reader.next())
        assertEquals("data: [DONE]", done.raw)
        assertEquals("[DONE]", done.event?.payload)
        assertNull(reader.next())
    }

    @Test
    fun consecutiveResponsesEventsKeepTheTerminalOutcomeAndUsageWithOrWithoutTrailingBlankLine() = runBlocking {
        val delta = """{"type":"response.output_text.delta","delta":"hello"}"""
        val terminal = """{"type":"response.completed","response":{"usage":{"total_tokens":7}}}"""
        for (ending in listOf("", "\r\n", "\r\n\r\n")) {
            val stream = "data: $delta\r\ndata: $terminal$ending"
            val reader = UpstreamSseReader(ByteReadChannel(stream), 256, 256)
            assertEquals(delta, reader.next()?.event?.payload)
            val event = assertNotNull(reader.next()?.event?.json)
            assertEquals(ResponsesOutcome.COMPLETED, ResponsesOutcome.fromEvent(event))
            assertEquals(7L, UsageParser.fromResponsesJson(event)?.total)
            assertNull(reader.next())
        }
    }

    @Test
    fun nestedObjectOnItsOwnDataLineStaysInTheMultilineEvent() = runBlocking {
        val start = """{"type":"response.completed","response":"""
        val nested = """{"usage":{"total_tokens":9}}"""
        val raw = "event: response.completed\ndata: $start\ndata: $nested\n: ping\ndata: }\ndata:"
        val reader = UpstreamSseReader(ByteReadChannel("$raw\n\ndata: [DONE]"), 128, 128)
        val frame = assertNotNull(reader.next())
        assertEquals(raw, frame.raw)
        assertEquals("$start\n$nested\n}\n", frame.event?.payload)
        val event = assertNotNull(frame.event?.json)
        assertEquals(ResponsesOutcome.COMPLETED, ResponsesOutcome.fromEvent(event))
        assertEquals(9L, UsageParser.fromResponsesJson(event)?.total)
        assertEquals("[DONE]", reader.next()?.event?.payload)
        assertNull(reader.next())
    }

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
