package dev.soven.prismllm.integration

import dev.soven.prismllm.admin.domain.NewFingerprintTestRun
import dev.soven.prismllm.admin.persistence.FingerprintTestJobRepository
import dev.soven.prismllm.api.FingerprintRunRequest
import dev.soven.prismllm.api.GatewayApplication
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("integration")
@Tag("shard-3")
class FingerprintTestJobIntegrationTest : GatewayIntegrationTestBase() {
    private suspend fun HttpClient.submit(cookie: String, csrf: String, request: FingerprintRunRequest): HttpResponse =
        post("/admin/api/model-tests/fingerprint") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody(GatewayApplication.gatewayJson.encodeToString(request))
        }

    private suspend fun HttpClient.job(cookie: String, jobId: String): JsonObject {
        val response = get("/admin/api/model-tests/fingerprint/jobs/" + jobId) {
            header(HttpHeaders.Cookie, cookie)
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private suspend fun HttpClient.completedJob(cookie: String, jobId: String): JsonObject = withTimeout(10_000) {
        var status = job(cookie, jobId)
        while (status["status"]!!.jsonPrimitive.content == "running") {
            delay(20)
            status = job(cookie, jobId)
        }
        assertEquals("completed", status["status"]!!.jsonPrimitive.content, status.toString())
        status
    }

    private fun ageJob(jobId: String, ageMs: Long) {
        DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement("update fingerprint_test_jobs set created_at = ? where job_id = ?").use { statement ->
                statement.setLong(1, System.currentTimeMillis() - ageMs)
                statement.setString(2, jobId)
                statement.executeUpdate()
            }
        }
    }

    @Test
    fun acceptedJobOutlivesSubmittingClientAndDuplicatesNeverSampleAgain() = runBlocking {
        val channel = createChannel("fingerprint-held", "key-health")
        val hold = fake.holdChatRequests()
        val jobId = UUID.randomUUID().toString()
        val request = FingerprintRunRequest(channel.id, "m1", protocol = "chat_completions", jobId = jobId)
        val session = app.sessions.create("admin")
        val cookie = "gw_session=" + session.token
        try {
            testApplication {
                application { app.install(this) }
                val submittingClient = createClient {}
                val accepted = withTimeout(5_000) { submittingClient.submit(cookie, session.session.csrf, request) }
                assertEquals(HttpStatusCode.Accepted, accepted.status, accepted.bodyAsText())
                assertEquals(jobId, Json.parseToJsonElement(accepted.bodyAsText()).jsonObject["jobId"]!!.jsonPrimitive.content)
                submittingClient.close()
                withTimeout(10_000) { while (fake.requests.size < 3) delay(20) }
                assertFalse(hold.isCompleted)
                assertEquals("running", client.job(cookie, jobId)["status"]!!.jsonPrimitive.content)
                coroutineScope {
                    (1..4).map { async { client.submit(cookie, session.session.csrf, request) } }.awaitAll()
                }.forEach { assertEquals(HttpStatusCode.Accepted, it.status, it.bodyAsText()) }
                repeat(3) { client.job(cookie, jobId) }
                assertEquals(3, fake.requests.size)
                val conflict = client.submit(cookie, session.session.csrf, request.copy(model = "m2"))
                assertEquals(HttpStatusCode.Conflict, conflict.status, conflict.bodyAsText())
                assertTrue(conflict.bodyAsText().contains("fingerprint_job_conflict"))
                hold.complete(Unit)
                val completed = client.completedJob(cookie, jobId)
                val runId = completed["runId"]!!.jsonPrimitive.content.toLong()
                val detail = client.get("/admin/api/model-tests/fingerprint/" + runId) {
                    header(HttpHeaders.Cookie, cookie)
                }
                assertEquals(HttpStatusCode.OK, detail.status, detail.bodyAsText())
                val replay = client.submit(cookie, session.session.csrf, request)
                assertEquals(HttpStatusCode.Accepted, replay.status)
                assertEquals(runId.toString(), Json.parseToJsonElement(replay.bodyAsText()).jsonObject["runId"]!!.jsonPrimitive.content)
                assertEquals(3, fake.requests.size)
                assertEquals(0, fake.cancellations.get())
                assertEquals(1, app.fingerprintTestRunRepository.list(100).size)
                assertNotNull(app.fingerprintTestRunRepository.find(runId))
                assertEquals("completed", app.fingerprintTestJobRepository.find(jobId)?.status)
            }
        } finally {
            hold.complete(Unit)
        }
    }

    @Test
    fun firstSubmissionsClaimPersistentJobIdAtomically() = runBlocking {
        val repository = app.fingerprintTestJobRepository
        val jobId = UUID.randomUUID().toString()
        val claims = coroutineScope {
            (1..8).map { async { repository.create(jobId, "request-snapshot") } }.awaitAll()
        }
        assertEquals(1, claims.count { it })
        val persisted = assertNotNull(FingerprintTestJobRepository(app.databaseFactory.database).find(jobId))
        assertEquals("running", persisted.status)
        assertEquals("request-snapshot", persisted.requestJson)
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun restartPreservesTaskIdentityWithoutRepeatingPaidSamples() = runBlocking {
        val channel = createChannel("fingerprint-restart", "ok")
        val jobId = UUID.randomUUID().toString()
        val request = FingerprintRunRequest(channel.id, "m1", protocol = "chat_completions", jobId = jobId)
        app.fingerprintTestJobRepository.create(jobId, GatewayApplication.gatewayJson.encodeToString(request.copy(jobId = null)))
        // 模拟进程崩溃后遗留的任务：超过采样上限仍未完成，启动清理才应终止它。
        ageJob(jobId, 9 * 60 * 1000L)
        val session = app.sessions.create("admin")
        val cookie = "gw_session=" + session.token
        testApplication {
            application { app.install(this) }
            val interrupted = client.job(cookie, jobId)
            assertEquals("failed", interrupted["status"]!!.jsonPrimitive.content)
            assertTrue(interrupted["error"]!!.jsonPrimitive.content.contains("不会自动重新发起"))
            val replay = client.submit(cookie, session.session.csrf, request)
            assertEquals(HttpStatusCode.Accepted, replay.status)
            assertEquals("failed", Json.parseToJsonElement(replay.bodyAsText()).jsonObject["status"]!!.jsonPrimitive.content)
            assertTrue(fake.requests.isEmpty())
            assertTrue(app.fingerprintTestRunRepository.list(100).isEmpty())
        }
    }

    @Test
    fun rollingRestartKeepsJobsStillOwnedByAnotherInstance() = runBlocking {
        val channel = createChannel("fingerprint-rolling", "key-health")
        val hold = fake.holdChatRequests()
        val jobId = UUID.randomUUID().toString()
        val request = FingerprintRunRequest(channel.id, "m1", protocol = "chat_completions", jobId = jobId)
        val session = app.sessions.create("admin")
        val cookie = "gw_session=" + session.token
        try {
            testApplication {
                application { app.install(this) }
                val accepted = client.submit(cookie, session.session.csrf, request)
                assertEquals(HttpStatusCode.Accepted, accepted.status, accepted.bodyAsText())
                withTimeout(10_000) { while (fake.requests.size < 3) delay(20) }
                assertEquals("running", client.job(cookie, jobId)["status"]!!.jsonPrimitive.content)
                // 第二个实例启动时，旧实例仍在采样，不能把仍在执行的任务误标失败。
                app.fingerprintTestJobRepository.interruptRunning()
                assertEquals("running", client.job(cookie, jobId)["status"]!!.jsonPrimitive.content)
                hold.complete(Unit)
                assertEquals("completed", client.completedJob(cookie, jobId)["status"]!!.jsonPrimitive.content)
                assertEquals(3, fake.requests.size)
            }
        } finally {
            hold.complete(Unit)
        }
    }

    @Test
    fun staleJobsFailOnLookupAndCannotBeOverwrittenByLateCompletion() = runBlocking {
        val jobId = UUID.randomUUID().toString()
        app.fingerprintTestJobRepository.create(jobId, "request-snapshot")
        ageJob(jobId, 9 * 60 * 1000L)
        val expired = assertNotNull(app.fingerprintTestJobRepository.find(jobId))
        assertEquals("failed", expired.status)
        assertTrue(expired.error!!.contains("8 分钟"))
        app.fingerprintTestRunRepository.insert(
            NewFingerprintTestRun(
                channelId = "channel-1",
                channelName = "测试渠道",
                channelKeyId = null,
                channelKeyName = null,
                model = "m1",
                protocol = "chat_completions",
                success = false,
                statusCode = null,
                latencyMs = 0,
                decision = "unscorable",
                prediction = null,
                predictionName = null,
                probability = null,
                usedOutputs = 0,
                totalOutputs = 3,
                analysisJson = "{}",
                samplesJson = "[]",
                errorMessage = "测试",
                usage = null,
            ),
            jobId,
        )
        assertEquals("failed", app.fingerprintTestJobRepository.find(jobId)?.status)
    }

    @Test
    fun submissionAndLookupRetainAdminCsrfAndModelAuthorizationChecks() = runBlocking {
        val channel = createChannel("fingerprint-validation", "ok")
        val jobId = UUID.randomUUID().toString()
        val request = FingerprintRunRequest(channel.id, "not-authorized", protocol = "chat_completions", jobId = jobId)
        val session = app.sessions.create("admin")
        val cookie = "gw_session=" + session.token
        testApplication {
            application { app.install(this) }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/model-tests/fingerprint/jobs/" + jobId).status)
            assertEquals(HttpStatusCode.Unauthorized, client.submit("", "", request).status)
            assertEquals(HttpStatusCode.Forbidden, client.submit(cookie, "", request).status)
            val rejected = client.submit(cookie, session.session.csrf, request)
            assertEquals(HttpStatusCode.BadRequest, rejected.status, rejected.bodyAsText())
            assertTrue(rejected.bodyAsText().contains("model_not_authorized"))
            assertNull(app.fingerprintTestJobRepository.find(jobId))
            val invalid = client.submit(cookie, session.session.csrf, request.copy(model = "m1", jobId = "bad/id"))
            assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.bodyAsText())
            val missing = client.get("/admin/api/model-tests/fingerprint/jobs/" + jobId) {
                header(HttpHeaders.Cookie, cookie)
            }
            assertEquals(HttpStatusCode.NotFound, missing.status)
            assertTrue(fake.requests.isEmpty())
        }
    }
}
