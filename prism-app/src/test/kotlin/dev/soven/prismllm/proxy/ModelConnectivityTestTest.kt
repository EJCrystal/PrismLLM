package dev.soven.prismllm.proxy

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.protocol.extractReportedModel
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.KeyCredentialResolver
import dev.soven.prismllm.shared.domain.UpstreamProtocolOverrides
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertNotNull
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

@Tag("component")
class ModelConnectivityTestTest {
    @Test
    fun adjacentDoneStopsProbeBeforeLateCompletion() {
        val result = parseResponsesStreamText(
            """data: {"type":"response.output_text.delta","delta":"partial"}
                |data: [DONE]
                |data: {"type":"response.completed","response":{"model":"late","usage":{"total_tokens":99}}}""".trimMargin(),
        )
        assertEquals("partial", collectText(result?.get("output_text")))
        assertEquals(true, result?.get("stream_truncated")?.jsonPrimitive?.boolean)
        assertNull(result?.get("model"))
        assertNull(result?.get("usage"))
    }

    @Test
    fun firstProbeFailureKeepsItsUsageBeforeAdjacentDoneAndLateSuccess() {
        val result = parseResponsesStreamText(
            """event: response.failed
                |data: {"response":{"error":{"message":"failed"},"usage":{"total_tokens":7}}}
                |data: [DONE]
                |data: {"type":"response.completed","response":{"usage":{"total_tokens":99}}}""".trimMargin(),
        )
        assertEquals("failed", result?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.content)
        assertEquals(7L, extractModelTestUsage(GatewayProtocol.RESPONSES, result)?.total)
        assertNull(result?.get("stream_truncated"))
    }

    @Test
    fun consecutiveProbeDataLinesPreserveCompletionAtEof() {
        val result = parseResponsesStreamText(
            """data: {"type":"response.output_text.delta","delta":"OK"}
                |data: {"type":"response.completed","response":{"usage":{"total_tokens":5}}}""".trimMargin(),
        )
        assertEquals("OK", collectText(result?.get("output_text")))
        assertEquals(5L, extractModelTestUsage(GatewayProtocol.RESPONSES, result)?.total)
        assertNull(result?.get("error"))
    }

    @Test
    fun multipleDataLinesInTheFinalProbeEventPreserveUsage() {
        val result = parseResponsesStreamText(
            """data: {"type":"response.completed",
                |data: "response":{"model":"m","usage":{"total_tokens":7}}}""".trimMargin(),
        )
        assertEquals("m", result?.get("model")?.jsonPrimitive?.content)
        assertEquals(7L, extractModelTestUsage(GatewayProtocol.RESPONSES, result)?.total)
        assertNull(result?.get("error"))
    }

    @Test
    fun adjacentNamedProbeEventsPreserveDeltasAndMultilineCompletionAtEof() {
        val result = parseResponsesStreamText(
            """event: response.output_text.delta
                |data: {"delta":"OK"}
                |event: response.completed
                |data: {"response":{"model":"m"},
                |data: "usage":{"total_tokens":7}}""".trimMargin(),
        )
        assertEquals("OK", collectText(result?.get("output_text")))
        assertEquals("m", result?.get("model")?.jsonPrimitive?.content)
        assertEquals(7L, extractModelTestUsage(GatewayProtocol.RESPONSES, result)?.total)
        assertNull(result?.get("stream_truncated"))
        assertNull(result?.get("error"))
    }

    @Test
    fun probeEventNameIsScopedToOneEventAndExplicitJsonTypeTakesPrecedence() {
        val failure = parseResponsesStreamText(
            """event: response.completed
                |
                |data: {"response":{"model":"ignored"}}
                |
                |event: error
                |data: {"message":"unavailable"}""".trimMargin(),
        )
        assertEquals("unavailable", failure?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.content)
        assertNull(failure?.get("stream_truncated"))
        val explicit = parseResponsesStreamText(
            """event: error
                |data: {"type":"response.completed","response":{"model":"explicit"}}""".trimMargin(),
        )
        assertEquals("explicit", explicit?.get("model")?.jsonPrimitive?.content)
        assertNull(explicit?.get("error"))
    }

    @Test
    fun `builds chat body with prompt and no reasoning effort`() {
        val body = Json.parseToJsonElement(
            buildModelTestBody(
                protocol = GatewayProtocol.CHAT_COMPLETIONS,
                model = "gpt-test",
                prompt = "say ok",
                maxOutputTokens = 128,
            ),
        ).jsonObject

        assertEquals("gpt-test", body["model"]?.jsonPrimitive?.content)
        assertNull(body["reasoning_effort"])
        assertEquals("say ok", body["messages"]?.jsonArray?.first()?.jsonObject?.get("content")?.jsonPrimitive?.content)
    }

