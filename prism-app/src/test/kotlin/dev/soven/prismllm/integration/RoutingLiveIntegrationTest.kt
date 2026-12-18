package dev.soven.prismllm.integration

import dev.soven.prismllm.api.routingLiveScores
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.quota.domain.ClientKeyAccessPolicy
import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.resilience.CooldownKey
import dev.soven.prismllm.resilience.CooldownStateSnapshot
import dev.soven.prismllm.resilience.FailureKind
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.crypto.ClientKeyHasher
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
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("shard-2")
class RoutingLiveIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun currentScoresFollowLatestContextPoliciesAndCooldownWithoutChangingDecisionScores() = runBlocking {
        val first = createChannel("score-context-first", "ok")
        val second = createChannel("score-context-second", "ok")
        exposeAsModel("score-context", first to "m1", second to "m1")
        val candidates = listOf(first, second).mapIndexed { index, channel ->
            RouteCandidate(channel, channel.keys.single(), "m1", index)
        }
        for (candidate in candidates) repeat(5) {
            val attempt = UpstreamAttemptRecord(index = 1, channelId = candidate.channel.id,
                channelKeyId = candidate.credential.id, upstreamModel = "m1", statusCode = 200, elapsedMs = 6_000)
            app.routeCandidateStats.record(attempt)
            app.routeCandidateStats.record(attempt.copy(firstTokenMs = 15_000), stream = true)
        }
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            suspend fun live() = Json.parseToJsonElement(client.get("/admin/api/routing/live") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()).jsonObject
            fun current(payload: kotlinx.serialization.json.JsonObject) =
                payload.getValue("routes").jsonArray.single().jsonObject.getValue("candidates").jsonArray
            fun decisionCandidates(payload: kotlinx.serialization.json.JsonObject) = payload.getValue("traces").jsonArray
                .single { it.jsonObject.getValue("requestId").jsonPrimitive.content == "score-original" }
                .jsonObject.getValue("candidates")
            val policy = ModelRoutingPolicy("score-context", RoutingStrategy.ADAPTIVE, RoutingPriorityMode.HARD, 0, 0)
            val scheduled = app.candidateScheduler.schedule("score-context", candidates, policy,
                app.routeCandidateStats, emptyMap(), false, respectPriority = false)
            val earlierStream = app.routingLiveTraces.start("score-earlier-stream", "caller", "Caller", "score-context",
                GatewayProtocol.CHAT_COMPLETIONS.value, true)
            earlierStream.route("manual", 1)
            earlierStream.configureCandidates("adaptive", "hard", true, candidates)
            earlierStream.attemptStarted(candidates.first(), GatewayProtocol.CHAT_COMPLETIONS.value, null)
            val original = app.routingLiveTraces.start("score-original", "caller", "Caller", "score-context",
                GatewayProtocol.CHAT_COMPLETIONS.value, false)
            original.route("manual", 1)
            original.configureCandidates("adaptive", "hard", true, scheduled.candidates, scheduled.scores)
            original.attemptStarted(candidates.first(), GatewayProtocol.CHAT_COMPLETIONS.value, null)
            original.finish(200, null, null, 20, null, false)
            assertEquals(
                listOf(candidates.first().credential.id),
                app.routingLiveTraces.snapshot().routes.single().candidates.map { it.credentialId },
            )
            earlierStream.streamProgress(512)
            val before = live()
            assertEquals("false", current(before).first().jsonObject.getValue("score").jsonObject.getValue("stream").jsonPrimitive.content)
            assertEquals(scheduled.scores.getValue(candidates.first()).total,
                current(before).first().jsonObject.getValue("score").jsonObject.getValue("total").jsonPrimitive.double, 0.000001)
            val frozen = decisionCandidates(before)
            val revision = app.adminEvents.providers
            val changed = client.put("/admin/api/model-routing-policies/score-context") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"strategy":"adaptive","priorityMode":"soft","topK":1,"expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.OK, changed.status, changed.bodyAsText())
            assertTrue(app.adminEvents.providers > revision)
            val latest = app.routingLiveTraces.start("score-latest", "caller", "Caller", "score-context",
                GatewayProtocol.RESPONSES.value, true)
            latest.route("manual", 1)
            latest.configureCandidates("adaptive", "soft", true, candidates)
            for (candidate in candidates) latest.attemptStarted(candidate, GatewayProtocol.RESPONSES.value, null)
            latest.finish(200, null, null, 20, null, false)
            earlierStream.streamProgress(512)
            val expected = app.candidateScheduler.scores(candidates, policy.copy(priorityMode = RoutingPriorityMode.SOFT, topK = 1),
                app.routeCandidateStats, emptyMap(), true, respectPriority = false)
            val after = live()
            for (candidate in current(after)) {
                val score = candidate.jsonObject.getValue("score").jsonObject
                val identity = candidates.single { it.credential.id == candidate.jsonObject.getValue("credentialId").jsonPrimitive.content }
                assertEquals(expected.getValue(identity).total, score.getValue("total").jsonPrimitive.double, 0.000001)
                assertEquals("responses", score.getValue("protocol").jsonPrimitive.content)
                assertEquals("true", score.getValue("stream").jsonPrimitive.content)
                assertEquals("soft", score.getValue("priorityMode").jsonPrimitive.content)
                assertTrue(score["priority"].let { it == null || it == JsonNull })
            }
            assertEquals(frozen, decisionCandidates(after))
            val permit = assertNotNull(app.candidateCooldown.forceAcquire(first.id, first.keys.single().id, "m1"))
            app.candidateCooldown.recordFailure(permit, FailureKind.RATE_LIMITED, retryAfterMs = 60_000)
            val cooling = live()
            val coolingCandidate = current(cooling).single { it.jsonObject.getValue("channelId").jsonPrimitive.content == first.id }.jsonObject
            assertTrue(coolingCandidate["score"].let { it == null || it == JsonNull })
            val available = current(cooling).single { it.jsonObject.getValue("channelId").jsonPrimitive.content == second.id }.jsonObject
            assertEquals("single_candidate", available.getValue("score").jsonObject.getValue("reason").jsonPrimitive.content)
            app.candidateCooldown.restore(listOf(CooldownStateSnapshot(
                CooldownKey.KeyCandidate(first.id, first.keys.single().id, "m1").id,
                1,
                System.currentTimeMillis() - 1,
            )))
            assertTrue(current(live()).all { it.jsonObject["score"].let { score -> score != null && score != JsonNull } })
            val probe = assertNotNull(app.candidateCooldown.acquire(first.id, first.keys.single().id, "m1"))
            assertNull(app.candidateCooldown.cooldownState(first.id, first.keys.single().id, "m1"))
            val probing = current(live()).associate { it.jsonObject.getValue("channelId").jsonPrimitive.content to it.jsonObject }
            assertTrue(probing.getValue(first.id)["score"].let { it == null || it == JsonNull })
            assertEquals("single_candidate", probing.getValue(second.id).getValue("score").jsonObject.getValue("reason").jsonPrimitive.content)
            assertNull(app.candidateCooldown.acquire(first.id, first.keys.single().id, "m1"))
            app.candidateCooldown.recordSuccess(probe)
            assertTrue(current(live()).all { it.jsonObject["score"].let { score -> score != null && score != JsonNull } })
            val disabled = client.put("/admin/api/model-routing-settings") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"schedulerEnabled":false}""")
            }
            assertEquals(HttpStatusCode.OK, disabled.status, disabled.bodyAsText())
            val stopped = live()
            assertTrue(current(stopped).all { it.jsonObject["score"].let { score -> score == null || score == JsonNull } })
            assertEquals(frozen, decisionCandidates(stopped))
        }
    }

    @Test
    fun deniedAndPendingRequestsCannotReplaceAuthorizedScoringContext() = runBlocking {
        val first = createChannel("score-authorized-first", "ok")
        val second = createChannel("score-authorized-second", "ok")
        exposeAsModel("score-authorized", first to "m1", second to "m1")
        val allowedKey = createClientKey()
        val deniedKeys = listOf(
            ClientKeyAccessPolicy(allowedModelIds = emptySet()),
            ClientKeyAccessPolicy(allowedChannelIds = emptySet()),
        ).map { policy ->
            val generated = ClientKeyHasher.generate()
            app.clientKeyRepository.create(
                name = "score-denied",
                keyHash = generated.hash,
                keyPrefix = generated.prefix,
                enabled = true,
                expiresAt = null,
                quotas = ClientKeyQuotaLimits(maxConcurrentRequests = 1),
                accessPolicy = policy,
            )
            generated.raw
        }
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val accepted = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $allowedKey")
                header("X-Request-Id", "score-authorized-request")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"score-authorized","stream":false,"messages":[{"role":"user","content":"hello"}]}""")
            }
            assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
            for ((index, key) in deniedKeys.withIndex()) {
                val denied = client.post("/v1/responses") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    header("X-Request-Id", "score-denied-$index")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"score-authorized","stream":true,"input":"hello"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, denied.status, denied.bodyAsText())
            }
            val activeCandidate = RouteCandidate(first, first.keys.single(), "m1", 0)
            val active = app.routingLiveTraces.start("score-authorized-active", "caller", "Caller", "score-authorized",
                GatewayProtocol.CHAT_COMPLETIONS.value, false)
            active.route("manual", 1L)
            active.configureCandidates("ordered", "hard", false, listOf(activeCandidate))
            active.attemptStarted(activeCandidate, GatewayProtocol.CHAT_COMPLETIONS.value, null)
            val pending = app.routingLiveTraces.start("score-pending", "caller", "Caller", "score-authorized",
                GatewayProtocol.RESPONSES.value, true)
            try {
                val snapshot = app.routingLiveTraces.snapshot()
                val authorized = snapshot.traces.single { it.requestId == "score-authorized-request" }
                assertTrue(authorized.candidates.isNotEmpty())
                for (index in deniedKeys.indices) {
                    val denied = snapshot.traces.single { it.requestId == "score-denied-$index" }
                    assertEquals("responses", denied.protocol)
                    assertTrue(denied.stream)
                    assertTrue(denied.candidates.isEmpty())
                    assertTrue(denied.startedSeq > authorized.startedSeq)
                }
                val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
                assertEquals(HttpStatusCode.OK, response.status)
                val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val scores = payload.getValue("routes").jsonArray.single().jsonObject.getValue("candidates").jsonArray
                assertEquals(2, scores.size)
                assertEquals(authorized.attempts.single().channelId,
                    scores.first().jsonObject.getValue("channelId").jsonPrimitive.content)
                for (candidate in scores) {
                    val score = candidate.jsonObject.getValue("score").jsonObject
                    assertEquals("chat_completions", score.getValue("protocol").jsonPrimitive.content)
                    assertEquals("false", score.getValue("stream").jsonPrimitive.content)
                }
                assertTrue(app.routingLiveScores(snapshot.copy(traces = snapshot.traces.filter { it.candidates.isEmpty() }),
                    System.currentTimeMillis(), null).isEmpty())
            } finally {
                pending.finish(499, "cancelled", null, 0, null, true)
                active.finish(200, null, null, 10, null, false)
            }
        }
    }

    @Test
    fun liveScoresRefreshWithoutChangingFrozenRequestScores() = runBlocking {
        val first = createChannel("score-first", "ok")
        val second = createChannel("score-second", "ok")
        exposeAsModel("score-model", first to "m1", second to "m1")
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            app.modelRoutingPolicyRepository.save("score-model", RoutingStrategy.ADAPTIVE, RoutingPriorityMode.HARD, 1, 0)
            val candidates = listOf(first, second).mapIndexed { index, channel ->
                RouteCandidate(channel, channel.keys.single(), "m1", index)
            }
            for (candidate in candidates) repeat(5) {
                app.routeCandidateStats.record(UpstreamAttemptRecord(
                    index = 1, channelId = candidate.channel.id, channelKeyId = candidate.credential.id,
                    upstreamModel = "m1", statusCode = 200, elapsedMs = 6_000,
                ))
            }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", "score-request")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"score-model","messages":[{"role":"user","content":"private-score-prompt"}]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val trace = app.routingLiveTraces.snapshot().traces.single()
            val original = trace.candidates
            assertTrue(original.all { it.score != null && !it.score.stream })
            assertTrue(original.all { it.score!!.value.liveSamples == 5L })
            val invokedCredentialId = trace.attempts.last().credentialId
            val activeCandidate = candidates.single { it.credential.id == invokedCredentialId }
            val active = app.routingLiveTraces.start("score-active", "caller", "Caller", "score-model",
                GatewayProtocol.CHAT_COMPLETIONS.value, false)
            active.route("manual", 1L)
            active.configureCandidates("ordered", "hard", false, listOf(activeCandidate))
            active.attemptStarted(activeCandidate, GatewayProtocol.CHAT_COMPLETIONS.value, null)

            suspend fun live() = Json.parseToJsonElement(client.get("/admin/api/routing/live") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()).jsonObject
            fun currentCandidates(payload: kotlinx.serialization.json.JsonObject) =
                payload.getValue("routes").jsonArray.single().jsonObject.getValue("candidates").jsonArray
            fun current(payload: kotlinx.serialization.json.JsonObject, credential: String) =
                currentCandidates(payload)
                    .single { it.jsonObject.getValue("credentialId").jsonPrimitive.content == credential }.jsonObject
            fun frozenCandidates(payload: kotlinx.serialization.json.JsonObject) = payload.getValue("traces").jsonArray
                .single { it.jsonObject.getValue("requestId").jsonPrimitive.content == "score-request" }
                .jsonObject.getValue("candidates")
            val before = live()
            val firstCandidate = candidates.single { it.credential.id == invokedCredentialId }
            val currentBefore = current(before, firstCandidate.credential.id).getValue("score").jsonObject
            val expected = app.candidateScheduler.scores(candidates,
                ModelRoutingPolicy("score-model", RoutingStrategy.ADAPTIVE, RoutingPriorityMode.HARD, 1, 1),
                app.routeCandidateStats, emptyMap(), false, respectPriority = false).getValue(firstCandidate)
            assertEquals(expected.total, currentBefore.getValue("total").jsonPrimitive.double, 0.000001)
            assertEquals(false.toString(), currentBefore.getValue("stream").jsonPrimitive.content)
            val frozen = frozenCandidates(before)
            val slot = app.upstreamOccupancy.begin(firstCandidate.channel.id, firstCandidate.credential.id, "m1")
            try {
                val after = live()
                val updated = current(after, firstCandidate.credential.id).getValue("score").jsonObject
                assertEquals(0.2, currentBefore.getValue("load").jsonPrimitive.double - updated.getValue("load").jsonPrimitive.double, 0.000001)
                assertTrue(updated.getValue("sampledAt").jsonPrimitive.long >= currentBefore.getValue("sampledAt").jsonPrimitive.long)
                assertEquals(frozen, frozenCandidates(after))
                assertEquals(original, app.routingLiveTraces.snapshot().traces.single { it.requestId == "score-request" }.candidates)
            } finally {
                app.upstreamOccupancy.end(slot)
            }
            app.modelRoutingSettingsRepository.update { it.copy(schedulerEnabled = false) }
            app.adminEvents.providersChanged()
            val disabled = live()
            assertTrue(current(disabled, firstCandidate.credential.id)["score"].let { it == null || it == JsonNull })
            assertEquals(frozen, frozenCandidates(disabled))
            app.modelRoutingSettingsRepository.update { it.copy(schedulerEnabled = true) }
            val remainingCandidate = candidates.single { it != firstCandidate }
            exposeAsModel("score-model", remainingCandidate.channel to "m1")
            app.adminEvents.providersChanged()
            val removed = live()
            assertTrue(current(removed, firstCandidate.credential.id)["score"].let { it == null || it == JsonNull })
            assertEquals(setOf(firstCandidate.credential.id, remainingCandidate.credential.id), currentCandidates(removed).map {
                it.jsonObject.getValue("credentialId").jsonPrimitive.content
            }.toSet())
            assertEquals(frozen, frozenCandidates(removed))
            active.finish(200, null, null, 10, null, false)
        }
    }

    @Test
    fun activeModelsIncludeAllSupportingChannelsWithoutRoutingRequestsToThem() = runBlocking {
        val primary = createChannel("visible-primary", "concurrency-hold")
        val alternate = createChannel("visible-alternate", "ok")
        val otherModel = createChannel("hidden-other-model", "ok")
        exposeAsModel("gpt-6.1-sol", primary to "m1", alternate to "m1")
        exposeAsModel("gpt-6.2-sol", otherModel to "m1")
        configureModelRoute("gpt-6.1-sol", primary to primary.keys.single())
        data class CatalogCase(val name: String, val enabled: Boolean, val active: Boolean, val supported: Boolean)
        for (entry in listOf(
            CatalogCase("disabled-channel", false, true, true),
            CatalogCase("dormant-mapping", true, false, true),
            CatalogCase("unauthorized-model", true, true, false),
        )) {
            app.channelRepository.create(
                name = entry.name,
                baseUrl = fake.baseUrl + "/ok/v1",
                keys = listOf(NewChannelKey(
                    name = "unused-key", credential = app.credentialCipher.encrypt("upstream-secret"),
                    models = listOf(if (entry.active && entry.supported) "m1" else "m2"),
                )),
                authType = "bearer",
                protocols = GatewayProtocol.default,
                enabled = entry.enabled,
                modelMappings = listOf(ChannelModelRecord("m1", "gpt-6.1-sol", catalogActive = entry.active), ChannelModelRecord("m2")),
            )
        }
        val clientKey = createClientKey()
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            suspend fun live() = Json.parseToJsonElement(client.get("/admin/api/routing/live") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()).jsonObject
            assertTrue(live().getValue("routes").jsonArray.isEmpty())
            coroutineScope {
                val release = fake.holdChatRequests()
                val pending = async {
                    client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $clientKey")
                        header("X-Request-Id", "visible-model-request")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"gpt-6.1-sol","stream":true,"messages":[{"role":"user","content":"hello"}]}""")
                    }
                }
                try {
                    awaitCondition("active visible-model") {
                        app.routingLiveTraces.snapshot().traces.any { trace ->
                            trace.requestId == "visible-model-request" && trace.attempts.any { it.state == "active" }
                        }
                    }
                    val payload = live()
                    val route = payload.getValue("routes").jsonArray.single().jsonObject
                    assertEquals("gpt-6.1-sol", route.getValue("modelId").jsonPrimitive.content)
                    val candidates = route.getValue("candidates").jsonArray.map { it.jsonObject }
                    assertEquals(setOf(primary.id, alternate.id), candidates.map { it.getValue("channelId").jsonPrimitive.content }.toSet())
                    val unused = candidates.single { it.getValue("channelId").jsonPrimitive.content == alternate.id }
                    assertEquals("unrouted", unused.getValue("state").jsonPrimitive.content)
                    assertEquals(0, unused.getValue("attempts").jsonPrimitive.int)
                    assertEquals(0, unused.getValue("activeRequests").jsonPrimitive.int)
                    assertTrue(unused["lastUsedAt"].let { it == null || it == JsonNull })
                    assertTrue(unused["score"].let { it == null || it == JsonNull })
                    val trace = payload.getValue("traces").jsonArray
                        .single { it.jsonObject.getValue("requestId").jsonPrimitive.content == "visible-model-request" }
                        .jsonObject
                    assertEquals(listOf(primary.id), trace.getValue("attempts").jsonArray.map { it.jsonObject.getValue("channelId").jsonPrimitive.content })
                    assertEquals(listOf(primary.id), trace.getValue("candidates").jsonArray.map { it.jsonObject.getValue("channelId").jsonPrimitive.content })
                } finally {
                    release.complete(Unit)
                    val response = pending.await()
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                    fake.clearChatHold()
                }
                awaitCondition("completed visible-model") {
                    app.routingLiveTraces.snapshot().traces.any { it.requestId == "visible-model-request" && it.finishedAt != null }
                }
                assertTrue(live().getValue("routes").jsonArray.isEmpty())
                assertEquals(1, fake.requests.size)
            }
        }
    }

    @Test
    fun activeModelChannelsRefreshWhenCatalogChangesEvenWithSchedulerDisabled() = runBlocking {
        val primary = createChannel("refresh-primary", "concurrency-hold")
        val alternate = createChannel("refresh-alternate", "ok")
        exposeAsModel("gpt-6.1-sol", primary to "m1")
        app.modelRoutingSettingsRepository.update { it.copy(schedulerEnabled = false) }
        val clientKey = createClientKey()
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            suspend fun live() = Json.parseToJsonElement(client.get("/admin/api/routing/live") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()).jsonObject
            fun activeRoute(payload: kotlinx.serialization.json.JsonObject) =
                payload.getValue("routes").jsonArray.single().jsonObject
            coroutineScope {
                val release = fake.holdChatRequests()
                val pending = async {
                    client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $clientKey")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"gpt-6.1-sol","stream":true,"messages":[{"role":"user","content":"hello"}]}""")
                    }
                }
                try {
                    awaitCondition("active refresh-model") {
                        app.routingLiveTraces.snapshot().traces.any { trace ->
                            trace.modelId == "gpt-6.1-sol" && trace.attempts.any { it.state == "active" }
                        }
                    }
                    assertEquals(1, activeRoute(live()).getValue("candidates").jsonArray.size)
                    exposeAsModel("gpt-6.1-sol", primary to "m1", alternate to "m1")
                    app.adminEvents.providersChanged()
                    val updated = activeRoute(live()).getValue("candidates").jsonArray
                    assertEquals(setOf(primary.id, alternate.id), updated.map { it.jsonObject.getValue("channelId").jsonPrimitive.content }.toSet())
                    assertTrue(updated.all { it.jsonObject["score"].let { score -> score == null || score == JsonNull } })
                    app.channelRepository.replaceModels(alternate.id, listOf(ChannelModelRecord("m1", "gpt-6.2-sol")))
                    app.adminEvents.providersChanged()
                    val remapped = activeRoute(live())
                    assertEquals("gpt-6.1-sol", remapped.getValue("modelId").jsonPrimitive.content)
                    assertEquals(listOf(primary.id), remapped.getValue("candidates").jsonArray.map { it.jsonObject.getValue("channelId").jsonPrimitive.content })
                } finally {
                    release.complete(Unit)
                    val response = pending.await()
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                    fake.clearChatHold()
                }
                awaitCondition("completed refresh-model") {
                    app.routingLiveTraces.snapshot().traces.any { it.finishedAt != null }
                }
                assertTrue(live().getValue("routes").jsonArray.isEmpty())
                assertEquals(1, app.routingLiveTraces.snapshot().traces.size)
            }
        }
    }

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
        val alternate = createChannel("live-alternate", "ok")
        exposeAsModel("live-model", channel to "m1", alternate to "m1")
        configureModelRoute("live-model", channel to channel.keys.single())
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
                    configureModelRoute("live-model", alternate to alternate.keys.single())
                    app.adminEvents.providersChanged()
                    val active = app.routingLiveTraces.snapshot()
                    val route = active.routes.single { it.modelId == "live-model" }
                    assertEquals(1, route.activeRequests)
                    assertEquals("active", route.candidates.single().state)
                    assertEquals(1, route.candidates.single().activeRequests)
                    assertTrue(route.candidates.single().tokensPerSecond == null)
                    val activeResponse = Json.parseToJsonElement(client.get("/admin/api/routing/live") {
                        header(HttpHeaders.Cookie, cookie)
                    }.bodyAsText()).jsonObject
                    val activeCandidate = activeResponse.getValue("routes").jsonArray.single().jsonObject
                        .getValue("candidates").jsonArray.single { it.jsonObject.getValue("channelId").jsonPrimitive.content == channel.id }
                        .jsonObject
                    assertEquals("active", activeCandidate.getValue("state").jsonPrimitive.content)
                    assertEquals(1, activeCandidate.getValue("attempts").jsonPrimitive.int)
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
                assertTrue(snapshot.routes.isEmpty())

                val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                val body = response.bodyAsText()
                val completedPayload = Json.parseToJsonElement(body).jsonObject
                assertTrue(completedPayload.getValue("routes").jsonArray.isEmpty())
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
            assertTrue(snapshot.routes.isEmpty())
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
        val channel = createChannel("live-fingerprints", "ok")
        val candidate = RouteCandidate(channel, channel.keys.single(), "m1", 0)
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
                handle.configureCandidates("ordered", "hard", false, listOf(candidate))
                handle.attemptStarted(candidate, GatewayProtocol.RESPONSES.value, null)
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
            val unusedCandidate = RouteCandidate(channel, channel.keys.single(), "m2", 1)
            val handle = app.routingLiveTraces.start(
                "protocol-request", "client", "Cindy", "protocol-model", "responses", false,
            )
            handle.configureCandidates("ordered", "hard", false, listOf(candidate, unusedCandidate))
            handle.attemptStarted(candidate, GatewayProtocol.RESPONSES.value, null)

            val response = client.get("/admin/api/routing/live") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val route = payload.getValue("routes").jsonArray.single().jsonObject
            val candidateResponse = route.getValue("candidates").jsonArray.single().jsonObject
            assertEquals(60_000L, payload.getValue("activityWindowMs").jsonPrimitive.long)
            assertEquals("m1", candidateResponse.getValue("upstreamModel").jsonPrimitive.content)
            assertEquals(
                protocols.map { it.value },
                candidateResponse.getValue("protocols").jsonArray.map { it.jsonPrimitive.content },
            )
            handle.finish(200, null, null, 10, null, false)
            val completed = Json.parseToJsonElement(client.get("/admin/api/routing/live") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()).jsonObject
            assertTrue(completed.getValue("routes").jsonArray.isEmpty())
        }
    }

    @Test
    fun `routing live omits models without an actual upstream attempt`() = runBlocking {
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
            assertTrue(payload.getValue("routes").jsonArray.isEmpty())
            val trace = payload.getValue("traces").jsonArray.single().jsonObject
            assertEquals("manual", trace.getValue("routeMode").jsonPrimitive.content)
            assertEquals("000000000000000c", trace.getValue("routeFingerprint").jsonPrimitive.content)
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
            assertTrue(payload.getValue("routes").jsonArray.isEmpty())
            val trace = payload.getValue("traces").jsonArray.single().jsonObject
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
                assertEquals(1, routeA.getValue("activeRequests").jsonPrimitive.int)
                assertEquals(1, routeA.getValue("candidates").jsonArray.single().jsonObject.getValue("activeRequests").jsonPrimitive.int)
                assertFalse("model-b" in routes)
            } finally {
                app.upstreamOccupancy.end(slot)
                active.finish(200, null, null, 10, null, false)
            }
        }
    }
}
