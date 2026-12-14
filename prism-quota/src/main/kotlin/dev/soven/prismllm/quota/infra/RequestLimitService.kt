package dev.soven.prismllm.quota.infra

import dev.soven.prismllm.quota.domain.ClientKeyQuotaUsage
import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.quota.domain.RequestRateLimitDecision
import dev.soven.prismllm.quota.domain.RequestRateLease
import dev.soven.prismllm.quota.domain.RequestRateLimiter
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.math.BigDecimal

/**
 * 统一请求准入与结算：先应用密钥速率限制，再应用密钥每日额度与并发。
 */
class RequestLimitService(
    private val clientKeyQuotaService: ClientKeyQuotaService,
    private val rateLimiter: RequestRateLimiter = RequestRateLimiter(),
    private val beforeAcquire: suspend (String) -> Unit = {},
) {
    suspend fun acquire(clientKey: ClientKeyRecord): RequestLimitLease {
        beforeAcquire(clientKey.id)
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
        val quotaLease = clientKeyQuotaService.acquire(clientKey)
        return RequestLimitLease(rateLease, quotaLease)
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

    suspend fun clientKeyUsage(clientKeyId: String): ClientKeyQuotaUsage {
        val usage = clientKeyQuotaService.currentUsage(clientKeyId)
        return usage.copy(currentMinuteRequests = rateLimiter.currentKeyUsage(clientKeyId))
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
