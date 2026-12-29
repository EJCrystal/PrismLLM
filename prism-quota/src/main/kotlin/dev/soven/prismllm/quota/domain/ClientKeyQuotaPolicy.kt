package dev.soven.prismllm.quota.domain

import dev.soven.prismllm.shared.domain.DailyResetSchedule
import dev.soven.prismllm.shared.domain.MAX_DAILY_COST_LIMIT
import java.math.BigDecimal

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
    /** 重置规则代次；规则变更时递增，用于隔离切换前后的账本与结算。 */
    val resetRevision: Long = 0,
) {
    init {
        require(
            dailyUsdLimit == null ||
                (dailyUsdLimit.signum() >= 0 && dailyUsdLimit.scale() <= 8 && dailyUsdLimit < MAX_DAILY_COST_LIMIT),
        ) {
            "每日费用上限必须是非负数字，最多 8 位小数且小于 10000000000"
        }
    }

    val hasDailyLimit: Boolean
        get() = dailyTokens != null || dailyRequestLimit != null || dailyUsdLimit != null
}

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
 * 在缺少用量或计费结果时，至少累计上游已返回的 token，避免费用额度无法约束这种请求。
 */
fun quotaTokensFromUsage(total: Long?, input: Long?, output: Long?): Long =
    (total ?: ((input ?: 0L) + (output ?: 0L))).coerceAtLeast(0L)
