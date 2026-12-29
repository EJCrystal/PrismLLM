package dev.soven.prismllm.channel.persistence

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyQuotaTarget
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyRequestAdmission
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyUsage
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyUsageStore
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyWindow
import org.jetbrains.exposed.v1.core.DecimalColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.math.BigDecimal

private class StoredQuotaTarget(
    override val channelId: String,
    override val id: String,
    override val configVersion: Long,
    override val rateLimit: ChannelKeyRateLimitPolicy,
) : ChannelKeyDailyQuotaTarget

/** 渠道密钥每日额度账本：请求数在准入时原子占用，token 与 USD 在请求结束后结算。 */
class ChannelKeyDailyUsageRepository(private val database: Database) : ChannelKeyDailyUsageStore {
    /** 同一条查询读取当前密钥的版本和限流规则，避免在准入、结算时加载整个渠道。 */
    suspend fun findQuotaTarget(channelId: String, keyId: String): ChannelKeyDailyQuotaTarget? = suspendTransaction(database) {
        val row = (ChannelKeys innerJoin Channels leftJoin ChannelKeyRateLimits)
            .select(
                ChannelKeys.configVersion, ChannelKeys.quotaResetRevision,
                ChannelKeyRateLimits.keyId, ChannelKeyRateLimits.enabled,
                ChannelKeyRateLimits.requestsPerMinute, ChannelKeyRateLimits.maxConcurrentRequests,
                ChannelKeyRateLimits.dailyRequestLimit, ChannelKeyRateLimits.dailyTokenLimit, ChannelKeyRateLimits.dailyUsdLimit,
                ChannelKeyRateLimits.dailyResetTimezone, ChannelKeyRateLimits.dailyResetTime,
            )
            .where { (ChannelKeys.id eq keyId) and (ChannelKeys.channelId eq channelId) and (Channels.kind eq "custom") }
            .singleOrNull() ?: return@suspendTransaction null
        val policy = if (row.getOrNull(ChannelKeyRateLimits.keyId) == null) {
            ChannelKeyRateLimitPolicy()
        } else {
            row.toRateLimitPolicy(row[ChannelKeys.quotaResetRevision])
        }
        StoredQuotaTarget(channelId, keyId, row[ChannelKeys.configVersion], policy)
    }

    override suspend fun usage(
        channelKeyId: String,
        period: Long,
        resetRevision: Long,
    ): ChannelKeyDailyUsage = suspendTransaction(database) {
        usageInTransaction(channelKeyId, period, resetRevision)
    }

    override suspend fun usages(targets: Collection<ChannelKeyDailyWindow>): Map<ChannelKeyDailyWindow, ChannelKeyDailyUsage> {
        if (targets.isEmpty()) return emptyMap()
        val wanted = targets.toSet()
        return suspendTransaction(database) {
            val predicate = wanted
                .map { window ->
                    (ChannelKeyDailyUsages.channelKeyId eq window.channelKeyId) and
                        (ChannelKeyDailyUsages.period eq window.period) and
                        (ChannelKeyDailyUsages.resetRevision eq window.resetRevision)
                }
                .reduce { left, right -> left or right }
            ChannelKeyDailyUsages.selectAll()
                .where { predicate }
                .associate { row ->
                    val window = ChannelKeyDailyWindow(
                        channelKeyId = row[ChannelKeyDailyUsages.channelKeyId],
                        period = row[ChannelKeyDailyUsages.period],
                        resetRevision = row[ChannelKeyDailyUsages.resetRevision],
                    )
                    window to toUsage(row)
                }
        }
    }

