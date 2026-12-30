package dev.soven.prismllm.quota.infra

import dev.soven.prismllm.quota.domain.ClientKeyQuotaUsage
import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.quota.domain.MinuteUsageSnapshot
import dev.soven.prismllm.shared.domain.DailyResetSchedule
import dev.soven.prismllm.quota.domain.RequestRateLimitDecision
import dev.soven.prismllm.quota.domain.RequestRateLease
import dev.soven.prismllm.quota.domain.RequestRateLimiter
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.serviceUnavailable
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.math.BigDecimal

/**
 * 统一请求准入与结算：先拒绝超过分钟限额的请求，再应用密钥每日额度与并发。
 * 读取当日用量前先确认已完成请求的结算，避免使用补偿入库前的旧余额准入。
 */
class RequestLimitService(
    private val clientKeyQuotaService: ClientKeyQuotaService,
    private val rateLimiter: RequestRateLimiter = RequestRateLimiter(),
    private val ensureSettled: suspend (String, Long, Long) -> Boolean = { _, _, _ -> true },
) {
    suspend fun acquire(clientKey: ClientKeyRecord): RequestLimitLease {
        val rateLease = when (
            val decision = rateLimiter.acquire(clientKey.id, clientKey.quotas.requestsPerMinute)
        ) {
            is RequestRateLimitDecision.Allowed -> decision.lease
            RequestRateLimitDecision.Denied -> throw GatewayError(
                HttpStatusCode.TooManyRequests,
                "key_rate_limit_exceeded",
                "密钥每分钟请求数已达上限",
                "rate_limit_error",
            )
        }
        try {
            val quotaLease = clientKeyQuotaService.acquire(clientKey) { clientKeyId, resetRevision, period ->
                if (!ensureSettled(clientKeyId, resetRevision, period)) {
                    throw serviceUnavailable(
                        "quota_settlement_pending", "用量结算正在恢复，请稍后重试",
                    )
                }
            }
            return RequestLimitLease(rateLease, quotaLease)
        } catch (cause: Throwable) {
            withContext(NonCancellable) { rateLimiter.release(rateLease) }
            throw cause
        }
    }

    suspend fun settle(
        lease: RequestLimitLease,
        tokens: Long,
        usdCost: BigDecimal,
    ) = withContext(NonCancellable) {
        clientKeyQuotaService.settle(lease.quotaLease, tokens, usdCost)
    }

    suspend fun release(lease: RequestLimitLease) = withContext(NonCancellable) {
        clientKeyQuotaService.release(lease.quotaLease)
    }

    suspend fun minuteUsageSnapshot(): MinuteUsageSnapshot = rateLimiter.snapshot()

    suspend fun clientKeyUsage(
        clientKeyId: String,
        resetSchedule: DailyResetSchedule = DailyResetSchedule(),
        resetRevision: Long = 0,
        snapshot: MinuteUsageSnapshot? = null,
    ): ClientKeyQuotaUsage {
        val usage = clientKeyQuotaService.currentUsage(clientKeyId, resetSchedule, resetRevision, snapshot?.sampledAt)
        val requests = if (snapshot == null) rateLimiter.currentKeyUsage(clientKeyId) else snapshot.requests[clientKeyId] ?: 0
        return usage.copy(currentMinuteRequests = requests)
    }

    /** 当前各调用方密钥的在途请求数快照，仅用于管理面展示。 */
    fun clientKeyOccupancy(): Map<String, Int> = clientKeyQuotaService.activeRequestCounts()
}

data class RequestLimitLease(
    val rateLease: RequestRateLease,
    val quotaLease: QuotaLease,
) {
    val clientKeyId: String get() = quotaLease.clientKeyId
}
