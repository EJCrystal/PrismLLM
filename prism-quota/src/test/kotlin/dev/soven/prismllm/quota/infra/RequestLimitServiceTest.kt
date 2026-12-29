package dev.soven.prismllm.quota.infra

import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.quota.domain.ClientKeyQuotaUsage
import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.quota.domain.RequestRateLimiter
import dev.soven.prismllm.shared.error.GatewayError
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RequestLimitServiceTest {
    @Test
    fun `key request limit rejects before quota reservation`() = runBlocking {
        var quotaReads = 0
        val quotaService = quotaService { quotaReads++ }
        val service = RequestLimitService(
            clientKeyQuotaService = quotaService,
            rateLimiter = RequestRateLimiter(now = { 0L }),
        )
        val key = key(
            id = "key-a",
            quotas = ClientKeyQuotaLimits(requestsPerMinute = 1, dailyTokens = 100),
        )

        val lease = service.acquire(key)
        assertEquals(1, quotaReads)
        val rejected = assertFailsWith<GatewayError> { service.acquire(key) }
        assertEquals("key_rate_limit_exceeded", rejected.code)
        // 限流拒绝发生在配额读取之前，不能因拒绝而多读或占用并发。
        assertEquals(1, quotaReads)
        service.release(lease)
        assertEquals(0, quotaService.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `admission without daily limits skips balance reads but still checks pending writes and concurrency`() = runBlocking {
        var reads = 0
        var checks = 0
        val quota = quotaService { reads++ }
        val service = RequestLimitService(quota, ensureSettled = { _, _, _ ->
            checks++
            true
        })
        val key = key("no-daily-limit", ClientKeyQuotaLimits(maxConcurrentRequests = 1))
        val lease = service.acquire(key)
        val denied = assertFailsWith<GatewayError> { service.acquire(key) }
        assertEquals("concurrency_limit_exceeded", denied.code)
        assertEquals(2, checks)
        assertEquals(0, reads)

        service.settle(lease, 7, BigDecimal("0.25"))
        assertEquals(ClientKeyQuotaUsage(7, BigDecimal("0.25")), quota.currentUsage(key.id))
        assertEquals(1, reads)
    }

    @Test
    fun `failed daily balance read releases the minute slot and leaves concurrency free`() = runBlocking {
        var failRead = true
        val quota = quotaService { if (failRead) error("ledger unavailable") }
        val service = RequestLimitService(quota, rateLimiter = RequestRateLimiter(now = { 0L }))
        val key = key("daily-balance", ClientKeyQuotaLimits(requestsPerMinute = 1, dailyTokens = 5))

        assertFailsWith<IllegalStateException> { service.acquire(key) }
        assertEquals(emptyMap(), quota.activeRequestCounts())
        failRead = false
        service.release(service.acquire(key))
    }

    @Test
    fun `daily request rejection releases the minute slot`() = runBlocking {
        val quota = ClientKeyQuotaService(
            usageReader = { _, _, _ -> ClientKeyQuotaUsage() },
            usageWriter = { _, _, _, _, _ -> },
            consumeDailyRequest = { _, _, _, _ -> false },
        )
        val service = RequestLimitService(
            clientKeyQuotaService = quota,
            rateLimiter = RequestRateLimiter(now = { 0L }),
        )
        val key = key(
            id = "key-daily",
            quotas = ClientKeyQuotaLimits(requestsPerMinute = 1, dailyRequestLimit = 1),
        )

        val first = assertFailsWith<GatewayError> { service.acquire(key) }
        val second = assertFailsWith<GatewayError> { service.acquire(key) }

        assertEquals("daily_request_quota_exceeded", first.code)
        assertEquals("daily_request_quota_exceeded", second.code)
        assertEquals(0, quota.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `rate limit rejection skips settlement recovery`() = runBlocking {
        var pending = false
        var recoveries = 0
        val service = RequestLimitService(
            clientKeyQuotaService = quotaService(),
            rateLimiter = RequestRateLimiter(now = { 0L }),
            ensureSettled = { _, _, _ ->
                if (pending) recoveries++
                !pending
            },
        )
        val key = key(id = "key-b", quotas = ClientKeyQuotaLimits(requestsPerMinute = 1))

        val lease = service.acquire(key)
        assertEquals(0, recoveries)
        pending = true
        val rejected = assertFailsWith<GatewayError> { service.acquire(key) }
        assertEquals("key_rate_limit_exceeded", rejected.code)
        // 已超出分钟限额的请求不应先触发补偿回放或返回结算等待。
        assertEquals(0, recoveries)
        service.release(lease)
    }

    @Test
    fun `pending settlement is settled before the next admission`() = runBlocking {
        var recoveries = 0
        val service = RequestLimitService(
            clientKeyQuotaService = quotaService { assertEquals(1, recoveries) },
            rateLimiter = RequestRateLimiter(now = { 0L }),
            ensureSettled = { clientKeyId, _, period ->
                assertEquals("key-c", clientKeyId)
                assertEquals(0L, period)
                recoveries++
                true
            },
        )
        val key = key(id = "key-c", quotas = ClientKeyQuotaLimits(dailyUsdLimit = BigDecimal.ONE))

        val lease = service.acquire(key)
        assertEquals(1, recoveries)
        service.release(lease)
    }

    @Test
    fun `settlement completing during a usage read cannot admit on the stale balance`() = runBlocking {
        var pending = true
        val quota = ClientKeyQuotaService(
            usageReader = { _, _, _ ->
                val tokens = if (pending) 0L else 5L
                pending = false
                ClientKeyQuotaUsage(dailyTokens = tokens)
            },
            usageWriter = { _, _, _, _, _ -> },
        )
        val service = RequestLimitService(
            clientKeyQuotaService = quota,
            ensureSettled = { _, _, _ ->
                pending = false
                true
            },
        )
        val client = key("quota-race", ClientKeyQuotaLimits(dailyTokens = 5))

        val error = assertFailsWith<GatewayError> { service.acquire(client) }
        assertEquals("daily_token_quota_exceeded", error.code)
        assertEquals(emptyMap(), quota.activeRequestCounts())
    }

    @Test
    fun `unresolved settlement still returns quota pending and releases the rate slot`() = runBlocking {
        var pending = true
        var recoveries = 0
        val service = RequestLimitService(
            clientKeyQuotaService = quotaService(),
            rateLimiter = RequestRateLimiter(now = { 0L }),
            ensureSettled = { _, _, _ ->
                if (pending) recoveries++
                !pending
            },
        )
        val key = key(id = "key-d", quotas = ClientKeyQuotaLimits(requestsPerMinute = 1))

        val error = assertFailsWith<GatewayError> { service.acquire(key) }
        assertEquals("quota_settlement_pending", error.code)
        assertEquals(503, error.status.value)
        assertEquals(1, recoveries)
        pending = false
        val lease = service.acquire(key)
        service.release(lease)
    }

    @Test
    fun `release frees concurrency from a cancelled coroutine context`() = runBlocking {
        val quotaService = quotaService()
        val service = RequestLimitService(clientKeyQuotaService = quotaService)
        val key = key(id = "key-a", quotas = ClientKeyQuotaLimits(maxConcurrentRequests = 1))

        val lease = service.acquire(key)
        assertEquals(1, quotaService.currentUsage(key.id).concurrentRequests)

        // 模拟客户端断开：协程已进入执行后才取消，finally 里的 release 仍必须释放并发名额。
        // started 信号保证协程确已启动并挂起在 awaitCancellation，否则未启动即取消时
        // finally 不会执行，测试会退化为竞态（CI 曾因此失败：expected 0 but was 1）。
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job())
        val job = scope.launch {
            try {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            } finally {
                service.release(lease)
            }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(0, quotaService.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `settle and release free the key concurrency`() = runBlocking {
        val quotaService = quotaService()
        val service = RequestLimitService(clientKeyQuotaService = quotaService)
        val key = key(id = "key-a")

        val lease = service.acquire(key)
        assertEquals(1, quotaService.currentUsage(key.id).concurrentRequests)
        service.settle(lease, tokens = 10L, usdCost = BigDecimal("0.01"))
        assertEquals(0, quotaService.currentUsage(key.id).concurrentRequests)

        val second = service.acquire(key)
        assertEquals(1, quotaService.currentUsage(key.id).concurrentRequests)
        service.release(second)
        assertEquals(0, quotaService.currentUsage(key.id).concurrentRequests)
    }
}

private fun quotaService(onRead: () -> Unit = {}): ClientKeyQuotaService {
    val usage = mutableMapOf<String, ClientKeyQuotaUsage>()
    return ClientKeyQuotaService(
        usageReader = { id, _, _ ->
            onRead()
            usage[id] ?: ClientKeyQuotaUsage()
        },
        usageWriter = { id, _, _, tokens, usdCost ->
            val previous = usage[id] ?: ClientKeyQuotaUsage()
            usage[id] = ClientKeyQuotaUsage(
                dailyTokens = previous.dailyTokens + tokens,
                dailyUsdCost = previous.dailyUsdCost + usdCost,
            )
        },
        now = { 0L },
    )
}

private fun key(id: String, quotas: ClientKeyQuotaLimits = ClientKeyQuotaLimits()) = ClientKeyRecord(
    id = id,
    name = id,
    keyHash = "hash-$id",
    keyPrefix = "sk-gw-test",
    enabled = true,
    expiresAt = null,
    quotas = quotas,
    createdAt = 0,
    rotatedAt = null,
    revokedAt = null,
)
