package dev.soven.prismllm.channel.domain.key

import java.math.BigDecimal

/** 渠道密钥在单个每日周期内累计的准入请求数、token 与 USD 费用。 */
data class ChannelKeyDailyUsage(
    val requests: Long = 0,
    val tokens: Long = 0,
    val usdCost: BigDecimal = BigDecimal.ZERO,
)

/** 单次每日请求名额占用结果；[exhausted] 表示本次占用后已达到上限。 */
data class ChannelKeyDailyRequestAdmission(
    val allowed: Boolean,
    val exhausted: Boolean,
)

/** 渠道密钥每日额度的结算凭证；请求结束后的 token 与 USD 用量归属准入时固定的周期。 */
data class ChannelKeyDailyLease(
    val channelId: String,
    val channelKeyId: String,
    val period: Long,
    val requestExhausted: Boolean = false,
)

sealed interface ChannelKeyDailyDecision {
    data class Allowed(val lease: ChannelKeyDailyLease?) : ChannelKeyDailyDecision

    data class Denied(
        val reason: ChannelKeyRateLimitReason,
        val retryAfterMs: Long,
    ) : ChannelKeyDailyDecision

    /** 该密钥当前周期的待结算用量尚无法补齐；跳过候选，避免按旧余额放行。 */
    data object SettlementPending : ChannelKeyDailyDecision
}

/** 渠道密钥每日额度账本的持久化端口。 */
interface ChannelKeyDailyUsageStore {
    suspend fun usage(channelKeyId: String, period: Long): ChannelKeyDailyUsage

    suspend fun usages(targets: Map<String, Long>): Map<Pair<String, Long>, ChannelKeyDailyUsage>

    suspend fun tryConsumeDailyRequest(channelKeyId: String, period: Long, limit: Long): ChannelKeyDailyRequestAdmission

    /** 累计 token 与 USD；重复的 [eventId] 不重复累加，仍返回当前周期用量。 */
    suspend fun addUsage(
        channelKeyId: String,
        period: Long,
        tokens: Long,
        usdCost: BigDecimal,
        eventId: String? = null,
    ): ChannelKeyDailyUsage?

    suspend fun hasQuotaReceipt(eventId: String): Boolean
}