    override suspend fun tryConsumeDailyRequest(
        channelKeyId: String,
        period: Long,
        limit: Long,
        resetRevision: Long,
        expectedConfigVersion: Long?,
    ): ChannelKeyDailyRequestAdmission {
        if (limit <= 0) return ChannelKeyDailyRequestAdmission(allowed = false, exhausted = true)
        return suspendTransaction(database) {
            maxAttempts = 1
            queryTimeout = 3
            exec("SET LOCAL statement_timeout = '3s'")
            if (expectedConfigVersion != null) {
                val current = exec(
                    "select 1 from channel_keys where id = ? and config_version = ? and quota_reset_revision = ? for share",
                    listOf(
                        TextColumnType() to channelKeyId,
                        LongColumnType() to expectedConfigVersion,
                        LongColumnType() to resetRevision,
                    ),
                    StatementType.SELECT,
                ) { it.next() } ?: false
                if (!current) {
                    return@suspendTransaction ChannelKeyDailyRequestAdmission(
                        allowed = false,
                        exhausted = false,
                        stale = true,
                    )
                }
            }
            val consumed = exec(
                """
                    insert into channel_key_daily_usage (channel_key_id, reset_revision, period, requests)
                    values (?, ?, ?, 1)
                    on conflict (channel_key_id, reset_revision, period) do update
                    set requests = channel_key_daily_usage.requests + 1
                    where channel_key_daily_usage.requests < ?
                    returning requests
                """.trimIndent(),
                listOf(
                    TextColumnType() to channelKeyId,
                    LongColumnType() to resetRevision,
                    LongColumnType() to period,
                    LongColumnType() to limit,
                ),
                StatementType.SELECT,
            ) { result -> if (result.next()) result.getLong(1) else null }
            if (consumed == null) {
                ChannelKeyDailyRequestAdmission(allowed = false, exhausted = true)
            } else {
                ChannelKeyDailyRequestAdmission(allowed = true, exhausted = consumed >= limit)
            }
        }
    }

    override suspend fun addUsage(
        channelKeyId: String,
        period: Long,
        tokens: Long,
        usdCost: BigDecimal,
        eventId: String?,
        resetRevision: Long,
    ): ChannelKeyDailyUsage? = suspendTransaction(database) {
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
            if (!inserted) return@suspendTransaction usageInTransaction(channelKeyId, period, resetRevision)
            val keyExists = exec(
                "select 1 from channel_keys where id = ? for key share",
                listOf(TextColumnType() to channelKeyId),
            ) { it.next() } ?: false
            if (!keyExists) return@suspendTransaction null
        }
        val args = listOf<Pair<IColumnType<*>, Any?>>(
            TextColumnType() to channelKeyId,
            LongColumnType() to resetRevision,
            LongColumnType() to period,
            LongColumnType() to tokens.coerceAtLeast(0L),
            DecimalColumnType(18, 8) to usdCost,
        )
        exec(
            """
                insert into channel_key_daily_usage (channel_key_id, reset_revision, period, tokens, usd_cost)
                values (?, ?, ?, ?, ?)
                on conflict (channel_key_id, reset_revision, period) do update
                set tokens = channel_key_daily_usage.tokens + excluded.tokens,
                    usd_cost = channel_key_daily_usage.usd_cost + excluded.usd_cost
                returning requests, tokens, usd_cost
            """.trimIndent(),
            args,
            StatementType.SELECT,
        ) { result ->
            if (result.next()) ChannelKeyDailyUsage(result.getLong(1), result.getLong(2), result.getBigDecimal(3)) else null
        }
    }

    override suspend fun hasQuotaReceipt(eventId: String): Boolean = suspendTransaction(database) {
        maxAttempts = 1
        queryTimeout = 3
        exec(
            "select 1 from durable_quota_receipts where event_id = ? limit 1",
            listOf(TextColumnType() to eventId),
            StatementType.SELECT,
        ) { it.next() } ?: false
    }

    private fun usageInTransaction(channelKeyId: String, period: Long, resetRevision: Long): ChannelKeyDailyUsage =
        ChannelKeyDailyUsages.selectAll()
            .where {
                (ChannelKeyDailyUsages.channelKeyId eq channelKeyId) and
                    (ChannelKeyDailyUsages.resetRevision eq resetRevision) and
                    (ChannelKeyDailyUsages.period eq period)
            }
            .singleOrNull()
            ?.let(::toUsage)
            ?: ChannelKeyDailyUsage()

    private fun toUsage(row: ResultRow) = ChannelKeyDailyUsage(
        requests = row[ChannelKeyDailyUsages.requests],
        tokens = row[ChannelKeyDailyUsages.tokens],
        usdCost = row[ChannelKeyDailyUsages.usdCost],
    )
}
