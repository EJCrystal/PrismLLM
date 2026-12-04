package dev.soven.prismllm.integration

import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitDecision
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.resilience.FailureKind
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import io.ktor.server.testing.runTestApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("integration")
@Tag("shard-1")
@Tag("channel")
@Tag("bounded-queue")
class BoundedQueueIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun twentyWaitersAreReportedAndTheTwentyFirstIsRejected() = runBlocking {
        app.close()
        app = GatewayApplication(config(totalTimeoutMs = 30_000))
        val channel = limitedChannel("bounded-queue", maxConcurrentRequests = 3)
        val key = createClientKey()
        val leases = List(3) {
            assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(channel.keys.single())).lease
        }
        var released = false

        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val waiting = List(20) { async(Dispatchers.Default) { client.send(channel.name, key) } }
            try {
                awaitCondition("twenty requests are waiting without calling upstream") {
                    app.channelKeyRateLimiter.queueSnapshot().singleOrNull()?.waitingRequests == 20
                }
                val overflow = client.send(channel.name, key)
                assertEquals(HttpStatusCode.TooManyRequests, overflow.status)
                assertTrue(overflow.bodyAsText().contains("upstream_key_rate_limit_exceeded"))
                assertTrue(overflow.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.let { it >= 1 } == true)
                assertTrue(fake.requests.isEmpty())

                val response = client.get("/admin/api/occupancy") { header(HttpHeaders.Cookie, cookie) }
                assertEquals(HttpStatusCode.OK, response.status)
                val row = Json.parseToJsonElement(response.bodyAsText()).jsonObject["channels"]!!.jsonArray.single().jsonObject
                assertEquals(channel.id, row["channelId"]!!.jsonPrimitive.content)
                assertEquals("0", row["concurrentRequests"]!!.jsonPrimitive.content)
                assertEquals("20", row["waitingRequests"]!!.jsonPrimitive.content)
                val keyRow = row["keys"]!!.jsonArray.single().jsonObject
                assertEquals(channel.keys.single().id, keyRow["keyId"]!!.jsonPrimitive.content)
                assertEquals("20", keyRow["waitingRequests"]!!.jsonPrimitive.content)
                assertTrue(keyRow["models"]!!.jsonArray.isEmpty())

                leases.forEach { app.channelKeyRateLimiter.release(it) }
                released = true
                withTimeout(15_000) {
                    waiting.forEach { assertEquals(HttpStatusCode.OK, it.await().status) }
                }
                assertTrue(app.channelKeyRateLimiter.queueSnapshot().isEmpty())
                assertEquals(20, fake.requests.size)
            } finally {
                waiting.forEach { it.cancelAndJoin() }
                if (!released) leases.forEach { app.channelKeyRateLimiter.release(it) }
            }
        }
    }

    @Test
    fun waitingRequestUsesAnotherChannelAsSoonAsItBecomesAvailable() = runBlocking {
        val primary = limitedChannel("queue-primary")
        val backup = limitedChannel("queue-backup")
        exposeAsModel("queued-router", primary to "m1", backup to "m1")
        val key = createClientKey()
        val primaryLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(primary.keys.single())).lease
        var backupLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(backup.keys.single())).lease

        testApplication {
            application { app.install(this) }
            val waiting = async { client.send("queued-router", key) }
            try {
                awaitCondition("request waits on the first channel") {
                    app.channelKeyRateLimiter.queueSnapshot().singleOrNull()?.channelId == primary.id
                }
                assertTrue(fake.requests.isEmpty())
                app.channelKeyRateLimiter.release(backupLease)
                backupLease = null
                assertEquals(HttpStatusCode.OK, withTimeout(3_000) { waiting.await() }.status)
                assertTrue(app.channelKeyRateLimiter.queueSnapshot().isEmpty())
                assertEquals(backup.id, awaitRequestLog().channelId)
                assertIs<ChannelKeyRateLimitDecision.Denied>(app.channelKeyRateLimiter.acquire(primary.keys.single()))
                assertEquals(1, fake.requests.size)
            } finally {
                waiting.cancelAndJoin()
                app.channelKeyRateLimiter.release(primaryLease)
                app.channelKeyRateLimiter.release(backupLease)
            }
        }
    }

    @Test
    fun aFullPrimaryQueueUsesTheNextKeysQueueWithoutDoubleCounting() = runBlocking {
        val primary = limitedChannel("queue-full-primary")
        val backup = limitedChannel("queue-full-backup")
        exposeAsModel("queue-full-router", primary to "m1", backup to "m1")
        val key = createClientKey()
        val primaryLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(primary.keys.single())).lease
        var backupLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(backup.keys.single())).lease
        val primaryTickets = List(20) { assertNotNull(app.channelKeyRateLimiter.enqueue(primary.keys.single())) }

        testApplication {
            application { app.install(this) }
            val waiting = async { client.send("queue-full-router", key) }
            try {
                awaitCondition("full primary queue spills over to backup queue") {
                    app.channelKeyRateLimiter.queueSnapshot().any { it.channelId == backup.id && it.waitingRequests == 1 }
                }
                assertEquals(21, app.channelKeyRateLimiter.queueSnapshot().sumOf { it.waitingRequests })
                app.channelKeyRateLimiter.release(backupLease)
                backupLease = null
                assertEquals(HttpStatusCode.OK, withTimeout(3_000) { waiting.await() }.status)
                assertEquals(20, app.channelKeyRateLimiter.queueSnapshot().single().waitingRequests)
            } finally {
                waiting.cancelAndJoin()
                primaryTickets.forEach { app.channelKeyRateLimiter.removeFromQueue(it) }
                app.channelKeyRateLimiter.release(primaryLease)
                app.channelKeyRateLimiter.release(backupLease)
            }
        }
    }

    @Test
    fun aRouteRemovedWhileWaitingCannotCallTheOldCandidate() = runBlocking {
        val channel = limitedChannel("queue-removed-route")
        val key = createClientKey()
        var lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(channel.keys.single())).lease

        testApplication {
            application { app.install(this) }
            val waiting = async { client.send(channel.name, key) }
            try {
                awaitCondition("request queues before its route is removed") { app.channelKeyRateLimiter.queueSnapshot().isNotEmpty() }
                val route = assertNotNull(app.modelCredentialRouteRepository.find(channel.name))
                app.modelCredentialRouteRepository.save(channel.name, route.revision, emptyList())
                app.channelKeyRateLimiter.release(lease)
                lease = null
                assertEquals(HttpStatusCode.BadGateway, withTimeout(3_000) { waiting.await() }.status)
                assertTrue(app.channelKeyRateLimiter.queueSnapshot().isEmpty())
                assertTrue(fake.requests.isEmpty())
                val probe = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(channel.keys.single()))
                app.channelKeyRateLimiter.release(probe.lease)
            } finally {
                waiting.cancelAndJoin()
                app.channelKeyRateLimiter.release(lease)
            }
        }
    }

    @Test
    fun cooldownFailOpenStillRespectsConcurrencyAndResumesTheQueue() = runBlocking {
        val channel = limitedChannel("queue-cooldown")
        val key = createClientKey()
        val channelKey = channel.keys.single()
        var lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(channelKey)).lease
        val cooldown = assertNotNull(app.candidateCooldown.acquire(channel.id, channelKey.id, "m1"))
        app.candidateCooldown.recordFailure(cooldown, FailureKind.RATE_LIMITED)

        testApplication {
            application { app.install(this) }
            val waiting = async { client.send(channel.name, key) }
            try {
                awaitCondition("cooldown fail-open request still waits for concurrency") {
                    app.channelKeyRateLimiter.queueSnapshot().isNotEmpty()
                }
                assertTrue(fake.requests.isEmpty())
                app.channelKeyRateLimiter.release(lease)
                lease = null
                assertEquals(HttpStatusCode.OK, withTimeout(3_000) { waiting.await() }.status)
                assertTrue(app.channelKeyRateLimiter.queueSnapshot().isEmpty())
            } finally {
                waiting.cancelAndJoin()
                app.channelKeyRateLimiter.release(lease)
            }
        }
    }

    @Test
    fun cancelledWaitingRequestReleasesItsQueueSlotAndCallerConcurrency() = runBlocking {
        val channel = limitedChannel("queue-cancel")
        val key = createClientKey()
        var lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(channel.keys.single())).lease
        val serverJob = CompletableDeferred<Job>()

        testApplication {
            application {
                app.install(this)
                install(createApplicationPlugin("capture-queued-request-job") {
                    onCall { call ->
                        if (call.request.headers[HttpHeaders.Authorization] == "Bearer $key") {
                            serverJob.complete(assertNotNull(currentCoroutineContext()[Job]))
                        }
                    }
                })
            }
            val waiting = async { runCatching { client.send(channel.name, key) } }
            try {
                val servingJob = withTimeout(3_000) { serverJob.await() }
                awaitCondition("request enters queue before cancellation") { app.channelKeyRateLimiter.queueSnapshot().isNotEmpty() }
                servingJob.cancel(CancellationException("cancel queued request"))
                withTimeout(3_000) { servingJob.join() }
                awaitCondition("cancelled waiter releases queue and caller occupancy") {
                    app.channelKeyRateLimiter.queueSnapshot().isEmpty() && app.requestLimitService.clientKeyOccupancy().isEmpty()
                }
                assertTrue(fake.requests.isEmpty())
                assertIs<ChannelKeyRateLimitDecision.Denied>(app.channelKeyRateLimiter.acquire(channel.keys.single()))
                app.channelKeyRateLimiter.release(lease)
                lease = null
                assertEquals(HttpStatusCode.OK, client.send(channel.name, key).status)
            } finally {
                waiting.cancelAndJoin()
                app.channelKeyRateLimiter.release(lease)
            }
        }
    }

    @Test
    fun waitingHonorsTheShorterRequestDeadline() = runBlocking {
        app.close()
        app = GatewayApplication(config(totalTimeoutMs = 250))
        val channel = limitedChannel("queue-request-deadline")
        val key = createClientKey()
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(channel.keys.single())).lease

        testApplication {
            application { app.install(this) }
            try {
                val response = withTimeout(5_000) { client.send(channel.name, key) }
                assertEquals(HttpStatusCode.GatewayTimeout, response.status)
                assertTrue(response.bodyAsText().contains("upstream_timeout"))
                assertTrue(app.channelKeyRateLimiter.queueSnapshot().isEmpty())
                assertTrue(fake.requests.isEmpty())
            } finally {
                app.channelKeyRateLimiter.release(lease)
            }
        }
    }

    @Test
    fun queuedRequestReturns429AfterSixtySecondsWithoutCallingUpstream() = runBlocking {
        app.close()
        app = GatewayApplication(config(totalTimeoutMs = 90_000))
        val channel = limitedChannel("queue-sixty-second-deadline")
        val key = createClientKey()
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(app.channelKeyRateLimiter.acquire(channel.keys.single())).lease

        runTestApplication {
            application { app.install(this) }
            startApplication()
            try {
                val started = System.nanoTime()
                val response = withTimeout(65_000) { client.send(channel.name, key) }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                assertEquals(HttpStatusCode.TooManyRequests, response.status)
                assertTrue(response.bodyAsText().contains("upstream_key_rate_limit_exceeded"))
                assertTrue(elapsedMs in 59_000..65_000)
                assertTrue(app.channelKeyRateLimiter.queueSnapshot().isEmpty())
                assertTrue(fake.requests.isEmpty())
                assertEquals(0, awaitRequestLog().upstreamAttempts)
            } finally {
                app.channelKeyRateLimiter.release(lease)
            }
        }
    }

    private suspend fun limitedChannel(name: String, maxConcurrentRequests: Int = 1): ChannelRecord =
        app.channelRepository.create(
            name = name,
            baseUrl = fake.baseUrl + "/ok/v1",
            keys = listOf(NewChannelKey(
                name = "queue-key",
                credential = app.credentialCipher.encrypt("queue-secret"),
                models = listOf("m1"),
                rateLimit = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = maxConcurrentRequests),
            )),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("m1"),
        ).also { exposeAsModel(name, it to "m1") }

    private suspend fun HttpClient.send(model: String, key: String) = post("/v1/chat/completions") {
        header(HttpHeaders.Authorization, "Bearer $key")
        contentType(ContentType.Application.Json)
        setBody("""{"model":"$model","messages":[]}""")
    }
}
