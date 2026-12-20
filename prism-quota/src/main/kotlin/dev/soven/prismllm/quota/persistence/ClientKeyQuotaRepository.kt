package dev.soven.prismllm.quota.persistence

import dev.soven.prismllm.quota.domain.ClientKeyQuotaUsage
import org.jetbrains.exposed.v1.core.DecimalColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.math.BigDecimal

/**
 * 调用方密钥按重置周期累计的 token、费用与请求数账本。
 */
class ClientKeyQuotaRepository(private val database: Database) {
    suspend fun usage(clientKeyId: String, period: Long, resetRevision: Long = 0): ClientKeyQuotaUsage = suspendTransaction(database) {
        ClientKeyQuotaUsages
            .selectAll()
            .where {
                (ClientKeyQuotaUsages.clientKeyId eq clientKeyId) and
                    (ClientKeyQuotaUsages.resetRevision eq resetRevision) and
                    (ClientKeyQuotaUsages.period eq period)
            }
            .singleOrNull()
            ?.let(::toUsage)
            ?: ClientKeyQuotaUsage()
    }

    /** 该结算收据是否已落库；用于区分“额度已结算、日志仍待重试”的事件。 */
    suspend fun hasQuotaReceipt(eventId: String): Boolean = suspendTransaction(database) {
        maxAttempts = 1
        queryTimeout = 3
        exec(
            "select 1 from durable_quota_receipts where event_id = ? limit 1",
            listOf(TextColumnType() to eventId),
            StatementType.SELECT,
        ) { it.next() } ?: false
    }

    /**
     * 原子占用一次每日请求名额；达到上限时返回 false 且不增加计数。
     * 未配置每日请求上限的密钥不调用此方法，避免每次准入都写账本。
     */
    suspend fun tryConsumeDailyRequest(
        clientKeyId: String,
        period: Long,
        limit: Long,
        resetRevision: Long = 0,
    ): Boolean {
        if (limit <= 0) return false
        return suspendTransaction(database) {
            maxAttempts = 1
            queryTimeout = 3
            exec("SET LOCAL statement_timeout = '3s'")
            exec(
                """
                    insert into client_key_quota_usage (client_key_id, reset_revision, period, requests)
                    values (?, ?, ?, 1)
                    on conflict (client_key_id, reset_revision, period) do update
                    set requests = client_key_quota_usage.requests + 1
                    where client_key_quota_usage.requests < ?
                    returning requests
                """.trimIndent(),
                listOf(
                    TextColumnType() to clientKeyId,
                    LongColumnType() to resetRevision,
                    LongColumnType() to period,
                    LongColumnType() to limit,
                ),
                StatementType.SELECT,
            ) { it.next() } ?: false
        }
    }

    suspend fun addUsage(
        clientKeyId: String,
        period: Long,
        tokens: Long,
        usdCost: BigDecimal,
        eventId: String? = null,
        resetRevision: Long = 0,
    ): Unit = suspendTransaction(database) {
        maxAttempts = 1
        queryTimeout = 3
        exec("SET LOCAL statement_timeout = '3s'")
        if (eventId != null) {
            val inserted = exec(
                "insert into durable_quota_receipts (event_id, created_at) values (?, ?) " +
                    "on conflict (event_id) do nothing returning event_id",
                listOf(TextColumnType() to eventId, LongColumnType() to System.currentTimeMillis()),
                StatementType.SELECT,
            ) { it.next() } ?: false
            if (!inserted) return@suspendTransaction Unit
            val clientExists = exec(
                "select 1 from client_keys where id = ? for key share",
                listOf(TextColumnType() to clientKeyId),
            ) { it.next() } ?: false
            if (!clientExists) return@suspendTransaction Unit
        }
        val args = listOf<Pair<IColumnType<*>, Any?>>(
            TextColumnType() to clientKeyId,
            LongColumnType() to resetRevision,
            LongColumnType() to period,
            LongColumnType() to tokens.coerceAtLeast(0L),
            DecimalColumnType(18, 8) to usdCost,
        )
        // 首次插入与已有行增量都由 PostgreSQL 在同一条语句中原子完成，避免先读后写丢失用量。
        exec(
            """
                insert into client_key_quota_usage (client_key_id, reset_revision, period, tokens, usd_cost)
                values (?, ?, ?, ?, ?)
                on conflict (client_key_id, reset_revision, period) do update
                set tokens = client_key_quota_usage.tokens + excluded.tokens,
                    usd_cost = client_key_quota_usage.usd_cost + excluded.usd_cost
            """.trimIndent(),
            args,
        )
        Unit
    }

    private fun toUsage(row: ResultRow) = ClientKeyQuotaUsage(
        dailyTokens = row[ClientKeyQuotaUsages.tokens],
        dailyUsdCost = row[ClientKeyQuotaUsages.usdCost],
        dailyRequests = row[ClientKeyQuotaUsages.requests],
    )
}
