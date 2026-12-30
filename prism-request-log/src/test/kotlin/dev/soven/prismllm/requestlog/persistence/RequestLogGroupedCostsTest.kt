package dev.soven.prismllm.requestlog.persistence

import dev.soven.prismllm.requestlog.domain.RequestLogQuery
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.requestlog.domain.requestOutcome
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 分组费用聚合的回归测试：空串与 NULL 的分组 ID 是不同的 SQL 分组值，
 * 映射到同一个 unassigned 哨兵后必须累加，不能用 toMap 覆盖（PR #220 review 发现的回归）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("component")
class RequestLogGroupedCostsTest {
    private lateinit var databaseUrl: String
    private lateinit var factory: TestDatabase
    private lateinit var logs: RequestLogRepository
    private val now = 1_800_000_000_000L

    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        databaseUrl = SharedPostgres.newDatabase()
        factory = TestDatabase(databaseUrl, postgres.username, postgres.password)
        logs = RequestLogRepository(factory.database) { _, _ -> emptyMap() }
    }

    @AfterAll
    fun stop() {
        if (::factory.isInitialized) factory.close()
    }

    private fun log(clientKeyId: String?, cost: String) = RequestLogRecord(
        requestId = UUID.randomUUID().toString(),
        clientKeyId = clientKeyId,
        clientKeyName = clientKeyId?.takeIf { it.isNotBlank() },
        alias = "test-model",
        channelId = null,
        channelName = null,
        upstreamModel = "test-model",
        protocol = GatewayProtocol.CHAT_COMPLETIONS,
        stream = false,
        statusCode = 200,
        firstTokenMs = null,
        totalMs = 100,
        inputTokens = 10,
        outputTokens = 10,
        cachedTokens = null,
        reasoningTokens = null,
        reasoningEffort = null,
        totalTokens = 20,
        usageKnown = true,
        costAmount = BigDecimal(cost),
        costCurrency = "USD",
        inputPricePerMillion = null,
        outputPricePerMillion = null,
        cachedInputPricePerMillion = null,
        cachedInputWritePricePerMillion = null,
        cachedWriteTokens = null,
        errorCode = null,
        failureStage = null,
        errorMessage = null,
        upstreamErrorCode = null,
        createdAt = now - 1,
        upstreamAttempts = 1,
        attempts = emptyList(),
    )

    /** 同一渠道变更名称后，费用完整性仍覆盖该渠道全部历史请求。 */
    @Test
    fun mixedCoverageAndZeroCostsSurviveNameChangesAndSummaryQueries() = runBlocking {
        val timestamp = now + 1
        val priced = log("a", "0.25").copy(channelId = "a", channelName = "before", createdAt = timestamp)
        val free = log("b", "0").copy(channelId = "b", createdAt = timestamp)
        val unpriced = log("a", "0").copy(channelId = "a", channelName = "after", costAmount = null, createdAt = timestamp)
        val unmeasured = log("c", "0.75").copy(
            channelId = "c", totalTokens = null, inputTokens = null, outputTokens = null, createdAt = timestamp,
        )
        val missing = log("d", "0").copy(channelId = "d", costAmount = null, createdAt = timestamp)
        listOf(priced, free, unpriced, unmeasured, missing).forEach { logs.insert(it) }

        val query = UsageReportQuery(from = timestamp, to = timestamp, model = "test-model")
        val report = logs.report(query)
        val rows = report.byChannel.associateBy { it.id }
        assertFalse(rows.getValue("a").costCoverageComplete)
        assertEquals(2L, rows.getValue("a").requests)
        assertEquals(0, rows.getValue("a").costUsd?.compareTo(BigDecimal("0.25")))
        assertTrue(rows.getValue("b").costCoverageComplete)
        assertEquals(0, rows.getValue("b").costUsd?.signum())
        assertFalse(rows.getValue("c").costCoverageComplete)
        assertFalse(rows.getValue("d").costCoverageComplete)
        assertNull(rows.getValue("d").costUsd)
        assertFalse(report.byModel.single().costCoverageComplete)
        val summary = logs.report(query, summaryOnly = true)
        assertEquals(5L, summary.total.requests)
        assertEquals(0, summary.total.costUsd?.compareTo(BigDecimal.ONE))
        assertTrue(summary.byChannel.isEmpty() && summary.trend.isEmpty())
        assertNull(logs.report(query.copy(channelId = "d"), summaryOnly = true).total.costUsd)
    }

    @Test
    fun failedGroupsIncludeReportedUsageAndKnownCostsOnlyForMatchingRequests() = runBlocking {
        val timestamp = now + 5
        val failure = log("client", "0.00011").copy(
            createdAt = timestamp, protocol = GatewayProtocol.GEMINI, errorCode = "chat_failed",
            inputTokens = 7, outputTokens = 2, totalTokens = null, cachedTokens = 3, cachedWriteTokens = 1,
            reasoningTokens = 1, firstTokenMs = 45, upstreamAttempts = 2,
        )
        listOf(
            failure,
            failure.copy(errorCode = " chat_failed ", firstTokenMs = null, costAmount = BigDecimal.ZERO),
            failure.copy(errorCode = " ", costAmount = null),
            failure.copy(errorCode = null, statusCode = 503),
            failure.copy(errorCode = null),
            failure.copy(protocol = GatewayProtocol.RESPONSES),
        ).forEach { logs.insert(it.copy(requestId = UUID.randomUUID().toString())) }

        val query = UsageReportQuery(timestamp, timestamp, protocol = "gemini", timezoneOffsetMinutes = 345)
        val report = logs.report(query)
        assertEquals(5L, report.total.requests)
        assertEquals(4L, report.total.errors)
        assertEquals(report.total.errors, report.byErrorCode.sumOf { it.requests })
        val group = report.byErrorCode.first()
        assertEquals("chat_failed", group.id)
        assertEquals(2L, group.requests)
        assertEquals(group.requests, group.errors)
        assertEquals(14L, group.inputTokens)
        assertEquals(4L, group.outputTokens)
        assertEquals(6L, group.cachedTokens)
        assertEquals(2L, group.cachedWriteTokens)
        assertEquals(2L, group.reasoningTokens)
        assertEquals(18L, group.totalTokens)
        assertEquals(2L, group.failovers)
        assertEquals(45L, group.avgFirstTokenMs)
        assertEquals(100L, group.avgTotalMs)
        assertEquals(0, group.costUsd?.compareTo(BigDecimal("0.00011")))
        assertTrue(group.costCoverageComplete)
        assertNull(report.byErrorCode.single { it.id == "unknown_error" }.costUsd)
        assertEquals(9L, report.byErrorCode.single { it.id == "503" }.totalTokens)
        assertFalse(report.trend.single().costCoverageComplete)
        assertEquals(0L, (report.trend.single().bucketStart + 345 * 60_000L) % 3_600_000L)
    }

    @Test
    fun errorGroupsAndLogFiltersAgreeForEmptyCodesAndCancellations() = runBlocking {
        val timestamp = now + 6
        val base = log("client", "0").copy(createdAt = timestamp)
        val records = listOf(
            base.copy(requestId = "ok"),
            base.copy(requestId = "empty", errorCode = "", upstreamErrorCode = ""),
            base.copy(requestId = "blank", errorCode = "   "),
            base.copy(requestId = "upstream", upstreamErrorCode = "rejected"),
            base.copy(requestId = "stream", errorCode = " chat_failed "),
            base.copy(requestId = "empty-4xx", statusCode = 429, errorCode = ""),
            base.copy(requestId = "null-5xx", statusCode = 503),
            base.copy(requestId = "closed", statusCode = 499),
            base.copy(requestId = "cancelled", errorCode = "client_cancelled"),
        )
        records.forEach { logs.insert(it) }
        val query = UsageReportQuery(timestamp, timestamp)
        val report = logs.report(query)
        val expected = mapOf(
            "unknown_error" to setOf("blank", "upstream"), "chat_failed" to setOf("stream"),
            "429" to setOf("empty-4xx"), "503" to setOf("null-5xx"),
            "499" to setOf("closed"), "client_cancelled" to setOf("cancelled"),
        )
        val filters = RequestLogQuery(from = timestamp, to = timestamp + 1)
        val abnormal = logs.listForDisplay(20, filters = filters.copy(outcome = "abnormal"))
        assertEquals(expected.values.flatten().toSet(), abnormal.map { it.requestId }.toSet())
        assertTrue(abnormal.all { it.requestOutcome() in setOf("failed", "cancelled") })
        assertEquals(2L, report.total.successfulLatencySamples)
        assertEquals(7L, report.total.errors)
        assertEquals(report.total.errors, logs.report(query, summaryOnly = true).total.errors)
        assertEquals(report.total.errors, report.trend.single().errors)
        assertEquals(report.total.errors, report.byErrorCode.sumOf { it.requests })
        assertEquals(expected.keys, report.byErrorCode.map { it.id }.toSet())
        for (group in report.byErrorCode) {
            val matching = logs.listForDisplay(20, filters = filters.copy(errorCode = group.id))
            assertEquals(expected[group.id], matching.map { it.requestId }.toSet(), group.id)
            assertEquals(group.requests, group.errors)
            assertEquals(group.requests, matching.size.toLong())
        }
    }

    @Test
    fun errorsUseTheSameSnapshotAsTotalsWhenLogsAreUpdatedDuringNameResolution() = runBlocking {
        val timestamp = now + 3
        val record = log("client", "0.01").copy(createdAt = timestamp)
        logs.insert(record)
        val postgres = SharedPostgres.container
        val reader = RequestLogRepository(factory.database) { kind, _ ->
            if (kind == RequestLogNameKind.CLIENT_KEY) {
                val settings = TransactionManager.current().exec(
                    "select current_setting('transaction_isolation'), current_setting('transaction_read_only')",
                ) { result ->
                    check(result.next())
                    result.getString(1) to result.getString(2)
                }
                assertEquals("repeatable read" to "on", settings)
                DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { writer ->
                    writer.prepareStatement("update request_logs set status_code = 503 where request_id = ?").use {
                        it.setString(1, record.requestId)
                        assertEquals(1, it.executeUpdate())
                    }
                }
            }
            emptyMap()
        }
        val query = UsageReportQuery(timestamp, timestamp)
        val report = reader.report(query)
        assertEquals(0L, report.total.errors)
        assertTrue(report.byErrorCode.isEmpty())
        assertEquals("503", logs.report(query).byErrorCode.single().id)
    }

    @Test
    fun historicalTotalsPreferExplicitZeroAndOnlyUseAvailableInputAndOutput() = runBlocking {
        val timestamp = now + 2
        val base = log("client", "0.00000001").copy(
            channelId = "channel", channelKeyId = "credential", createdAt = timestamp,
            totalTokens = null, reasoningTokens = 3, cachedTokens = 4, cachedWriteTokens = 5,
        )
        listOf(
            base,
            base.copy(outputTokens = null),
            base.copy(inputTokens = null),
            base.copy(totalTokens = 0),
            base.copy(totalTokens = 1),
        ).forEach { logs.insert(it.copy(requestId = UUID.randomUUID().toString())) }

        val query = UsageReportQuery(timestamp, timestamp, timezoneOffsetMinutes = 330)
        val report = logs.report(query)
        assertEquals(41L, report.total.totalTokens)
        assertEquals(41L, logs.report(query, summaryOnly = true).total.totalTokens)
        assertEquals(41L, report.trend.single().totalTokens)
        assertTrue(report.trend.single().costCoverageComplete)
        assertEquals(0, report.total.costUsd?.compareTo(BigDecimal("0.00000005")))
        for (dimension in listOf(report.byClientKey, report.byChannel, report.byChannelKey, report.byModel, report.byProtocol)) {
            val group = dimension.single()
            assertEquals(41L, group.totalTokens)
            assertTrue(group.costCoverageComplete)
        }
    }

    @Test
    fun unassignedLatencyWeightsEachSampleAndIncludesZeroDurationRequests() = runBlocking {
        val timestamp = now + 4
        logs.insert(log(null, "0").copy(createdAt = timestamp, totalMs = 0))
        logs.insert(log(null, "0").copy(createdAt = timestamp, totalMs = 30, firstTokenMs = 10))
        logs.insert(log("", "0").copy(createdAt = timestamp, totalMs = 90, firstTokenMs = 20))

        val report = logs.report(UsageReportQuery(timestamp, timestamp))
        val group = report.byClientKey.single()
        assertEquals(3L, group.requests)
        assertEquals(40L, group.avgTotalMs)
        assertEquals(15L, group.avgFirstTokenMs)
        assertEquals(report.total.avgTotalMs, group.avgTotalMs)
        assertEquals(report.total.avgFirstTokenMs, group.avgFirstTokenMs)
    }

    @Test
    fun `unassigned costs from null and blank group ids are summed not overwritten`() = runBlocking {
        logs.insert(log(null, "0.25"))
        logs.insert(log("", "0.75"))
        logs.insert(log("key-a", "1.00"))

        val report = logs.report(UsageReportQuery(from = now - 86_400_000L, to = now))

        val unassigned = report.byClientKey.single { it.id == "__unassigned_key__" }
        assertEquals(0, unassigned.costUsd?.compareTo(BigDecimal("1.00")), "null 与空串分组的费用必须累加")
        val assigned = report.byClientKey.single { it.id == "key-a" }
        assertEquals(0, assigned.costUsd?.compareTo(BigDecimal("1.00")))
        assertEquals(0, report.total.costUsd?.compareTo(BigDecimal("2.00")))
        assertEquals(2L, report.total.activeClientKeys)
        assertEquals(2L, logs.report(UsageReportQuery(now - 86_400_000L, now), summaryOnly = true).total.activeClientKeys)
    }
}
