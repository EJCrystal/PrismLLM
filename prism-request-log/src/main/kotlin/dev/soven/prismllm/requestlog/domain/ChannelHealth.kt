package dev.soven.prismllm.requestlog.domain

import dev.soven.prismllm.shared.domain.formatDurationText
import kotlinx.serialization.Serializable

enum class AttemptOutcome { SUCCESS, FAILURE, EXCLUDED }

private val excludedErrors = setOf(
    "client_cancelled", "client_disconnect", "responses_cancelled",
    "protocol_conversion_failed", "protocol_conversion_unsupported",
    "quota_settlement_pending", "key_rate_limit_exceeded", "upstream_key_rate_limit_exceeded",
    "daily_request_quota_exceeded", "daily_token_quota_exceeded", "daily_cost_quota_exceeded",
)

/** 健康度、候选评分与告警共享此口径。按次计费另由实际生成结果决定。 */
fun attemptOutcome(attempt: UpstreamAttemptRecord): AttemptOutcome {
    if (attempt.skipped || attempt.errorCode in excludedErrors) return AttemptOutcome.EXCLUDED
    val status = attempt.upstreamErrorStatusCode ?: attempt.statusCode
    if ((status == 400 || status == 422) && !attempt.retryable) return AttemptOutcome.EXCLUDED
    if (attempt.upstreamErrorCode != null) return AttemptOutcome.FAILURE
    val completedSocket = status == 101 && attempt.forwardingMode == "websocket" &&
        attempt.committed && attempt.upstreamErrorStatusCode == null
    if (status !in 200..299 && !completedSocket) return AttemptOutcome.FAILURE
    return when (attempt.errorCode) {
        null -> AttemptOutcome.SUCCESS
        "responses_incomplete" -> if (attempt.outputLimitReached) AttemptOutcome.EXCLUDED else AttemptOutcome.FAILURE
        else -> AttemptOutcome.FAILURE
    }
}

val healthWindows = linkedMapOf(
    "15m" to 900_000L, "1h" to 3_600_000L, "6h" to 21_600_000L, "24h" to 86_400_000L,
    "7d" to 7 * 86_400_000L, "15d" to 15 * 86_400_000L, "30d" to 30 * 86_400_000L,
)

fun healthBucketWidth(window: String): Long = when (window) {
    "15m" -> 60_000L
    "1h" -> 300_000L
    "6h" -> 900_000L
    "24h" -> 3_600_000L
    "7d" -> 21_600_000L
    else -> 86_400_000L
}

object ChannelHealthThresholds {
    const val MINIMUM_SAMPLES = 20
    const val STALE_AFTER_MS = 3_600_000L
    const val WARNING_ERROR_RATE = 0.05
    const val CRITICAL_ERROR_RATE = 0.20
}

/**
 * 健康度的延迟判定阈值，与冷却策略刻意分开：放宽这里只减少大盘提示，
 * 不会让慢候选继续留在路由池里，故障转移仍按 CooldownPolicy 判定。
 *
 * P50 提示阈值高于 P95 判定阈值时那一档永远不会触发，因此构造期直接拒绝。
 */
data class HealthPolicy(
    /** 首 token P95 超过该值时渠道显示「需关注」。 */
    val slowFirstTokenMs: Long = 30_000,
    /** 首 token P50 超过该值时同样提示「需关注」，比 P95 更早暴露整体偏慢。 */
    val slowP50FirstTokenMs: Long = 10_000,
) {
    init {
        require(slowFirstTokenMs > 0) { "slowFirstTokenMs must be positive" }
        require(slowP50FirstTokenMs > 0) { "slowP50FirstTokenMs must be positive" }
        require(slowP50FirstTokenMs <= slowFirstTokenMs) {
            "slowP50FirstTokenMs must not exceed slowFirstTokenMs"
        }
    }
}

