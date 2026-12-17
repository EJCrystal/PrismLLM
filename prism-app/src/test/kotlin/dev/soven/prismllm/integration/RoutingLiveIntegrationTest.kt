package dev.soven.prismllm.integration

import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("shard-2")
class RoutingLiveIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun `routing live requires admin and starts empty`() = runBlocking {
        testApplication {
            application { app.install(this) }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/routing/live").status)
            val (cookie, _) = client.loginAdmin()
            val response = client.get("/admin/api/routing/live") {
                header(HttpHeaders.Cookie, cookie)
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertTrue(payload.getValue("sampledAt").jsonPrimitive.content.toLong() > 0)
            assertTrue(payload.getValue("routes").jsonArray.isEmpty())
            assertTrue(payload.getValue("traces").jsonArray.isEmpty())
        }
    }

    @Test
    fun `live trace shows in-flight attempt then completed request without prompt or secrets`() = runBlocking {
        val channel = createChannel("live-hold", "concurrency-hold")
        exposeAsModel("live-model", channel to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            coroutineScope {
                val release = fake.holdChatRequests()
                val pending = async {
                    client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $key")
                        header("X-Request-Id", "live-request-1")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"live-model","stream":true,"messages":[{"role":"user","content":"private-live-prompt"}]}""")
                    }
                }
                try {
                    awaitCondition("in-flight routing trace") {
                        app.routingLiveTraces.snapshot().traces.any {
                            it.requestId == "live-request-1" && it.state == "attempting" && it.attempts.singleOrNull()?.state == "active"
                        }
                    }
                    val active = app.routingLiveTraces.snapshot()
                    val route = active.routes.single { it.modelId == "live-model" }
                    assertEquals(1, route.activeRequests)
                    assertEquals("active", route.candidates.single().state)
                    assertEquals(1, route.candidates.single().activeRequests)
                    assertTrue(route.candidates.single().tokensPerSecond == null)
                } finally {
                    release.complete(Unit)
                    val response = pending.await()
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                    fake.clearChatHold()
                }
                awaitCondition("completed routing trace") {
                    app.routingLiveTraces.snapshot().traces.any {
                        it.requestId == "live-request-1" && it.state == "succeeded" && it.finishedAt != null
                    }
                }
                val snapshot = app.routingLiveTraces.snapshot()
                val trace = snapshot.traces.single { it.requestId == "live-request-1" }
                assertEquals(1, trace.attempts.size)
                assertEquals("success", trace.attempts.single().state)
                assertEquals(200, trace.attempts.single().statusCode)
                assertEquals("live-model", trace.modelId)
                assertTrue(trace.totalTokens != null && trace.totalTokens > 0)
                val route = snapshot.routes.single { it.modelId == "live-model" }
                assertEquals("success", route.candidates.single().state)

                val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                val body = response.bodyAsText()
                assertTrue(body.contains("live-request-1"))
                assertTrue(body.contains("live-model"))
                assertFalse(body.contains("private-live-prompt"))
                assertFalse(body.contains("upstream-secret"))
            }
        }
    }

    @Test
    fun `live trace records failover between candidates`() = runBlocking {
        val primary = createChannel("live-primary", "pseudo-400")
        val secondary = createChannel("live-secondary", "ok")
        exposeAsModel("failover-live", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", "live-failover-1")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"failover-live","stream":false,"messages":[{"role":"user","content":"hello"}]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            awaitCondition("failover routing trace") {
                app.routingLiveTraces.snapshot().traces.any {
                    it.requestId == "live-failover-1" && it.state == "succeeded" && it.attempts.size == 2
                }
            }
            val snapshot = app.routingLiveTraces.snapshot()
            val trace = snapshot.traces.single { it.requestId == "live-failover-1" }
            assertEquals("failed", trace.attempts[0].state)
            assertEquals("success", trace.attempts[1].state)
            assertEquals(1, trace.attempts[1].failoverFromIndex)
            val route = snapshot.routes.single { it.modelId == "failover-live" }
            assertEquals(listOf("failed", "success"), route.candidates.map { it.state })
        }
    }

    @Test
    fun `stream byte count uses utf8 bytes for non ascii content`() = runBlocking {
        val channel = createChannel("live-unicode", "unicode")
        exposeAsModel("live-unicode-model", channel to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", "live-unicode-1")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"live-unicode-model","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val body = response.bodyAsText()
            assertTrue(body.contains("你好🙂"))
            awaitCondition("unicode routing trace") {
                app.routingLiveTraces.snapshot().traces.any {
                    it.requestId == "live-unicode-1" && it.state == "succeeded" && it.finishedAt != null
                }
            }
            val trace = app.routingLiveTraces.snapshot().traces.single { it.requestId == "live-unicode-1" }
            val utf8Bytes = body.toByteArray(Charsets.UTF_8).size.toLong()
            assertTrue(utf8Bytes > body.length.toLong())
            assertEquals(utf8Bytes, trace.bytesOut)
        }
    }

    @Test
    fun `routing live returns each trace candidate order`() = runBlocking {
        val channel = createChannel("trace-order", "ok")
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val candidateA = RouteCandidate(channel, channel.keys.single(), "m1", 0)
            val candidateB = RouteCandidate(channel, channel.keys.single(), "m2", 1)
            val handle = app.routingLiveTraces.start(
                "order-request", "client", "Cindy", "order-model", "chat_completions", false,
            )
            handle.route("manual", 1L)
            handle.configureCandidates("ordered", "hard", false, listOf(candidateA, candidateB))

            val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val trace = payload.getValue("traces").jsonArray.single().jsonObject
            val candidates = trace.getValue("candidates").jsonArray
            assertEquals(2, candidates.size)
            assertEquals(listOf("m1", "m2"), candidates.map { it.jsonObject.getValue("upstreamModel").jsonPrimitive.content })
            assertEquals(listOf(0, 1), candidates.map { it.jsonObject.getValue("order").jsonPrimitive.int })
        }
    }

    @Test
    fun `routing live returns lossless hexadecimal route fingerprints`() = runBlocking {
        val cases = listOf(
            0L to "0000000000000000",
            7L to "0000000000000007",
            Long.MAX_VALUE to "7fffffffffffffff",
            Long.MIN_VALUE to "8000000000000000",
            -1L to "ffffffffffffffff",
        )
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            cases.forEachIndexed { index, (revision, _) ->
                val handle = app.routingLiveTraces.start(
                    "fingerprint-request-$index", "client", "Cindy", "fingerprint-model-$index", "responses", false,
                )
                handle.route("auto", revision)
            }

            val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val expectedByModel = cases.mapIndexed { index, (_, fingerprint) ->
                "fingerprint-model-$index" to fingerprint
            }.toMap()
            for (collection in listOf("routes", "traces")) {
                val records = payload.getValue(collection).jsonArray
                assertEquals(cases.size, records.size)
                records.forEach { record ->
                    val fields = record.jsonObject
                    val fingerprint = fields.getValue("routeFingerprint").jsonPrimitive
                    assertTrue(fingerprint.isString)
                    assertEquals(expectedByModel.getValue(fields.getValue("modelId").jsonPrimitive.content), fingerprint.content)
                    assertFalse("routeRevision" in fields)
                }
            }
        }
    }

    @Test
    fun `routing live preserves configured candidate protocols`() = runBlocking {
        val protocols = listOf(GatewayProtocol.RESPONSES, GatewayProtocol.CHAT_COMPLETIONS)
        val channel = createChannel("live-protocols", "ok").copy(protocols = protocols)
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val candidate = RouteCandidate(channel, channel.keys.single(), "m1", 0)
            val handle = app.routingLiveTraces.start(
                "protocol-request", "client", "Cindy", "protocol-model", "responses", false,
            )
            handle.configureCandidates("ordered", "hard", false, listOf(candidate))

            val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val route = payload.getValue("routes").jsonArray.single().jsonObject
            val candidateResponse = route.getValue("candidates").jsonArray.single().jsonObject
            assertEquals(
                protocols.map { it.value },
                candidateResponse.getValue("protocols").jsonArray.map { it.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun `routing live keeps model route metadata without candidates`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val handle = app.routingLiveTraces.start(
                "no-candidate-request", "client", "Cindy", "missing-model", "chat_completions", false,
            )
            handle.route("manual", 12L)
            handle.finish(403, "model_access_denied", null, 5, null, false)

            val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val route = payload.getValue("routes").jsonArray.single().jsonObject
            assertEquals("manual", route.getValue("mode").jsonPrimitive.content)
            assertEquals("000000000000000c", route.getValue("routeFingerprint").jsonPrimitive.content)
            assertTrue(route.getValue("candidates").jsonArray.isEmpty())
        }
    }

    @Test
    fun routingLiveLeavesFingerprintEmptyWhenModelHasNoRoute() = runBlocking {
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", "missing-route-fingerprint")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"missing-route-fingerprint-model","messages":[]}""")
            }
            assertEquals(HttpStatusCode.NotFound, response.status)

            val liveResponse = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, liveResponse.status)
            val payload = Json.parseToJsonElement(liveResponse.bodyAsText()).jsonObject
            val route = payload.getValue("routes").jsonArray.single().jsonObject
            val trace = payload.getValue("traces").jsonArray.single().jsonObject
            assertTrue(route["routeFingerprint"] == null || route["routeFingerprint"] == JsonNull)
            assertTrue(trace["routeFingerprint"] == null || trace["routeFingerprint"] == JsonNull)
        }
    }

    @Test
    fun `shared upstream slot does not mark an idle public model as active`() = runBlocking {
        val channel = createChannel("shared-slot", "ok")
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val candidate = RouteCandidate(channel, channel.keys.single(), "m1", 0)

            val active = app.routingLiveTraces.start(
                "shared-active", "client", "Cindy", "model-a", "chat_completions", true,
            )
            active.route("manual", 1L)
            active.configureCandidates("ordered", "hard", false, listOf(candidate))
            active.attemptStarted(candidate, "chat_completions", null)

            val history = app.routingLiveTraces.start(
                "shared-history", "client", "Cindy", "model-b", "chat_completions", false,
            )
            history.route("manual", 1L)
            history.configureCandidates("ordered", "hard", false, listOf(candidate))
            history.attemptStarted(candidate, "chat_completions", null)
            history.attemptFinished(
                UpstreamAttemptRecord(
                    index = 1,
                    channelId = channel.id,
                    channelName = channel.name,
                    channelKeyId = candidate.credential.id,
                    channelKeyName = candidate.credential.name,
                    upstreamModel = "m1",
                    statusCode = 200,
                    elapsedMs = 10,
                ),
                null,
            )
            history.finish(200, null, null, 20, null, false)

            val slot = app.upstreamOccupancy.begin(channel.id, candidate.credential.id, "m1")
            try {
                val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
                assertEquals(HttpStatusCode.OK, response.status)
                val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val routes = payload.getValue("routes").jsonArray.associate {
                    val route = it.jsonObject
                    route.getValue("modelId").jsonPrimitive.content to route
                }
                val routeA = routes.getValue("model-a")
                val routeB = routes.getValue("model-b")
                assertEquals(1, routeA.getValue("activeRequests").jsonPrimitive.int)
                assertEquals(1, routeA.getValue("candidates").jsonArray.single().jsonObject.getValue("activeRequests").jsonPrimitive.int)
                assertEquals(0, routeB.getValue("activeRequests").jsonPrimitive.int)
                assertEquals(0, routeB.getValue("candidates").jsonArray.single().jsonObject.getValue("activeRequests").jsonPrimitive.int)
                assertEquals("success", routeB.getValue("candidates").jsonArray.single().jsonObject.getValue("state").jsonPrimitive.content)
            } finally {
                app.upstreamOccupancy.end(slot)
                active.finish(200, null, null, 10, null, false)
            }
        }
    }
}