    @Test
    fun `builds responses body without reasoning effort`() {
        val body = Json.parseToJsonElement(
            buildModelTestBody(
                protocol = GatewayProtocol.RESPONSES,
                model = "gpt-test",
                prompt = "say ok",
                maxOutputTokens = 128,
            ),
        ).jsonObject

        assertNull(body["reasoning"])
        assertFalse(body.containsKey("store") && body["store"]?.jsonPrimitive?.content == "true")
        assertEquals(false, body["store"]?.jsonPrimitive?.boolean)
        val input = body["input"]?.jsonArray
        assertEquals(1, input?.size)
        val item = input?.first()?.jsonObject
        assertEquals("message", item?.get("type")?.jsonPrimitive?.content)
        assertEquals("user", item?.get("role")?.jsonPrimitive?.content)
        val content = item?.get("content")?.jsonArray?.first()?.jsonObject
        assertEquals("input_text", content?.get("type")?.jsonPrimitive?.content)
        assertEquals("say ok", content?.get("text")?.jsonPrimitive?.content)
    }

    @Test
    fun `messages body omits reasoning effort`() {
        val body = Json.parseToJsonElement(
            buildModelTestBody(
                protocol = GatewayProtocol.MESSAGES,
                model = "claude-test",
                prompt = "say ok",
                maxOutputTokens = 128,
            ),
        ).jsonObject

        assertNull(body["reasoning_effort"])
        assertNull(body["reasoning"])
    }


