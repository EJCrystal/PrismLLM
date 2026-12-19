package dev.soven.prismllm.quota.domain

import java.math.BigDecimal
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val RESET_TIME_PATTERN = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
private val RESET_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/**
 * 调用方密钥的每日额度重置规则：按指定时区的本地时刻重置，默认 UTC 00:00。
 */
data class DailyResetSchedule(
    val timezone: ZoneId = ZoneId.of("UTC"),
    val time: LocalTime = LocalTime.MIDNIGHT,
) {
    val timezoneId: String get() = timezone.id
    val timeText: String get() = time.format(RESET_TIME_FORMAT)
}

/**
 * 解析管理面提交的时区与重置时刻；空白或 null 使用默认 UTC 00:00。
 */
fun parseDailyResetSchedule(timezone: String?, time: String?): DailyResetSchedule {
    val zone = timezone?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
        if (raw.length > 64) throw IllegalArgumentException("每日重置时区名称不能超过 64 个字符")
        try {
            ZoneId.of(raw)
        } catch (_: DateTimeException) {
            throw IllegalArgumentException("每日重置时区无效")
        }
    } ?: ZoneId.of("UTC")
    val resetTime = time?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
        if (!RESET_TIME_PATTERN.matches(raw)) {
            throw IllegalArgumentException("每日重置时间必须是 HH:mm 格式")
        }
        LocalTime.parse(raw, RESET_TIME_FORMAT)
    } ?: LocalTime.MIDNIGHT
    return DailyResetSchedule(zone, resetTime)
}

/**
 * 调用方密钥的可选每日额度、每日请求数、每分钟请求数和并发上限。null 表示该维度不设限。
 * 费用额度按 USD 计。
 */
data class ClientKeyQuotaLimits(
    val dailyTokens: Long? = null,
    val dailyUsdLimit: BigDecimal? = null,
    val maxConcurrentRequests: Int? = null,
    val requestsPerMinute: Int? = null,
    val dailyRequestLimit: Long? = null,
    val resetSchedule: DailyResetSchedule = DailyResetSchedule(),
)

/**
 * 按重置周期累计的额度用量。费用按 USD 累计。
 */
data class ClientKeyQuotaUsage(
    val dailyTokens: Long = 0,
    val dailyUsdCost: BigDecimal = BigDecimal.ZERO,
    val concurrentRequests: Int = 0,
    val currentMinuteRequests: Int = 0,
    val dailyRequests: Long = 0,
)

enum class QuotaRejectionReason(val code: String) {
    DAILY_TOKENS("daily_token_quota_exceeded"),
    DAILY_REQUESTS("daily_request_quota_exceeded"),
    DAILY_COST("daily_cost_quota_exceeded"),
    CONCURRENCY("concurrency_limit_exceeded"),
}

data class QuotaCheckResult(
    val allowed: Boolean,
    val reason: QuotaRejectionReason? = null,
    val message: String = "",
)

/**
 * 在请求进入上游前检查已用额度；本轮请求的实际费用在完成后独立结算。
 */
fun checkClientKeyQuota(
    limits: ClientKeyQuotaLimits,
    usage: ClientKeyQuotaUsage,
): QuotaCheckResult {
    limits.dailyTokens?.let { limit ->
        if (usage.dailyTokens >= limit) {
            return QuotaCheckResult(false, QuotaRejectionReason.DAILY_TOKENS, "今日 token 额度已用完")
        }
    }
    limits.dailyRequestLimit?.let { limit ->
        if (usage.dailyRequests >= limit) {
            return QuotaCheckResult(false, QuotaRejectionReason.DAILY_REQUESTS, "今日请求数额度已用完")
        }
    }
    limits.maxConcurrentRequests?.let { limit ->
        if (usage.concurrentRequests >= limit) {
            return QuotaCheckResult(false, QuotaRejectionReason.CONCURRENCY, "并发请求数已达上限")
        }
    }
    limits.dailyUsdLimit?.let { limit ->
        if (limit.signum() >= 0 && usage.dailyUsdCost >= limit) {
            return QuotaCheckResult(
                false,
                QuotaRejectionReason.DAILY_COST,
                "今日 USD 费用额度已用完",
            )
        }
    }
    return QuotaCheckResult(true)
}

/**
 * 每日价格上限校验。金额为非负有限小数，最多保留 8 位。
 */
fun parseDailyCostLimit(value: String?): BigDecimal? {
    if (value == null || value.isBlank()) return null
    val amount = value.trim().toBigDecimalOrNull() ?: throw IllegalArgumentException("每日费用上限必须是数字")
    if (amount.signum() < 0 || amount.scale() > 8) throw IllegalArgumentException("每日费用上限必须是非负数字，最多 8 位小数")
    return amount.stripTrailingZeros()
}

/**
 * 每日额度周期编号：按密钥重置规则算出当前窗口开始日期，取该日期的 epoch day。
 * 默认 UTC 00:00 时与原有 UTC 自然日编号完全一致。
 */
fun dailyQuotaPeriod(
    epochMillis: Long,
    schedule: DailyResetSchedule = DailyResetSchedule(),
): Long {
    val zone = schedule.timezone
    val localDate = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
    val boundary = localDate.atTime(schedule.time).atZone(zone).toInstant().toEpochMilli()
    val startDate = if (epochMillis < boundary) localDate.minusDays(1) else localDate
    return startDate.toEpochDay()
}

/**
 * 在缺少用量或计费结果时，至少累计上游已返回的 token，避免费用额度无法约束这种请求。
 */
fun quotaTokensFromUsage(total: Long?, input: Long?, output: Long?): Long =
    (total ?: ((input ?: 0L) + (output ?: 0L))).coerceAtLeast(0L)
