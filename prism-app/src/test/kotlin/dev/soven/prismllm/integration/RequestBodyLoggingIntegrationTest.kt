package dev.soven.prismllm.integration

import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.api.RequestBodyCompressionMode
import dev.soven.prismllm.api.RequestBodyCompressionStatus
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.DriverManager
import java.time.LocalTime
import java.time.ZoneId
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

@Tag("shard-2")
class RequestBodyLoggingIntegrationTest : GatewayIntegrationTestBase() {
    private val body = """ {"model":"body-test","messages":[{"role":"user","content":"PRIVATE_PROMPT_中文"}]} """

    @Test
    fun disabledByDefaultButStillMeasuresActualRequestBytes() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = prepareProxy()
            assertFalse(app.retentionSettingsRepository.isRequestBodyLoggingEnabled())

            assertEquals(HttpStatusCode.OK, client.sendProxy(key, body).status)
            val log = awaitRequestLog()
            assertEquals(body.toByteArray().size.toLong(), log.requestBodySizeBytes)
            assertTrue(log.requestBodySizeExact)
            assertFalse(log.requestBodyCaptured)
            assertFalse(log.requestBodyTruncated)
            assertNull(app.requestLogRepository.findRequestBody(log.id!!))
        }
    }

    @Test
    fun enabledBodyIsAdminOnlyOnDemandAndNeverIncludedInLogList() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = prepareProxy()
            val admin = jsonClient()
            val (cookie, csrf) = admin.loginAdmin()
            assertEquals(HttpStatusCode.OK, admin.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"cleanupEnabled":false,"requestBodyLoggingEnabled":true,"requestBodyLogLimitKiB":128}""")
            }.status)
            val retention = admin.get("/admin/api/request-log-retention") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(128, Json.parseToJsonElement(retention.bodyAsText()).jsonObject["requestBodyLogLimitKiB"]!!.jsonPrimitive.content.toInt())

            assertEquals(HttpStatusCode.OK, client.sendProxy(key, body).status)
            val log = awaitRequestLog()
            assertTrue(log.requestBodyCaptured)
            assertNull(log.requestBody)
            assertEquals(body, app.requestLogRepository.findRequestBody(log.id!!))
            assertEquals(body.toByteArray().size.toLong(), log.requestBodySizeBytes)

            val path = "/admin/api/request-logs/" + log.id + "/body"
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            assertEquals(HttpStatusCode.Unauthorized, client.get(path) {
                header(HttpHeaders.Authorization, "Bearer $key")
            }.status)
            val saved = admin.get(path) { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, saved.status)
            assertEquals("no-store", saved.headers[HttpHeaders.CacheControl])
            assertEquals(body, Json.parseToJsonElement(saved.bodyAsText()).jsonObject["body"]!!.jsonPrimitive.content)

            val listed = admin.get("/admin/api/request-logs") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, listed.status)
            val listing = listed.bodyAsText()
            assertFalse(listing.contains("PRIVATE_PROMPT"))
            val row = Json.parseToJsonElement(listing).jsonArray.single().jsonObject
            assertFalse("requestBody" in row)
            assertTrue(row["requestBodyCaptured"]!!.jsonPrimitive.boolean)
            assertEquals(HttpStatusCode.BadRequest, admin.get("/admin/api/request-logs/-1/body") {
                header(HttpHeaders.Cookie, cookie)
            }.status)
            assertEquals(HttpStatusCode.NotFound, admin.get("/admin/api/request-logs/9223372036854775807/body") {
                header(HttpHeaders.Cookie, cookie)
            }.status)
        }
    }

    @Test
    fun malformedJsonIncludingNullBytesIsCapturedWithoutBreakingLogPersistence() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = createClientKey()
            app.updateLogCleanupEnabled(false, true)
            val invalid = "{\"model\":\"broken\",\"messages\":\u0000中文"
            assertEquals(HttpStatusCode.BadRequest, client.sendProxy(key, invalid).status)

            val log = awaitRequestLog()
            assertEquals("invalid_json", log.errorCode)
            assertTrue(log.requestBodyCaptured)
            assertTrue(log.requestBodySizeExact)
            assertEquals(invalid.toByteArray().size.toLong(), log.requestBodySizeBytes)
            assertEquals(invalid, app.requestLogRepository.findRequestBody(log.id!!))
        }
    }

    @Test
    fun authenticationFailureDoesNotReadOrStoreUntrustedBody() = runBlocking {
        testApplication {
            application { app.install(this) }
            app.updateLogCleanupEnabled(false, true)
            assertEquals(HttpStatusCode.Unauthorized, client.sendProxy("invalid-key", body).status)

            val log = awaitRequestLog()
            assertNull(log.requestBodySizeBytes)
            assertFalse(log.requestBodyCaptured)
            assertNull(app.requestLogRepository.findRequestBody(log.id!!))
        }
    }

    @Test
    fun largeBodyIsTruncatedOnlyInLogsWhileProxyReceivesTheWholeRequest() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = prepareProxy()
            app.updateLogCleanupEnabled(false, true)
            val large = body.replace("PRIVATE_PROMPT_中文", "x".repeat(70 * 1024))
            assertEquals(HttpStatusCode.OK, client.sendProxy(key, large).status)

            val log = awaitRequestLog()
            assertTrue(log.requestBodyCaptured)
            assertTrue(log.requestBodyTruncated)
            assertTrue(log.requestBodySizeExact)
            assertEquals(large.toByteArray().size.toLong(), log.requestBodySizeBytes)
            assertEquals(large.take(64 * 1024), app.requestLogRepository.findRequestBody(log.id!!))
            val forwarded = Json.parseToJsonElement(fake.requests.single().body).jsonObject
            assertEquals("x".repeat(70 * 1024), forwarded["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun configuredRequestBodyLogLimitAppliesToNewRequests() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = prepareProxy()
            app.updateLogCleanupEnabled(false, true, 128)
            val large = body.replace("PRIVATE_PROMPT_中文", "x".repeat(70 * 1024))
            assertEquals(HttpStatusCode.OK, client.sendProxy(key, large).status)

            val log = awaitRequestLog()
            assertTrue(log.requestBodyCaptured)
            assertFalse(log.requestBodyTruncated)
            assertEquals(large.toByteArray().size.toLong(), log.requestBodySizeBytes)
            assertEquals(large, app.requestLogRepository.findRequestBody(log.id!!))
        }
    }

    @Test
    fun declaredOversizedBodyIsRejectedWithoutReadingIt() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = createClientKey()
            app.updateLogCleanupEnabled(false, true)
            assertEquals(HttpStatusCode.PayloadTooLarge, client.sendProxy(key, "x".repeat(1024 * 1024 + 1)).status)

            val log = awaitRequestLog()
            assertEquals("request_too_large", log.errorCode)
            assertNull(log.requestBodySizeBytes)
            assertFalse(log.requestBodyCaptured)
        }
    }

    @Test
    fun oversizedChunkedBodyRecordsReadPrefixAndLowerBoundSize() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = createClientKey()
            app.updateLogCleanupEnabled(false, true)
            val bytes = ByteArray(1024 * 1024 + 10) { 'x'.code.toByte() }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody(object : OutgoingContent.ReadChannelContent() {
                    override val contentType = ContentType.Application.Json
                    override fun readFrom(): ByteReadChannel = ByteReadChannel(bytes)
                })
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)

            val log = awaitRequestLog()
            assertTrue(log.requestBodyCaptured)
            assertTrue(log.requestBodyTruncated)
            assertFalse(log.requestBodySizeExact)
            assertEquals(1024 * 1024L + 1, log.requestBodySizeBytes)
            assertEquals("x".repeat(64 * 1024), app.requestLogRepository.findRequestBody(log.id!!))
        }
    }

    @Test
    fun turningCaptureOffStopsNewBodiesButKeepsExistingOnes() = runBlocking {
        testApplication {
            application { app.install(this) }
            val key = prepareProxy()
            app.updateLogCleanupEnabled(false, true)
            assertEquals(HttpStatusCode.OK, client.sendProxy(key, body).status)
            val captured = awaitRequestLog()

            app.updateLogCleanupEnabled(false, false)
            assertEquals(HttpStatusCode.OK, client.sendProxy(key, body).status)
            val uncaptured = awaitRequestLog()
            assertFalse(uncaptured.requestBodyCaptured)
            assertEquals(body.toByteArray().size.toLong(), uncaptured.requestBodySizeBytes)
            assertNull(app.requestLogRepository.findRequestBody(uncaptured.id!!))
            assertEquals(body, app.requestLogRepository.findRequestBody(captured.id!!))
        }
    }

    @Test
    fun settingsRequireAdminAndCsrfAndSurviveRestartAndLegacyPayloads() = runBlocking {
        testApplication {
            application { app.install(this) }
            val admin = jsonClient()
            val (cookie, csrf) = admin.loginAdmin()
            val initial = admin.get("/admin/api/request-log-retention") { header(HttpHeaders.Cookie, cookie) }
            val initialPolicy = Json.parseToJsonElement(initial.bodyAsText()).jsonObject
            assertFalse(initialPolicy["requestBodyLoggingEnabled"]!!.jsonPrimitive.boolean)
            assertEquals("64", initialPolicy["requestBodyLogLimitKiB"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.Unauthorized, client.put("/admin/api/request-log-retention") {
                contentType(ContentType.Application.Json)
                setBody("""{"cleanupEnabled":false,"requestBodyLoggingEnabled":true}""")
            }.status)
            assertEquals(HttpStatusCode.Forbidden, admin.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, cookie)
                contentType(ContentType.Application.Json)
                setBody("""{"cleanupEnabled":false,"requestBodyLoggingEnabled":true}""")
            }.status)
            assertFalse(app.retentionSettingsRepository.isRequestBodyLoggingEnabled())
            assertEquals(HttpStatusCode.OK, admin.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"cleanupEnabled":false,"requestBodyLoggingEnabled":true,"requestBodyLogLimitKiB":128}""")
            }.status)
            assertEquals(128 * 1024, app.retentionSettingsRepository.requestBodyLogLimitBytes())
            assertEquals(HttpStatusCode.BadRequest, admin.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"cleanupEnabled":false,"requestBodyLogLimitKiB":2049}""")
            }.status)
            assertEquals(128 * 1024, app.retentionSettingsRepository.requestBodyLogLimitBytes())
            assertEquals(HttpStatusCode.OK, admin.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"cleanupEnabled":false}""")
            }.status)
            assertTrue(app.retentionSettingsRepository.isRequestBodyLoggingEnabled())
            assertEquals(128 * 1024, app.retentionSettingsRepository.requestBodyLogLimitBytes())
        }

        app.close()
        app = GatewayApplication(config())
        testApplication {
            application { app.install(this) }
            startApplication()
            assertTrue(app.retentionSettingsRepository.isRequestBodyLoggingEnabled())
            assertEquals(128 * 1024, app.retentionSettingsRepository.requestBodyLogLimitBytes())
            // 旧版只改开关和正文大小，不应把启动时的默认天数固化到数据库。
            val defaults = app.config.retention.copy(retentionDays = 14)
            assertEquals(14, app.retentionSettingsRepository.loadCleanupPolicy(defaults)?.retentionDays)
            assertEquals(true, app.retentionSettingsRepository.loadRequestBodyLoggingEnabled())
        }
    }

    @Test
    fun adminRetentionScheduleSurvivesRestartAndManualCleanupUsesSavedDays() = runBlocking {
        val zone = "Asia/Shanghai"
        val time = LocalTime.now(ZoneId.of(zone)).plusHours(6).withSecond(0).withNano(0).toString()
        val now = System.currentTimeMillis()
        app.requestLogRepository.insert(requestLog("expired", now - 8 * 86_400_000L).copy(requestBody = "old"))
        app.requestLogRepository.insert(requestLog("kept", now - 6 * 86_400_000L).copy(requestBody = "new"))
        val records = app.requestLogRepository.list(10).associateBy(RequestLogRecord::requestId)
        val expiredId = records.getValue("expired").id!!
        val keptId = records.getValue("kept").id!!
        testApplication {
            application { app.install(this) }
            val admin = jsonClient()
            val (cookie, csrf) = admin.loginAdmin()
            suspend fun save(payload: String) = admin.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }

            val saved = save("""{"cleanupEnabled":true,"retentionDays":7,"dailyCleanupTime":"$time","dailyCleanupTimezone":"$zone"}""")
            assertEquals(HttpStatusCode.OK, saved.status)
            val policy = Json.parseToJsonElement(saved.bodyAsText()).jsonObject
            assertEquals("7", policy.getValue("retentionDays").jsonPrimitive.content)
            assertEquals(time, policy.getValue("dailyCleanupTime").jsonPrimitive.content)
            assertEquals(zone, policy.getValue("dailyCleanupTimezone").jsonPrimitive.content)
            assertTrue(app.logRetentionService.scheduledCleanupRunning)
            val invalidUpdates = listOf(
                """{"cleanupEnabled":false,"retentionDays":0}""",
                """{"cleanupEnabled":false,"retentionDays":3651}""",
                """{"cleanupEnabled":false,"dailyCleanupTime":"24:00"}""",
                """{"cleanupEnabled":false,"dailyCleanupTime":"03:00","dailyCleanupTimezone":"Invalid/Zone"}""",
                """{"cleanupEnabled":false,"dailyCleanupTime":"03:00","dailyCleanupTimezone":"  "}""",
                """{"cleanupEnabled":false,"dailyCleanupTimezone":"UTC"}""",
            )
            for (payload in invalidUpdates) {
                assertEquals(HttpStatusCode.BadRequest, save(payload).status, payload)
            }
            assertTrue(app.logRetentionService.scheduledCleanupRunning)
            assertEquals(HttpStatusCode.OK, save("""{"cleanupEnabled":true}""").status)
        }

        app.close()
        app = GatewayApplication(config())
        testApplication {
            application { app.install(this) }
            val admin = jsonClient()
            val (cookie, csrf) = admin.loginAdmin()
            val loaded = admin.get("/admin/api/request-log-retention") { header(HttpHeaders.Cookie, cookie) }
            val policy = Json.parseToJsonElement(loaded.bodyAsText()).jsonObject
            assertEquals("7", policy.getValue("retentionDays").jsonPrimitive.content)
            assertEquals(time, policy.getValue("dailyCleanupTime").jsonPrimitive.content)
            assertEquals(zone, policy.getValue("dailyCleanupTimezone").jsonPrimitive.content)
            assertTrue(app.logRetentionService.scheduledCleanupRunning)
            assertEquals("old", app.requestLogRepository.findRequestBody(expiredId))

            val manual = admin.post("/admin/api/request-log-retention/cleanup") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }
            assertEquals(HttpStatusCode.OK, manual.status)
            assertNull(app.requestLogRepository.findRequestBody(expiredId))
            assertEquals("new", app.requestLogRepository.findRequestBody(keptId))
            assertEquals(listOf("kept"), app.requestLogRepository.list(10).map { it.requestId })

            val interval = admin.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"cleanupEnabled":false,"dailyCleanupTime":""}""")
            }
            assertEquals(HttpStatusCode.OK, interval.status)
            assertFalse(app.logRetentionService.scheduledCleanupRunning)
            val stored = app.retentionSettingsRepository.loadCleanupPolicy(app.config.retention)!!
            assertNull(stored.dailyCleanup)
            assertEquals(7, stored.retentionDays)
        }
    }

    @Test
    fun retentionCascadesToBodiesWithoutDeletingRecentOnes() = runBlocking {
        val now = System.currentTimeMillis()
        app.requestLogRepository.insert(requestLog("old-body", now - 31 * 86_400_000L).copy(requestBody = "old"))
        app.requestLogRepository.insert(requestLog("recent-body", now).copy(requestBody = "recent"))
        val records = app.requestLogRepository.list(10).associateBy(RequestLogRecord::requestId)
        val oldId = records.getValue("old-body").id!!
        val recentId = records.getValue("recent-body").id!!

        assertEquals(1, app.logRetentionService.cleanExpired().deleted)
        assertNull(app.requestLogRepository.findRequestBody(oldId))
        assertEquals("recent", app.requestLogRepository.findRequestBody(recentId))
    }

    @Test
    fun storedBodiesUseGzipWhileLegacyBase64RowsRemainReadable() = runBlocking {
        val now = System.currentTimeMillis()
        val body = "{\"model\":\"binary\",\"messages\":\"中文\u0000😀\"}" + "x".repeat(4096)
        app.requestLogRepository.insert(requestLog("gzip-body", now).copy(requestBody = body))
        val stored = app.requestLogRepository.list(10).first { it.requestId == "gzip-body" }

        assertEquals(body, app.requestLogRepository.findRequestBody(stored.id!!))
        assertEquals(
            1,
            scalarInt(
                "select count(*) from request_log_bodies where log_id = ? and body_gzip is not null and body_base64 is null",
                stored.id!!,
            ),
        )

        app.requestLogRepository.insert(requestLog("legacy-body", now))
        val legacy = app.requestLogRepository.list(10).first { it.requestId == "legacy-body" }
        executeSql(
            "insert into request_log_bodies (log_id, body_base64) values (?, ?)",
            legacy.id!!,
            Base64.getEncoder().encodeToString("legacy-body-中文".toByteArray(Charsets.UTF_8)),
        )
        assertEquals("legacy-body-中文", app.requestLogRepository.findRequestBody(legacy.id!!))
    }

    @Test
    fun historicalBodyCompressionCanVerifyStopAndResume() = runBlocking {
        val now = System.currentTimeMillis()
        val bodies = (1..4).associate { index ->
            val text = "legacy-body-$index-中文-" + "x".repeat(2048)
            val logId = app.requestLogRepository.insertWithId(requestLog("legacy-compress-$index", now + index))!!
            executeSql(
                "insert into request_log_bodies (log_id, body_base64) values (?, ?)",
                logId,
                Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8)),
            )
            logId to text
        }

        assertEquals(
            "running",
            app.startRequestBodyCompression(RequestBodyCompressionMode.VERIFY, batchSize = 2, pauseMs = 0).state,
        )
        val verified = awaitCompression { it.state == "completed" && it.mode == "verify" }
        assertEquals(4, verified.scannedRows)
        assertEquals(4, verified.lastVerifiedRows)
        assertEquals(0, scalarInt("select count(*) from request_log_bodies where body_gzip is not null"))

        assertEquals(
            "running",
            app.startRequestBodyCompression(RequestBodyCompressionMode.COMPRESS, batchSize = 1, pauseMs = 800).state,
        )
        awaitCompression { it.mode == "compress" && it.processedRows >= 1 }
        app.requestBodyCompressionService.stop()
        val paused = awaitCompression { it.state == "paused" }
        assertEquals("compress", paused.mode)
        assertTrue(paused.processedRows in 1L..3L)

        assertEquals(
            "paused",
            app.requestBodyCompressionService.status().state,
        )
        app.resumeRequestBodyCompression(batchSize = 4, pauseMs = 0)
        val completed = awaitCompression { it.state == "completed" && it.mode == "compress" }
        assertEquals(4, completed.scannedRows)
        assertEquals(4, completed.processedRows)
        assertEquals(0, completed.remainingRows)

        bodies.forEach { (logId, text) ->
            assertEquals(text, app.requestLogRepository.findRequestBody(logId))
        }
        assertEquals(
            0,
            scalarInt("select count(*) from request_log_bodies where body_gzip is null and body_base64 is not null"),
        )
    }

    @Test
    fun compressionTaskApiRequiresAdminAndVerificationBeforeCompression() = runBlocking {
        testApplication {
            application { app.install(this) }
            val admin = jsonClient()
            val (cookie, csrf) = admin.loginAdmin()

            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/admin/api/request-log-bodies/compression").status,
            )
            val status = admin.get("/admin/api/request-log-bodies/compression") {
                header(HttpHeaders.Cookie, cookie)
            }
            assertEquals(HttpStatusCode.OK, status.status)
            assertEquals("idle", Json.parseToJsonElement(status.bodyAsText()).jsonObject["state"]!!.jsonPrimitive.content)

            val start = admin.post("/admin/api/request-log-bodies/compression/start") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }
            assertEquals(HttpStatusCode.BadRequest, start.status)
            assertTrue(start.bodyAsText().contains("request_body_compression_not_verified"))
        }
    }

    @Test
    fun staleRunningCompressionStateCanBeResumed() = runBlocking {
        val now = System.currentTimeMillis()
        val body = "stale-running-body-中文-" + "x".repeat(1024)
        val logId = app.requestLogRepository.insertWithId(requestLog("stale-running", now))!!
        executeSql(
            "insert into request_log_bodies (log_id, body_base64) values (?, ?)",
            logId,
            Base64.getEncoder().encodeToString(body.toByteArray(Charsets.UTF_8)),
        )
        app.startRequestBodyCompression(RequestBodyCompressionMode.VERIFY, batchSize = 1, pauseMs = 0)
        awaitCompression { it.state == "completed" && it.mode == "verify" }

        val verified = app.requestBodyCompressionStateRepository.load()
        app.requestBodyCompressionStateRepository.save(
            verified.copy(
                mode = "compress",
                status = "running",
                cursorLogId = 0,
                scannedRows = 0,
                processedRows = 0,
                failedRows = 0,
                bytesBefore = 0,
                bytesAfter = 0,
                error = null,
                startedAt = now,
                updatedAt = now,
                completedAt = null,
            ),
        )

        assertEquals("paused", app.requestBodyCompressionService.status().state)
        app.resumeRequestBodyCompression(batchSize = 1, pauseMs = 0)
        val completed = awaitCompression { it.state == "completed" && it.mode == "compress" }
        assertEquals(1, completed.processedRows)
        assertEquals(body, app.requestLogRepository.findRequestBody(logId))
    }

    private suspend fun awaitCompression(
        timeoutMs: Long = 10_000,
        predicate: (RequestBodyCompressionStatus) -> Boolean,
    ): RequestBodyCompressionStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val status = app.requestBodyCompressionService.status()
            if (predicate(status)) return status
            delay(25)
        }
        throw AssertionError("compression task did not reach expected state: " + app.requestBodyCompressionService.status())
    }

    private fun executeSql(sql: String, vararg parameters: Any) {
        DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(sql).use { statement ->
                parameters.forEachIndexed { index, parameter -> statement.setObject(index + 1, parameter) }
                statement.executeUpdate()
            }
        }
    }

    private suspend fun prepareProxy(): String {
        val channel = createChannel("body-channel", "ok")
        exposeAsModel("body-test", channel to "gpt-4o-mini")
        return createClientKey()
    }

    private suspend fun HttpClient.sendProxy(key: String, content: String) = post("/v1/chat/completions") {
        header(HttpHeaders.Authorization, "Bearer $key")
        contentType(ContentType.Application.Json)
        setBody(content)
    }
}