@Serializable
data class HealthMetrics(
    val attempts: Long = 0,
    val successes: Long = 0,
    val failures: Long = 0,
    val excluded: Long = 0,
    val successRate: Double? = null,
    val firstTokenSamples: Long = 0,
    val p50FirstTokenMs: Double? = null,
    val p95FirstTokenMs: Double? = null,
    val p50TotalMs: Double? = null,
    val p95TotalMs: Double? = null,
    val outputTokensPerSecond: Double? = null,
    val throughputSamples: Long = 0,
    val lastSuccessAt: Long? = null,
    val lastFailureAt: Long? = null,
    val lastObservedAt: Long? = null,
    val failureKinds: Map<String, Long> = emptyMap(),
    val outputLimited: Long = 0,
)

@Serializable
data class HealthRequests(
    val requests: Long = 0,
    val successes: Long = 0,
    val successRate: Double? = null,
    val failoverRequests: Long = 0,
    val failoverRate: Double? = null,
    val legacyRequests: Long = 0,
)

/** 渠道当前冷却概览：最早恢复时间、主因和候选计数；仅供管理面展示。 */
data class ChannelCooldownSummary(
    val until: Long? = null,
    val reason: String? = null,
    val coolingCandidates: Int = 0,
    val totalCandidates: Int = 0,
)

@Serializable
data class ChannelHealthSummary(
    val channelId: String,
    val metrics: HealthMetrics = HealthMetrics(),
    val requests: HealthRequests = HealthRequests(),
    val state: String = "UNKNOWN",
    val reason: String = "暂无请求",
    val cooldownUntil: Long? = null,
    val cooldownReason: String? = null,
    val coolingCandidates: Int = 0,
    val totalCandidates: Int = 0,
    val recent: ChannelHealthSnapshot? = null,
    val recentAttempts: List<HealthRecentAttempt> = emptyList(),
)

@Serializable
data class HealthBucket(
    val from: Long, val to: Long, val metrics: HealthMetrics,
    val requests: Long = 0, val failoverRate: Double? = null,
)

@Serializable
data class HealthModelKey(
    val id: String, val name: String, val model: String, val keyId: String?, val metrics: HealthMetrics,
)

@Serializable
data class HealthCooldownEvent(
    val at: Long, val scope: String, val cleared: Boolean,
    val keyName: String? = null, val model: String? = null, val reason: String? = null,
)

@Serializable
data class ChannelHealthSnapshot(
    val from: Long, val to: Long, val metrics: HealthMetrics, val state: String, val reason: String,
)

@Serializable
data class HealthRecentAttempt(
    val logId: Long, val attemptIndex: Int, val createdAt: Long, val outcome: String,
    val statusCode: Int? = null, val errorCode: String? = null, val upstreamModel: String? = null,
    val elapsedMs: Long, val firstTokenMs: Long? = null,
)

@Serializable
data class HealthBreakdown(val id: String, val name: String, val metrics: HealthMetrics)

@Serializable
data class HealthError(val code: String, val count: Long, val lastAt: Long)

@Serializable
data class HealthAvailability(
    val keyId: String, val keyName: String, val model: String, val state: String,
    val reason: String? = null, val until: Long? = null,
    /** 生效的冷却范围：channel / key / candidate；非冷却状态为 null。 */
    val cooldownScope: String? = null,
)

@Serializable
data class ChannelHealthReport(
    val window: String, val from: Long, val to: Long,
    val retentionDays: Int, val indexing: Boolean,
    val minimumSamples: Int = ChannelHealthThresholds.MINIMUM_SAMPLES,
    /** 近 1 小时快照的时效，整体状态使用报告的 [from] 和 [to]。 */
    val staleAfterMs: Long = ChannelHealthThresholds.STALE_AFTER_MS,
    val warningErrorRate: Double = ChannelHealthThresholds.WARNING_ERROR_RATE,
    val criticalErrorRate: Double = ChannelHealthThresholds.CRITICAL_ERROR_RATE,
    val slowFirstTokenMs: Long,
    val slowP50FirstTokenMs: Long,
    val channels: List<ChannelHealthSummary>,
)

