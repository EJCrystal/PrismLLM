package dev.soven.prismllm.integration

import com.sun.net.httpserver.HttpServer
import dev.soven.prismllm.admin.domain.WebSearchSettingsRecord
import dev.soven.prismllm.shared.redaction.RedactionAction
import dev.soven.prismllm.shared.redaction.RedactionHitSummary
import dev.soven.prismllm.shared.redaction.RedactionSessionSummary
import dev.soven.prismllm.shared.redaction.RedactionSettings
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import io.ktor.client.request.get
import io.ktor.client.request.put
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("shard-2")
class RedactionIntegrationTest : GatewayIntegrationTestBase() {
    private val secret = "sk-proj-abc123def456ghi789jkl012"
    private val email = "alice@acme-corp.cn"

    @Test
    fun adminCanLoadOlderRedactionRequestsUsingCursor() = runBlocking {
        val summary = RedactionSessionSummary(
            hitCount = 1,
            maskedCount = 1,
            warnedCount = 0,
            blocked = false,
            restoredCount = 0,
            unrecoveredCount = 0,
            kinds = mapOf("API_KEY" to 1),
            hits = listOf(RedactionHitSummary("{{API_KEY_x2k3m4n5}}", "API_KEY", "mask", 1, 0)),
        )
        val createdAt = System.currentTimeMillis()
        for (index in 1..3) {
            app.redactionRepository.record("page-$index", createdAt, null, null, "model", "chat_completions", summary)
        }

        testApplication {
            application { app.install(this) }
            val path = "/admin/api/redaction/requests?days=7&limit=2&model=model&q=page-"
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            val (cookie, _) = client.loginAdmin()
            val first = client.get(path) { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
            assertEquals("no-store", first.headers[HttpHeaders.CacheControl])
            val firstPage = Json.parseToJsonElement(first.bodyAsText()).jsonArray
            assertEquals(listOf("page-3", "page-2"), firstPage.map { it.jsonObject["requestId"]!!.jsonPrimitive.content })
            val cursor = firstPage.last().jsonObject["id"]!!.jsonPrimitive.content

            val second = client.get("$path&beforeId=$cursor") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
            assertEquals("no-store", second.headers[HttpHeaders.CacheControl])
            val secondPage = Json.parseToJsonElement(second.bodyAsText()).jsonArray
            assertEquals(listOf("page-1"), secondPage.map { it.jsonObject["requestId"]!!.jsonPrimitive.content })
            val lastCursor = secondPage.last().jsonObject["id"]!!.jsonPrimitive.content
            val end = client.get("$path&beforeId=$lastCursor") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, end.status, end.bodyAsText())
            assertTrue(Json.parseToJsonElement(end.bodyAsText()).jsonArray.isEmpty())
        }
    }

    @Test
    fun adminCanCompareRedactionBodiesHeldInMemoryOnly() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        app.updateLogCleanupEnabled(false, true)
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            fun io.ktor.client.request.HttpRequestBuilder.adminHeaders() {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }

            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(requestBody(false))
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            val log = awaitRequestLog()
            val logId = requireNotNull(log.id)
            val storedBody = requireNotNull(app.requestLogRepository.findRequestBody(logId))
            assertFalse(storedBody.contains(secret), storedBody)
            assertFalse(storedBody.contains(email), storedBody)
            assertTrue(storedBody.contains("{{API_KEY_"), storedBody)
            assertTrue(storedBody.contains("{{EMAIL_"), storedBody)

