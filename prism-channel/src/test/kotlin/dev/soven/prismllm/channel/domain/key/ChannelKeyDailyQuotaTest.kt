package dev.soven.prismllm.channel.domain.key

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.infra.ChannelKeyDailyQuotaService
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyWindow
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.shared.domain.nextDailyQuotaReset
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelKeyDailyQuotaTest {
    private val boundary = Instant.parse("2026-12-19T00:30:00Z").toEpochMilli()
    private val shanghaiSchedule = parseDailyResetSchedule("Asia/Shanghai", "08:30")

    @Test
    fun `policy validates daily limits and reports daily configuration`() {
        val policy = ChannelKeyRateLimitPolicy(
            enabled = true,
            dailyRequestLimit = 10,
            dailyTokenLimit = 1000,
            dailyUsdLimit = BigDecimal("1.50"),
            resetSchedule = shanghaiSchedule,
        )
        assertTrue(policy.configured)
        assertTrue(policy.hasDailyLimit)
        assertTrue(policy.hasAnyLimit)
        assertFalse(ChannelKeyRateLimitPolicy(enabled = false, dailyRequestLimit = 10).configured)
        assertFalse(ChannelKeyRateLimitPolicy().hasDailyLimit)
        assertTrue(runCatching { ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = -1) }.isFailure)
        assertTrue(runCatching { ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = -1) }.isFailure)
        assertTrue(runCatching { ChannelKeyRateLimitPolicy(enabled = true, dailyUsdLimit = BigDecimal("-0.01")) }.isFailure)
    }

    @Test
    fun `policies without daily limits skip the ledger`() = runBlocking {
        val store = FakeStore()
        val service = ChannelKeyDailyQuotaService(store)
        val key = key(ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 60))

        assertNull((assertIs<ChannelKeyDailyDecision.Allowed>(service.acquire(key))).lease)
        assertEquals(0, store.reads)
    }

    @Test
    fun `daily request limit is consumed at admission and denies beyond the limit`() = runBlocking {
        val store = FakeStore()
        val disabled = mutableListOf<DisableCall>()
        val service = ChannelKeyDailyQuotaService(
            store = store,
            disableKey = { target, until, reason, message -> disabled += DisableCall(target.id, until, reason, message); true },
            now = { boundary },
        )
        val key = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 2, resetSchedule = shanghaiSchedule),
        )

        val first = assertIs<ChannelKeyDailyDecision.Allowed>(service.acquire(key)).lease
        val second = assertIs<ChannelKeyDailyDecision.Allowed>(service.acquire(key)).lease
        assertFalse(first!!.requestExhausted)
        assertTrue(second!!.requestExhausted)
        assertEquals(2L, store.usage(key.id, first.period).requests)

        val denied = assertIs<ChannelKeyDailyDecision.Denied>(service.acquire(key))
        assertEquals(ChannelKeyRateLimitReason.DAILY_REQUESTS, denied.reason)
        assertEquals(nextDailyQuotaReset(boundary, shanghaiSchedule) - boundary, denied.retryAfterMs)
        val call = disabled.single()
        assertEquals(key.id, call.keyId)
        assertEquals(nextDailyQuotaReset(boundary, shanghaiSchedule), call.until)
        assertEquals("daily_request_limit", call.reasonCode)
        assertEquals("每日请求上限已用完", call.message)
    }

    @Test
    fun `exhausted request lease disables only inside the same period`() = runBlocking {
        val store = FakeStore()
        var current = boundary
        val disabled = mutableListOf<DisableCall>()
        val key = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 1, resetSchedule = shanghaiSchedule),
        )
        val service = ChannelKeyDailyQuotaService(
            store = store,
            loadKey = { _, keyId -> key.takeIf { it.id == keyId } },
            disableKey = { target, until, reason, message -> disabled += DisableCall(target.id, until, reason, message); true },
            now = { current },
        )

        val lease = assertIs<ChannelKeyDailyDecision.Allowed>(service.acquire(key)).lease!!
        assertTrue(lease.requestExhausted)
        service.disableAfterExhaustion(key, lease)
        assertEquals(1, disabled.size)
        assertEquals("daily_request_limit", disabled.single().reasonCode)

        current = nextDailyQuotaReset(boundary, shanghaiSchedule)
        service.disableAfterExhaustion(key, lease)
        assertEquals(1, disabled.size)
    }

    @Test
    fun `exhausted request lease rechecks current rule and usage before disabling`() = runBlocking {
        val store = FakeStore()
        val disabled = mutableListOf<DisableCall>()
        var latest = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 1, resetSchedule = shanghaiSchedule),
        )
        val service = ChannelKeyDailyQuotaService(
            store = store,
            loadKey = { _, keyId -> latest.takeIf { it.id == keyId } },
            disableKey = { target, until, reason, message -> disabled += DisableCall(target.id, until, reason, message); true },
            now = { boundary },
        )
        val admission = latest
        val lease = assertIs<ChannelKeyDailyDecision.Allowed>(service.acquire(admission)).lease!!
        assertTrue(lease.requestExhausted)

        latest = latest.copy(
            rateLimit = latest.rateLimit.copy(dailyRequestLimit = 2),
            configVersion = latest.configVersion + 1,
        )
        service.disableAfterExhaustion(admission, lease)
        assertTrue(disabled.isEmpty(), "提高上限后不应按旧规则停用")

        latest = latest.copy(
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 60, resetSchedule = shanghaiSchedule),
            configVersion = latest.configVersion + 1,
        )
        service.disableAfterExhaustion(admission, lease)
        assertTrue(disabled.isEmpty(), "关闭每日请求上限后不应停用")

        latest = latest.copy(
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyRequestLimit = 1,
                resetSchedule = parseDailyResetSchedule("UTC", "00:00"),
                resetRevision = 1,
            ),
            configVersion = latest.configVersion + 1,
        )
        service.disableAfterExhaustion(admission, lease)
        assertTrue(disabled.isEmpty(), "重置规则变化后旧租约不应停用")

        latest = latest.copy(
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 1, resetSchedule = shanghaiSchedule),
            configVersion = latest.configVersion + 1,
        )
        store.rows.clear()
        service.disableAfterExhaustion(admission, lease)
        assertTrue(disabled.isEmpty(), "当前用量低于最新上限时不应停用")

        store.rows[ChannelKeyDailyWindow(latest.id, lease.period, lease.resetRevision)] = ChannelKeyDailyUsage(requests = 1)
        service.disableAfterExhaustion(admission, lease)
        assertEquals(1, disabled.size)
        assertEquals("daily_request_limit", disabled.single().reasonCode)
    }

    @Test
    fun `token and usd pre-check denies and temporarily disables the key`() = runBlocking {
        val store = FakeStore()
        val disabled = mutableListOf<DisableCall>()
        val service = ChannelKeyDailyQuotaService(
            store = store,
            disableKey = { target, until, reason, message -> disabled += DisableCall(target.id, until, reason, message); true },
            now = { boundary },
        )
        val tokenKey = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 100, resetSchedule = shanghaiSchedule),
            id = "token-key",
        )
        val period = dailyQuotaPeriod(boundary, shanghaiSchedule)
        store.rows[ChannelKeyDailyWindow(tokenKey.id, period)] = ChannelKeyDailyUsage(tokens = 100)

        val tokenDenied = assertIs<ChannelKeyDailyDecision.Denied>(service.acquire(tokenKey))
        assertEquals(ChannelKeyRateLimitReason.DAILY_TOKENS, tokenDenied.reason)
        assertEquals("daily_token_limit", disabled.single().reasonCode)

        val usdKey = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyUsdLimit = BigDecimal("1.5"), resetSchedule = shanghaiSchedule),
            id = "usd-key",
        )
        store.rows[ChannelKeyDailyWindow(usdKey.id, period)] = ChannelKeyDailyUsage(usdCost = BigDecimal("1.50"))
        val usdDenied = assertIs<ChannelKeyDailyDecision.Denied>(service.acquire(usdKey))
        assertEquals(ChannelKeyRateLimitReason.DAILY_USD, usdDenied.reason)
        assertEquals("daily_usd_limit", disabled.last().reasonCode)
    }

    @Test
    fun `settle accumulates token and usd then disables until next reset`() = runBlocking {
        val store = FakeStore()
        val disabled = mutableListOf<DisableCall>()
        val key = key(
            ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyTokenLimit = 10,
                dailyUsdLimit = BigDecimal("1"),
                resetSchedule = shanghaiSchedule,
            ),
        )
        val service = ChannelKeyDailyQuotaService(
            store = store,
            loadKey = { _, keyId -> key.takeIf { it.id == keyId } },
            disableKey = { target, until, reason, message -> disabled += DisableCall(target.id, until, reason, message); true },
            now = { boundary },
        )
        val lease = ChannelKeyDailyLease(key.channelId, key.id, dailyQuotaPeriod(boundary, shanghaiSchedule))

        service.settle(lease, tokens = 6, usdCost = BigDecimal("0.50"))
        assertTrue(disabled.isEmpty())
        service.settle(lease, tokens = 4, usdCost = BigDecimal("0.50"))

        assertEquals(10L, store.rows[ChannelKeyDailyWindow(key.id, lease.period, lease.resetRevision)]?.tokens)
        assertEquals(1, disabled.size)
        assertEquals("daily_token_limit", disabled.single().reasonCode)
        assertEquals(nextDailyQuotaReset(boundary, shanghaiSchedule), disabled.single().until)
    }

    @Test
    fun `usd settlement disables when token limit is not configured`() = runBlocking {
        val store = FakeStore()
        val disabled = mutableListOf<DisableCall>()
        val key = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyUsdLimit = BigDecimal("1"), resetSchedule = shanghaiSchedule),
        )
        val service = ChannelKeyDailyQuotaService(
            store = store,
            loadKey = { _, keyId -> key.takeIf { it.id == keyId } },
            disableKey = { target, until, reason, message -> disabled += DisableCall(target.id, until, reason, message); true },
            now = { boundary },
        )
        val lease = ChannelKeyDailyLease(key.channelId, key.id, dailyQuotaPeriod(boundary, shanghaiSchedule))

        service.settle(lease, tokens = 1, usdCost = BigDecimal("1.00"))

        assertEquals("daily_usd_limit", disabled.single().reasonCode)
    }

    @Test
    fun `settlement after the reset boundary records old period without disabling new period`() = runBlocking {
        val store = FakeStore()
        var current = boundary
        val disabled = mutableListOf<DisableCall>()
        val key = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1, resetSchedule = shanghaiSchedule),
        )
        val service = ChannelKeyDailyQuotaService(
            store = store,
            loadKey = { _, keyId -> key.takeIf { it.id == keyId } },
            disableKey = { target, until, reason, message -> disabled += DisableCall(target.id, until, reason, message); true },
            now = { current },
        )
        val lease = ChannelKeyDailyLease(key.channelId, key.id, dailyQuotaPeriod(boundary, shanghaiSchedule))
        current = nextDailyQuotaReset(boundary, shanghaiSchedule)

        service.settle(lease, tokens = 5, usdCost = BigDecimal.ZERO)

        assertEquals(5L, store.rows[ChannelKeyDailyWindow(key.id, lease.period, lease.resetRevision)]?.tokens)
        assertTrue(disabled.isEmpty())
    }

    @Test
    fun `unsettled pending usage blocks admission instead of reading stale balance`() = runBlocking {
        val store = FakeStore()
        val service = ChannelKeyDailyQuotaService(
            store = store,
            ensureSettled = { _, _, _ -> false },
            now = { boundary },
        )
        val key = key(ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1, resetSchedule = shanghaiSchedule))

        assertIs<ChannelKeyDailyDecision.SettlementPending>(service.acquire(key))
        assertEquals(0, store.reads)
    }

    @Test
    fun `current usages resolve each key period from its own reset schedule`() = runBlocking {
        val store = FakeStore()
        val service = ChannelKeyDailyQuotaService(store, now = { boundary })
        val shanghai = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 10, resetSchedule = shanghaiSchedule),
            id = "shanghai",
        )
        val utc = key(
            ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 10),
            id = "utc",
        )
        val untracked = key(ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1), id = "rpm")
        store.rows[ChannelKeyDailyWindow(shanghai.id, LocalDate.of(2026, 12, 19).toEpochDay())] = ChannelKeyDailyUsage(requests = 3)
        store.rows[ChannelKeyDailyWindow(utc.id, LocalDate.of(2026, 12, 19).toEpochDay())] = ChannelKeyDailyUsage(requests = 7)

        val usages = service.currentUsages(listOf(shanghai, utc, untracked))

        assertEquals(ChannelKeyDailyUsage(requests = 3), usages["shanghai"])
        assertEquals(ChannelKeyDailyUsage(requests = 7), usages["utc"])
        assertFalse(untracked.id in usages)
        assertEquals(ChannelKeyDailyUsage(requests = 7), service.currentUsage(utc))
    }

    private data class DisableCall(val keyId: String, val until: Long, val reasonCode: String, val message: String)

    private fun key(rateLimit: ChannelKeyRateLimitPolicy, id: String = "channel-key") = ChannelKeyRecord(
        id = id,
        channelId = "channel-1",
        name = id,
        credentialCiphertext = "cipher",
        credentialNonce = "nonce",
        credentialKeyVersion = 1,
        state = ChannelKeyState.ACTIVE,
        models = listOf("m1"),
        rateLimit = rateLimit,
        createdAt = 0,
        updatedAt = 0,
    )

    private class FakeStore : ChannelKeyDailyUsageStore {
        val rows = mutableMapOf<ChannelKeyDailyWindow, ChannelKeyDailyUsage>()
        var reads = 0

        override suspend fun usage(
            channelKeyId: String,
            period: Long,
            resetRevision: Long,
        ): ChannelKeyDailyUsage {
            reads++
            return rows[ChannelKeyDailyWindow(channelKeyId, period, resetRevision)] ?: ChannelKeyDailyUsage()
        }

        override suspend fun usages(
            targets: Collection<ChannelKeyDailyWindow>,
        ): Map<ChannelKeyDailyWindow, ChannelKeyDailyUsage> =
            targets.mapNotNull { window -> rows[window]?.let { window to it } }.toMap()

        override suspend fun tryConsumeDailyRequest(
            channelKeyId: String,
            period: Long,
            limit: Long,
            resetRevision: Long,
            expectedConfigVersion: Long?,
        ): ChannelKeyDailyRequestAdmission {
            if (limit <= 0) return ChannelKeyDailyRequestAdmission(allowed = false, exhausted = true)
            val window = ChannelKeyDailyWindow(channelKeyId, period, resetRevision)
            val current = rows[window] ?: ChannelKeyDailyUsage()
            if (current.requests >= limit) return ChannelKeyDailyRequestAdmission(allowed = false, exhausted = true)
            val next = current.copy(requests = current.requests + 1)
            rows[window] = next
            return ChannelKeyDailyRequestAdmission(allowed = true, exhausted = next.requests >= limit)
        }

        override suspend fun addUsage(
            channelKeyId: String,
            period: Long,
            tokens: Long,
            usdCost: BigDecimal,
            eventId: String?,
            resetRevision: Long,
        ): ChannelKeyDailyUsage {
            val window = ChannelKeyDailyWindow(channelKeyId, period, resetRevision)
            val current = rows[window] ?: ChannelKeyDailyUsage()
            val next = current.copy(
                tokens = current.tokens + tokens.coerceAtLeast(0),
                usdCost = current.usdCost + usdCost,
            )
            rows[window] = next
            return next
        }

        override suspend fun hasQuotaReceipt(eventId: String): Boolean = false
    }
}
