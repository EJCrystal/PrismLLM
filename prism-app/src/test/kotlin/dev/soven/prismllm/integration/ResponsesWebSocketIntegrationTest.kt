package dev.soven.prismllm.integration

import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.channel.domain.ChannelEgressProxy
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.fake.RecordingSocks5Proxy
import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.requestlog.domain.RequestLogQuery
import dev.soven.prismllm.requestlog.domain.requestOutcome
import dev.soven.prismllm.shared.domain.GatewayProtocol
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.uri
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.encodeUtf8
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-1")
@Tag("channel")
@Tag("protocol")
class ResponsesWebSocketIntegrationTest : GatewayIntegrationTestBase() {
    private val create = """ { "type":"response.create", "model":"m1", "input":"你好" } """
    private val created = """{ "type":"response.created", "response":{"id":"resp_1"} }"""
    private val completed = """{ "type":"response.completed", "response":{"id":"resp_1","usage":{"input_tokens":4,"output_tokens":2,"total_tokens":6}} }"""
    private val cancelled = """{"type":"response.cancelled","response":{"id":"resp_1"}}"""
    private val frames = ConcurrentLinkedQueue<String>()
    private val headers = ConcurrentLinkedQueue<Map<String, String>>()
    private val uris = ConcurrentLinkedQueue<String>()
    private val closed = AtomicInteger()