@Serializable
data class ChannelHealthDetail(
    val report: ChannelHealthReport, val trend: List<HealthBucket>,
    val byModel: List<HealthBreakdown>, val byProtocol: List<HealthBreakdown>,
    val byKey: List<HealthBreakdown>, val errors: List<HealthError>,
    val availability: List<HealthAvailability>,
    val byModelKey: List<HealthModelKey> = emptyList(),
    val cooldownEvents: List<HealthCooldownEvent> = emptyList(),
)

/**
 * 渠道健康状态的判定顺序：停用 → 无可用凭据 → 窗口内无有效样本 → 成功率与延迟。
 * [windowStart] 与查询的起点一致，默认按近 1 小时判定近期状态和告警。
 *
 * `DISABLED` 是运营者主动停用；`NO_CREDENTIALS` 是渠道仍启用、但支持它的凭据全部不可路由
 * （人工停用、永久停用或尚未到期的临时停用），此时渠道接不到任何请求。
 * [routableCredentials] 为 null 表示调用方没有提供凭据信息，不参与判定。
 */
fun healthState(
    metrics: HealthMetrics,
    enabled: Boolean,
    now: Long,
    health: HealthPolicy,
    routableCredentials: Int? = null,
    windowStart: Long = now - ChannelHealthThresholds.STALE_AFTER_MS,
): Pair<String, String> = when {
    !enabled -> "DISABLED" to "渠道已停用"
    routableCredentials == 0 -> "NO_CREDENTIALS" to "没有可用的上游凭据"
    metrics.attempts == 0L || metrics.lastObservedAt == null || metrics.lastObservedAt < windowStart ->
        "UNKNOWN" to "暂无有效样本"
    metrics.failures.toDouble() / metrics.attempts >= ChannelHealthThresholds.CRITICAL_ERROR_RATE ->
        "CRITICAL" to "上游失败率达到 ${ChannelHealthThresholds.CRITICAL_ERROR_RATE.asPercent()}%"
    metrics.failures.toDouble() / metrics.attempts >= ChannelHealthThresholds.WARNING_ERROR_RATE ->
        "WARNING" to "上游失败率达到 ${ChannelHealthThresholds.WARNING_ERROR_RATE.asPercent()}%"
    metrics.firstTokenSamples >= ChannelHealthThresholds.MINIMUM_SAMPLES && (metrics.p95FirstTokenMs ?: 0.0) > health.slowFirstTokenMs ->
        "WARNING" to "P95 首 token 超过 ${formatDurationText(health.slowFirstTokenMs)} 判定阈值"
    metrics.firstTokenSamples >= ChannelHealthThresholds.MINIMUM_SAMPLES && (metrics.p50FirstTokenMs ?: 0.0) > health.slowP50FirstTokenMs ->
        "WARNING" to "P50 首 token 超过 ${formatDurationText(health.slowP50FirstTokenMs)} 提示阈值"
    else -> "HEALTHY" to "成功率正常"
}

private fun Double.asPercent(): Int = (this * 100).toInt()

/** 健康度概览里单个渠道密钥的只读事实。 */
data class HealthChannelKey(
    val id: String,
    val models: List<String>,
    val routable: Boolean,
)

/** 渠道健康度概览：只含渠道身份、启用状态与凭据可路由性。 */
data class HealthChannelOverview(
    val id: String,
    val enabled: Boolean,
    val keys: List<HealthChannelKey>,

    val routableCredentials: Int = 0,
)

data class HealthChannelSubject(
    val id: String,
    val enabled: Boolean,
    val keyNames: Map<String, String> = emptyMap(),
)

interface ChannelHealthDirectory {
    suspend fun overviews(now: Long): List<HealthChannelOverview>

}