    @Test
    fun `responses stream test body aggregates sse deltas and completed event`() {
        val body = parseResponsesStreamText(
            listOf(
                "event: response.output_text.delta",
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"OK\"}",
                "",
                "event: response.completed",
                "data: {\"type\":\"response.completed\",\"response\":{\"model\":\"gpt-6-luna\"},\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        assertEquals("OK", collectText(body?.get("output_text")))
        assertEquals("gpt-6-luna", body?.get("model")?.jsonPrimitive?.content)
        val usage = extractModelTestUsage(GatewayProtocol.RESPONSES, body)
        assertEquals(3L, usage?.input)
        assertEquals(2L, usage?.output)
    }

    @Test
    fun `responses stream with completed-only event extracts output array and usage`() {
        val body = parseResponsesStreamText(
            listOf(
                "event: response.completed",
                "data: {\"type\":\"response.completed\",\"response\":{\"model\":\"gpt-5.6-terra\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"terra ok\"}]}],\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        assertEquals("terra ok", collectText(body?.get("output_text")))
        val output = body?.get("output")?.jsonArray
        assertEquals(1, output?.size)
        assertEquals("message", output?.first()?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun `responses stream terminated by response failed reports error`() {
        val body = parseResponsesStreamText(
            listOf(
                "event: response.output_text.delta",
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}",
                "event: response.failed",
                "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"server_error\",\"message\":\"boom\"}}}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        val error = body?.get("error")?.jsonObject
        assertEquals("boom", error?.get("message")?.jsonPrimitive?.content)
    }

    @Test
    fun `http 200 stream with error events reports failure with message`() = runBlocking {
        val sseBody = listOf(
            "event: response.output_text.delta",
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}",
            "event: error",
            "data: {\"type\":\"error\",\"code\":\"server_error\",\"message\":\"stream boom\"}",
        ).joinToString("\n")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/responses") { exchange ->
            val bytes = sseBody.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val channel = ChannelRecord(
                id = "provider",
                name = "provider",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                authType = "bearer",
                protocols = listOf(GatewayProtocol.RESPONSES),
                enabled = true,
                createdAt = 0,
                updatedAt = 0,
                modelMappings = listOf(ChannelModelRecord("gpt-6-luna")),
            )
            val result = testChannelModelConnectivity(
                channel = channel,
                credentialRef = testKey(),
                credentials = KeyCredentialResolver { "access-token" },
                model = "gpt-6-luna",
                protocol = GatewayProtocol.RESPONSES,
                prompt = "say ok",
                httpClient = HttpClient(Java),
            )
            assertFalse(result.success)
            assertEquals(200, result.statusCode)
            assertEquals("stream boom", result.errorMessage)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `truncated stream without termination event reports failure`() {
        val body = parseResponsesStreamText(
            listOf(
                "event: response.output_text.delta",
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        assertNotNull(body?.get("stream_truncated"))
        val error = body?.get("error")?.jsonObject
        assertEquals("上游流式响应未收到终止事件，连接可能中断", error?.get("message")?.jsonPrimitive?.content)
    }

    @Test
    fun `terminated stream does not carry truncation marker`() {
        val body = parseResponsesStreamText(
            listOf(
                "event: response.completed",
                "data: {\"type\":\"response.completed\",\"response\":{\"model\":\"m\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        assertNull(body?.get("stream_truncated"))
    }

    @Test
    fun `truncated 200 stream reports failure via caller`() = runBlocking {
        val sseBody = listOf(
            "event: response.output_text.delta",
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}",
        ).joinToString("\n")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/responses") { exchange ->
            val bytes = sseBody.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val channel = ChannelRecord(
                id = "provider",
                name = "provider",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                authType = "bearer",
                protocols = listOf(GatewayProtocol.RESPONSES),
                enabled = true,
                createdAt = 0,
                updatedAt = 0,
                modelMappings = listOf(ChannelModelRecord("gpt-6-luna")),
            )
            val result = testChannelModelConnectivity(
                channel = channel,
                credentialRef = testKey(),
                credentials = KeyCredentialResolver { "access-token" },
                model = "gpt-6-luna",
                protocol = GatewayProtocol.RESPONSES,
                prompt = "say ok",
                httpClient = HttpClient(Java),
            )
            assertFalse(result.success)
            assertEquals("上游流式响应未收到终止事件，连接可能中断", result.errorMessage)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `empty stream before any delta reports truncation failure`() = runBlocking {
        val sseBody = listOf(
            "event: response.created",
            "data: {\"type\":\"response.created\"}",
        ).joinToString("\n")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/responses") { exchange ->
            val bytes = sseBody.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val channel = ChannelRecord(
                id = "provider",
                name = "provider",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                authType = "bearer",
                protocols = listOf(GatewayProtocol.RESPONSES),
                enabled = true,
                createdAt = 0,
                updatedAt = 0,
                modelMappings = listOf(ChannelModelRecord("gpt-6-luna")),
            )
            val result = testChannelModelConnectivity(
                channel = channel,
                credentialRef = testKey(),
                credentials = KeyCredentialResolver { "access-token" },
                model = "gpt-6-luna",
                protocol = GatewayProtocol.RESPONSES,
                prompt = "say ok",
                httpClient = HttpClient(Java),
            )
            assertFalse(result.success)
            assertTrue(result.errorMessage!!.contains("未收到终止事件"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `empty response body reports truncation failure`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/responses") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, -1)
            exchange.responseBody.close()
        }
        server.start()
        try {
            val channel = ChannelRecord(
                id = "provider",
                name = "provider",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                authType = "bearer",
                protocols = listOf(GatewayProtocol.RESPONSES),
                enabled = true,
                createdAt = 0,
                updatedAt = 0,
                modelMappings = listOf(ChannelModelRecord("gpt-6-luna")),
            )
            val result = testChannelModelConnectivity(
                channel = channel,
                credentialRef = testKey(),
                credentials = KeyCredentialResolver { "access-token" },
                model = "gpt-6-luna",
                protocol = GatewayProtocol.RESPONSES,
                prompt = "say ok",
                httpClient = HttpClient(Java),
            )
            assertFalse(result.success)
            assertTrue(result.errorMessage!!.contains("未收到终止事件"))
        } finally {
            server.stop(0)
        }
    }


    @Test
    fun `response incomplete due to token limit reports readable error`() {
        val body = parseResponsesStreamText(
            listOf(
                "data: {\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        assertNull(body?.get("stream_truncated"))
        val error = body?.get("error")?.jsonObject
        assertEquals("响应因达到输出上限被截断（max_output_tokens）", error?.get("message")?.jsonPrimitive?.content)
    }


    @Test
    fun `completed stream with error does not report truncation`() {
        val body = parseResponsesStreamText(
            listOf(
                "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"boom\"}}}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        assertNull(body?.get("stream_truncated"))
        assertNotNull(body?.get("error"))
    }


    @Test
    fun `responses stream with standalone error event reports error`() {
        val body = parseResponsesStreamText(
            listOf(
                "event: error",
                "data: {\"type\":\"error\",\"code\":\"server_error\",\"message\":\"standalone boom\"}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        val error = body?.get("error")?.jsonObject
        assertEquals("standalone boom", error?.get("message")?.jsonPrimitive?.content)
    }

    @Test
    fun `responses stream completed text replaces incremental text instead of duplicating`() {
        val body = parseResponsesStreamText(
            listOf(
                "event: response.output_text.delta",
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"OK\"}",
                "event: response.completed",
                "data: {\"type\":\"response.completed\",\"response\":{\"model\":\"gpt-6-luna\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"OK\"}]}]}}",
            ).joinToString("\n"),
        )
        assertNotNull(body)
        assertEquals("OK", collectText(body?.get("output_text")))
    }

    @Test
    fun `codex model list skips entries whose slug id and name are all blank`() {
        val models = parseModelList(
            """{"models":[{"slug":"","id":"valid"},{"slug":"","id":"  ","name":"blank-name"},{"slug":"kept"}]}""",
        )
        assertEquals(listOf("blank-name", "kept", "valid"), models.map { it.id })
    }



    @Test
    fun `extracts text from each protocol response`() {
        val chat = Json.parseToJsonElement(
            """{"choices":[{"message":{"content":"chat ok"}}]}""",
        ).jsonObject
        val responses = Json.parseToJsonElement(
            """{"output":[{"content":[{"type":"output_text","text":"responses ok"}]}]}""",
        ).jsonObject
        val messages = Json.parseToJsonElement(
            """{"content":[{"type":"text","text":"messages ok"}]}""",
        ).jsonObject

        assertEquals("chat ok", extractModelTestResponseText(GatewayProtocol.CHAT_COMPLETIONS, chat))
        assertEquals("responses ok", extractModelTestResponseText(GatewayProtocol.RESPONSES, responses))
        assertEquals("messages ok", extractModelTestResponseText(GatewayProtocol.MESSAGES, messages))
    }

    @Test
    fun extracts_model_identifier_reported_in_upstream_response_metadata() {
        val responses = Json.parseToJsonElement("{\"model\":\" mapped-model \"}").jsonObject
        val gemini = Json.parseToJsonElement("{\"modelVersion\":\"gemini-test\"}").jsonObject
        val invalid = Json.parseToJsonElement("{\"model\":42}").jsonObject

        assertEquals("mapped-model", extractReportedModel(GatewayProtocol.RESPONSES, responses))
        assertEquals("gemini-test", extractReportedModel(GatewayProtocol.GEMINI, gemini))
        assertNull(extractReportedModel(GatewayProtocol.CHAT_COMPLETIONS, invalid))
        assertNull(extractReportedModel(GatewayProtocol.MESSAGES, null))
    }

    @Test
    fun extracts_model_from_protocol_specific_stream_metadata_shapes() {
        val responses = Json.parseToJsonElement("{\"response\":{\"model\":\"responses-model\"}}").jsonObject
        val messages = Json.parseToJsonElement("{\"type\":\"message_start\",\"message\":{\"model\":\"messages-model\"}}").jsonObject

        assertEquals("responses-model", extractReportedModel(GatewayProtocol.RESPONSES, responses))
        assertEquals("messages-model", extractReportedModel(GatewayProtocol.MESSAGES, messages))
    }

    @Test
    fun `channel test and detection expand extra body on independent sessions matching custom headers`() = runBlocking {
        val received = java.util.concurrent.CopyOnWriteArrayList<Pair<String, kotlinx.serialization.json.JsonObject>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
            received += exchange.requestHeaders.getFirst("X-Session") to body
            if (exchange.requestURI.path == "/responses" && body["prompt_cache_key"] == null) {
                val error = """{"error":{"message":"prompt_cache_key is required"}}""".toByteArray()
                exchange.sendResponseHeaders(400, error.size.toLong())
                exchange.responseBody.use { it.write(error) }
            } else {
                reply(exchange, """{"output":[{"content":[{"type":"output_text","text":"OK"}]}]}""")
            }
        }
        server.start()
        val client = HttpClient(Java)
        try {
            val overrides = UpstreamRequestOverrides(
                headers = mapOf("X-Session" to "${'$'}{sessionId}"),
                protocols = mapOf("responses" to UpstreamProtocolOverrides(
                    extraBody = Json.parseToJsonElement("""{"prompt_cache_key":"${'$'}{sessionId}"}""").jsonObject,
                )),
            )
            val channel = ChannelRecord(
                id = "channel", name = "channel", baseUrl = "http://127.0.0.1:${server.address.port}",
                authType = "bearer", protocols = listOf(GatewayProtocol.RESPONSES), enabled = true,
                createdAt = 0, updatedAt = 0, requestOverrides = overrides,
            )
            val key = ChannelKeyRecord(
                id = "key", channelId = "channel", name = "key", credentialCiphertext = "unused",
                credentialNonce = "unused", credentialKeyVersion = 1,
                state = dev.soven.prismllm.channel.domain.key.ChannelKeyState.ACTIVE,
                createdAt = 0, updatedAt = 0,
            )
            val credentials = KeyCredentialResolver { "upstream-secret" }
            suspend fun test(c: ChannelRecord, isolated: Boolean = false) = testChannelModelConnectivity(
                channel = c, credentialRef = key, model = "m", protocol = GatewayProtocol.RESPONSES,
                prompt = "say OK", credentials = credentials, httpClient = client, isolatedIqRequest = isolated,
                systemPrompt = "dedicated test system prompt",
            )
            val missing = test(channel.copy(requestOverrides = overrides.copy(protocols = emptyMap())))
            assertFalse(missing.success)
            assertEquals(400, missing.statusCode)
            assertEquals("prompt_cache_key is required", missing.errorMessage)
            assertTrue(test(channel).success)
            assertTrue(test(channel, isolated = true).success)
            val samples = received.takeLast(2)
            samples.forEach { (header, body) ->
                assertTrue(header.startsWith("prismllm-test-"))
                assertEquals(header, body["prompt_cache_key"]?.jsonPrimitive?.content)
                assertEquals("128", body["max_output_tokens"]?.jsonPrimitive?.content)
            }
            assertEquals("dedicated test system prompt", samples[0].second["instructions"]?.jsonPrimitive?.content)
            assertNull(samples[1].second["instructions"], "isolated tests keep their own prompt while still using extraBody")
            assertTrue(samples[0].first != samples[1].first)
            val probes = probeUpstreamProtocols(channel, key, "m", credentials, client)
            assertTrue(probes.first { it.protocol == GatewayProtocol.RESPONSES }.supported)
            val (header, body) = received.first { it.second["max_output_tokens"]?.jsonPrimitive?.content == "1" }
            assertEquals(header, body["prompt_cache_key"]?.jsonPrimitive?.content)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `Gemini connectivity test uses protocol base URL override and falls back to channel base URL`() = runBlocking {
        val requestedPaths = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requestedPaths += exchange.requestURI.path
            if (exchange.requestURI.path.startsWith("/v1/models/")) {
                val error = """{"error":{"code":"model_not_found","message":"No available channel for model gemini-4-neon"}}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(503, error.size.toLong())
                exchange.responseBody.use { it.write(error) }
            } else {
                reply(exchange, """{"candidates":[{"content":{"parts":[{"text":"OK"}]},"finishReason":"STOP"}]}""")
            }
        }
        server.start()
        val client = HttpClient(Java)
        try {
            val base = "http://127.0.0.1:${server.address.port}/v1"
            val channel = ChannelRecord(
                id = "provider",
                name = "provider",
                baseUrl = base,
                authType = "bearer",
                protocols = listOf(GatewayProtocol.GEMINI),
                enabled = true,
                createdAt = 0,
                updatedAt = 0,
                modelMappings = listOf(ChannelModelRecord("gemini-4-neon")),
            )
            suspend fun test(candidate: ChannelRecord) = testChannelModelConnectivity(
                channel = candidate,
                credentialRef = testKey(),
                credentials = KeyCredentialResolver { "access-token" },
                model = "gemini-4-neon",
                protocol = GatewayProtocol.GEMINI,
                prompt = "say ok",
                httpClient = client,
            )

            val withoutOverride = test(channel)
            assertFalse(withoutOverride.success)
            assertEquals(503, withoutOverride.statusCode)

            val withOverride = test(
                channel.copy(protocolBaseUrls = mapOf(GatewayProtocol.GEMINI.value to "http://127.0.0.1:${server.address.port}/v1beta")),
            )
            assertTrue(withOverride.success)
            assertEquals("OK", withOverride.responseText)
            assertEquals(
                listOf("/v1/models/gemini-4-neon:generateContent", "/v1beta/models/gemini-4-neon:generateContent"),
                requestedPaths,
            )
        } finally {
            client.close()
            server.stop(0)
        }
    }

    private fun reply(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    private fun testKey() = ChannelKeyRecord(
        id = "key", channelId = "provider", name = "key", credentialCiphertext = "unused",
        credentialNonce = "unused", credentialKeyVersion = 1,
        state = dev.soven.prismllm.channel.domain.key.ChannelKeyState.ACTIVE,
        createdAt = 0, updatedAt = 0,
    )

}