    private class Client : WebSocket.Listener, AutoCloseable {
        private val events = LinkedBlockingQueue<String>()
        private val buffer = StringBuilder()
        lateinit var socket: WebSocket
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                events.add(buffer.toString())
                buffer.setLength(0)
            }
            webSocket.request(1)
            return null
        }
        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            events.add("closed $statusCode $reason")
            return null
        }
        override fun onError(webSocket: WebSocket, error: Throwable) { events.add("failed $error") }
        fun send(text: String) { socket.sendText(text, true).get(3, TimeUnit.SECONDS) }
        fun receive() = assertNotNull(events.poll(6, TimeUnit.SECONDS), "no WebSocket response")
        override fun close() {
            // 对端已发关闭帧时，JDK 会自行应答。此时再次 sendClose 会与自动关闭竞争。
            if (socket.isInputClosed || socket.isOutputClosed) return
            try {
                socket.sendClose(1000, "test done").get(2, TimeUnit.SECONDS)
            } catch (failure: ExecutionException) {
                if (!socket.isInputClosed || failure.cause !is java.io.IOException) throw failure
            }
        }
    }

    private inner class Fixture(val http: HttpClient, val gateway: String, val base: String) {
        suspend fun channel(name: String = "native", enabled: Boolean = true, passthrough: Boolean = true) =
            createChannelWithBaseUrl(name, base, listOf(GatewayProtocol.RESPONSES), mappingsOf("m1", "m2"),
                requestPassthrough = passthrough, requestPassthroughHeaders = listOf("x-extra"), responsesWebSocket = enabled)
        fun connect(key: String, query: String = "", turnMetadata: String? = null): Client = Client().also { client ->
            client.socket = http.newWebSocketBuilder()
                .apply { if (turnMetadata != null) header("X-Codex-Turn-Metadata", turnMetadata) }
                .header("Authorization", "Bearer $key")
                .header("X-Request-Id", "same-handshake")
                .header("X-Extra", "allowed")
                .header("X-Secret", "blocked")
                .header("Cookie", "private=true")
                .header("OpenAI-Beta", "responses_websockets=2026-02-06")
                .header("X-Codex-Turn-State", "local-state")
                .buildAsync(URI.create("$gateway/v1/responses$query"), client).get(5, TimeUnit.SECONDS)
        }
        fun assertDenied(key: String, status: Int) {
            val failure = assertFailsWith<ExecutionException> { connect(key).close() }
            assertEquals(status, (failure.cause as WebSocketHandshakeException).response.statusCode())
        }
        suspend fun assertCanReconnect(key: String) {
            awaitCondition("connection slot released") {
                try {
                    connect(key).close()
                    true
                } catch (failure: ExecutionException) {
                    if ((failure.cause as? WebSocketHandshakeException)?.response?.statusCode() !in listOf(429, 503)) throw failure
                    false
                }
            }
        }
    }

    private fun withServers(block: suspend Fixture.() -> Unit) = runBlocking {
        frames.clear(); headers.clear(); uris.clear(); closed.set(0)
        val upstream = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                webSocket("/v1/responses") {
                    headers.add(call.request.headers.entries().associate { it.key.lowercase() to it.value.single() })
                    uris.add(call.request.uri)
                    try {
                        for (frame in incoming) {
                            val text = (frame as Frame.Text).readText()
                            frames.add(text)
                            when {
                                "response.cancel" in text -> send(cancelled)
                                "Count from 1 to 100." in text -> send(created)
                                "Call prism_probe once." in text -> send("""{"type":"response.completed","response":{"id":"resp_tool","output":[{"type":"function_call","name":"prism_probe","call_id":"call_7"}]}}""")
                                "full-output-probe" in text -> send("""{"type":"response.completed","response":{"id":"resp_1","output_text":"OK"}}""")
                                "empty-probe" in text -> send("""{"type":"response.completed","response":{}}""")
                                "nested-ws-failure" in text -> send("""{"type":"response.done","response":{"id":"resp_failed","status":"failed","error":{"message":"upstream failed"}}}""")
                                "disconnect" in text -> return@webSocket
                                "hold" in text -> send(created)
                                "reject" in text -> send("""{"type":"error","error":{"message":"limit"}}""")
                                else -> { send(created); send(completed) }
                            }
                        }
                    } finally { closed.incrementAndGet() }
                }
            }
        }.start(false)
        val gateway = embeddedServer(Netty, host = "127.0.0.1", port = 0) { app.install(this) }.start(false)
        try {
            val url = "ws://127.0.0.1:" + gateway.engine.resolvedConnectors().single().port
            val base = "http://127.0.0.1:" + upstream.engine.resolvedConnectors().single().port + "/v1"
            HttpClient.newHttpClient().use { Fixture(it, url, base).block() }
        } finally {
            gateway.stop(0, 1_000)
            upstream.stop(0, 1_000)
        }
    }

    @Test
    fun failedDoneEventIsFreeAndCannotBeContinued() = withServers {
        val native = channel()
        app.modelPriceRepository.create(channelId = native.id, upstreamModel = "m1", currency = "USD",
            inputPricePerMillion = java.math.BigDecimal.ZERO, outputPricePerMillion = java.math.BigDecimal.ZERO, cachedInputPricePerMillion = null,
            pricingMode = dev.soven.prismllm.pricing.domain.PricingMode.PER_REQUEST, perRequestPrice = java.math.BigDecimal("0.05"))
        connect(createClientKey()).use { client ->
            client.send(create.replace("你好", "nested-ws-failure"))
            assertTrue(client.receive().contains("failed"))
            awaitRequestLogCount(1)
            val log = app.requestLogRepository.list(1).single()
            client.send("""{"type":"response.create","model":"m1","previous_response_id":"resp_failed","input":"next"}""")
            val next = client.receive()
            assertEquals("responses_failed", log.errorCode)
            assertEquals(java.math.BigDecimal("0.00000000"), log.costAmount)
            assertTrue(next.contains("previous_response_not_found"))
        }
    }

    @Test
    fun nativeReasoningModesPreserveFramesAndAreLoggedPerTurn() = withServers {
        channel()
        val requests = listOf(
            """{"type":"response.create","model":"m1","reasoning":{"effort":"disabled"},"input":"one"}""",
            """{"type":"response.create","model":"m1","reasoning":{"effort":"ultra"},"input":"two"}""",
        )
        connect(createClientKey()).use { client ->
            for (text in requests) {
                client.send(text)
                assertEquals(created, client.receive())
                assertEquals(completed, client.receive())
            }
        }
        assertEquals(requests, frames.toList())
        awaitRequestLogCount(2)
        val logs = app.requestLogRepository.list(10)
        assertEquals(setOf("persistent", "ultra"), logs.map { it.reasoningMode }.toSet())
        assertTrue(logs.all { it.reasoningEffort == null && it.totalTokens == 6L && it.errorCode == null })
    }

    @Test
    fun codexModeFollowsEachFrameWithoutReusingTheHandshakeEffort() = withServers {
        channel()
        val requests = mutableListOf<String>()
        connect(createClientKey(), turnMetadata = """{"reasoning_effort":"ultra"}""").use { client ->
            suspend fun send(turn: String?, expected: String) {
                val metadata = if (turn == null) "" else
                    ""","client_metadata":{"x-codex-turn-metadata":"{\"reasoning_effort\":\"$turn\"}"}"""
                val frame = """{"type":"response.create","model":"m1","input":[],"reasoning":{"effort":"max"}$metadata}"""
                requests.add(frame)
                client.send(frame)
                assertEquals(created, client.receive())
                assertEquals(completed, client.receive())
                val log = awaitRequestLog()
                assertEquals(expected, log.reasoningMode)
                assertEquals("max", log.reasoningEffort)
            }
            send(null, "ultra")
            send("max", "standard")
            send("ultra", "ultra")
            send(null, "standard")
        }
        assertEquals(requests, frames.toList())
    }

    @Test
    fun authenticatesBeforeUpgradeAndForwardsWarmupAndContinuationOnOneConnection() = withServers {
        val native = channel()
        val wrong = assertFailsWith<ExecutionException> { connect("bad") }
        assertEquals(401, (wrong.cause as WebSocketHandshakeException).response.statusCode())
        val key = createClientKey()
        val warmup = """ { "type":"response.create", "model":"m1", "generate":false, "input":[] } """
        val next = """{"type":"response.create","model":"m1","previous_response_id":"resp_1","input":"你好"}"""
        connect(key, "?a=%20&%6bey=local&x%2Dapi-key=drop&b='%27'&X-Goog-Api-Key=drop&a=+&bare").use { client ->
            for (text in listOf(warmup, next)) {
                client.send(text)
                assertEquals(created, client.receive())
                assertEquals(completed, client.receive())
            }
        }
        assertEquals(listOf(warmup, next), frames.toList())
        assertEquals("/v1/responses?a=%20&b='%27'&a=+&bare", uris.single())
        val received = headers.single()
        assertEquals("Bearer upstream-secret", received["authorization"])
        assertEquals("allowed", received["x-extra"])
        assertEquals("local-state", received["x-codex-turn-state"])
        assertEquals("responses_websockets=2026-02-06", received["openai-beta"])
        assertNull(received["sec-websocket-extensions"])
        for (field in listOf("cookie", "x-secret", "content-type", "x-request-id")) assertNull(received[field], field)
        awaitRequestLogCount(2)
        val logs = app.requestLogRepository.list(10)
        assertTrue(logs.all { it.attempts.single().forwardingMode == "websocket" && it.attempts.single().modelRewritten == false })
        for (log in logs) {
            val details = requireNotNull(log.attempts.single().forwarding)
            assertEquals("filtered", details.queryHandling)
            assertEquals("original", details.bodyHandling)
            assertEquals("websocket", details.transport)
            assertTrue(requireNotNull(details.filteredHeaders) >= 3)
            assertTrue(requireNotNull(details.forwardedHeaders) >= 3)
            val encoded = dev.soven.prismllm.requestlog.infra.UpstreamAttemptCodec.encode(log.attempts)
            assertTrue(listOf("local-state", "private=true", "x-secret", "upstream-secret").none { it in encoded })
        }
        val metrics = app.channelHealthRepository.report("24h", mapOf(native.id to true), 30,
            now = System.currentTimeMillis() + 1).channels.single().metrics
        assertEquals(2L, metrics.successes)
        assertEquals(0L, metrics.failures)
        assertEquals(2, logs.map { it.requestId }.distinct().size)
        assertTrue(logs.all { it.channelId == native.id && it.totalTokens == 6L && it.errorCode == null })
        assertTrue(app.upstreamOccupancy.snapshot().isEmpty())
    }

    @Test
    fun holdsOneSlotBeforeFirstTurnAndBetweenTurnsUntilTheSocketCloses() = withServers {
        channel()
        val key = createClientKey(ClientKeyQuotaLimits(maxConcurrentRequests = 1))
        val other = createClientKey()
        connect(key).use { client ->
            assertDenied(key, 429)
            connect(other).close()
            assertTrue(headers.isEmpty())
            client.send(create)
            assertEquals(created, client.receive())
            assertEquals(completed, client.receive())
            awaitRequestLogCount(1)
            assertDenied(key, 429)
            assertTrue(app.requestLimitService.clientKeyOccupancy().values.all { it == 0 })
        }
        assertCanReconnect(key)
        assertEquals(listOf(create), frames.toList())
    }

    @Test
    fun limitsUnrestrictedKeysAndGlobalConnectionsAndReleasesOnTimeout() {
        app.close()
        app = GatewayApplication(config().copy(responsesWsMaxConnections = 2, responsesWsMaxConnectionsPerKey = 1))
        withServers {
            channel()
            val key = createClientKey()
            val other = createClientKey()
            val third = createClientKey()
            connect(key).use { idle ->
                assertDenied(key, 429)
                connect(other).use {
                    assertDenied(third, 503)
                    assertTrue(idle.receive().startsWith("closed"))
                }
            }
            assertCanReconnect(key)
            assertTrue(headers.isEmpty())
        }
    }

    @Test
    fun nativeWebSocketProbeUsesSavedChannelAndDoesNotChargeClients() = withServers {
        val native = channel()
        val result = dev.soven.prismllm.api.testNativeChannel(app, native, native.keys.single(),
            GatewayProtocol.RESPONSES, "m1", "test", "websocket")
        assertTrue(result.success, result.errorMessage)
        assertEquals(101, result.statusCode)
        assertTrue(frames.single().contains("response.create"))
        assertTrue(app.requestLogRepository.list(1).isEmpty())
    }

    @Test
    fun fullSessionChecksIdleContinuationToolRoundTripAndCancellation() = withServers {
        val native = channel()
        val probe = dev.soven.prismllm.api.testNativeChannel(app, native, native.keys.single(),
            GatewayProtocol.RESPONSES, "m1", "full-output-probe", "websocket_session")
        assertTrue(probe.success, probe.errorMessage)
        val sent = frames.toList()
        assertEquals(1, headers.size)
        assertEquals(5, sent.size)
        assertTrue(sent[1].contains(""""previous_response_id":"resp_1""""))
        assertTrue(sent[2].contains("function_call_output") && sent[2].contains("call_7") && sent[2].contains("resp_tool"))
        assertTrue(sent.last().contains("response.cancel"))
        val empty = dev.soven.prismllm.api.testNativeChannel(app, native, native.keys.single(),
            GatewayProtocol.RESPONSES, "m1", "empty-probe", "websocket")
        assertTrue(!empty.success)
        val noOutput = dev.soven.prismllm.api.testNativeChannel(app, native, native.keys.single(),
            GatewayProtocol.RESPONSES, "m1", "usage-only", "websocket_session")
        assertTrue(!noOutput.success)
        assertEquals("WebSocket 检测失败（单轮生成）", noOutput.errorMessage)
    }

    @Test
    fun nativeProbeReportsRejectedHandshakeStatus() = withServers {
        val native = createChannelWithBaseUrl("missing", "$base/missing", listOf(GatewayProtocol.RESPONSES),
            mappingsOf("m1"), requestPassthrough = true, responsesWebSocket = true)
        val result = dev.soven.prismllm.api.testNativeChannel(app, native, native.keys.single(),
            GatewayProtocol.RESPONSES, "m1", "test", "websocket")
        assertTrue(!result.success)
        assertEquals(404, result.statusCode)
        assertEquals("WebSocket 握手失败", result.errorMessage)
    }

    @Test
    fun adminCanInspectAndDisconnectOneSession() = withServers {
        channel()
        val sessions = app.responsesWebSocketLimits
        val key = createClientKey()
        connect(key).use { client ->
            client.send(create)
            assertEquals(created, client.receive())
            assertEquals(completed, client.receive())
            awaitCondition("turn recorded and idle") {
                sessions.snapshot().sessions.singleOrNull()?.let { it.turns == 1L && !it.active } == true
            }
            val session = sessions.snapshot().sessions.single()
            assertEquals("native", session.channel)
            assertTrue(!session.active)
            assertTrue(app.metrics.scrape().contains("gateway_responses_ws_connections"))
            val admin = app.sessions.create("admin")
            val url = gateway.replace("ws://", "http://") + "/admin/api/responses-connections"
            fun request(delete: Boolean = false, login: Boolean = true, csrf: Boolean = false): HttpResponse<String> {
                val builder = HttpRequest.newBuilder(URI.create(if (delete) "$url/" + session.id else url))
                if (login) builder.header("Cookie", "gw_session=" + admin.token)
                if (csrf) builder.header("X-CSRF-Token", admin.session.csrf)
                if (delete) builder.DELETE()
                return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            }
            assertEquals(401, request(login = false).statusCode())
            assertEquals(403, request(delete = true).statusCode())
            val listed = request()
            assertEquals(200, listed.statusCode())
            assertTrue(listed.body().contains(session.id))
            assertEquals(204, request(delete = true, csrf = true).statusCode())
            awaitCondition("session disconnected") { sessions.snapshot().sessions.isEmpty() }
            assertEquals(404, request(delete = true, csrf = true).statusCode())
        }
    }

    @Test
    fun cancellationAndDisconnectReleaseTurnResources() = withServers {
        val native = channel()
        val key = createClientKey(ClientKeyQuotaLimits(maxConcurrentRequests = 1))
        val cancel = """{ "type": "response.cancel", "response_id": "resp_1" }"""
        val hold = create.replace("你好", "hold")
        connect(key).use { client ->
            client.send(hold)
            assertEquals(created, client.receive())
            client.send(cancel)
            assertEquals(cancelled, client.receive())
            client.send(create)
            assertEquals(created, client.receive())
            assertEquals(completed, client.receive())
            client.send(hold)
            assertEquals(created, client.receive())
        }
        awaitRequestLogCount(3)
        awaitCondition("upstream disconnected") { closed.get() == 1 }
        assertTrue(app.requestLimitService.clientKeyOccupancy().values.all { it == 0 })
        assertEquals(listOf(hold, cancel, create, hold), frames.toList())
        assertTrue(app.upstreamOccupancy.snapshot().isEmpty())
        val metrics = app.channelHealthRepository.report("24h", mapOf(native.id to true), 30,
            now = System.currentTimeMillis() + 1).channels.single().metrics
        assertEquals(1L, metrics.successes)
        assertEquals(2L, metrics.excluded)
        assertEquals(setOf("responses_cancelled", null, "client_disconnect"), app.requestLogRepository.list(10).map { it.errorCode }.toSet())
        val cancellations = app.requestLogRepository.listForDisplay(10, filters = RequestLogQuery(outcome = "cancelled"))
        assertEquals(setOf("responses_cancelled", "client_disconnect"), cancellations.map { it.errorCode }.toSet())
        assertTrue(cancellations.all { it.requestOutcome() == "cancelled" })
        assertTrue(app.requestLogRepository.listForDisplay(10, filters = RequestLogQuery(outcome = "failed")).isEmpty())
        val cancelledTrace = app.routingLiveTraces.snapshot().traces.single { it.errorCode == "responses_cancelled" }
        assertEquals("cancelled", cancelledTrace.state)
        assertEquals("cancelled", cancelledTrace.attempts.single().state)
    }

    @Test
    fun rechecksRevocationAndRateLimitsWithoutOpeningAnotherUpstream() = withServers {
        channel()
        val key = createClientKey()
        connect(key).use { client ->
            client.send(create)
            assertEquals(created, client.receive())
            assertEquals(completed, client.receive())
            app.clientKeyRepository.revoke(app.clientKeyRepository.list().single().id)
            client.send(create)
            assertTrue(client.receive().contains("invalid_api_key"))
        }
        connect(createClientKey(ClientKeyQuotaLimits(requestsPerMinute = 1))).use { client ->
            client.send(create)
            assertEquals(created, client.receive())
            assertEquals(completed, client.receive())
            client.send(create)
            assertTrue(client.receive().contains("key_rate_limit_exceeded"))
        }
        assertEquals(listOf(create, create), frames.toList())
        assertEquals(2, headers.size)
    }

    @Test
    fun rejectsOverlappingCreatesAndForwardsUpstreamErrorsVerbatim() = withServers {
        channel()
        val key = createClientKey()
        val hold = create.replace("你好", "hold")
        connect(key).use { client ->
            client.send(hold)
            assertEquals(created, client.receive())
            client.send(create)
            assertTrue(client.receive().contains("invalid_websocket_event"))
        }
        val rejected = create.replace("你好", "reject")
        connect(key).use { client ->
            client.send(rejected)
            assertEquals("""{"type":"error","error":{"message":"limit"}}""", client.receive())
        }
        assertEquals(listOf(hold, rejected), frames.toList())
        awaitRequestLogCount(2)
        assertTrue(app.requestLogRepository.list(10).any { it.errorCode == "responses_failed" })
    }

    @Test
    fun neverUsesHttpOnlyOrNonPassthroughChannels() = withServers {
        channel("http", enabled = false)
        channel("standard", passthrough = false)
        val key = createClientKey()
        val denied = assertFailsWith<ExecutionException> { connect(key) }
        assertEquals(426, (denied.cause as WebSocketHandshakeException).response.statusCode())
        assertTrue(headers.isEmpty())
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun rejectsInvalidRequestsAndForeignResponseIds() = withServers {
        channel()
        val key = createClientKey()
        for ((body, code) in listOf("[]" to "invalid_json", "{}" to "invalid_websocket_event",
            create.replace("\"input\"", "\"previous_response_id\":\"resp_foreign\",\"input\"") to "previous_response_not_found")) {
            connect(key).use { client -> client.send(body); assertTrue(client.receive().contains(code), code) }
        }
        assertTrue(headers.isEmpty())
        assertTrue(frames.isEmpty())
    }

    @Test
    fun respectsConfiguredSocksProxyAndFailsClosedOnRefusal() = withServers {
        val key = createClientKey()
        for (refusing in listOf(false, true)) {
            RecordingSocks5Proxy(refusing = refusing).use { proxy ->
                val model = if (refusing) "blocked" else "proxied"
                app.channelRepository.create(
                    name = model, baseUrl = "http://socks-target.invalid:${URI(base).port}/v1", enabled = true,
                    authType = "bearer", protocols = listOf(GatewayProtocol.RESPONSES), modelMappings = mappingsOf(model),
                    requestPassthrough = true, responsesWebSocket = true,
                    keys = listOf(NewChannelKey("one", app.credentialCipher.encrypt("local"), models = listOf(model), egressProxyId = model)),
                    egressProxies = listOf(ChannelEgressProxy(model, model, proxy.url)),
                )
                connect(key).use { client ->
                    client.send(create.replace("m1", model))
                    if (refusing) {
                        assertTrue(client.receive().contains("upstream_websocket_handshake_failed"))
                    } else {
                        assertEquals(created, client.receive())
                        assertEquals(completed, client.receive())
                    }
                }
                assertEquals("socks-target.invalid", proxy.targets.single().host)
            }
        }
        assertEquals(listOf(create.replace("m1", "proxied")), frames.toList())
    }

    @Test
    fun unapprovedModelOrDisabledChannelCannotReceiveTheNextTurn() = withServers {
        val native = channel()
        createChannelWithBaseUrl("only-http", base, listOf(GatewayProtocol.RESPONSES), mappingsOf("other"), requestPassthrough = true)
        val key = createClientKey()
        connect(key).use { client ->
            client.send(create.replace("m1", "other"))
            assertTrue(client.receive().contains("websocket_not_supported"))
        }
        connect(key).use { client ->
            client.send(create)
            assertEquals(created, client.receive())
            assertEquals(completed, client.receive())
            app.channelRepository.update(native.id, native.name, native.baseUrl, authType = native.authType,
                enabled = true, responsesWebSocket = false)
            client.send(create)
            assertTrue(client.receive().contains("websocket_route_changed"))
        }
        assertEquals(listOf(create), frames.toList())
    }

    @Test
    fun oversizedContinuationIsRejectedEvenWhenTheUpstreamWithholdsTheBody() = withServers {
        // 只发续帧头，不发负载。若等到 OkHttp 完整组装后才检查，客户端只会收到超时错误。
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            createChannelWithBaseUrl("fragment", "http://127.0.0.1:${server.localPort}/v1",
                listOf(GatewayProtocol.RESPONSES), mappingsOf("m1"), requestPassthrough = true, responsesWebSocket = true)
            connect(createClientKey()).use { client ->
                client.send(create)
                server.accept().use { peer ->
                    peer.soTimeout = 5_000
                    val input = peer.getInputStream()
                    val lines = input.bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }
                    val key = lines.single { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
                    val accept = (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeUtf8().sha1().base64()
                    val output = java.io.DataOutputStream(peer.getOutputStream())
                    output.writeBytes("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n")
                    assertEquals(0x81, input.read())
                    output.write(byteArrayOf(0x01, 1, '{'.code.toByte(), 0x80.toByte(), 127))
                    output.writeLong(app.config.upstreamBodyLimitBytes.toLong())
                    val error = client.receive()
                    assertTrue(error.contains("upstream_event_too_large"), error)
                }
            }
        }
    }

    @Test
    fun oversizedUpstreamEventIsRejectedBeforeItReachesTheClient() {
        app.close()
        app = GatewayApplication(config().copy(upstreamBodyLimitBytes = created.toByteArray().size - 1))
        withServers {
            channel()
            connect(createClientKey()).use { client ->
                client.send(create)
                assertTrue(client.receive().contains("upstream_event_too_large"))
            }
            assertEquals(listOf(create), frames.toList())
            awaitRequestLogCount(1)
            assertEquals("upstream_event_too_large", app.requestLogRepository.list(1).single().errorCode)
            assertTrue(app.upstreamOccupancy.snapshot().isEmpty())
        }
    }

    @Test
    fun rejectsBinaryAndOversizedMessagesAndTimesOutStalledTurns() = withServers {
        channel()
        val key = createClientKey()
        connect(key).use { client ->
            client.socket.sendBinary(java.nio.ByteBuffer.wrap(create.toByteArray()), true).join()
            assertTrue(client.receive().contains("invalid_websocket_frame"))
        }
        connect(key).use { client ->
            client.send(create + " ".repeat(1024 * 1024))
            val error = client.receive()
            assertTrue(error.contains("1009") || error.contains("request_too_large"), error)
        }
        assertTrue(headers.isEmpty())
        connect(key).use { client ->
            client.send(create.replace("你好", "hold"))
            assertEquals(created, client.receive())
            assertTrue(client.receive().contains("upstream_timeout"))
        }
        awaitCondition("stalled upstream released") { closed.get() == 1 && app.upstreamOccupancy.snapshot().isEmpty() }
    }

    @Test
    fun neverReplaysAfterDisconnectOrSwitchesModelOnAnOpenConnection() = withServers {
        channel()
        channel("second")
        val key = createClientKey()
        connect(key).use { client ->
            client.send(create)
            assertEquals(created, client.receive())
            assertEquals(completed, client.receive())
            client.send(create.replace("m1", "m2"))
            assertTrue(client.receive().contains("websocket_route_changed"))
        }
        val drop = create.replace("你好", "disconnect")
        connect(key).use { client ->
            client.send(drop)
            assertTrue(client.receive().contains("upstream_websocket_closed"))
        }
        assertEquals(listOf(create, drop), frames.toList())
    }
}
