package dev.soven.prismllm.quota.infra

import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.quota.domain.ClientKeyQuotaUsage
import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import dev.soven.prismllm.shared.error.GatewayError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ClientKeyQuotaServiceTest {
    @Test
    fun `releases concurrency after success`() = runBlocking {
        val service = InMemoryUsageRepository().service()
        val key = key(ClientKeyQuotaLimits(maxConcurrentRequests = 1))

        val lease = service.acquire(key)
        service.settle(lease, tokens = 7, usdCost = BigDecimal("0.25"))

        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
        assertEquals(7, service.currentUsage(key.id).dailyTokens)
    }

    @Test
    fun `releases concurrency after failure without usage`() = runBlocking {
        val service = InMemoryUsageRepository().service()
        val key = key(ClientKeyQuotaLimits(maxConcurrentRequests = 1))

        val lease = service.acquire(key)
        service.settle(lease, tokens = 0, usdCost = BigDecimal.ZERO)

        service.acquire(key)
        assertEquals(1, service.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `rejects second request while first request is active`() = runBlocking {
        val service = InMemoryUsageRepository().service()
        val key = key(ClientKeyQuotaLimits(maxConcurrentRequests = 1))
        val first = service.acquire(key)

        val error = assertFailsWith<GatewayError> { service.acquire(key) }

        assertEquals(429, error.status.value)
        assertEquals("concurrency_limit_exceeded", error.code)
        service.release(first)
    }

    @Test
    fun `allows concurrent acquisitions up to limit`() = runBlocking {
        val service = InMemoryUsageRepository().service()
        val key = key(ClientKeyQuotaLimits(maxConcurrentRequests = 2))
        val gate = CompletableDeferred<Unit>()

        val leases = listOf(
            async { gate.await(); service.acquire(key) },
            async { gate.await(); service.acquire(key) },
        )
        gate.complete(Unit)
        leases.awaitAll().forEach(service::release)

        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `checks persisted tokens and costs on next acquisition`() = runBlocking {
        val storage = InMemoryUsageRepository()
        val service = storage.service()
        val key = key(ClientKeyQuotaLimits(dailyTokens = 5, dailyUsdLimit = BigDecimal("1")))

        val lease = service.acquire(key)
        service.settle(lease, tokens = 5, usdCost = BigDecimal("1"))

        val error = assertFailsWith<GatewayError> { service.acquire(key) }
        assertEquals("daily_token_quota_exceeded", error.code)
        assertTrue(storage.usage[key.id]!!.dailyTokens == 5L)
    }

    @Test
    fun `in flight requests can settle beyond soft daily limits`() = runBlocking {
        val service = InMemoryUsageRepository().service()
        val key = key(ClientKeyQuotaLimits(dailyTokens = 5, dailyUsdLimit = BigDecimal("1")))
        val first = service.acquire(key)
        val second = service.acquire(key)

        service.settle(first, tokens = 4, usdCost = BigDecimal("0.75"))
        service.settle(second, tokens = 4, usdCost = BigDecimal("0.75"))

        val usage = service.currentUsage(key.id)
        assertEquals(8L, usage.dailyTokens)
        assertEquals(BigDecimal("1.50"), usage.dailyUsdCost)
        assertEquals(0, usage.concurrentRequests)
        assertEquals("daily_token_quota_exceeded", assertFailsWith<GatewayError> { service.acquire(key) }.code)
    }

    @Test
    fun `consumes daily request at admission and rejects beyond limit`() = runBlocking {
        var consumed = 0L
        val service = ClientKeyQuotaService(
            usageReader = { _, _, _ -> ClientKeyQuotaUsage(dailyRequests = consumed) },
            usageWriter = { _, _, _, _, _ -> },
            now = { 1L },
            consumeDailyRequest = { _, _, _, limit ->
                if (consumed >= limit) {
                    false
                } else {
                    consumed++
                    true
                }
            },
        )
        val key = key(ClientKeyQuotaLimits(dailyRequestLimit = 2))

        val first = service.acquire(key)
        val second = service.acquire(key)
        val rejected = assertFailsWith<GatewayError> { service.acquire(key) }
        assertEquals(429, rejected.status.value)
        assertEquals("daily_request_quota_exceeded", rejected.code)
        assertEquals(2L, consumed)
        assertEquals(2, service.currentUsage(key.id).concurrentRequests)

        service.settle(first, tokens = 0, usdCost = BigDecimal.ZERO)
        service.release(second)
        assertEquals(2L, consumed)
        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
        assertEquals(2L, service.currentUsage(key.id).dailyRequests)
    }

    @Test
    fun `does not consume daily request when another quota rejects admission`() = runBlocking {
        var consumed = 0
        val service = ClientKeyQuotaService(
            usageReader = { _, _, _ -> ClientKeyQuotaUsage(dailyTokens = 10) },
            usageWriter = { _, _, _, _, _ -> },
            consumeDailyRequest = { _, _, _, _ ->
                consumed++
                true
            },
        )
        val key = key(ClientKeyQuotaLimits(dailyTokens = 10, dailyRequestLimit = 5))

        val error = assertFailsWith<GatewayError> { service.acquire(key) }

        assertEquals("daily_token_quota_exceeded", error.code)
        assertEquals(0, consumed)
        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `daily request counter failure leaves no concurrency behind`() = runBlocking {
        val service = ClientKeyQuotaService(
            usageReader = { _, _, _ -> ClientKeyQuotaUsage() },
            usageWriter = { _, _, _, _, _ -> },
            consumeDailyRequest = { _, _, _, _ -> false },
        )
        val key = key(ClientKeyQuotaLimits(dailyRequestLimit = 1))

        val error = assertFailsWith<GatewayError> { service.acquire(key) }

        assertEquals("daily_request_quota_exceeded", error.code)
        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `concurrent release during daily request database wait is not overwritten`() = runBlocking {
        val writeStarted = CompletableDeferred<Unit>()
        val allowWrite = CompletableDeferred<Unit>()
        var dailyRequests = 0
        val service = ClientKeyQuotaService(
            usageReader = { _, _, _ -> ClientKeyQuotaUsage() },
            usageWriter = { _, _, _, _, _ -> },
            consumeDailyRequest = { _, _, _, limit ->
                dailyRequests++
                if (dailyRequests == 2) {
                    writeStarted.complete(Unit)
                    allowWrite.await()
                }
                true
            },
        )
        val key = key(ClientKeyQuotaLimits(maxConcurrentRequests = 2, dailyRequestLimit = 10))
        val first = service.acquire(key)
        val pending = async { service.acquire(key) }
        writeStarted.await()
        service.release(first)
        assertEquals(0, service.currentUsage(key.id).concurrentRequests)

        allowWrite.complete(Unit)
        val second = pending.await()
        assertEquals(1, service.currentUsage(key.id).concurrentRequests)
        service.release(second)
        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `uses key reset schedule for daily period and current usage`() = runBlocking {
        val boundary = Instant.parse("2026-12-19T00:30:00Z").toEpochMilli()
        var current = boundary - 1
        val usage = mutableMapOf<Pair<String, Long>, ClientKeyQuotaUsage>()
        val service = ClientKeyQuotaService(
            usageReader = { id, _, period -> usage[id to period] ?: ClientKeyQuotaUsage() },
            usageWriter = { _, _, _, _, _ -> },
            now = { current },
            consumeDailyRequest = { id, _, period, _ ->
                val previous = usage[id to period] ?: ClientKeyQuotaUsage()
                usage[id to period] = previous.copy(dailyRequests = previous.dailyRequests + 1)
                true
            },
        )
        val key = key(
            ClientKeyQuotaLimits(
                dailyRequestLimit = 5,
                resetSchedule = parseDailyResetSchedule("Asia/Shanghai", "08:30"),
            ),
        )

        val beforeBoundary = service.acquire(key)
        assertEquals(LocalDate.of(2026, 12, 18).toEpochDay(), beforeBoundary.period)
        assertEquals(1L, service.currentUsage(key.id, key.quotas.resetSchedule).dailyRequests)

        current = boundary
        val atBoundary = service.acquire(key)
        assertEquals(LocalDate.of(2026, 12, 19).toEpochDay(), atBoundary.period)
        assertEquals(1L, service.currentUsage(key.id, key.quotas.resetSchedule).dailyRequests)
        assertEquals(2, service.currentUsage(key.id, key.quotas.resetSchedule).concurrentRequests)
    }

    @Test
    fun `settlement after UTC midnight uses the acquisition lease period`() = runBlocking {
        val midnight = 86_400_000L * 20_011
        var current = midnight - 1
        val usage = mutableMapOf<Pair<String, Long>, ClientKeyQuotaUsage>()
        val service = ClientKeyQuotaService(
            usageReader = { id, _, period -> usage[id to period] ?: ClientKeyQuotaUsage() },
            usageWriter = { id, _, period, tokens, usdCost ->
                val previous = usage[id to period] ?: ClientKeyQuotaUsage()
                usage[id to period] = ClientKeyQuotaUsage(
                    dailyTokens = previous.dailyTokens + tokens,
                    dailyUsdCost = previous.dailyUsdCost + usdCost,
                )
            },
            now = { current },
        )
        val key = key(ClientKeyQuotaLimits(dailyTokens = 5, maxConcurrentRequests = 2))
        val beforeMidnight = service.acquire(key)
        assertEquals(20_010L, beforeMidnight.period)

        current = midnight
        val afterMidnight = service.acquire(key)
        assertEquals(20_011L, afterMidnight.period)
        service.settle(beforeMidnight, tokens = 7, usdCost = BigDecimal("0.25"))

        assertEquals(ClientKeyQuotaUsage(7, BigDecimal("0.25")), usage[key.id to beforeMidnight.period])
        assertEquals(ClientKeyQuotaUsage(concurrentRequests = 1), service.currentUsage(key.id))

        service.settle(afterMidnight, tokens = 3, usdCost = BigDecimal("0.50"))
        assertEquals(ClientKeyQuotaUsage(3, BigDecimal("0.50")), service.currentUsage(key.id))
        assertEquals(ClientKeyQuotaUsage(7, BigDecimal("0.25")), usage[key.id to beforeMidnight.period])
    }

    @Test
    fun `releases concurrency when usage write is cancelled`() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        var writes = 0
        val service = ClientKeyQuotaService(
            usageReader = { _, _, _ -> ClientKeyQuotaUsage() },
            usageWriter = { _, _, _, _, _ ->
                writes++
                writing.complete(Unit)
                awaitCancellation()
            },
            now = { 1L },
        )
        val key = key(ClientKeyQuotaLimits(maxConcurrentRequests = 1))
        val lease = service.acquire(key)
        val job = launch { service.settle(lease, tokens = 10, usdCost = BigDecimal("0.25")) }
        writing.await()
        assertEquals(1, service.currentUsage(key.id).concurrentRequests)

        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertEquals(1, writes)
        assertEquals(ClientKeyQuotaUsage(), service.currentUsage(key.id))
        val next = service.acquire(key)
        service.release(next)
        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
    }

    @Test
    fun `releases concurrency when usage write fails`() = runBlocking {
        var shouldFail = true
        val service = ClientKeyQuotaService(
            usageReader = { _, _, _ -> ClientKeyQuotaUsage() },
            usageWriter = { _, _, _, _, _ ->
                if (shouldFail) throw IllegalStateException("database unavailable")
            },
            now = { 1L },
        )
        val key = key(ClientKeyQuotaLimits(maxConcurrentRequests = 1))
        val lease = service.acquire(key)

        assertFailsWith<IllegalStateException> {
            service.settle(lease, tokens = 10, usdCost = BigDecimal.ZERO)
        }

        shouldFail = false
        val next = service.acquire(key)
        service.release(next)
        assertEquals(0, service.currentUsage(key.id).concurrentRequests)
    }

    private fun key(quotas: ClientKeyQuotaLimits) = ClientKeyRecord(
        id = "key-a",
        name = "test",
        keyHash = "hash",
        keyPrefix = "sk-gw-test",
        enabled = true,
        expiresAt = null,
        quotas = quotas,
        createdAt = 0,
    )

    private class InMemoryUsageRepository : InMemoryQuotaStore()

    private open class InMemoryQuotaStore {
        val usage = mutableMapOf<String, ClientKeyQuotaUsage>()

        fun service(now: () -> Long = { 1L }) = ClientKeyQuotaService(
            usageReader = { id, _, _ -> usage[id] ?: ClientKeyQuotaUsage() },
            usageWriter = { id, _, _, tokens, usdCost ->
                val previous = usage[id] ?: ClientKeyQuotaUsage()
                usage[id] = ClientKeyQuotaUsage(
                    dailyTokens = previous.dailyTokens + tokens,
                    dailyUsdCost = previous.dailyUsdCost + usdCost,
                )
            },
            now = now,
        )
    }
}
