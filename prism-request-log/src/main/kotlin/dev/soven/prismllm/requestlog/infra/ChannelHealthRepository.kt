package dev.soven.prismllm.requestlog.infra

import dev.soven.prismllm.requestlog.domain.ChannelCooldownSummary
import dev.soven.prismllm.requestlog.domain.ChannelHealthDetail
import dev.soven.prismllm.requestlog.domain.ChannelHealthDirectory
import dev.soven.prismllm.requestlog.domain.ChannelHealthReport
import dev.soven.prismllm.requestlog.domain.ChannelHealthSummary
import dev.soven.prismllm.requestlog.domain.ChannelHealthSnapshot
import dev.soven.prismllm.requestlog.domain.ChannelHealthThresholds
import dev.soven.prismllm.requestlog.domain.HealthAvailability
import dev.soven.prismllm.requestlog.domain.HealthBreakdown
import dev.soven.prismllm.requestlog.domain.HealthBucket
import dev.soven.prismllm.requestlog.domain.HealthChannelOverview
import dev.soven.prismllm.requestlog.domain.HealthChannelSubject
import dev.soven.prismllm.requestlog.domain.HealthError
import dev.soven.prismllm.requestlog.domain.HealthModelKey
import dev.soven.prismllm.requestlog.domain.healthBucketWidth
import dev.soven.prismllm.requestlog.domain.HealthPolicy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import dev.soven.prismllm.requestlog.domain.HealthMetrics
import dev.soven.prismllm.requestlog.domain.HealthRequests
import dev.soven.prismllm.requestlog.domain.HealthRecentAttempt
import dev.soven.prismllm.requestlog.domain.healthState
import dev.soven.prismllm.requestlog.domain.healthWindows
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelSuspendTransaction
import java.sql.Connection
import java.sql.ResultSet

