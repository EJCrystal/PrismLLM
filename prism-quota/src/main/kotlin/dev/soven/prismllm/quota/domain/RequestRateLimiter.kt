package dev.soven.prismllm.quota.domain

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一次分钟窗口限流准入结果。拒绝不消耗窗口名额。 */
sealed interface RequestRateLimitDecision {
    data class Allowed(val lease: RequestRateLease) : RequestRateLimitDecision

    data object Denied : RequestRateLimitDecision
}

/**
 * 按 UTC 固定分钟窗口限制密钥请求数。
 * 状态只在单实例内保存，分钟切换时旧窗口会被清理。
 */
class RequestRateLimiter(
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val keyWindows = mutableMapOf<String, WindowCounter>()
    private var lastPrunedMinute: Long? = null

    suspend fun acquire(clientKeyId: String, requestsPerMinute: Int?): RequestRateLimitDecision = mutex.withLock {
        val minute = currentMinute(now())
        pruneExpiredWindows(minute)
        val keyWindow = keyWindows.getOrPut(clientKeyId) { WindowCounter(minute) }
        if (requestsPerMinute != null && keyWindow.requests >= requestsPerMinute) {
            return@withLock RequestRateLimitDecision.Denied
        }
        keyWindow.requests += 1
        RequestRateLimitDecision.Allowed(RequestRateLease(clientKeyId = clientKeyId, minute = minute))
    }

    /** 归还一次未被使用的窗口名额；跨分钟后不回溯旧窗口。 */
    suspend fun release(lease: RequestRateLease) = mutex.withLock {
        val keyWindow = keyWindows[lease.clientKeyId] ?: return@withLock
        if (keyWindow.minute != lease.minute) return@withLock
        keyWindow.requests = (keyWindow.requests - 1).coerceAtLeast(0)
    }

    suspend fun currentKeyUsage(clientKeyId: String): Int = mutex.withLock {
        val minute = currentMinute(now())
        pruneExpiredWindows(minute)
        keyWindows[clientKeyId]?.requests ?: 0
    }

    /** 在同一临界区读取时间与计数，供密钥列表在跨分钟、跨日时复用。 */
    suspend fun snapshot(): MinuteUsageSnapshot = mutex.withLock {
        val sampledAt = now()
        pruneExpiredWindows(currentMinute(sampledAt))
        MinuteUsageSnapshot(sampledAt, keyWindows.mapValues { it.value.requests })
    }

    private fun pruneExpiredWindows(minute: Long) {
        if (lastPrunedMinute == minute) return
        keyWindows.entries.removeIf { it.value.minute != minute }
        lastPrunedMinute = minute
    }

    private data class WindowCounter(
        val minute: Long,
        var requests: Int = 0,
    )
}

data class RequestRateLease(
    val clientKeyId: String,
    val minute: Long,
)

data class MinuteUsageSnapshot(val sampledAt: Long, val requests: Map<String, Int>)

fun currentMinute(now: Long): Long = now / 60_000L
