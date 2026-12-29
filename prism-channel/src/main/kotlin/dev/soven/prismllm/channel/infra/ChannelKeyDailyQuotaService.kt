package dev.soven.prismllm.channel.infra

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyDecision
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyQuotaTarget
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyUsage
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyUsageStore
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyWindow
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitReason
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.shared.domain.nextDailyQuotaReset
import java.math.BigDecimal

/**
 * 渠道密钥每日额度准入与结算。
 *
 * 每日请求数在准入时占用并可直接拒绝；每日 token 与 USD 在请求结束后按准入周期结算。
 * 任一每日上限耗尽时调用方通过 [disableKey] 将密钥临时停用至下一次重置。
 */
class ChannelKeyDailyQuotaService(
    private val store: ChannelKeyDailyUsageStore,
    private val loadKey: (suspend (channelId: String, channelKeyId: String) -> ChannelKeyDailyQuotaTarget?)? = null,
    private val disableKey: suspend (ChannelKeyDailyQuotaTarget, Long, String, String) -> Boolean = { _, _, _, _ -> false },
    private val ensureSettled: suspend (String, Long, Long) -> Boolean = { _, _, _ -> true },
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun acquire(key: ChannelKeyRecord): ChannelKeyDailyDecision {
        var currentKey = if (loadKey == null) key else loadKey.invoke(key.channelId, key.id)
            ?: return ChannelKeyDailyDecision.Allowed(null)
        repeat(3) {
            val policy = currentKey.rateLimit
            if (!policy.configured || !policy.hasDailyLimit) return ChannelKeyDailyDecision.Allowed(null)
            val current = now()
            val schedule = policy.resetSchedule
            val resetRevision = policy.resetRevision
            val period = dailyQuotaPeriod(current, schedule)
            if (!ensureSettled(currentKey.id, resetRevision, period)) return ChannelKeyDailyDecision.SettlementPending
            val usage = store.usage(currentKey.id, period, resetRevision)
            val retryAfterMs = (nextDailyQuotaReset(current, schedule) - current).coerceAtLeast(1)
            policy.dailyTokenLimit?.let { limit ->
                if (usage.tokens >= limit) {
                    disable(currentKey, resetRevision, period, current, "daily_token_limit", "每日 token 上限已用完")
                    return ChannelKeyDailyDecision.Denied(ChannelKeyRateLimitReason.DAILY_TOKENS, retryAfterMs)
                }
            }
            policy.dailyUsdLimit?.let { limit ->
                if (usage.usdCost >= limit) {
                    disable(currentKey, resetRevision, period, current, "daily_usd_limit", "每日 USD 上限已用完")
                    return ChannelKeyDailyDecision.Denied(ChannelKeyRateLimitReason.DAILY_USD, retryAfterMs)
                }
            }
            policy.dailyRequestLimit?.let { limit ->
                val admission = store.tryConsumeDailyRequest(
                    currentKey.id,
                    period,
                    limit,
                    resetRevision,
                    expectedConfigVersion = currentKey.configVersion,
                )
                if (admission.stale) {
                    currentKey = loadKey?.invoke(currentKey.channelId, currentKey.id)
                        ?: return ChannelKeyDailyDecision.Allowed(null)
                    return@repeat
                }
                if (!admission.allowed) {
                    disable(currentKey, resetRevision, period, current, "daily_request_limit", "每日请求上限已用完")
                    return ChannelKeyDailyDecision.Denied(ChannelKeyRateLimitReason.DAILY_REQUESTS, retryAfterMs)
                }
                return ChannelKeyDailyDecision.Allowed(
                    ChannelKeyDailyLease(
                        channelId = currentKey.channelId,
                        channelKeyId = currentKey.id,
                        period = period,
                        requestExhausted = admission.exhausted,
                        resetRevision = resetRevision,
                    ),
                )
            }
            return ChannelKeyDailyDecision.Allowed(
                ChannelKeyDailyLease(
                    channelId = currentKey.channelId,
                    channelKeyId = currentKey.id,
                    period = period,
                    requestExhausted = false,
                    resetRevision = resetRevision,
                ),
            )
        }
        return ChannelKeyDailyDecision.Denied(ChannelKeyRateLimitReason.DAILY_REQUESTS, 1_000)
    }

    /** 最后一个请求名额被本请求占用后，在尝试结束后临时停用到下一次重置。 */
    suspend fun disableAfterExhaustion(key: ChannelKeyRecord, lease: ChannelKeyDailyLease) {
        if (!lease.requestExhausted) return
        val current = now()
        val latest = if (loadKey == null) key else loadKey.invoke(key.channelId, key.id) ?: return
        val policy = latest.rateLimit
        if (!policy.configured || !policy.hasDailyLimit || policy.resetRevision != lease.resetRevision) return
        if (dailyQuotaPeriod(current, policy.resetSchedule) != lease.period) return
        val limit = policy.dailyRequestLimit ?: return
        val usage = store.usage(latest.id, lease.period, lease.resetRevision)
        if (usage.requests < limit) return
        disable(latest, lease.resetRevision, lease.period, current, "daily_request_limit", "每日请求上限已用完")
    }

    /** 结算准入周期内的 token 与 USD；达到任一每日上限时临时停用密钥至下一次重置。 */
    suspend fun settle(
        lease: ChannelKeyDailyLease,
        tokens: Long,
        usdCost: BigDecimal,
        eventId: String? = null,
    ) {
        if (tokens <= 0 && usdCost.signum() <= 0) return
        val updated = store.addUsage(
            lease.channelKeyId,
            lease.period,
            tokens,
            usdCost,
            eventId,
            lease.resetRevision,
        ) ?: return
        val key = loadKey?.invoke(lease.channelId, lease.channelKeyId) ?: return
        val policy = key.rateLimit
        if (!policy.configured || policy.resetRevision != lease.resetRevision) return
        val current = now()
        if (policy.dailyTokenLimit?.let { updated.tokens >= it } == true) {
            disable(key, lease.resetRevision, lease.period, current, "daily_token_limit", "每日 token 上限已用完")
        } else if (policy.dailyUsdLimit?.let { updated.usdCost >= it } == true) {
            disable(key, lease.resetRevision, lease.period, current, "daily_usd_limit", "每日 USD 上限已用完")
        }
    }

    suspend fun currentUsage(key: ChannelKeyRecord): ChannelKeyDailyUsage {
        if (!key.rateLimit.hasDailyLimit) return ChannelKeyDailyUsage()
        val period = dailyQuotaPeriod(now(), key.rateLimit.resetSchedule)
        return store.usage(key.id, period, key.rateLimit.resetRevision)
    }

    suspend fun currentUsages(keys: List<ChannelKeyRecord>): Map<String, ChannelKeyDailyUsage> {
        val current = now()
        val targets = keys.filter { it.rateLimit.hasDailyLimit }.associate { key ->
            key.id to ChannelKeyDailyWindow(
                channelKeyId = key.id,
                period = dailyQuotaPeriod(current, key.rateLimit.resetSchedule),
                resetRevision = key.rateLimit.resetRevision,
            )
        }
        if (targets.isEmpty()) return emptyMap()
        val stored = store.usages(targets.values)
        return targets.mapValues { (_, window) -> stored[window] ?: ChannelKeyDailyUsage() }
    }

    private suspend fun disable(
        key: ChannelKeyDailyQuotaTarget,
        resetRevision: Long,
        period: Long,
        current: Long,
        reasonCode: String,
        message: String,
    ) {
        val schedule = key.rateLimit.resetSchedule
        if (key.rateLimit.resetRevision != resetRevision) return
        if (dailyQuotaPeriod(current, schedule) != period) return
        disableKey(key, nextDailyQuotaReset(current, schedule), reasonCode, message)
    }
}
