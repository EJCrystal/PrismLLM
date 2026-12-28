package dev.soven.prismllm.integration

import dev.soven.prismllm.admin.domain.SystemPromptRule
import dev.soven.prismllm.admin.domain.SystemPromptSettingsRecord
import dev.soven.prismllm.admin.domain.WebSearchSettingsRecord
import dev.soven.prismllm.api.ChannelEgressProxyRequest
import dev.soven.prismllm.api.normalizeChannelProxies
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.fake.RecordingSocks5Proxy
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-1")
@Tag("channel")
@Tag("protocol")
class ChannelRequestPassthroughIntegrationTest : GatewayIntegrationTestBase() {
    private val protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES)

    private fun HttpRequestBuilder.agentRequest(key: String, body: String) {
        header(HttpHeaders.Authorization, "Bearer $key")
        header(HttpHeaders.UserAgent, "local-agent/1.2.3")
        header("X-Client-Request-Id", "local-test")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun withRealGateway(block: suspend (HttpClient, String) -> Unit) {
        // testApplication 的客户端会先改写查询串。经真实 Netty 入口并在上游检查原始 URI。
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) { app.install(this) }.start(false)
        try {
            val base = "http://127.0.0.1:" + server.engine.resolvedConnectors().single().port
            HttpClient.newHttpClient().use { block(it, base) }
        } finally {
            server.stop(0, 1_000)
        }
    }

    @Test
    fun malformedSuccessCannotPassAConnectivityCheck() {
        for (protocol in GatewayProtocol.entries) {
            assertFalse(dev.soven.prismllm.api.validProbeResponse(protocol, kotlinx.serialization.json.JsonObject(emptyMap())))
        }
        val refusal = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"choices":[{"message":{"content":null,"refusal":"declined"},"finish_reason":"stop"}]}""",
        ) as kotlinx.serialization.json.JsonObject
        assertTrue(dev.soven.prismllm.api.validProbeResponse(GatewayProtocol.CHAT_COMPLETIONS, refusal))
        for (body in listOf(
            """data: {"type":"response.done","response":{"status":"incomplete","error":null,"usage":{"input_tokens":2}}}""",
            """data: {"type":"response.output_text.delta","delta":"hi"}""",
            """data: {"type":"response.done","response":{"status":"failed","usage":{"input_tokens":2}}}""",
        )) {
            assertFalse(dev.soven.prismllm.api.validProbeResponse(GatewayProtocol.RESPONSES,
                dev.soven.prismllm.proxy.parseResponsesStreamText(body)))
        }
    }

    @Test
    fun nativeProbeSkipsOverridesAndUsesSseForResponses() = runBlocking {
        val channel = createChannelWithBaseUrl("test", fake.baseUrl + "/ok/v1", protocols, mappingsOf("m1"),
            requestPassthrough = true, requestOverrides = UpstreamRequestOverrides(headers = mapOf("X-Test" to "override")))
        for (protocol in protocols) {
            val result = dev.soven.prismllm.api.testNativeChannel(app, channel, channel.keys.single(), protocol, "m1", "hi", "http")
            assertTrue(result.success, result.errorMessage)
            assertNull(fake.requests.last().requestHeaders["x-test"])
        }
        assertTrue(app.requestLogRepository.list(1).isEmpty())
    }

    @Test
    fun channelProxyAlsoPreservesOriginalQueryAndContentType() = runBlocking {
        RecordingSocks5Proxy(username = "测试", password = "local-test").use { proxy ->
            val port = URI(fake.baseUrl).port
            val endpoint = ChannelEgressProxyRequest("socks", "SOCKS5", proxy.url, "测试", "local-test")
            app.channelRepository.create(
                name = "proxied", baseUrl = "http://socks-target.invalid:$port/ok/v1", enabled = true,
                authType = "bearer", protocols = protocols + GatewayProtocol.GEMINI, modelMappings = mappingsOf("m1"), requestPassthrough = true,
                keys = listOf(NewChannelKey("one", app.credentialCipher.encrypt("test"), models = listOf("m1"), egressProxyId = "socks")),
                egressProxies = normalizeChannelProxies(app, listOf(endpoint)),
            )
            val key = createClientKey()
            withRealGateway { http, base ->
                val type = """application/json;charset="utf-8"; profile=custom"""
                suspend fun send(path: String, body: String, expected: String) {
                    val request = HttpRequest.newBuilder(URI.create(base + path))
                        .header(HttpHeaders.Authorization, "Bearer $key")
                        .header(HttpHeaders.ContentType, type)
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build()
                    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, response.statusCode(), response.body())
                    val sent = fake.requests.last()
                    assertEquals(expected, sent.uri)
                    assertEquals(listOf(type), sent.requestHeaders["content-type"])
                    assertEquals(body, sent.body)
                    assertNull(sent.requestHeaders["proxy-authorization"])
                }
                val plain = "a=1&b=a%20b&a=3&A=4&bare&empty=&p=%2f+%2B%27"
                val mixed = "$plain&f='a%27b'&&'name=%2527&flag'&a=b=c'&"
                for (query in listOf(plain, mixed)) for (stream in listOf(false, true)) {
                    send("/v1/responses?%6Bey=drop'&x-api-key=drop&X-Goog%2DAPI-Key=drop&$query", """{"model":"m1","input":"test","stream":$stream}""",
                        "/ok/v1/responses?$query")
                }
                send("/v1beta/models/m1:streamGenerateContent?%61lt=drop'&$mixed", """{"contents":[]}""",
                    "/ok/v1/models/m1:streamGenerateContent?alt=sse&$mixed")
                assertEquals(5, fake.requests.size)
                assertEquals(List(5) { "测试" }, proxy.authenticatedUsers.toList())
                assertTrue(proxy.targets.all { it.addressType == 3 && it.host == "socks-target.invalid" && it.port == port })
            }
        }
    }

    @Test
    fun preservesWireQueryAndJsonMediaTypeAcrossRealHttpConnections() = runBlocking {
        createChannelWithBaseUrl(
            "native", fake.baseUrl + "/ok/v1", protocols + GatewayProtocol.GEMINI, mappingsOf("m1"),
            requestPassthrough = true, requestPassthroughHeaders = listOf("x-agent-feature"),
        )
        val key = createClientKey()
        withRealGateway { http, base ->
            val first = "feature=one&option=x%20y&feature=two&Flag=A&flag=b"
            val last = "empty=&bare&&q=x+y%2bz%2F%26%3D&%66eature=three&equals=a=b&quote='%27&"
            val query = "$first&%6Bey=$key&AcCess%5ftoken=omit&API%2DKEY=omit&$last"
            val type = """Application/vnd.test+JSON; profile="abc, def";Charset="UTF-8""""
            suspend fun send(path: String, body: String, vararg types: String): HttpResponse<String> {
                val request = HttpRequest.newBuilder(URI.create(base + path))
                    .header(HttpHeaders.Authorization, "Bearer $key")
                    .header("X-Agent-Feature", "enabled")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                types.forEach { request.header(HttpHeaders.ContentType, it) }
                return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
            }
            for (protocol in protocols) for (stream in listOf(false, true)) {
                val path = "/v1" + protocol.endpointPath
                val content = if (protocol == GatewayProtocol.RESPONSES) """"input":"你好"""" else """"messages":[]"""
                val body = """ { "model":"m1", $content, "stream":$stream } """
                val response = send("$path?X-Api-Key=drop&x-goog-api-key=drop&$query", body, type)
                assertEquals(200, response.statusCode(), response.body())
                val sent = fake.requests.last()
                assertEquals("/ok$path?$first&$last", sent.uri)
                assertEquals(listOf(type), sent.requestHeaders["content-type"])
                assertEquals(listOf("enabled"), sent.requestHeaders["x-agent-feature"])
                assertEquals(body, sent.body)
            }
            val path = "/v1beta/models/m1:streamGenerateContent"
            val google = send("$path?%61lt=json&$query&ALT=text", """{"contents":[]}""")
            assertEquals(200, google.statusCode(), google.body())
            val gemini = fake.requests.last()
            assertEquals("/ok/v1/models/m1:streamGenerateContent?alt=sse&$first&$last", gemini.uri)
            assertEquals(listOf("application/json"), gemini.requestHeaders["content-type"])

            val body = """{"model":"m1","input":"hi"}"""
            for (types in listOf(arrayOf("application/json; charset=utf-16"), arrayOf(type, "application/json"))) {
                val bad = send("/v1/responses", body, *types)
                assertEquals(400, bad.statusCode(), bad.body())
                assertTrue(bad.body().contains("invalid_passthrough_content_type"), bad.body())
            }
            assertEquals(5, fake.requests.size)
        }
    }

    @Test
    fun preservesNativeRequestsAndUsageForStreamingAndWholeResponses() = runBlocking {
        app.upstreamRequestSettingsRepository.save(UpstreamRequestOverrides(
            userAgent = "global-UA", headers = mapOf("X-Global" to "global"),
            body = Json.parseToJsonElement("""{"store":true}""").jsonObject,
        ))
        app.systemPromptSettingsRepository.save(SystemPromptSettingsRecord(
            enabled = true, rules = listOf(SystemPromptRule("global", "全局", prompt = "replacement")),
        ))
        app.webSearchSettingsRepository.save(WebSearchSettingsRecord(
            enabled = true, provider = "tavily", apiKey = "test", baseUrl = fake.baseUrl,
            maxResults = 3, timeoutMs = 1_000, maxRounds = 2, maxPageChars = 2_000, updatedAt = 0,
        ))
        val channel = createChannelWithBaseUrl(
            "native", fake.baseUrl + "/ok/v1", protocols, mappingsOf("m1"), requestPassthrough = true,
            requestOverrides = UpstreamRequestOverrides(
                userAgent = "channel-UA", headers = mapOf("X-Channel" to "channel"),
                extraBody = Json.parseToJsonElement("""{"temperature":0.5}""").jsonObject,
            ),
        )
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            for (protocol in protocols) for (stream in listOf(false, true)) {
                val path = "/v1" + protocol.endpointPath
                val content = if (protocol == GatewayProtocol.RESPONSES) {
                    """"input": "你好", "instructions": "original", "tools": [{"type":"web_search"}]"""
                } else {
                    """"messages": [{"role":"developer","content":"original"},{"role":"user","content":"你好"}]"""
                }
                val streamField = if (stream) """"stream": true,""" else ""
                val body = """  { "model" : "m1", $streamField
                    $content, "metadata": {"x":"\u0061"}, "store":false }  """ + "\n"
                val response = client.post("$path?feature=one&feature=two&key=$key") {
                    agentRequest(key, body)
                    header("X-API-Key", key)
                    header("X-Goog-Api-Key", key)
                    header(HttpHeaders.Cookie, "private=test")
                    header("X-Forwarded-For", "192.0.2.10")
                    header("X-Client-Secret", "private")
                    header("X-Amz-Security-Token", "private")
                    header("CF-Access-Jwt-Assertion", "private")
                    header("Baggage", "private")
                    header("Tracestate", "private")
                    header("X-Unlisted-Field", "private")
                    header("X-Codex-Private", "private")
                    header("Session_Id", "test-session")
                    header("OpenAI-Beta", "test-beta")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val sent = fake.requests.last()
                assertEquals("/ok$path?feature=one&feature=two", sent.uri)
                assertEquals(body, sent.body)
                assertEquals("Bearer upstream-secret", sent.authorization)
                assertEquals(listOf("local-agent/1.2.3"), sent.requestHeaders["user-agent"])
                assertEquals(listOf("test-session"), sent.requestHeaders["session_id"])
                assertEquals(listOf("test-beta"), sent.requestHeaders["openai-beta"])
                assertEquals(listOf("local-test"), sent.requestHeaders["x-client-request-id"])
                assertFalse(sent.requestHeaders.values.flatten().contains("private"))
                for (name in listOf("x-api-key", "x-goog-api-key", "cookie", "x-forwarded-for", "x-global", "x-channel", "originator", "version")) {
                    assertNull(sent.requestHeaders[name], name)
                }
                val log = awaitRequestLog()
                assertEquals(channel.id, log.channelId)
                assertEquals(protocol, log.upstreamProtocol)
                assertEquals(13L, log.totalTokens)
            }
            assertEquals(4, fake.requests.size)
        }
    }

    @Test
    fun onlySelectedResponsesHeadersRoundTripForJsonAndSse() = runBlocking {
        createChannelWithBaseUrl("native", fake.baseUrl + "/turn-state/v1", protocols, mappingsOf("m1"), requestPassthrough = true)
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            for (stream in listOf(false, true)) {
                val body = """{ "model": "m1", "input": "hi", "stream": $stream }"""
                val response = client.post("/v1/responses") {
                    agentRequest(key, body)
                    header("X-Request-Id", "gateway-id")
                    header("X-Codex-Turn-Metadata", "{}")
                    header("X-Codex-Exclude-Stream-Fields", "test")
                }
                val result = response.bodyAsText()
                assertEquals(HttpStatusCode.OK, response.status, result)
                if (stream) assertTrue(result.contains("response.completed"))
                val sent = fake.requests.last()
                assertEquals(body, sent.body)
                assertNull(sent.requestHeaders["x-codex-turn-state"])
                assertEquals(listOf("{}"), sent.requestHeaders["x-codex-turn-metadata"])
                assertEquals(listOf("test"), sent.requestHeaders["x-codex-exclude-stream-fields"])
                val turn = assertNotNull(response.headers.getAll("X-Codex-Turn-State")?.single())
                assertEquals("state-turn-state", turn)
                assertEquals("true", response.headers["X-Reasoning-Included"])
                assertEquals(listOf("gateway-id"), response.headers.getAll("X-Request-Id"))
                assertNull(response.headers[HttpHeaders.SetCookie])
                assertNull(response.headers[HttpHeaders.Authorization])
                assertNull(response.headers["X-Codex-Private"])
                val next = client.post("/v1/responses") {
                    agentRequest(key, body)
                    header("x-CoDeX-Turn-State", turn)
                }
                assertEquals(HttpStatusCode.OK, next.status, next.bodyAsText())
                assertEquals(listOf(turn), fake.requests.last().requestHeaders["x-codex-turn-state"])
            }
        }
    }

    @Test
    fun failedAttemptsCannotPublishHeadersBeforeFailover() = runBlocking {
        for ((model, scenario) in listOf("m1" to "turn-state-500", "m2" to "turn-state-empty-stream")) {
            val first = createChannelWithBaseUrl(
                scenario, fake.baseUrl + "/$scenario/v1", protocols, mappingsOf(model),
                requestPassthrough = true, requestPassthroughHeaders = listOf("x-first"),
            )
            pinModelChannel(model, first)
        }
        createChannelWithBaseUrl(
            "fallback", fake.baseUrl + "/ok/v1", protocols, mappingsOf("m1", "m2"),
            requestPassthrough = true, requestPassthroughHeaders = listOf("x-second"),
        )
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            for (model in listOf("m1", "m2")) {
                val stream = model == "m2"
                val response = client.post("/v1/responses") {
                    agentRequest(key, """{"model":"$model","input":"hi","stream":$stream}""")
                    header("X-First", "one")
                    header("X-Second", "two")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertNull(response.headers["X-Codex-Turn-State"])
                assertNull(response.headers["X-Reasoning-Included"])
            }
            assertEquals(listOf("turn-state-500", "ok", "turn-state-empty-stream", "ok"), fake.requests.map { it.scenario })
            for (sent in fake.requests) {
                val fallback = sent.scenario == "ok"
                assertEquals(if (fallback) null else listOf("one"), sent.requestHeaders["x-first"])
                assertEquals(if (fallback) listOf("two") else null, sent.requestHeaders["x-second"])
            }
        }
    }

    @Test
    fun standardChannelsAndFailuresWithHttp200DoNotReturnTurnState() = runBlocking {
        createChannelWithBaseUrl("standard", fake.baseUrl + "/turn-state/v1", protocols, mappingsOf("m1"))
        createChannelWithBaseUrl("failed", fake.baseUrl + "/turn-state-failed/v1", protocols, mappingsOf("m2"), requestPassthrough = true)
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            for (model in listOf("m1", "m2")) for (stream in listOf(false, true)) {
                val response = client.post("/v1/responses") {
                    agentRequest(key, """{"model":"$model","input":"hi","stream":$stream}""")
                }
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.OK, response.status, body)
                assertTrue(body.contains(if (model == "m1") "completed" else "failed"))
                assertNull(response.headers["X-Codex-Turn-State"])
                assertNull(response.headers["X-Reasoning-Included"])
            }
        }
    }

    @Test
    fun messagesAndGeminiUseOnlyTheirConfiguredCredentials() = runBlocking {
        createChannelWithBaseUrl(
            "multi", fake.baseUrl + "/ok/v1", listOf(GatewayProtocol.MESSAGES, GatewayProtocol.GEMINI),
            mappingsOf("m1"), protocolAuthTypes = mapOf("messages" to "anthropic", "gemini" to "google"),
            requestPassthrough = true,
        )
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val messages = """{ "model": "m1", "messages": [], "max_tokens":32 }"""
            val anthropic = client.post("/v1/messages?x-api-key=drop&feature=one") {
                header("x-api-key", key)
                header("anthropic-version", "2023-06-01")
                header("anthropic-beta", "local-feature")
                contentType(ContentType.Application.Json)
                setBody(messages)
            }
            assertEquals(HttpStatusCode.OK, anthropic.status, anthropic.bodyAsText())
            val first = fake.requests.single()
            assertEquals("/ok/v1/messages?feature=one", first.uri)
            assertEquals(messages, first.body)
            assertNull(first.authorization)
            assertEquals(listOf("upstream-secret"), first.requestHeaders["x-api-key"])
            assertEquals(listOf("2023-06-01"), first.requestHeaders["anthropic-version"])
            assertEquals(listOf("local-feature"), first.requestHeaders["anthropic-beta"])

            val contents = """{ "contents": [{"parts":[{"text":"hi"}]}] }"""
            val google = client.post("/v1beta/models/m1:streamGenerateContent?key=$key&x-goog-api-key=drop&alt=sse") {
                contentType(ContentType.Application.Json)
                setBody(contents)
            }
            assertEquals(HttpStatusCode.OK, google.status, google.bodyAsText())
            val second = fake.requests.last()
            assertEquals("/ok/v1/models/m1:streamGenerateContent?alt=sse", second.uri)
            assertEquals(contents, second.body)
            assertNull(second.authorization)
            assertEquals(listOf("upstream-secret"), second.requestHeaders["x-goog-api-key"])
        }
    }

    @Test
    fun staleChannelFormsCannotRestoreRevokedPassthroughSettings() = runBlocking {
        val session = app.sessions.create("admin")
        val url = fake.baseUrl + "/ok/v1"
        val initial = createChannelWithBaseUrl("policy", url, listOf(GatewayProtocol.RESPONSES), mappingsOf("m1"),
            requestPassthrough = true, requestPassthroughHeaders = listOf("x-team"), responsesWebSocket = true)
        testApplication {
            application { app.install(this) }
            suspend fun save(revision: Long, fields: String) = client.put("/admin/api/channels/${initial.id}") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"policy","baseUrl":"$url","expectedModelMappingRevision":$revision,$fields}""")
            }
            val original = """"requestPassthrough":true,"requestPassthroughHeaders":["x-team"],"responsesWebSocket":true"""
            val unchanged = save(initial.modelMappingRevision, original)
            assertEquals(HttpStatusCode.OK, unchanged.status, unchanged.bodyAsText())
            assertEquals(initial.modelMappingRevision, assertNotNull(app.channelRepository.find(initial.id)).modelMappingRevision)
            for (change in listOf(
                """"requestPassthroughHeaders":[]""",
                """"responsesWebSocket":false,"protocols":["responses"]""",
                """"requestPassthrough":false,"models":["m1"]""",
            )) {
                val before = assertNotNull(app.channelRepository.find(initial.id))
                val saved = save(before.modelMappingRevision, change)
                assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
                val current = assertNotNull(app.channelRepository.find(initial.id))
                assertEquals(before.modelMappingRevision + 1, current.modelMappingRevision)
                val stale = save(before.modelMappingRevision, """"enabled":false,$original""")
                assertEquals(HttpStatusCode.Conflict, stale.status)
                assertTrue(stale.bodyAsText().contains("channel_models_changed"))
                assertEquals(current, app.channelRepository.find(initial.id))
            }
            val saved = assertNotNull(app.channelRepository.find(initial.id))
            assertFalse(saved.requestPassthrough)
            assertFalse(saved.responsesWebSocket)
            assertTrue(saved.requestPassthroughHeaders.isEmpty())
        }
    }

    @Test
    fun channelApiDefaultsOffPreservesOmittedFieldAndRestoresOverridesOnDisable() = runBlocking {
        val session = app.sessions.create("admin")
        val key = createClientKey()
        val url = fake.baseUrl + "/ok/v1"
        fun HttpRequestBuilder.admin(body: String) {
            header(HttpHeaders.Cookie, "gw_session=" + session.token)
            header("X-CSRF-Token", session.session.csrf)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        testApplication {
            application { app.install(this) }
            val created = client.post("/admin/api/channels") {
                admin("""{"name":"toggle","baseUrl":"$url","credential":"test-upstream","models":["m1"],"requestOverrides":{"userAgent":"saved-UA"}}""")
            }
            val result = created.bodyAsText()
            assertEquals(HttpStatusCode.Created, created.status, result)
            val dto = Json.parseToJsonElement(result).jsonObject
            val id = dto.getValue("id").jsonPrimitive.content
            assertFalse(dto.getValue("requestPassthrough").jsonPrimitive.boolean)
            assertFalse(dto.getValue("responsesWebSocket").jsonPrimitive.boolean)
            assertTrue(dto.getValue("requestPassthroughHeaders").jsonArray.isEmpty())
            val extraNames = listOf("x-feature", "x-app-version")
            suspend fun update(extra: String, expected: Boolean, names: List<String> = extraNames) {
                val response = client.put("/admin/api/channels/$id") {
                    admin("""{"name":"toggle","baseUrl":"$url"$extra}""")
                }
                val data = response.bodyAsText()
                assertEquals(HttpStatusCode.OK, response.status, data)
                val saved = Json.parseToJsonElement(data).jsonObject
                assertEquals(expected, saved.getValue("requestPassthrough").jsonPrimitive.boolean)
                assertTrue(saved.getValue("responsesWebSocket").jsonPrimitive.boolean)
                assertEquals(names, saved.getValue("requestPassthroughHeaders").jsonArray.map { it.jsonPrimitive.content })
                val channel = assertNotNull(app.channelRepository.find(id))
                assertEquals(expected, channel.requestPassthrough)
                assertTrue(channel.responsesWebSocket)
                assertEquals(names, channel.requestPassthroughHeaders)
                val body = """{ "model": "m1", "messages": [] }"""
                val chat = client.post("/v1/chat/completions?feature=1") {
                    agentRequest(key, body)
                    header("X-Feature", "enabled")
                }
                assertEquals(HttpStatusCode.OK, chat.status, chat.bodyAsText())
                val sent = fake.requests.last()
                assertEquals(if (expected) "local-agent/1.2.3" else "saved-UA", sent.requestHeaders["user-agent"]?.single())
                assertEquals(expected, sent.body == body)
                assertEquals(expected, assertNotNull(sent.uri).endsWith("?feature=1"))
                assertEquals(expected && "x-feature" in names, sent.requestHeaders["x-feature"] == listOf("enabled"))
            }
            update(""", "requestPassthrough":true, "responsesWebSocket":true, "requestPassthroughHeaders":[" X-Feature ","x-feature","X-App-Version"]""", true)
            val blocked = client.put("/admin/api/channels/$id") {
                admin("""{"name":"toggle","baseUrl":"$url","requestPassthroughHeaders":["X-Api-Token"]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, blocked.status)
            assertTrue(blocked.bodyAsText().contains("invalid_passthrough_headers"))
            update("", true)
            update(""", "requestPassthrough":false""", false)
            update(""", "requestPassthrough":true""", true)
            update(""", "requestPassthroughHeaders":[]""", true, emptyList())
            val invalid = client.post("/admin/api/channels") {
                admin("""{"name":"invalid","baseUrl":"$url","requestPassthroughHeaders":["X-*"]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.bodyAsText())
            assertNull(app.channelRepository.findByName("invalid"))
        }
    }

    @Test
    fun unreachableAliasesAndConversionsAreRejectedBeforeAnyUpstreamCall() = runBlocking {
        createChannelWithBaseUrl(
            "native", fake.baseUrl + "/ok/v1", listOf(GatewayProtocol.RESPONSES),
            listOf(ChannelModelRecord("m1"), ChannelModelRecord("m2", "public-alias")), requestPassthrough = true,
        )
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val models = client.get("/v1/models") { header(HttpHeaders.Authorization, "Bearer $key") }.bodyAsText()
            assertTrue(models.contains("m1"))
            assertFalse(models.contains("public-alias"))
            val chat = client.post("/v1/chat/completions") { agentRequest(key, """{"model":"m1","messages":[]}""") }
            assertEquals(HttpStatusCode.BadRequest, chat.status)
            assertTrue(chat.bodyAsText().contains("protocol_not_supported"))
            val alias = client.post("/v1/responses") { agentRequest(key, """{"model":"public-alias","input":"hi"}""") }
            assertEquals(HttpStatusCode.BadRequest, alias.status)
            assertTrue(alias.bodyAsText().contains("passthrough_model_mismatch"))
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun retryUsesTheNextChannelsOwnPolicy() = runBlocking {
        val first = createChannelWithBaseUrl("first", fake.baseUrl + "/500/v1", requestPassthrough = true)
        createChannelWithBaseUrl("second", fake.baseUrl + "/ok/v1", requestOverrides = UpstreamRequestOverrides(userAgent = "second-UA"))
        pinModelChannel("m1", first)
        val key = createClientKey()
        val body = """{ "model": "m1", "messages": [] }"""
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") { agentRequest(key, body) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf("500", "ok"), fake.requests.map { it.scenario })
            assertEquals(body, fake.requests.first().body)
            assertEquals("second-UA", fake.requests.last().requestHeaders["user-agent"]?.single())
            assertNull(fake.requests.last().requestHeaders["x-client-request-id"])
            assertTrue(Json.parseToJsonElement(fake.requests.last().body).jsonObject.containsKey("stream"))
        }
    }

    @Test
    fun passthroughRetryUsesOriginalBytesAfterStandardMapping() = runBlocking {
        val first = createChannelWithBaseUrl(
            "standard", fake.baseUrl + "/500/v1", modelMappings = listOf(ChannelModelRecord("mapped", "m1")),
            requestOverrides = UpstreamRequestOverrides(userAgent = "first-UA", headers = mapOf("X-Configured" to "first")),
        )
        createChannelWithBaseUrl("native", fake.baseUrl + "/ok/v1", requestPassthrough = true)
        pinModelChannel("m1", first)
        val key = createClientKey()
        val body = """{ "model":"m1", "messages": [ {"role":"user", "content":"hi"} ] }"""
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") { agentRequest(key, body) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf("500", "ok"), fake.requests.map { it.scenario })
            assertEquals("mapped", Json.parseToJsonElement(fake.requests.first().body).jsonObject.getValue("model").jsonPrimitive.content)
            val native = fake.requests.last()
            assertEquals(body, native.body)
            assertEquals(listOf("local-agent/1.2.3"), native.requestHeaders["user-agent"])
            assertNull(native.requestHeaders["x-configured"])
        }
    }

    @Test
    fun passthroughEnforcesAuthenticationAndSizeLimits() = runBlocking {
        createChannelWithBaseUrl("native", fake.baseUrl + "/ok/v1", requestPassthrough = true)
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val path = "/v1/chat/completions"
            val body = """{"model":"m1","messages":[{"role":"user","content":"test"}]}"""
            assertEquals(HttpStatusCode.Unauthorized, client.post(path) { setBody(body) }.status)
            val large = client.post(path) { agentRequest(key, body + " ".repeat(1024 * 1024)) }
            assertEquals(HttpStatusCode.PayloadTooLarge, large.status)
            assertTrue(fake.requests.isEmpty())
        }
    }
}