            val path = "/admin/api/request-logs/$logId/redaction-comparison"
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            val listing = client.get("/admin/api/request-logs") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, listing.status)
            val row = Json.parseToJsonElement(listing.bodyAsText()).jsonArray
                .single { it.jsonObject["id"]!!.jsonPrimitive.content.toLong() == logId }
            assertEquals("true", row.jsonObject["redactionComparisonAvailable"]!!.jsonPrimitive.content)

            val comparison = client.get(path) { adminHeaders() }
            assertEquals(HttpStatusCode.OK, comparison.status, comparison.bodyAsText())
            assertEquals("no-store", comparison.headers[HttpHeaders.CacheControl])
            val values = Json.parseToJsonElement(comparison.bodyAsText()).jsonObject
            val before = values["before"]!!.jsonPrimitive.content
            val after = values["after"]!!.jsonPrimitive.content
            assertTrue(before.contains(secret), before)
            assertTrue(before.contains(email), before)
            assertFalse(after.contains(secret), after)
            assertFalse(after.contains(email), after)
            assertTrue(after.contains("{{API_KEY_"), after)
            assertTrue(after.contains("{{EMAIL_"), after)
            assertTrue(values["expiresAt"]!!.jsonPrimitive.content.toLong() > System.currentTimeMillis())

            awaitRedactionRequests(1)
            awaitCondition("redaction comparison cache") {
                app.redactionRepository.listRequests(1, 10).singleOrNull()?.let { row ->
                    app.redactionBodyComparisonCache.containsRedaction(row.id)
                } == true
            }
            val redactionRequests = client.get("/admin/api/redaction/requests?days=7") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, redactionRequests.status)
            val redactionRow = Json.parseToJsonElement(redactionRequests.bodyAsText()).jsonArray.single().jsonObject
            val redactionId = redactionRow["id"]!!.jsonPrimitive.content.toLong()
            assertEquals("true", redactionRow["redactionComparisonAvailable"]!!.jsonPrimitive.content)

            val redactionComparisonPath = "/admin/api/redaction/requests/$redactionId/comparison"
            assertEquals(HttpStatusCode.Unauthorized, client.get(redactionComparisonPath).status)
            val redactionComparison = client.get(redactionComparisonPath) { adminHeaders() }
            assertEquals(HttpStatusCode.OK, redactionComparison.status, redactionComparison.bodyAsText())
            assertEquals("no-store", redactionComparison.headers[HttpHeaders.CacheControl])
            val redactionValues = Json.parseToJsonElement(redactionComparison.bodyAsText()).jsonObject
            assertTrue(redactionValues["before"]!!.jsonPrimitive.content.contains(secret))
            assertTrue(redactionValues["before"]!!.jsonPrimitive.content.contains(email))
            assertFalse(redactionValues["after"]!!.jsonPrimitive.content.contains(secret))
            assertFalse(redactionValues["after"]!!.jsonPrimitive.content.contains(email))

            val hits = redactionRow["hits"]!!.jsonArray.map { it.jsonObject }
            assertTrue(hits.all { it["comparisonAvailable"]!!.jsonPrimitive.content == "true" })
            val emailPlaceholder = hits.first { it["kind"]!!.jsonPrimitive.content == "EMAIL" }["placeholder"]!!.jsonPrimitive.content
            val hitComparisonPath = "/admin/api/redaction/requests/$redactionId/hit-comparison?placeholder=${java.net.URLEncoder.encode(emailPlaceholder, Charsets.UTF_8)}"
            assertEquals(HttpStatusCode.Unauthorized, client.get(hitComparisonPath).status)
            val hitComparison = client.get(hitComparisonPath) { adminHeaders() }
            assertEquals(HttpStatusCode.OK, hitComparison.status, hitComparison.bodyAsText())
            assertEquals("no-store", hitComparison.headers[HttpHeaders.CacheControl])
            val hitPayload = Json.parseToJsonElement(hitComparison.bodyAsText()).jsonObject
            assertEquals(emailPlaceholder, hitPayload["placeholder"]!!.jsonPrimitive.content)
            assertEquals(email, hitPayload["values"]!!.jsonArray.single().jsonObject["before"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun comparisonDoesNotCaptureOriginalWhenRequestBodyLoggingIsDisabled() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        app.updateLogCleanupEnabled(false, false)
        assertFalse(app.retentionSettingsRepository.isRequestBodyLoggingEnabled())
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            fun io.ktor.client.request.HttpRequestBuilder.adminHeaders() {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }

            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(requestBody(false))
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            val logId = requireNotNull(awaitRequestLog().id)
            assertFalse(app.redactionBodyComparisonCache.contains(logId))
            val listing = client.get("/admin/api/request-logs") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, listing.status)
            val row = Json.parseToJsonElement(listing.bodyAsText()).jsonArray
                .single { it.jsonObject["id"]!!.jsonPrimitive.content.toLong() == logId }
            assertEquals("false", row.jsonObject["redactionComparisonAvailable"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.NotFound, client.get("/admin/api/request-logs/$logId/redaction-comparison") {
                adminHeaders()
            }.status)

            awaitRedactionRequests(1)
            val redactionRequests = client.get("/admin/api/redaction/requests?days=7") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, redactionRequests.status)
            val redactionRow = Json.parseToJsonElement(redactionRequests.bodyAsText()).jsonArray.single().jsonObject
            assertEquals("false", redactionRow["redactionComparisonAvailable"]!!.jsonPrimitive.content)
            val redactionId = redactionRow["id"]!!.jsonPrimitive.content.toLong()
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/admin/api/redaction/requests/$redactionId/comparison") { adminHeaders() }.status,
            )
            val hits = redactionRow["hits"]!!.jsonArray.map { it.jsonObject }
            assertTrue(hits.all { it["comparisonAvailable"]!!.jsonPrimitive.content == "false" })
            val emailPlaceholder = hits.first { it["kind"]!!.jsonPrimitive.content == "EMAIL" }["placeholder"]!!.jsonPrimitive.content
            assertEquals(
                HttpStatusCode.NotFound,
                client.get(
                    "/admin/api/redaction/requests/$redactionId/hit-comparison?placeholder=${java.net.URLEncoder.encode(emailPlaceholder, Charsets.UTF_8)}",
                ) { adminHeaders() }.status,
            )
        }
    }

    @Test
    fun comparisonUsesExactRedactionRequestWhenClientsReuseRequestId() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        app.updateLogCleanupEnabled(false, true)
        val key = prepareModel()
        val sharedRequestId = "shared-client-request-id"
        val firstEmail = "alice@acme-corp.cn"
        val secondEmail = "bob@acme-corp.cn"
        fun body(email: String) =
            """{"model":"redact-model","stream":false,"messages":[{"role":"user","content":"email=$email"}]}"""

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            fun io.ktor.client.request.HttpRequestBuilder.adminHeaders() {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }

            val first = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", sharedRequestId)
                contentType(ContentType.Application.Json)
                setBody(body(firstEmail))
            }
            assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
            awaitRequestLogCount(1)

            val second = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", sharedRequestId)
                contentType(ContentType.Application.Json)
                setBody(body(secondEmail))
            }
            assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
            awaitRequestLogCount(2)
            awaitRedactionRequests(2)
            awaitCondition("both redaction comparisons attached") {
                val rows = app.redactionRepository.listRequests(1, 10)
                rows.size == 2 && rows.all { app.redactionBodyComparisonCache.containsRedaction(it.id) }
            }

            val requests = client.get("/admin/api/redaction/requests?days=7&q=$sharedRequestId") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, requests.status)
            val rows = Json.parseToJsonElement(requests.bodyAsText()).jsonArray
                .map { it.jsonObject }
                .sortedBy { it["id"]!!.jsonPrimitive.content.toLong() }
            assertEquals(2, rows.size)
            assertTrue(rows.all { it["redactionComparisonAvailable"]!!.jsonPrimitive.content == "true" })

            val firstComparison = client.get(
                "/admin/api/redaction/requests/${rows[0]["id"]!!.jsonPrimitive.content}/comparison",
            ) { adminHeaders() }
            assertEquals(HttpStatusCode.OK, firstComparison.status, firstComparison.bodyAsText())
            val firstBefore = Json.parseToJsonElement(firstComparison.bodyAsText()).jsonObject["before"]!!.jsonPrimitive.content
            assertTrue(firstBefore.contains(firstEmail), firstBefore)
            assertFalse(firstBefore.contains(secondEmail), firstBefore)

            val secondComparison = client.get(
                "/admin/api/redaction/requests/${rows[1]["id"]!!.jsonPrimitive.content}/comparison",
            ) { adminHeaders() }
            assertEquals(HttpStatusCode.OK, secondComparison.status, secondComparison.bodyAsText())
            val secondBefore = Json.parseToJsonElement(secondComparison.bodyAsText()).jsonObject["before"]!!.jsonPrimitive.content
            assertTrue(secondBefore.contains(secondEmail), secondBefore)
            assertFalse(secondBefore.contains(firstEmail), secondBefore)
        }
    }

    @Test
    fun warnHitDoesNotExposeComparisonWhenAnotherRequestSharesRequestId() = runBlocking {
        app.redactionRepository.save(
            RedactionSettings(
                enabled = true,
                secretsEnabled = false,
                personalEnabled = true,
                actions = mapOf("EMAIL" to RedactionAction.WARN),
            ),
        )
        app.updateLogCleanupEnabled(false, true)
        val key = prepareModel()
        val sharedRequestId = "shared-warn-mask-id"
        val requestBody = """{"model":"redact-model","stream":false,"messages":[{"role":"user","content":"email=$email"}]}"""

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            fun io.ktor.client.request.HttpRequestBuilder.adminHeaders() {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }

            val first = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", sharedRequestId)
                contentType(ContentType.Application.Json)
                setBody(requestBody)
            }
            assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
            awaitRequestLogCount(1)

            app.redactionRepository.save(
                RedactionSettings(
                    enabled = true,
                    secretsEnabled = false,
                    personalEnabled = true,
                    actions = mapOf("EMAIL" to RedactionAction.MASK),
                ),
            )

            val second = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", sharedRequestId)
                contentType(ContentType.Application.Json)
                setBody(requestBody)
            }
            assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
            awaitRequestLogCount(2)
            awaitRedactionRequests(2)
            awaitCondition("second request hit comparison attached") {
                val rows = app.redactionRepository.listRequests(1, 10).sortedBy { it.id }
                rows.size == 2 && app.redactionHitComparisonCache.availablePlaceholders(rows[1].id).isNotEmpty()
            }

            val requests = client.get("/admin/api/redaction/requests?days=7&q=$sharedRequestId") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, requests.status)
            val rows = Json.parseToJsonElement(requests.bodyAsText()).jsonArray
                .map { it.jsonObject }
                .sortedBy { it["id"]!!.jsonPrimitive.content.toLong() }
            assertEquals(2, rows.size)
            val warnedRowHits = rows[0]["hits"]!!.jsonArray.map { it.jsonObject }
            val maskedRowHits = rows[1]["hits"]!!.jsonArray.map { it.jsonObject }
            val warnedRowWarnHits = warnedRowHits.filter { it["action"]!!.jsonPrimitive.content == "warn" }
            val maskedRowWarnHits = maskedRowHits.filter { it["action"]!!.jsonPrimitive.content == "warn" }
            val maskHits = maskedRowHits.filter { it["action"]!!.jsonPrimitive.content == "mask" }
            assertTrue(warnedRowWarnHits.isNotEmpty(), warnedRowHits.toString())
            assertTrue(warnedRowHits.all { it["comparisonAvailable"]!!.jsonPrimitive.content == "false" }, warnedRowHits.toString())
            assertTrue(maskHits.isNotEmpty(), maskedRowHits.toString())
            assertTrue(maskedRowWarnHits.all { it["comparisonAvailable"]!!.jsonPrimitive.content == "false" }, maskedRowHits.toString())
            assertTrue(maskHits.all { it["comparisonAvailable"]!!.jsonPrimitive.content == "true" }, maskedRowHits.toString())
        }
    }

    @Test
    fun hitComparisonRemainsAvailableWhenFullBodyExceedsBodyCacheLimit() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = false, personalEnabled = true))
        app.updateLogCleanupEnabled(false, true)
        val key = prepareModel()
        val email = "large-body@acme-corp.cn"
        // > 512 KiB JSON forces full-body comparison cache (2 MiB estimated) to skip this request.
        val padding = "x".repeat(600_000)
        val largeBody = """{"model":"redact-model","stream":false,"messages":[{"role":"user","content":"email=$email $padding"}]}"""

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            fun io.ktor.client.request.HttpRequestBuilder.adminHeaders() {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }

            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(largeBody)
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            awaitRedactionRequests(1)
            awaitCondition("hit comparison attached") {
                app.redactionRepository.listRequests(1, 10).singleOrNull()?.let { row ->
                    app.redactionHitComparisonCache.availablePlaceholders(row.id).isNotEmpty()
                } == true
            }

            val redactionRequests = client.get("/admin/api/redaction/requests?days=7") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, redactionRequests.status)
            val redactionRow = Json.parseToJsonElement(redactionRequests.bodyAsText()).jsonArray.single().jsonObject
            assertEquals("false", redactionRow["redactionComparisonAvailable"]!!.jsonPrimitive.content)
            val redactionId = redactionRow["id"]!!.jsonPrimitive.content.toLong()
            val hit = redactionRow["hits"]!!.jsonArray.single().jsonObject
            assertEquals("true", hit["comparisonAvailable"]!!.jsonPrimitive.content)
            val placeholder = hit["placeholder"]!!.jsonPrimitive.content

            val hitComparison = client.get(
                "/admin/api/redaction/requests/$redactionId/hit-comparison?placeholder=${java.net.URLEncoder.encode(placeholder, Charsets.UTF_8)}",
            ) { adminHeaders() }
            assertEquals(HttpStatusCode.OK, hitComparison.status, hitComparison.bodyAsText())
            assertEquals("no-store", hitComparison.headers[HttpHeaders.CacheControl])
            val payload = Json.parseToJsonElement(hitComparison.bodyAsText()).jsonObject
            assertEquals(email, payload["values"]!!.jsonArray.single().jsonObject["before"]!!.jsonPrimitive.content)
        }
    }

    private fun requestBody(stream: Boolean): String =
        """{"model":"redact-model","stream":$stream,"messages":[{"role":"user","content":"key=$secret email=$email"}]}"""

    private suspend fun awaitRedactionRequests(expected: Long) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            if (app.redactionRepository.stats(1).requests >= expected) return
            delay(40)
        }
        error("redaction stats not written within 3s")
    }

    private suspend fun prepareModel(): String {
        val channel = createChannel("redaction-echo", "redaction-echo")
        exposeAsModel("redact-model", channel to "gpt-4o-mini")
        return createClientKey()
    }

    @Test
    fun `redacts upstream request and restores non-stream response`() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(requestBody(false))
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertTrue(body.contains(secret), body)
            assertTrue(body.contains(email), body)
            assertFalse(body.contains("{{API_KEY_"), body)

            val upstreamBody = fake.requests.last().body
            assertFalse(upstreamBody.contains(secret), upstreamBody)
            assertFalse(upstreamBody.contains(email), upstreamBody)
            assertTrue(upstreamBody.contains("{{API_KEY_"), upstreamBody)
            assertTrue(upstreamBody.contains("{{EMAIL_"), upstreamBody)

            awaitRedactionRequests(1)
            val stats = app.redactionRepository.stats(1)
            assertTrue(stats.maskedCount >= 2)
            assertTrue(stats.restoredCount >= 2)
            val requests = app.redactionRepository.listRequests(1, 10)
            assertEquals(1, requests.size)
            assertEquals("test-key", requests.single().clientKeyName)
            assertEquals("redact-model", requests.single().modelAlias)
            assertTrue(requests.single().hits.all { it.placeholder.startsWith("{{") })
        }
    }

    @Test
    fun `restores placeholder split across streamed chunks`() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(requestBody(true))
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertTrue(body.contains("data: [DONE]"), body)
            assertTrue(body.contains(secret), body)
            assertTrue(body.contains(email), body)
            assertFalse(body.contains("{{API_KEY_"), body)
            assertFalse(body.contains("{{EMAIL_"), body)

            val upstreamBody = fake.requests.last().body
            assertFalse(upstreamBody.contains(secret), upstreamBody)
            assertTrue(upstreamBody.contains("{{API_KEY_"), upstreamBody)
            awaitRedactionRequests(1)
            val stats = app.redactionRepository.stats(1)
            assertTrue(stats.restoredCount >= 2)
        }
    }

    @Test
    fun `admin api saves settings previews and lists redaction metadata`() = runBlocking {
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            fun io.ktor.client.request.HttpRequestBuilder.adminHeaders() {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }

            val initial = client.get("/admin/api/redaction/settings") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, initial.status)
            val initialJson = Json.parseToJsonElement(initial.bodyAsText()).jsonObject
            assertEquals(false, initialJson["enabled"]!!.jsonPrimitive.content.toBoolean())
            assertTrue(initialJson["kinds"]!!.jsonArray.any { it.jsonObject["id"]!!.jsonPrimitive.content == "API_KEY" })

            val saved = client.put("/admin/api/redaction/settings") {
                adminHeaders()
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("enabled", true)
                        put("secretsEnabled", true)
                        put("personalEnabled", true)
                        put("action", "mask")
                        put("customWordsCaseInsensitive", true)
                        put("customWordsWhole", false)
                        putJsonArray("customWords") { add(kotlinx.serialization.json.JsonPrimitive("Project Nightjar")) }
                        putJsonArray("allowlist") {}
                        putJsonArray("rules") {}
                        putJsonObject("categories") {}
                        putJsonObject("actions") {}
                    }.toString(),
                )
            }
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())

            val preview = client.post("/admin/api/redaction/preview") {
                adminHeaders()
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("text", "key=$secret email=$email Project Nightjar") }.toString())
            }
            assertEquals(HttpStatusCode.OK, preview.status, preview.bodyAsText())
            val previewJson = Json.parseToJsonElement(preview.bodyAsText()).jsonObject
            val masked = previewJson["maskedText"]!!.jsonPrimitive.content
            val restored = previewJson["restoredText"]!!.jsonPrimitive.content
            assertTrue(masked.contains("{{API_KEY_"), masked)
            assertTrue(masked.contains("{{EMAIL_"), masked)
            assertFalse(masked.contains(secret), masked)
            assertTrue(restored.contains(secret), restored)
            assertTrue(previewJson["hits"]!!.jsonArray.size >= 3)

            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(requestBody(false))
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            awaitRedactionRequests(1)

            val stats = client.get("/admin/api/redaction/stats?days=7") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, stats.status)
            val statsJson = Json.parseToJsonElement(stats.bodyAsText()).jsonObject
            assertTrue(statsJson["maskedCount"]!!.jsonPrimitive.content.toLong() >= 2)

            val requests = client.get("/admin/api/redaction/requests?days=7") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, requests.status)
            assertEquals(1, Json.parseToJsonElement(requests.bodyAsText()).jsonArray.size)

            val values = client.get("/admin/api/redaction/values?days=7") { adminHeaders() }
            assertEquals(HttpStatusCode.OK, values.status)
            assertTrue(Json.parseToJsonElement(values.bodyAsText()).jsonArray.size >= 2)
        }
    }

    @Test
    fun `search stream restores placeholder split across adjacent text parts`() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        val placeholderPattern = Regex("""\{\{[A-Z0-9_]+_[a-z2-7]{8}\}\}""")
        val capturedPlaceholder = AtomicReference<String>()
        val chatCalls = AtomicInteger()
        fun chatCompletion(content: String, toolName: String?): String = buildJsonObject {
            put("id", "chatcmpl-redaction-search")
            put("object", "chat.completion")
            put("model", "gpt-4o-mini")
            putJsonArray("choices") {
                add(buildJsonObject {
                    put("index", 0)
                    putJsonObject("message") {
                        put("role", "assistant")
                        put("content", content)
                        if (toolName != null) {
                            putJsonArray("tool_calls") {
                                add(buildJsonObject {
                                    put("id", "call_search")
                                    put("type", "function")
                                    putJsonObject("function") {
                                        put("name", toolName)
                                        put("arguments", "{\"query\":\"fixture\"}")
                                    }
                                })
                            }
                        }
                    }
                    put("finish_reason", if (toolName != null) "tool_calls" else "stop")
                })
            }
            putJsonObject("usage") {
                put("prompt_tokens", 10)
                put("completion_tokens", 5)
                put("total_tokens", 15)
            }
        }.toString()

        val chat = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        chat.createContext("/v1/chat/completions") { exchange ->
            val requestBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            placeholderPattern.find(requestBody)?.value?.let(capturedPlaceholder::set)
            val call = chatCalls.incrementAndGet()
            val placeholder = capturedPlaceholder.get()
            val response = when (call) {
                1 -> chatCompletion("", "web_search")
                2 -> chatCompletion("Before " + placeholder.take(1), "web_search")
                else -> chatCompletion(placeholder.drop(1) + " after", null)
            }
            val bytes = response.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        chat.start()
        val search = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        search.createContext("/search") { exchange ->
            val bytes = """{"results":[{"title":"Fixture result","url":"https://example.com/result","content":"Local fixture response"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        search.start()
        try {
            app.webSearchSettingsRepository.save(
                WebSearchSettingsRecord(
                    enabled = true,
                    provider = "tavily",
                    apiKey = "fixture-key",
                    baseUrl = "http://127.0.0.1:" + search.address.port,
                    maxResults = 3,
                    timeoutMs = 2_000,
                    maxRounds = 1,
                    maxPageChars = 2_000,
                    updatedAt = 0,
                ),
            )
            val channel = createChannelWithBaseUrl(
                "redaction-search",
                "http://127.0.0.1:" + chat.address.port + "/v1",
                modelMappings = mappingsOf("gpt-4o-mini"),
            )
            exposeAsModel("redact-search-model", channel to "gpt-4o-mini")
            val key = createClientKey()
            testApplication {
                application { app.install(this) }
                val response = client.post("/v1/responses") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"redact-search-model","stream":true,"input":"email=$email","tools":[{"type":"web_search"}]}""")
                }
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.OK, response.status, body)
                val placeholder = capturedPlaceholder.get()
                assertTrue(placeholder != null, "upstream request should contain a redaction placeholder")
                assertTrue(body.contains(email), body)
                assertFalse(body.contains(placeholder!!), body)
                assertTrue(body.contains("Before "), body)
                assertTrue(body.contains(" after"), body)
            }
        } finally {
            chat.stop(0)
            search.stop(0)
        }
    }

    @Test
    fun `block action prevents upstream call and sanitizes captured request body`() = runBlocking {
        app.redactionRepository.save(
            RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true, action = RedactionAction.BLOCK),
        )
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            app.updateLogCleanupEnabled(false, requestBodyLoggingEnabled = true)

            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(requestBody(false))
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertTrue(body.contains("redaction_blocked"), body)
            assertTrue(fake.requests.isEmpty(), "blocked request must not reach upstream")

            val log = awaitRequestLog()
            assertEquals(0, log.upstreamAttempts)
            val captured = app.requestLogRepository.findRequestBody(log.id!!).orEmpty()
            assertFalse(captured.contains(secret), captured)
            assertFalse(captured.contains(email), captured)
            assertTrue(captured.isEmpty(), "blocked request must not persist a partial body: $captured")
            awaitRedactionRequests(1)
            assertEquals(1, app.redactionRepository.stats(1).blockedRequests)
        }
    }

    @Test
    fun `sanitizes captured body when validation fails after masking`() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            app.updateLogCleanupEnabled(false, requestBodyLoggingEnabled = true)
            val invalidBody = """{"model":"redact-model","stream":"invalid","messages":[{"role":"user","content":"key=$secret email=$email"}]}"""
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(invalidBody)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)

            val log = awaitRequestLog()
            assertTrue(log.requestBodyCaptured)
            val captured = app.requestLogRepository.findRequestBody(log.id!!).orEmpty()
            assertFalse(captured.contains(secret), captured)
            assertFalse(captured.contains(email), captured)
            assertTrue(captured.contains("{{API_KEY_"), captured)
            awaitRedactionRequests(1)
        }
    }

    @Test
    fun `conversation fallback restores prior-turn placeholder and allowlist placeholder skips masking`() = runBlocking {
        app.redactionRepository.save(RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true))
        val key = prepareModel()

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()

            val turn1 = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("x-session-id", "conv-redact-1")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"redact-model","stream":false,"messages":[{"role":"user","content":"key=$secret"}]}""")
            }
            assertEquals(HttpStatusCode.OK, turn1.status, turn1.bodyAsText())
            val upstream1 = Json.parseToJsonElement(fake.requests.last().body).jsonObject["messages"]!!.jsonArray[0]
                .jsonObject["content"]!!.jsonPrimitive.content
            val placeholder = Regex("""\{\{API_KEY_[a-z2-7]{8}\}\}""").find(upstream1)!!.value

            // 第二轮仅回传占位符（不包含原始 secret），依赖短 TTL 会话内存兜底仍可恢复响应里的占位符
            val turn2 = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("x-session-id", "conv-redact-1")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"redact-model","stream":false,"messages":[{"role":"user","content":"please echo $placeholder"}]}""")
            }
            assertEquals(HttpStatusCode.OK, turn2.status, turn2.bodyAsText())
            val reply2 = Json.parseToJsonElement(turn2.bodyAsText()).jsonObject["choices"]!!.jsonArray[0]
                .jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
            assertTrue(reply2.contains(secret), reply2)
            assertFalse(reply2.contains(placeholder), reply2)

            // 通过占位符免明文加入「从不脱敏」后，再发送原始 secret 将不再脱敏，且内存兜底同步清理
            val whitelistResp = client.put("/admin/api/redaction/settings") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"enabled":true,"secretsEnabled":true,"personalEnabled":true,"allowlist":["$placeholder"]}""")
            }
            assertEquals(HttpStatusCode.OK, whitelistResp.status, whitelistResp.bodyAsText())

            val turn3 = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("x-session-id", "conv-redact-1")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"redact-model","stream":false,"messages":[{"role":"user","content":"key=$secret"}]}""")
            }
            assertEquals(HttpStatusCode.OK, turn3.status, turn3.bodyAsText())
            val upstream3 = Json.parseToJsonElement(fake.requests.last().body).jsonObject["messages"]!!.jsonArray[0]
                .jsonObject["content"]!!.jsonPrimitive.content
            assertTrue(upstream3.contains(secret), upstream3)
            assertFalse(upstream3.contains(placeholder), upstream3)
        }
    }
}