class ChannelHealthRepository(
    private val database: Database,
    private val healthPolicy: HealthPolicy,
    private val directory: ChannelHealthDirectory,
) {
    /** 保证窗口、近期快照与明细读取同一批已提交的尝试，避免补写或清理穿插查询。 */
    private suspend fun <T> readSnapshot(block: suspend JdbcTransaction.() -> T): T =
        inTopLevelSuspendTransaction(
            db = database,
            transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ,
            readOnly = true,
            statement = block,
        )

    /** 渠道概览由应用层目录实现提供，日志模块只负责报表与详情查询。 */
    suspend fun listHealthChannelOverviews(now: Long = System.currentTimeMillis()): List<HealthChannelOverview> =
        directory.overviews(now)

    /**
     * [channels] 为渠道 id 与启用状态的映射；[routableCredentials] 提供每个渠道当前可路由的
     * 凭据数，缺省时不参与「无可用凭据」判定，现有调用方与测试可继续只传启用状态。
     */
    suspend fun report(
        window: String,
        channels: Map<String, Boolean>,
        retentionDays: Int,
        now: Long = System.currentTimeMillis(),
        cooldowns: Map<String, ChannelCooldownSummary> = emptyMap(),
        routableCredentials: Map<String, Int> = emptyMap(),
    ): ChannelHealthReport =
        readSnapshot {
            buildReport(window, channels, retentionDays, now, cooldowns = cooldowns, routableCredentials = routableCredentials)
        }

    private data class CachedOverview(
        val enabled: Map<String, Boolean>,
        val credentials: Map<String, Int>,
        val report: ChannelHealthReport,
    )

    private val overviewLock = Mutex()
    private var overview: CachedOverview? = null

    /** 仅列表使用。只缓存一份 24h 统计，凭据变化、索引未完成和手动刷新均重新查询。 */
    suspend fun compactOverview(
        channels: Map<String, Boolean>,
        retentionDays: Int,
        routableCredentials: Map<String, Int>,
        refresh: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): ChannelHealthReport = overviewLock.withLock {
        val cached = overview
        if (!refresh && cached != null && now - cached.report.to in 0L until 5_000L &&
            cached.enabled == channels && cached.credentials == routableCredentials && cached.report.retentionDays == retentionDays
        ) return@withLock cached.report

        val report = readSnapshot {
            buildReport("24h", channels, retentionDays, now, routableCredentials = routableCredentials, compact = true)
        }
        overview = if (report.indexing) null else CachedOverview(channels.toMap(), routableCredentials.toMap(), report)
        report
    }

    /** 告警只读取最近一小时的聚合，不加载图表、明细及长窗口统计。 */
    suspend fun recentHealth(now: Long = System.currentTimeMillis()): List<ChannelHealthSummary> {
        val channels = directory.overviews(now)
        return readSnapshot {
            val from = now - ChannelHealthThresholds.STALE_AFTER_MS
            val observations = groups(from, now, null, "channel_id")
            val pending = exec(
                "select channel_id, attempts_json from request_logs where not health_indexed and created_at >= ? and created_at < ?",
                args(from, now),
            ) { rs ->
                buildSet {
                    while (rs.next()) {
                        rs.getString("channel_id")?.let(::add)
                        UpstreamAttemptCodec.decode(rs.getString("attempts_json"))
                            .filterNot { it.skipped }.mapNotNull { it.channelId }.forEach(::add)
                    }
                }
            }.orEmpty()
            channels.map { channel ->
                val metrics = observations[channel.id] ?: HealthMetrics()
                val (state, reason) = healthState(metrics, channel.enabled, now, healthPolicy, channel.routableCredentials)
                val indexing = channel.id in pending && state !in setOf("DISABLED", "NO_CREDENTIALS")
                ChannelHealthSummary(
                    channelId = channel.id,
                    metrics = metrics,
                    state = if (indexing) "UNKNOWN" else state,
                    reason = if (indexing) "历史数据补齐中" else reason,
                )
            }
        }
    }

    suspend fun detail(
        window: String,
        channel: HealthChannelSubject,
        retentionDays: Int,
        availability: List<HealthAvailability>,
        now: Long = System.currentTimeMillis(),
        cooldown: ChannelCooldownSummary? = null,
        routableCredentials: Int? = null,
    ): ChannelHealthDetail {
        return readSnapshot {
            val report = buildReport(
                window, mapOf(channel.id to channel.enabled), retentionDays, now, channel.id,
                cooldowns = cooldown?.let { mapOf(channel.id to it) } ?: emptyMap(),
                routableCredentials = routableCredentials?.let { mapOf(channel.id to it) } ?: emptyMap(),
            )
            val width = healthBucketWidth(window)
            val bucket = "((created_at - ${report.from}) / $width)::text"
            val metrics = groups(report.from, now, channel.id, bucket)
            val traffic = exec("""
                select b, count(*) as requests, count(*) filter(where l.upstream_attempts > 1) as retries
                from (
                    select distinct $bucket as b, log_id from request_attempts
                    where created_at >= ? and created_at < ? and channel_id = ? and outcome <> 'EXCLUDED'
                ) a join request_logs l on l.id = a.log_id group by b
            """.trimIndent(), args(report.from, now, channel.id)) { rs ->
                buildMap {
                    while (rs.next()) put(rs.getString("b"), rs.getLong("requests") to rs.getLong("retries"))
                }
            }.orEmpty()
            val trend = generateSequence(report.from) { it + width }.takeWhile { it < now }.map { from ->
                val index = ((from - report.from) / width).toString()
                val (count, retries) = traffic[index] ?: (0L to 0L)
                HealthBucket(from, minOf(from + width, now), metrics[index] ?: HealthMetrics(), count, ratio(retries, count))
            }.toList()
            val pairs = groups(report.from, now, channel.id, "json_build_array(upstream_model, channel_key_id)::text")
                .map { (id, stats) ->
                    val pair = Json.parseToJsonElement(id).jsonArray
                    val model = pair[0].jsonPrimitive.contentOrNull ?: "未知模型"
                    val key = pair[1].jsonPrimitive.contentOrNull
                    val name = key?.let { channel.keyNames[it] ?: it } ?: "未知密钥"
                    HealthModelKey(id, name, model, key, stats)
                }.sortedWith(compareByDescending<HealthModelKey> { it.metrics.failures }.thenByDescending { it.metrics.attempts })
            fun breakdown(column: String, names: Map<String, String> = emptyMap()): List<HealthBreakdown> =
                groups(report.from, now, channel.id, column).map { (id, metrics) ->
                    HealthBreakdown(id, names[id] ?: id, metrics)
                }.sortedWith(compareByDescending<HealthBreakdown> { it.metrics.attempts }.thenBy { it.id })
            val errors = exec("""
                select coalesce(error_code, 'HTTP ' || status_code::text, 'unknown') as code, count(*) as n, max(created_at) as last_at
                from request_attempts where created_at >= ? and created_at < ? and channel_id = ? and outcome = 'FAILURE'
                group by code order by n desc, code limit 10
            """.trimIndent(), args(report.from, now, channel.id)) { rs ->
                buildList { while (rs.next()) add(HealthError(rs.getString("code"), rs.getLong("n"), rs.getLong("last_at"))) }
            }.orEmpty()
            ChannelHealthDetail(
                report, trend, breakdown("coalesce(upstream_model, '未知模型')"),
                breakdown("coalesce(upstream_protocol, '未知协议')"),
                breakdown(
                    "coalesce(channel_key_id, '未知密钥')",
                    channel.keyNames,
                ), errors, availability, byModelKey = pairs,
            )
        }
    }

    private fun JdbcTransaction.buildReport(
        window: String,
        channels: Map<String, Boolean>,
        retentionDays: Int,
        now: Long,
        channelId: String? = null,
        cooldowns: Map<String, ChannelCooldownSummary> = emptyMap(),
        routableCredentials: Map<String, Int> = emptyMap(),
        compact: Boolean = false,
    ): ChannelHealthReport {
        val from = now - healthWindows.getValue(window)
        val observations = groups(from, now, channelId, "channel_id", compact)
        val recentFrom = now - ChannelHealthThresholds.STALE_AFTER_MS
        val recentObservations = if (from == recentFrom) observations else groups(recentFrom, now, channelId, "channel_id", compact)
        val recentAttempts = recentAttempts(maxOf(from, now - 86_400_000L), now, channels.keys)
        val recentPendingChannels = mutableSetOf<String>()
        val pendingChannels = exec(
            "select channel_id, attempts_json, created_at from request_logs where not health_indexed and created_at >= ? and created_at < ?",
            args(minOf(from, recentFrom), now),
        ) { rs ->
            buildSet {
                while (rs.next()) {
                    val affected = buildSet {
                        rs.getString("channel_id")?.let(::add)
                        UpstreamAttemptCodec.decode(rs.getString("attempts_json"))
                            .filterNot { it.skipped }.mapNotNull { it.channelId }.forEach(::add)
                    }.filter { channelId == null || it == channelId }
                    if (rs.getLong("created_at") >= from) addAll(affected)
                    if (rs.getLong("created_at") >= recentFrom) recentPendingChannels.addAll(affected)
                }
            }
        }.orEmpty()
        val pending = pendingChannels.isNotEmpty()
        val requests = if (compact) emptyMap() else requests(from, now, channelId)
        val legacy = if (compact) emptyMap() else exec("""
            select channel_id, count(*) as n from request_logs
            where created_at >= ? and created_at < ? and health_indexed and channel_id is not null
              and (upstream_attempts is null or upstream_attempts > 0)
              and not exists(select 1 from request_attempts a where a.log_id = request_logs.id)
              ${if (channelId != null) "and channel_id = ?" else ""}
            group by channel_id
        """.trimIndent(), args(from, now, channelId)) { rs ->
            buildMap { while (rs.next()) put(rs.getString("channel_id"), rs.getLong("n")) }
        }.orEmpty()
        return ChannelHealthReport(
            window, from, now, retentionDays, pending,
            slowFirstTokenMs = healthPolicy.slowFirstTokenMs,
            slowP50FirstTokenMs = healthPolicy.slowP50FirstTokenMs,
            channels = channels.map { (id, enabled) ->
                val metrics = observations[id] ?: HealthMetrics()
                val (state, reason) = healthState(metrics, enabled, now, healthPolicy, routableCredentials[id], windowStart = from)
                val cooldown = cooldowns[id]
                // 无可用凭据是比「历史数据补齐中」更确定的事实，不能被索引进度覆盖。
                val pendingApplies = pendingChannels.contains(id) && enabled && state != "NO_CREDENTIALS"
                val recentMetrics = recentObservations[id] ?: HealthMetrics()
                val (recentState, recentReason) = healthState(recentMetrics, enabled, now, healthPolicy, routableCredentials[id])
                val recentPending = recentPendingChannels.contains(id) && enabled && recentState != "NO_CREDENTIALS"
                ChannelHealthSummary(
                    id, metrics, (requests[id] ?: HealthRequests()).copy(legacyRequests = legacy[id] ?: 0),
                    if (pendingApplies) "UNKNOWN" else state,
                    if (pendingApplies) "历史数据补齐中" else reason,
                    cooldownUntil = cooldown?.until,
                    cooldownReason = cooldown?.reason,
                    coolingCandidates = cooldown?.coolingCandidates ?: 0,
                    totalCandidates = cooldown?.totalCandidates ?: 0,
                    recent = ChannelHealthSnapshot(
                        recentFrom, now, recentMetrics,
                        if (recentPending) "UNKNOWN" else recentState,
                        if (recentPending) "历史数据补齐中" else recentReason,
                    ),
                    recentAttempts = recentAttempts[id].orEmpty(),
                )
            },
        )
    }

    private fun JdbcTransaction.requests(from: Long, to: Long, channelId: String?): Map<String, HealthRequests> = exec("""
        select i.channel_id, count(*) as requests,
          count(*) filter (where l.status_code between 200 and 299 and l.error_code is null and l.failure_stage is null) as successes,
          count(*) filter (where l.upstream_attempts > 1) as failovers
        from (
            select distinct channel_id, log_id from request_attempts
            where created_at >= ? and created_at < ? and outcome <> 'EXCLUDED' ${if (channelId != null) "and channel_id = ?" else ""}
        ) i join request_logs l on l.id = i.log_id group by i.channel_id
    """.trimIndent(), args(from, to, channelId)) { rs ->
        buildMap { while (rs.next()) {
            val count = rs.getLong("requests")
            val successes = rs.getLong("successes")
            val failovers = rs.getLong("failovers")
            put(rs.getString("channel_id"), HealthRequests(count, successes, ratio(successes, count), failovers, ratio(failovers, count)))
        } }
    }.orEmpty()

    // 旧索引只在末次尝试写入整笔输出量，只有序号为 1 的非空值能够确定归属。
    private val throughputSample = """
        outcome = 'SUCCESS' and stream and output_tokens > 0 and (attempt_index = 1 or output_tokens_per_attempt)
        and first_token_ms is not null and elapsed_ms > first_token_ms
    """.trimIndent()

    private val detailedPercentiles = """
          percentile_cont(0.5) within group(order by elapsed_ms) filter(where outcome = 'SUCCESS') as total_p50,
          percentile_cont(0.95) within group(order by elapsed_ms) filter(where outcome = 'SUCCESS') as total_p95,
          count(*) filter(where $throughputSample) as tps_samples,
          percentile_cont(0.5) within group(order by output_tokens * 1000.0 / nullif(elapsed_ms - first_token_ms, 0))
            filter(where $throughputSample) as tps,
    """.trimIndent()

    /** Expressions are internal constants, all external filters are bound parameters. */
    private fun JdbcTransaction.groups(
        from: Long, to: Long, channelId: String?, dimension: String, compact: Boolean = false,
    ): Map<String, HealthMetrics> = exec("""
        select $dimension as dimension,
          count(*) filter(where outcome <> 'EXCLUDED') as attempts,
          count(*) filter(where outcome = 'SUCCESS') as successes,
          count(*) filter(where outcome = 'FAILURE') as failures,
          count(*) filter(where outcome = 'EXCLUDED') as excluded,
          count(*) filter(where outcome = 'EXCLUDED' and error_code = 'responses_incomplete') as limited_output,
          count(*) filter(where failure_kind = 'limited') as limited,
          count(*) filter(where failure_kind = 'auth') as auth,
          count(*) filter(where failure_kind = 'timeout') as timeout,
          count(*) filter(where failure_kind = 'server') as server,
          count(*) filter(where failure_kind = 'incomplete') as incomplete,
          count(*) filter(where outcome = 'SUCCESS' and stream and first_token_ms is not null) as ttft_samples,
          percentile_cont(0.5) within group(order by first_token_ms) filter(where outcome = 'SUCCESS' and stream) as ttft_p50,
          percentile_cont(0.95) within group(order by first_token_ms) filter(where outcome = 'SUCCESS' and stream) as ttft_p95,
          ${if (compact) "" else detailedPercentiles}
          max(created_at) filter(where outcome = 'SUCCESS') as last_success,
          max(created_at) filter(where outcome = 'FAILURE') as last_failure,
          max(created_at) filter(where outcome <> 'EXCLUDED') as last_observed
        from (
            select *, case
              when outcome <> 'FAILURE' then null
              when status_code = 429 or error_code in ('rate_limit_exceeded','rate_limit','rate_limit_error') then 'limited'
              when status_code in (401,403) then 'auth'
              when status_code in (408,504) or error_code = 'upstream_timeout' then 'timeout'
              when error_code = 'responses_incomplete' then 'incomplete'
              when status_code >= 500 or error_code in ('upstream_unreachable','stream_interrupted','upstream_empty_stream') then 'server'
              else 'other' end as failure_kind
            from request_attempts where created_at >= ? and created_at < ? ${if (channelId != null) "and channel_id = ?" else ""}
        ) attempts_by_cause
        group by dimension
    """.trimIndent(), args(from, to, channelId)) { rs ->
        buildMap { while (rs.next()) {
            val count = rs.getLong("attempts")
            val successes = rs.getLong("successes")
            put(rs.getString("dimension"), HealthMetrics(
                attempts = count, successes = successes, failures = rs.getLong("failures"), excluded = rs.getLong("excluded"),
                outputLimited = rs.getLong("limited_output"),
                failureKinds = buildMap {
                    var other = rs.getLong("failures")
                    for (kind in listOf("limited", "auth", "timeout", "server", "incomplete")) {
                        val total = rs.getLong(kind)
                        if (total > 0) put(kind, total)
                        other -= total
                    }
                    if (other > 0) put("other", other)
                },
                successRate = ratio(successes, count), firstTokenSamples = rs.getLong("ttft_samples"),
                p50FirstTokenMs = rs.nullDouble("ttft_p50"), p95FirstTokenMs = rs.nullDouble("ttft_p95"),
                p50TotalMs = if (compact) null else rs.nullDouble("total_p50"),
                p95TotalMs = if (compact) null else rs.nullDouble("total_p95"),
                outputTokensPerSecond = if (compact) null else rs.nullDouble("tps"),
                throughputSamples = if (compact) 0L else rs.getLong("tps_samples"),
                lastSuccessAt = rs.nullLong("last_success"), lastFailureAt = rs.nullLong("last_failure"), lastObservedAt = rs.nullLong("last_observed"),
            ))
        } }
    }.orEmpty()

    /** 从各渠道的时间索引取最近 30 条，避免为全部历史尝试排序。 */
    private fun JdbcTransaction.recentAttempts(
        from: Long, to: Long, channelIds: Set<String>,
    ): Map<String, List<HealthRecentAttempt>> {
        val result = mutableMapOf<String, MutableList<HealthRecentAttempt>>()
        for (ids in channelIds.chunked(500)) {
            val values = ids.joinToString(",") { "(?::text)" }
            val params = ids.map { TextColumnType() to it } + args(from, to)
            exec("""
                select a.* from (values $values) channels(id)
                cross join lateral (
                    select channel_id, log_id, attempt_index, created_at, outcome, status_code, error_code,
                           upstream_model, elapsed_ms, first_token_ms
                    from request_attempts
                    where channel_id = channels.id and created_at >= ? and created_at < ? and outcome <> 'EXCLUDED'
                    order by created_at desc, log_id desc, attempt_index desc limit 30
                ) a order by channel_id, created_at, log_id, attempt_index
            """.trimIndent(), params) { rs ->
                while (rs.next()) {
                    result.getOrPut(rs.getString("channel_id")) { mutableListOf() }.add(HealthRecentAttempt(
                        logId = rs.getLong("log_id"), attemptIndex = rs.getInt("attempt_index"),
                        createdAt = rs.getLong("created_at"), outcome = rs.getString("outcome"),
                        statusCode = rs.nullLong("status_code")?.toInt(), errorCode = rs.getString("error_code"),
                        upstreamModel = rs.getString("upstream_model"), elapsedMs = rs.getLong("elapsed_ms"),
                        firstTokenMs = rs.nullLong("first_token_ms"),
                    ))
                }
            }
        }
        return result
    }

    private fun args(from: Long, to: Long, channelId: String? = null) =
        listOf(LongColumnType() to from, LongColumnType() to to) +
            if (channelId != null) listOf(TextColumnType() to channelId) else emptyList()

    private fun ratio(numerator: Long, denominator: Long): Double? = if (denominator > 0) numerator.toDouble() / denominator else null
    private fun ResultSet.nullDouble(column: String): Double? = getDouble(column).let { if (wasNull()) null else it }
    private fun ResultSet.nullLong(column: String): Long? = getLong(column).let { if (wasNull()) null else it }
}
