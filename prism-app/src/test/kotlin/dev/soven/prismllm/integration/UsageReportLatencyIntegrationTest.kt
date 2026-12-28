package dev.soven.prismllm.integration

import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.shared.domain.GatewayProtocol
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-4")
class UsageReportLatencyIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun missingCostIsDistinctFromKnownZeroAndLocalDenial() = testApplication {
        application { app.install(this) }
        val now = System.currentTimeMillis()
        listOf(true, false, false, true).forEachIndexed { i, known ->
            app.requestLogRepository.insert(requestLog("cost-$i", now).copy(
                costAmount = if (i == 0) java.math.BigDecimal.ZERO else null,
                usageKnown = known, upstreamAttempts = if (i == 2) 0 else 1,
            ))
        }
        val known = dev.soven.prismllm.api.attemptBilling(null, null, false).copy(costUsd = "0.25000000")
        val attempt = dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord(index = 1, elapsedMs = 1, billing = known)
        app.requestLogRepository.insert(requestLog("partial", now).copy(
            upstreamAttempts = 2, costAmount = java.math.BigDecimal("0.25"),
            attempts = listOf(attempt, attempt.copy(index = 2, billing = known.copy(costUsd = null))),
        ))
        val legacy = requestLog("legacy-known", now).copy(upstreamAttempts = null, usageKnown = true)
        app.requestLogRepository.insert(legacy)
        app.requestLogRepository.insert(legacy.copy(requestId = "legacy-local", statusCode = 403, usageKnown = false))
        app.requestLogRepository.insert(legacy.copy(requestId = "legacy-error", statusCode = 502,
            usageKnown = false, upstreamErrorCode = "rejected"))
        app.requestLogRepository.insert(legacy.copy(requestId = "explicit-local", upstreamAttempts = 0))
        val (cookie, _) = client.loginAdmin()
        val response = client.get("/admin/api/usage-report?from=$now&to=$now") { header(HttpHeaders.Cookie, cookie) }
        val data = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val total = data.getValue("total").jsonObject
        for (field in listOf("pricedRequests", "unpricedRequests", "unknownUsageRequests")) {
            val expected = mapOf("pricedRequests" to "1", "unpricedRequests" to "3", "unknownUsageRequests" to "2")
            assertEquals(expected[field], total.getValue(field).jsonPrimitive.content, field)
        }
        assertEquals("0.25", total.getValue("costUsd").jsonPrimitive.content)
        assertEquals("5", data.getValue("trend").jsonArray.single().jsonObject.getValue("missingCosts").jsonPrimitive.content)
    }

    /** 环比只读取同筛选条件下的汇总，拒绝歧义参数和溢出时间跨度。 */
    @Test
    fun summaryEndpointRetainsFiltersAndRequiresAdmin() = testApplication {
        application { app.install(this) }
        val now = System.currentTimeMillis()
        app.requestLogRepository.insert(requestLog("first", now).copy(upstreamModel = "first"))
        app.requestLogRepository.insert(requestLog("second", now).copy(upstreamModel = "second"))
        val url = "/admin/api/usage-report"
        assertEquals(HttpStatusCode.Unauthorized, client.get("$url?summaryOnly=true").status)
        val (cookie, _) = client.loginAdmin()
        for (params in listOf("summaryOnly=1", "summaryOnly=", "from=${Long.MIN_VALUE}&to=${Long.MAX_VALUE}")) {
            val invalid = client.get("$url?$params") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.BadRequest, invalid.status, params)
        }
        val response = client.get("$url?model=first&summaryOnly=true&from=$now&to=$now") {
            header(HttpHeaders.Cookie, cookie)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("1", json.getValue("total").jsonObject.getValue("requests").jsonPrimitive.content)
        for (key in listOf("trend", "byClientKey", "byModel", "byChannel", "byChannelKey", "byProtocol", "byErrorCode")) {
            assertEquals(0, json.getValue(key).jsonArray.size, key)
        }
    }

    @Test
    fun percentilesIncludeRecoveredSuccessAndExcludeUnsuccessfulOutcomes() = runBlocking {
        val now = System.currentTimeMillis()
        listOf(100L, 200L, 300L, 400L).forEachIndexed { index, duration ->
            app.requestLogRepository.insert(
                requestLog("success-$index", now).copy(totalMs = duration, upstreamAttempts = if (index == 3) 3 else 1),
            )
        }
        val base = requestLog("excluded", now).copy(totalMs = 10_000)
        listOf(
            base.copy(requestId = "http-error", statusCode = 500),
            base.copy(requestId = "redirect", statusCode = 302),
            base.copy(requestId = "cancelled", statusCode = 499),
            base.copy(requestId = "client-cancelled", errorCode = "client_cancelled"),
            base.copy(requestId = "disconnected", errorCode = "client_disconnect"),
            base.copy(requestId = "stream-failed", errorCode = "stream_interrupted"),
            base.copy(requestId = "upstream-failed", upstreamErrorCode = "rate_limit_exceeded"),
            base.copy(requestId = "invalid-latency", totalMs = -1),
        ).forEach { app.requestLogRepository.insert(it) }
        val total = app.requestLogRepository.report(UsageReportQuery(now - 1, now + 1)).total
        val summary = app.requestLogRepository.report(UsageReportQuery(now - 1, now + 1), summaryOnly = true)
        assertEquals(total.copy(successfulLatencySamples = 0, p50TotalMs = null, p90TotalMs = null, p99TotalMs = null), summary.total)
        assertEquals(emptyList(), summary.trend)
        assertEquals(emptyList(), summary.byChannel)
        assertEquals(12L, total.requests)
        assertEquals(4L, total.successfulLatencySamples)
        assertEquals(250.0, total.p50TotalMs)
        assertEquals(370.0, total.p90TotalMs)
        assertEquals(397.0, total.p99TotalMs)
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val response = client.get("/admin/api/usage-report?from=" + (now - 1) + "&to=" + (now + 1)) {
                header(HttpHeaders.Cookie, cookie)
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject["total"]!!.jsonObject
            assertEquals("4", json["successfulLatencySamples"]!!.jsonPrimitive.content)
            assertEquals("250.0", json["p50TotalMs"]!!.jsonPrimitive.content)
            assertEquals("370.0", json["p90TotalMs"]!!.jsonPrimitive.content)
            assertEquals("397.0", json["p99TotalMs"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun latencyPercentilesHonorTimeBoundariesAndEveryDimensionFilter() = runBlocking {
        val now = System.currentTimeMillis()
        val query = UsageReportQuery(now - 100, now, clientKeyId = "key", channelId = "channel", model = "model", protocol = "responses")
        val base = requestLog("base", now).copy(
            clientKeyId = "key", channelId = "channel", upstreamModel = "model", protocol = GatewayProtocol.RESPONSES, totalMs = 100,
        )
        listOf(
            base,
            base.copy(requestId = "lower-bound", createdAt = now - 100, totalMs = 300),
            base.copy(requestId = "too-old", createdAt = now - 101, totalMs = 9_000),
            base.copy(requestId = "too-new", createdAt = now + 1, totalMs = 9_000),
            base.copy(requestId = "other-key", clientKeyId = "other", totalMs = 9_000),
            base.copy(requestId = "other-channel", channelId = "other", totalMs = 9_000),
            base.copy(requestId = "other-model", upstreamModel = "other", totalMs = 9_000),
            base.copy(requestId = "other-protocol", protocol = GatewayProtocol.CHAT_COMPLETIONS, totalMs = 9_000),
        ).forEach { app.requestLogRepository.insert(it) }
        val total = app.requestLogRepository.report(query).total
        assertEquals(2L, total.requests)
        assertEquals(2L, total.successfulLatencySamples)
        assertEquals(200.0, total.p50TotalMs)
        assertEquals(280.0, total.p90TotalMs)
        assertEquals(298.0, total.p99TotalMs)
    }

    @Test
    fun noSamplesRemainNullWhileZeroMillisecondSuccessRemainsZero() = runBlocking {
        val now = System.currentTimeMillis()
        val query = UsageReportQuery(now - 1, now + 1)
        val empty = app.requestLogRepository.report(query).total
        assertEquals(0L, empty.successfulLatencySamples)
        assertNull(empty.p50TotalMs)
        assertNull(empty.p90TotalMs)
        assertNull(empty.p99TotalMs)
        app.requestLogRepository.insert(requestLog("failure", now).copy(statusCode = 503))
        val failed = app.requestLogRepository.report(query).total
        assertEquals(0L, failed.successfulLatencySamples)
        assertNull(failed.p50TotalMs)
        assertNull(failed.p90TotalMs)
        assertNull(failed.p99TotalMs)
        app.requestLogRepository.insert(requestLog("zero", now).copy(totalMs = 0))
        val zero = app.requestLogRepository.report(query).total
        assertEquals(1L, zero.successfulLatencySamples)
        assertEquals(0.0, zero.p50TotalMs)
        assertEquals(0.0, zero.p90TotalMs)
        assertEquals(0.0, zero.p99TotalMs)
    }
}
