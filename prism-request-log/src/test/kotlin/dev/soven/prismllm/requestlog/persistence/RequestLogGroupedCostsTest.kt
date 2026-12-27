package dev.soven.prismllm.requestlog.persistence

import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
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
    private lateinit var factory: TestDatabase
    private lateinit var logs: RequestLogRepository
    private val now = 1_800_000_000_000L

    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        val databaseUrl = SharedPostgres.newDatabase()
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
        val unmeasured = log("c", "0.75").copy(channelId = "c", totalTokens = null, createdAt = timestamp)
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
    }
}
