package dev.soven.prismllm.integration

import com.sun.net.httpserver.HttpServer
import dev.soven.prismllm.api.parseChannelProxy
import dev.soven.prismllm.api.withUpstreamClient
import dev.soven.prismllm.api.normalizeChannelProxies
import dev.soven.prismllm.api.ChannelEgressProxyRequest
import dev.soven.prismllm.api.ChannelRequest
import dev.soven.prismllm.api.ChannelKeyRequest
import dev.soven.prismllm.api.ChannelModelMappingRequest
import dev.soven.prismllm.fake.RecordingSocks5Proxy
import dev.soven.prismllm.channel.domain.ChannelEgressProxy
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.channel.domain.ChannelEgressConfigurationException
import dev.soven.prismllm.shared.domain.GatewayProtocol
import io.ktor.client.request.get
import io.ktor.client.request.delete
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import java.net.InetSocketAddress
import java.net.URI
import java.net.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.Base64
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith

@Tag("integration")
@Tag("shard-4")
@Tag("channel")
class ChannelEgressIntegrationTest : GatewayIntegrationTestBase() {
    private class RecordingProxy(private val failing: Boolean = false, username: String? = null, password: String? = null) : AutoCloseable {
        val requests = ConcurrentLinkedQueue<String>()
        private val authentication = username?.let { "Basic " + Base64.getEncoder().encodeToString((it + ":" + password.orEmpty()).toByteArray(Charsets.UTF_8)) }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val body = exchange.requestBody.bufferedReader().use { it.readText() }
                if (authentication != null && exchange.requestHeaders.getFirst("Proxy-Authorization") != authentication) {
                    exchange.responseHeaders.set("Proxy-Authenticate", "Basic realm=\"proxy\"")
                    exchange.sendResponseHeaders(407, -1)
                    exchange.close()
                    return@createContext
                }
                requests.add(exchange.requestMethod + " " + exchange.requestURI + " " + body)
                val streaming = body.contains("\"stream\":true")
                val response = when {
                    failing -> """{"error":{"message":"proxy unavailable","type":"api_error"}}"""
                    exchange.requestMethod == "GET" -> """{"object":"list","data":[{"id":"m1","object":"model"}]}"""
                    streaming -> "data: {\"id\":\"proxy\",\"object\":\"chat.completion.chunk\",\"model\":\"m1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"proxied\"},\"finish_reason\":null}]}\n\ndata: [DONE]\n\n"
                    else -> """{"id":"proxy","object":"chat.completion","model":"m1","choices":[{"index":0,"message":{"role":"assistant","content":"proxied"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
                }
                val bytes = response.toByteArray()
                exchange.responseHeaders.set("Content-Type", if (streaming && !failing) "text/event-stream" else "application/json")
                exchange.sendResponseHeaders(if (failing) 502 else 200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val url: String get() = "http://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    private suspend fun channel(
        proxies: List<ChannelEgressProxy>,
        bindings: List<String?>,
        baseUrl: String = "${fake.baseUrl}/ok/v1",
        requestPassthrough: Boolean = false,
    ): ChannelRecord = app.channelRepository.create(
        name = "egress-channel",
        baseUrl = baseUrl,
        keys = bindings.mapIndexed { index, proxyId ->
            NewChannelKey(
                name = "key-$index",
                credential = app.credentialCipher.encrypt("secret-$index"),
                models = listOf("m${index + 1}"),
                egressProxyId = proxyId,
            )
        },
        authType = "bearer",
        protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
        enabled = true,
        modelMappings = mappingsOf(*bindings.indices.map { "m${it + 1}" }.toTypedArray()),
        egressProxies = proxies,
        requestPassthrough = requestPassthrough,
    )

    @Test
    fun `saved authenticated pool proxy credentials are reused by discovery while inline draft is rejected`() = runBlocking {
        val password = "saved-proxy-secret"
        RecordingSocks5Proxy(username = "proxy-user", password = password).use { proxy ->
            val endpoint = normalizeChannelProxies(app, listOf(ChannelEgressProxyRequest("auth", "认证代理", proxy.url, "proxy-user", password))).single()
            val port = URI(fake.baseUrl).port
            val channel = channel(listOf(endpoint), listOf("auth"), "http://socks-target.invalid:$port/ok/v1")
            val session = app.sessions.create("admin")
            testApplication {
                application { app.install(this) }
                val rejectedDraft = client.post("/admin/api/channels/model-discovery") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"baseUrl":"${channel.baseUrl}","channelId":"${channel.id}","keyId":"${channel.keys.single().id}","egressProxy":{"id":"auth","name":"认证代理","url":"${proxy.url}","username":"proxy-user"}}""")
                }
                assertEquals(HttpStatusCode.BadRequest, rejectedDraft.status, rejectedDraft.bodyAsText())
                assertTrue(rejectedDraft.bodyAsText().contains("invalid_channel_proxy"), rejectedDraft.bodyAsText())
                assertTrue(fake.modelRequests.isEmpty())
                val response = client.post("/admin/api/channels/model-discovery") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"baseUrl":"${channel.baseUrl}","channelId":"${channel.id}","keyId":"${channel.keys.single().id}","egressProxyId":"auth"}""")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertFalse(response.bodyAsText().contains(password))
            }
            assertTrue(proxy.authenticatedUsers.isNotEmpty())
            assertTrue(fake.modelRequests.isNotEmpty())
        }
    }

    @Test
    fun `http proxy basic authentication works for streaming and non streaming calls`() = runBlocking {
        val password = " leading:p@ss#word "
        RecordingProxy(username = "proxy-user", password = password).use { proxy ->
            val endpoint = normalizeChannelProxies(app, listOf(ChannelEgressProxyRequest("auth", "认证代理", proxy.url, "proxy-user", password))).single()
            val channel = channel(listOf(endpoint), listOf("auth"))
            authorizeModelKeysFor("m1", channel to channel.keys.single())
            val key = createClientKey()
            testApplication {
                application { app.install(this) }
                for (stream in listOf(false, true)) {
                    val response = client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $key")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"m1","stream":$stream,"messages":[{"role":"user","content":"hi"}]}""")
                    }
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                }
            }
            assertEquals(2, proxy.requests.size)
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun authenticatedHttpProxyPreservesRawQuotesAndEncodedQuotesOnRetry() = runBlocking {
        RecordingProxy(username = "proxy-user", password = "local-test").use { proxy ->
            val request = ChannelEgressProxyRequest("auth", "认证代理", proxy.url, "proxy-user", "local-test")
            channel(normalizeChannelProxies(app, listOf(request)), listOf("auth"), requestPassthrough = true)
            val key = createClientKey()
            val query = "where=name%20eq%20'O%27Brien'&x=a+b&x=%2527&bare&flag=&"
            testApplication {
                application { app.install(this) }
                for (stream in listOf(false, true)) {
                    val body = """{"model":"m1","messages":[],"stream":$stream}"""
                    val response = client.post("/v1/chat/completions") {
                        url.encodedParameters.appendAll("%6bey=hidden'&$query", emptyList())
                        header(HttpHeaders.Authorization, "Bearer $key")
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                    assertEquals("POST ${fake.baseUrl}/ok/v1/chat/completions?$query $body", proxy.requests.last())
                }
            }
            assertEquals(2, proxy.requests.size)
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `authenticated socks5 forwards unicode credentials and resolves target domains at the proxy`() = runBlocking {
        val password = " leading:p@ss#word "
        RecordingSocks5Proxy(username = "住宅用户", password = password).use { proxy ->
            val endpoint = normalizeChannelProxies(app, listOf(ChannelEgressProxyRequest("auth", "认证代理", proxy.url, "住宅用户", password))).single()
            val port = URI(fake.baseUrl).port
            val channel = channel(listOf(endpoint), listOf("auth"), "http://socks-target.invalid:$port/ok/v1")
            authorizeModelKeysFor("m1", channel to channel.keys.single())
            val key = createClientKey()
            testApplication {
                application { app.install(this) }
                for (stream in listOf(false, true)) {
                    val response = client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $key")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"m1","stream":$stream,"messages":[{"role":"user","content":"hi"}]}""")
                    }
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                }
            }
            assertEquals(2, fake.requests.size)
            assertTrue(proxy.authenticatedUsers.isNotEmpty())
            assertTrue(proxy.authenticatedUsers.all { it == "住宅用户" })
            assertTrue(proxy.targets.all { it.host == "socks-target.invalid" && it.addressType == 3 })
            assertTrue(fake.requests.all { it.requestHeaders.keys.none { name -> name.equals("Proxy-Authorization", ignoreCase = true) } })
        }
    }

    private suspend fun assertProxyAuthenticationFailure(url: String, password: String? = "incorrect-password") {
        val endpoint = normalizeChannelProxies(app, listOf(ChannelEgressProxyRequest("auth", "认证代理", url, password?.let { "proxy-user" }, password))).single()
        val channel = channel(listOf(endpoint), listOf("auth"))
        authorizeModelKeysFor("m1", channel to channel.keys.single())
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertTrue(response.status.value in 400..599, response.bodyAsText())
            assertFalse(response.bodyAsText().contains("incorrect-password"))
        }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `http proxy authentication failure never falls back to direct`() = runBlocking {
        RecordingProxy(username = "proxy-user", password = "correct-password").use { assertProxyAuthenticationFailure(it.url) }
    }

    @Test
    fun `socks5 authentication failure never falls back to direct`() = runBlocking {
        RecordingSocks5Proxy(username = "proxy-user", password = "correct-password").use {
            assertProxyAuthenticationFailure(it.url)
            assertTrue(it.offeredMethods.isNotEmpty())
            assertTrue(it.offeredMethods.all { methods -> methods == listOf(2) })
            assertTrue(it.authenticatedUsers.isEmpty())
            assertTrue(it.targets.isEmpty())
        }
    }

    @Test
    fun `unauthenticated socks5 refuses proxies that require authentication`() = runBlocking {
        RecordingSocks5Proxy(username = "proxy-user", password = "test-password").use { proxy ->
            assertProxyAuthenticationFailure(proxy.url, password = null)
            assertTrue(proxy.offeredMethods.isNotEmpty())
            assertTrue(proxy.offeredMethods.all { it == listOf(0) })
            assertTrue(proxy.authenticatedUsers.isEmpty())
            assertTrue(proxy.targets.isEmpty())
        }
    }

    @Test
    fun `proxy passwords are encrypted never returned retained when omitted and explicitly clearable`() = runBlocking {
        val password = "proxy-password-not-for-output-489"
        val proxy = ChannelEgressProxyRequest("auth", "认证代理", "socks5://localhost:1080", "proxy-user", password)
        val request = ChannelRequest(
            name = "auth-storage", baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(ChannelKeyRequest(name = "key", credential = "upstream-secret", models = listOf("m1"))),
            modelMappings = listOf(ChannelModelMappingRequest("m1")), egressProxies = listOf(proxy),
        )
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val created = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(request))
            }
            val body = created.bodyAsText()
            assertEquals(HttpStatusCode.Created, created.status, body)
            assertFalse(body.contains(password))
            assertFalse(body.contains("passwordCiphertext"))
            val result = Json.parseToJsonElement(body).jsonObject
            val proxyResult = result.getValue("egressProxies").jsonArray.single().jsonObject
            assertEquals("true", proxyResult.getValue("passwordSet").jsonPrimitive.content)
            assertFalse(proxyResult.containsKey("password"))
            assertFalse(proxyResult.containsKey("authentication"))
            val id = result.getValue("id").jsonPrimitive.content
            val stored = app.channelRepository.find(id)!!.egressProxies.single()
            val raw = app.channelRepository.inTransaction {
                Channels.select(Channels.egressProxies).where { Channels.id eq id }.single()[Channels.egressProxies]
            }
            assertFalse(raw.contains(password))
            assertFalse(stored.toString().contains(password))
            val baseUpdate = request.copy(keys = null, modelMappings = null)
            for (updated in listOf(baseUpdate.copy(egressProxies = null), baseUpdate.copy(egressProxies = listOf(proxy.copy(url = "socks5://LOCALHOST/", password = ""))))) {
                val response = client.put("/admin/api/channels/$id") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody(Json.encodeToString(updated))
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertFalse(response.bodyAsText().contains(password))
                assertEquals(stored.authentication, app.channelRepository.find(id)!!.egressProxies.single().authentication)
            }
            val saved = app.channelRepository.find(id)!!.egressProxies.single()
            for (url in listOf("http://localhost:1080", "socks5://127.0.0.1:1080", "socks5://localhost:1081")) {
                val update = baseUpdate.copy(egressProxies = listOf(proxy.copy(url = url, username = null, password = null)))
                val response = client.put("/admin/api/channels/$id") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody(Json.encodeToString(update))
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                assertTrue(response.bodyAsText().contains("代理地址已变更"))
                assertEquals(saved, app.channelRepository.find(id)!!.egressProxies.single())
            }
            assertFalse(app.adminAuditRepository.list(100).toString().contains(password))
            val cleared = client.put("/admin/api/channels/$id") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(baseUpdate.copy(egressProxies = listOf(proxy.copy(url = "socks5://localhost:1081", username = null, password = null, clearAuthentication = true)))))
            }
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            assertEquals(null, app.channelRepository.find(id)!!.egressProxies.single().authentication)
        }
    }

    @Test
    fun `channel proxy clients close on success and failure without retaining credentials in the account cache`() = runBlocking {
        val request = ChannelEgressProxyRequest("auth", "认证代理", "socks5://127.0.0.1:1080", "proxy-user", "first-secret")
        val original = normalizeChannelProxies(app, listOf(request)).single()
        val changed = normalizeChannelProxies(app, listOf(request.copy(url = "socks5://127.0.0.1:1081", password = "second-secret")), listOf(original)).single()
        val first = withUpstreamClient(app, parseChannelProxy(app, original)) { it.coroutineContext.job to it.engine.coroutineContext.job }
        val second = withUpstreamClient(app, parseChannelProxy(app, changed)) { it.coroutineContext.job to it.engine.coroutineContext.job }
        assertNotSame(first.first, second.first)
        assertNotSame(first.second, second.second)
        lateinit var failed: Job
        lateinit var failedEngine: Job
        assertFailsWith<IllegalStateException> {
            withUpstreamClient(app, parseChannelProxy(app, changed)) { client ->
                failed = client.coroutineContext.job
                failedEngine = client.engine.coroutineContext.job
                error("test failure")
            }
        }
        lateinit var cancelled: Job
        lateinit var cancelledEngine: Job
        assertFailsWith<CancellationException> {
            withUpstreamClient(app, parseChannelProxy(app, original)) { client ->
                cancelled = client.coroutineContext.job
                cancelledEngine = client.engine.coroutineContext.job
                throw CancellationException("test cancellation")
            }
        }
        withTimeout(2_000) {
            listOf(first.first, first.second, second.first, second.second, failed, failedEngine, cancelled, cancelledEngine).forEach { it.join() }
        }
        assertTrue(app.accountEgressClients.isEmpty())
        assertFailsWith<ChannelEgressConfigurationException> { parseChannelProxy(app, original.copy(id = "different-id")) }
        assertFalse(request.toString().contains("first-secret"))
    }

    @Test
    fun `incomplete conflicting or oversized proxy authentication is rejected`() {
        val request = ChannelEgressProxyRequest("auth", "认证代理", "http://127.0.0.1:1080", "proxy-user", "secret")
        listOf(
            request.copy(password = null), request.copy(username = null), request.copy(username = ""),
            request.copy(username = "user:tenant"), request.copy(password = "密".repeat(86)),
            request.copy(username = "x".repeat(256)), request.copy(password = "bad\npassword"),
            request.copy(clearAuthentication = true),
        ).forEach { invalid ->
            assertFailsWith<ChannelEgressConfigurationException> { normalizeChannelProxies(app, listOf(invalid)) }
        }
    }

    @Test
    fun `socks5 forwards streaming and non streaming requests with proxy side dns`() = runBlocking {
        RecordingSocks5Proxy().use { proxy ->
            val port = URI(fake.baseUrl).port
            val channel = channel(listOf(ChannelEgressProxy("socks", "SOCKS5", proxy.url)), listOf("socks"), "http://socks-target.invalid:$port/ok/v1")
            authorizeModelKeysFor("m1", channel to channel.keys.single())
            val clientKey = createClientKey()
            testApplication {
                application { app.install(this) }
                for (stream in listOf(false, true)) {
                    val response = client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $clientKey")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"m1","stream":$stream,"messages":[{"role":"user","content":"hi"}]}""")
                    }
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                }
            }
            assertEquals(2, fake.requests.size)
            assertTrue(proxy.targets.isNotEmpty())
            assertTrue(proxy.targets.all { it.host == "socks-target.invalid" && it.port == port && it.addressType == 3 })
        }
    }

    @Test
    fun `socks5 is used by saved and draft model discovery and connectivity tests`() = runBlocking {
        RecordingSocks5Proxy().use { proxy ->
            val port = URI(fake.baseUrl).port
            val channel = channel(listOf(ChannelEgressProxy("socks", "SOCKS5", proxy.url)), listOf("socks"), "http://socks-target.invalid:$port/ok/v1")
            val session = app.sessions.create("admin")
            testApplication {
                application { app.install(this) }
                val models = client.get("/admin/api/channels/${channel.id}/models?keyId=${channel.keys.single().id}") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                }
                assertEquals(HttpStatusCode.OK, models.status, models.bodyAsText())
                for ((path, body) in listOf(
                    "/channels/model-discovery" to """{"baseUrl":"${channel.baseUrl}","credential":"draft-secret","egressProxyId":"socks"}""",
                    "/channels/${channel.id}/model-test" to """{"model":"m1","protocol":"chat_completions"}""",
                    "/channels/${channel.id}/probe-protocols" to """{"model":"m1"}""",
                )) {
                    val result = client.post("/admin/api$path") {
                        header(HttpHeaders.Cookie, "gw_session=${session.token}")
                        header("X-CSRF-Token", session.session.csrf)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.OK, result.status, result.bodyAsText())
                }
            }
            assertTrue(proxy.targets.isNotEmpty())
            assertTrue(proxy.targets.all { it.host == "socks-target.invalid" && it.addressType == 3 })
            assertTrue(fake.modelRequests.size >= 2)
        }
    }

    @Test
    fun `socks5 connection refusal never falls back to direct requests`() = runBlocking {
        RecordingSocks5Proxy(refusing = true).use { proxy ->
            val channel = channel(listOf(ChannelEgressProxy("socks", "SOCKS5", proxy.url)), listOf("socks"))
            authorizeModelKeysFor("m1", channel to channel.keys.single())
            val clientKey = createClientKey()
            testApplication {
                application { app.install(this) }
                val response = client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $clientKey")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"m1","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
                }
                assertEquals(HttpStatusCode.BadGateway, response.status, response.bodyAsText())
            }
            assertTrue(proxy.targets.isNotEmpty())
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `proxy endpoints preserve scheme and default ports without resolving hosts`() {
        val http = parseChannelProxy(app, "http://127.0.0.1:1080")
        val socks = parseChannelProxy(app, "socks5://127.0.0.1:1080")
        assertEquals(Proxy.Type.HTTP, http.type())
        assertEquals(Proxy.Type.SOCKS, socks.type())
        assertEquals(http.address(), socks.address())
        assertTrue((socks.address() as InetSocketAddress).isUnresolved)
        assertEquals(1080, (parseChannelProxy(app, "socks5://localhost").address() as InetSocketAddress).port)
        assertEquals(80, (parseChannelProxy(app, "http://localhost").address() as InetSocketAddress).port)
    }

    @Test
    fun `each key uses its assigned proxy for streaming and non streaming while unbound keys keep existing egress`() = runBlocking {
        RecordingProxy().use { first ->
            RecordingProxy().use { second ->
                val channel = channel(listOf(ChannelEgressProxy("us", "美国", first.url), ChannelEgressProxy("jp", "日本", second.url)), listOf("us", "jp", null))
                channel.keys.forEach { credential -> authorizeModelKeysFor(credential.models.single(), channel to credential) }
                val clientKey = createClientKey()
                testApplication {
                    application { app.install(this) }
                    for (model in listOf("m1", "m2", "m3")) {
                        for (stream in listOf(false, true)) {
                            val response = client.post("/v1/chat/completions") {
                                header(HttpHeaders.Authorization, "Bearer $clientKey")
                                contentType(ContentType.Application.Json)
                                setBody("""{"model":"$model","stream":$stream,"messages":[{"role":"user","content":"hi"}]}""")
                            }
                            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                        }
                    }
                }
                assertEquals(2, first.requests.size)
                assertEquals(2, second.requests.size)
                assertTrue(first.requests.all { it.contains("\"model\":\"m1\"") })
                assertTrue(second.requests.all { it.contains("\"model\":\"m2\"") })
                assertEquals(2, fake.requests.size)
            }
        }
    }

    @Test
    fun `saved proxy is used by model discovery connectivity tests and protocol probes`() = runBlocking {
        RecordingProxy().use { proxy ->
            val channel = channel(listOf(ChannelEgressProxy("us", "美国", proxy.url)), listOf("us"))
            val session = app.sessions.create("admin")
            testApplication {
                application { app.install(this) }
                val response = client.get("/admin/api/channels/${channel.id}/models?keyId=${channel.keys.single().id}") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                for ((path, body) in listOf(
                    "/channels/model-discovery" to """{"baseUrl":"${channel.baseUrl}","channelId":"${channel.id}","keyId":"${channel.keys.single().id}"}""",
                    "/channels/${channel.id}/model-test" to """{"model":"m1","protocol":"chat_completions"}""",
                    "/channels/${channel.id}/probe-protocols" to """{"model":"m1"}""",
                )) {
                    val result = client.post("/admin/api$path") {
                        header(HttpHeaders.Cookie, "gw_session=${session.token}")
                        header("X-CSRF-Token", session.session.csrf)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.OK, result.status, result.bodyAsText())
                }
            }
            assertTrue(proxy.requests.count { it.startsWith("GET") } >= 2)
            assertTrue(proxy.requests.count { it.startsWith("POST") } >= 2)
            assertTrue(fake.requests.isEmpty())
            assertTrue(fake.modelRequests.isEmpty())
        }
    }

    @Test
    fun `proxy failure never falls back to direct requests`() = runBlocking {
        RecordingProxy(failing = true).use { proxy ->
            val channel = channel(listOf(ChannelEgressProxy("us", "美国", proxy.url)), listOf("us"))
            authorizeModelKeysFor("m1", channel to channel.keys.single())
            val clientKey = createClientKey()
            testApplication {
                application { app.install(this) }
                val response = client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $clientKey")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"m1","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
                }
                assertEquals(HttpStatusCode.BadGateway, response.status, response.bodyAsText())
            }
            assertTrue(proxy.requests.isNotEmpty())
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `admin updates preserve legacy bindings and reject deleting an assigned proxy atomically`() = runBlocking {
        val channel = channel(listOf(ChannelEgressProxy("us", "美国", "http://127.0.0.1:7897")), listOf("us", "us"))
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            for ((extra, expected) in listOf("" to HttpStatusCode.OK, ",\"egressProxies\":[]" to HttpStatusCode.BadRequest)) {
                val response = client.put("/admin/api/channels/${channel.id}") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"updated","baseUrl":"${channel.baseUrl}","enabled":true$extra}""")
                }
                assertEquals(expected, response.status, response.bodyAsText())
            }
            val saved = app.channelRepository.find(channel.id)!!
            assertEquals(channel.egressProxies, saved.egressProxies)
            assertTrue(saved.keys.all { it.egressProxyId == "us" })
            val updates = saved.keys.joinToString(",") { """{"id":"${it.id}","name":"${it.name}","models":${Json.encodeToString(it.models)},"clearEgressProxy":true}""" }
            val cleared = client.put("/admin/api/channels/${channel.id}") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"updated","baseUrl":"${channel.baseUrl}","enabled":true,"egressProxies":[],"keys":[$updates]}""")
            }
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            assertTrue(app.channelRepository.find(channel.id)!!.keys.all { it.egressProxyId == null })
            assertTrue(app.channelRepository.find(channel.id)!!.egressProxies.isEmpty())
            assertEquals("us", app.egressProxyPool.list().single().id)
        }
    }

    @Test
    fun legacyProxyEditsIncrementChannelRevisionOnlyWhenChanged() = runBlocking {
        val proxy = ChannelEgressProxy("local", "出口", "http://localhost:7897")
        val original = channel(listOf(proxy), listOf(proxy.id))
        suspend fun save(value: ChannelEgressProxy) = app.channelRepository.update(
            id = original.id, name = original.name, baseUrl = original.baseUrl, authType = original.authType,
            enabled = true, egressProxies = listOf(value),
        )!!
        assertEquals(original.modelMappingRevision, save(proxy).modelMappingRevision)
        val edited = save(proxy.copy(name = "备用出口"))
        assertEquals(original.modelMappingRevision + 1, edited.modelMappingRevision)
        assertEquals(edited.modelMappingRevision, save(edited.egressProxies.single()).modelMappingRevision)
    }

    @Test
    fun `legacy channel updates bind shared proxies by key without taking ownership`() = runBlocking {
        val legacy = ChannelEgressProxy("legacy", "渠道出口", "http://localhost:7897")
        val original = app.channelRepository.create(
            name = "owner", baseUrl = "${fake.baseUrl}/ok/v1", authType = "bearer", enabled = true,
            keys = listOf(NewChannelKey("owner-key", app.credentialCipher.encrypt("test"), egressProxyId = legacy.id)),
            egressProxies = listOf(legacy),
        )
        val pool = ChannelEgressProxy("pool", "共享出口", "http://localhost:7898")
        assertTrue(app.egressProxyPool.create(pool.copy(name = "旧名称")))
        assertTrue(app.egressProxyPool.update(pool))
        val shared = channel(emptyList(), listOf(null, null))
        val proxies = listOf(legacy, pool)
        val request = ChannelRequest(
            name = shared.name, baseUrl = shared.baseUrl,
            keys = shared.keys.zip(proxies) { key, proxy ->
                ChannelKeyRequest(key.id, key.name, models = key.models, egressProxyId = proxy.id)
            },
            egressProxies = proxies.map { ChannelEgressProxyRequest(it.id, it.name, it.url) },
        )
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            suspend fun save(update: ChannelRequest, expected: HttpStatusCode) {
                val response = client.put("/admin/api/channels/${shared.id}") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody(Json.encodeToString(update))
                }
                assertEquals(expected, response.status, response.bodyAsText())
            }
            save(request, HttpStatusCode.OK)
            val assigned = app.channelRepository.find(shared.id)!!
            save(request.copy(keys = null), HttpStatusCode.OK)
            assertEquals(assigned.modelMappingRevision, app.channelRepository.find(shared.id)!!.modelMappingRevision)
            val retained = request.keys!!.map { it.copy(egressProxyId = null) }
            save(request.copy(keys = retained), HttpStatusCode.OK)
            val bound = app.channelRepository.find(shared.id)!!
            assertEquals(listOf(legacy, pool.copy(revision = 1)), bound.egressProxies)
            val bindings = app.egressProxyPool.bindings()
            for ((key, proxy) in shared.keys.zip(proxies)) {
                assertEquals(proxy.id, bound.keys.single { it.id == key.id }.egressProxyId)
                assertEquals(key.id, bindings.getValue(proxy.id).single { it.channelId == shared.id }.keyId)
            }
            for (target in proxies) {
                val renamed = request.egressProxies!!.map { if (it.id == target.id) it.copy(name = "改名") else it }
                save(request.copy(egressProxies = renamed), HttpStatusCode.BadRequest)
            }
            val cleared = retained.map { it.copy(clearEgressProxy = true) }
            save(request.copy(keys = cleared, egressProxies = null), HttpStatusCode.OK)
            assertTrue(app.channelRepository.find(shared.id)!!.egressProxies.isEmpty())
            val remaining = app.egressProxyPool.bindings()
            assertEquals(original.id, remaining.getValue(legacy.id).single().channelId)
            assertFalse(pool.id in remaining)
            assertEquals(pool.copy(revision = 1), app.egressProxyPool.find(pool.id))
            val ownerEdit = app.channelRepository.update(
                id = original.id, name = original.name, baseUrl = original.baseUrl, authType = original.authType,
                enabled = true, egressProxies = listOf(legacy.copy(name = "新出口")),
            )!!
            assertEquals("新出口", ownerEdit.egressProxies.single().name)
        }
    }

    @Test
    fun `legacy proxy survives deletion of its original channel and rejects shared edits`() = runBlocking {
        val proxy = ChannelEgressProxy("local", "出口", "http://localhost:7897")
        val original = channel(listOf(proxy), listOf(proxy.id))
        val shared = app.channelRepository.create(
            name = "shared", baseUrl = original.baseUrl, authType = "bearer", enabled = true,
            keys = listOf(NewChannelKey("shared-key", app.credentialCipher.encrypt("test"), egressProxyId = proxy.id)),
        )
        assertFailsWith<ChannelEgressConfigurationException> {
            app.channelRepository.update(
                id = original.id, name = original.name, baseUrl = original.baseUrl, authType = original.authType, enabled = true,
                egressProxies = listOf(proxy.copy(url = "http://localhost:8888")),
            )
        }
        assertTrue(app.channelRepository.delete(original.id))
        assertEquals(proxy, app.channelRepository.find(shared.id)!!.egressProxies.single())
        assertEquals(shared.id, app.egressProxyPool.bindings().getValue(proxy.id).single().channelId)
    }

    @Test
    fun `admin create validates proxy ownership url format and single binding contract`() = runBlocking {
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            for ((proxyUrl, binding, expected) in listOf(
                Triple("http://127.0.0.1:7897", "us", HttpStatusCode.Created),
                Triple("socks5://127.0.0.1:1080", "us", HttpStatusCode.Created),
                Triple("http://127.0.0.1:7897", "other-channel", HttpStatusCode.BadRequest),
                Triple("http://remote.example:7897", "us", HttpStatusCode.Created),
                Triple("socks5://remote.example:1080", "us", HttpStatusCode.Created),
                Triple("socks5://user:secret@127.0.0.1:1080", "us", HttpStatusCode.BadRequest),
                Triple("http://user:secret@127.0.0.1:7897", "us", HttpStatusCode.BadRequest),
            )) {
                val response = client.post("/admin/api/channels") {
                    header(HttpHeaders.Cookie, "gw_session=${session.token}")
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"create-$binding-$proxyUrl","baseUrl":"${fake.baseUrl}/ok/v1","modelMappings":[{"upstreamModel":"m1"}],"egressProxies":[{"id":"us","name":"美国","url":"$proxyUrl"}],"keys":[{"name":"key","credential":"secret","models":["m1"],"egressProxyId":"$binding"}]}""")
                }
                assertEquals(expected, response.status, response.bodyAsText())
                if (expected == HttpStatusCode.Created) {
                    val id = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content
                    val saved = app.channelRepository.find(id)!!
                    assertEquals(saved.egressProxies.single().id, saved.keys.single().egressProxyId)
                    assertEquals(proxyUrl, saved.egressProxies.single().url)
                }
            }
        }
    }

    @Test
    fun `global proxy is shared across channels and protected until the last key is removed`() = runBlocking {
        val session = app.sessions.create("admin")
        fun HttpRequestBuilder.admin() {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
            contentType(ContentType.Application.Json)
        }
        RecordingProxy(username = "proxy-user", password = "pool-password").use { proxy ->
            testApplication {
                application { app.install(this) }
                val pool = "/admin/api/egress-proxies"
                val created = client.post(pool) {
                    admin()
                    setBody("""{"name":"共享","url":"${proxy.url}","username":"proxy-user","password":"pool-password"}""")
                }
                assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
                assertFalse(created.bodyAsText().contains("pool-password"))
                val id = Json.parseToJsonElement(created.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content
                val channels = listOf("first", "second").map { name ->
                    val saved = client.post("/admin/api/channels") {
                        admin()
                        setBody("""{"name":"$name","baseUrl":"${fake.baseUrl}/ok/v1","modelMappings":[{"upstreamModel":"m1"}],"keys":[{"name":"$name-key","credential":"never-return","models":["m1"],"egressProxyId":"$id"}]}""")
                    }
                    assertEquals(HttpStatusCode.Created, saved.status, saved.bodyAsText())
                    Json.parseToJsonElement(saved.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content
                }
                val listing = client.get("$pool?bindings=true") { admin() }.bodyAsText()
                assertFalse(listOf("pool-password", "never-return", "Ciphertext", "Nonce").any(listing::contains))
                val bindings = Json.parseToJsonElement(listing).jsonArray.single().jsonObject.getValue("bindings").jsonArray
                assertEquals(listOf("first-key", "second-key"), bindings.map { it.jsonObject.getValue("keyName").jsonPrimitive.content })
                val update = """{"name":"改名","url":"${proxy.url}","expectedRevision":0}"""
                assertEquals(HttpStatusCode.OK, client.put("$pool/$id") { admin(); setBody(update) }.status)
                assertEquals(HttpStatusCode.Conflict, client.put("$pool/$id") { admin(); setBody(update) }.status)
                assertTrue(app.channelRepository.list().all { it.egressProxies.single().name == "改名" })
                val discovery = client.post("/admin/api/channels/model-discovery") {
                    admin()
                    setBody("""{"credential":"draft","baseUrl":"${fake.baseUrl}/ok/v1","egressProxyId":"$id"}""")
                }
                assertEquals(HttpStatusCode.OK, discovery.status, discovery.bodyAsText())
                assertTrue(proxy.requests.isNotEmpty())
                assertTrue(fake.modelRequests.isEmpty())
                for (channelId in channels) {
                    assertEquals(HttpStatusCode.BadRequest, client.delete("$pool/$id") { admin() }.status)
                    assertTrue(app.channelRepository.delete(channelId))
                }
                assertEquals(HttpStatusCode.NoContent, client.delete("$pool/$id") { admin() }.status)
                assertTrue(app.egressProxyPool.list().isEmpty())
                val missing = client.post("/admin/api/channels/model-discovery") {
                    admin()
                    setBody("""{"credential":"draft","baseUrl":"${fake.baseUrl}/ok/v1","egressProxyId":"$id"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, missing.status)
                assertTrue(fake.modelRequests.isEmpty())
            }
        }
    }

    @Test
    fun `non loopback proxies work directly from pool while allowlist endpoint and inline discovery draft are removed`() = runBlocking {
        val session = app.sessions.create("admin")
        fun HttpRequestBuilder.admin() {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
            contentType(ContentType.Application.Json)
        }
        testApplication {
            application { app.install(this) }
            val createdIds = listOf(
                """{"name":"HTTP 远端","url":"http://egress.example.com:8080"}""",
                """{"name":"SOCKS5 远端","url":"socks5://proxy.example.com:1080"}""",
            ).map { payload ->
                val created = client.post("/admin/api/egress-proxies") {
                    admin()
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
                Json.parseToJsonElement(created.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content
            }

            val accepted = client.post("/admin/api/channels") {
                admin()
                setBody("""{"name":"direct-pool-channel","baseUrl":"${fake.baseUrl}/ok/v1","modelMappings":[{"upstreamModel":"m1"}],"keys":[{"name":"key","credential":"secret","models":["m1"],"egressProxyId":"${createdIds.first()}"}]}""")
            }
            assertEquals(HttpStatusCode.Created, accepted.status, accepted.bodyAsText())
            val id = Json.parseToJsonElement(accepted.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content
            assertEquals(createdIds.first(), app.channelRepository.find(id)!!.keys.single().egressProxyId)

            val getAllowlist = client.get("/admin/api/channel-egress-settings") { admin() }
            assertEquals(HttpStatusCode.NotFound, getAllowlist.status, getAllowlist.bodyAsText())

            val putAllowlist = client.put("/admin/api/channel-egress-settings") {
                admin()
                setBody("""{"hosts":["*.example.com"]}""")
            }
            assertEquals(HttpStatusCode.NotFound, putAllowlist.status, putAllowlist.bodyAsText())

            val rejectedDraft = client.post("/admin/api/channels/model-discovery") {
                admin()
                setBody("""{"baseUrl":"${fake.baseUrl}/ok/v1","credential":"draft-secret","egressProxy":{"id":"draft","name":"草稿代理","url":"http://egress.example.com:8080"}}""")
            }
            assertEquals(HttpStatusCode.BadRequest, rejectedDraft.status, rejectedDraft.bodyAsText())
            assertTrue(rejectedDraft.bodyAsText().contains("invalid_channel_proxy"), rejectedDraft.bodyAsText())
            assertTrue(fake.modelRequests.isEmpty())
        }
    }
}
