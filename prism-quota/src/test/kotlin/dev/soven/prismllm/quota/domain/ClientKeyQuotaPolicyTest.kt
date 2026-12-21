package dev.soven.prismllm.quota.domain

import dev.soven.prismllm.shared.domain.DailyResetSchedule
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.shared.domain.parseDailyCostLimit
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import dev.soven.prismllm.shared.domain.nextDailyQuotaReset
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientKeyQuotaPolicyTest {
    @Test
    fun `allows usage below daily token and usd budget`() {
        val result = checkClientKeyQuota(
            ClientKeyQuotaLimits(
                dailyTokens = 100,
                dailyUsdLimit = BigDecimal("1.00"),
                maxConcurrentRequests = 2,
            ),
            ClientKeyQuotaUsage(
                dailyTokens = 99,
                dailyUsdCost = BigDecimal("0.99"),
                concurrentRequests = 1,
            ),
        )

        assertTrue(result.allowed)
        assertNull(result.reason)
    }

    @Test
    fun `rejects exactly consumed token budget`() {
        val result = checkClientKeyQuota(
            ClientKeyQuotaLimits(dailyTokens = 10),
            ClientKeyQuotaUsage(dailyTokens = 10),
        )

        assertFalse(result.allowed)
        assertEquals(QuotaRejectionReason.DAILY_TOKENS, result.reason)
    }

    @Test
    fun `rejects usd budget when consumed cost reaches the limit`() {
        val limits = ClientKeyQuotaLimits(dailyUsdLimit = BigDecimal("1.00"))

        assertFalse(checkClientKeyQuota(
            limits,
            ClientKeyQuotaUsage(dailyUsdCost = BigDecimal("1.01")),
        ).allowed)
        assertTrue(checkClientKeyQuota(
            limits,
            ClientKeyQuotaUsage(dailyUsdCost = BigDecimal("0.99")),
        ).allowed)
    }

    @Test
    fun `rejects when concurrency limit is exhausted`() {
        val result = checkClientKeyQuota(
            ClientKeyQuotaLimits(maxConcurrentRequests = 3),
            ClientKeyQuotaUsage(concurrentRequests = 3),
        )

        assertFalse(result.allowed)
        assertEquals(QuotaRejectionReason.CONCURRENCY, result.reason)
    }

    @Test
    fun `zero token budget blocks all new requests`() {
        assertFalse(checkClientKeyQuota(
            ClientKeyQuotaLimits(dailyTokens = 0),
            ClientKeyQuotaUsage(),
        ).allowed)
    }

    @Test
    fun `rejects daily request count at limit and allows below`() {
        val limits = ClientKeyQuotaLimits(dailyRequestLimit = 2)

        assertTrue(checkClientKeyQuota(limits, ClientKeyQuotaUsage(dailyRequests = 1)).allowed)
        val rejected = checkClientKeyQuota(limits, ClientKeyQuotaUsage(dailyRequests = 2))
        assertFalse(rejected.allowed)
        assertEquals(QuotaRejectionReason.DAILY_REQUESTS, rejected.reason)
    }

    @Test
    fun `zero daily request limit blocks all requests`() {
        val result = checkClientKeyQuota(
            ClientKeyQuotaLimits(dailyRequestLimit = 0),
            ClientKeyQuotaUsage(),
        )

        assertFalse(result.allowed)
        assertEquals(QuotaRejectionReason.DAILY_REQUESTS, result.reason)
    }

    @Test
    fun `daily period changes exactly at UTC midnight`() {
        val midnight = 86_400_000L * 20_011
        assertEquals(dailyQuotaPeriod(midnight - 1), dailyQuotaPeriod(midnight) - 1)
        assertEquals(dailyQuotaPeriod(midnight), dailyQuotaPeriod(midnight + 86_400_000L - 1))
    }

    @Test
    fun `reset schedule defaults to UTC midnight`() {
        assertEquals(DailyResetSchedule(), parseDailyResetSchedule(null, null))
        assertEquals(DailyResetSchedule(), parseDailyResetSchedule("  ", " "))
        assertEquals(DailyResetSchedule(), parseDailyResetSchedule("UTC", "00:00"))
        val shanghai = parseDailyResetSchedule(" Asia/Shanghai ", "08:30")
        assertEquals("Asia/Shanghai", shanghai.timezoneId)
        assertEquals("08:30", shanghai.timeText)
    }

    @Test
    fun `reset schedule rejects invalid timezone and time`() {
        assertFalse(runCatching { parseDailyResetSchedule("Mars/Olympus", "00:00") }.isSuccess)
        assertFalse(runCatching { parseDailyResetSchedule("a".repeat(65), "00:00") }.isSuccess)
        assertFalse(runCatching { parseDailyResetSchedule("UTC", "24:00") }.isSuccess)
        assertFalse(runCatching { parseDailyResetSchedule("UTC", "8:00") }.isSuccess)
        assertFalse(runCatching { parseDailyResetSchedule("UTC", "08:60") }.isSuccess)
    }

    @Test
    fun `daily period follows configured timezone and reset time`() {
        val schedule = parseDailyResetSchedule("Asia/Shanghai", "08:30")
        val boundary = Instant.parse("2026-12-19T00:30:00Z")

        assertEquals(
            LocalDate.of(2026, 12, 18).toEpochDay(),
            dailyQuotaPeriod(boundary.toEpochMilli() - 1, schedule),
        )
        assertEquals(
            LocalDate.of(2026, 12, 19).toEpochDay(),
            dailyQuotaPeriod(boundary.toEpochMilli(), schedule),
        )
    }

    @Test
    fun `daily period handles DST spring forward and fall back`() {
        val newYork = parseDailyResetSchedule("America/New_York", "00:00")
        // 2026-03-08 夏令时开始，本地零点为 05:00Z。
        val springMidnight = Instant.parse("2026-03-08T05:00:00Z")
        assertEquals(
            LocalDate.of(2026, 3, 7).toEpochDay(),
            dailyQuotaPeriod(springMidnight.toEpochMilli() - 1, newYork),
        )
        assertEquals(
            LocalDate.of(2026, 3, 8).toEpochDay(),
            dailyQuotaPeriod(springMidnight.toEpochMilli(), newYork),
        )
        // 2026-11-01 夏令时结束，本地零点为 04:00Z。
        val fallMidnight = Instant.parse("2026-11-01T04:00:00Z")
        assertEquals(
            LocalDate.of(2026, 10, 31).toEpochDay(),
            dailyQuotaPeriod(fallMidnight.toEpochMilli() - 1, newYork),
        )
        assertEquals(
            LocalDate.of(2026, 11, 1).toEpochDay(),
            dailyQuotaPeriod(fallMidnight.toEpochMilli(), newYork),
        )
    }

    @Test
    fun `next reset follows the same timezone DST and reset time boundaries`() {
        val shanghai = parseDailyResetSchedule("Asia/Shanghai", "08:30")
        val boundary = Instant.parse("2026-12-19T00:30:00Z")
        assertEquals(
            Instant.parse("2026-12-20T00:30:00Z").toEpochMilli(),
            nextDailyQuotaReset(boundary.toEpochMilli(), shanghai),
        )
        assertEquals(
            boundary.toEpochMilli(),
            nextDailyQuotaReset(boundary.toEpochMilli() - 1, shanghai),
        )

        val newYork = parseDailyResetSchedule("America/New_York", "00:00")
        // 春季跳变当天只有 23 小时，次日零点为 04:00Z。
        assertEquals(
            Instant.parse("2026-03-09T04:00:00Z").toEpochMilli(),
            nextDailyQuotaReset(Instant.parse("2026-03-08T05:00:00Z").toEpochMilli(), newYork),
        )
        assertEquals(
            Instant.parse("2026-03-08T05:00:00Z").toEpochMilli(),
            nextDailyQuotaReset(Instant.parse("2026-03-08T04:59:59.999Z").toEpochMilli(), newYork),
        )
    }

    @Test
    fun `late reset time crossing DST gap does not move the window forward early`() {
        // America/Nuuk 在 2026-03-29T01:00Z 由本地 03-28 23:00 跳至 03-29 00:00；
        // 03-28 的 23:30 落在缺口内，解析边界为 03-29T01:30Z，不能按固定回退一天提前切窗。
        val schedule = parseDailyResetSchedule("America/Nuuk", "23:30")
        val beforeGapResolution = Instant.parse("2026-03-29T01:00:00Z").toEpochMilli()
        val boundary = Instant.parse("2026-03-29T01:30:00Z").toEpochMilli()
        assertEquals(
            LocalDate.of(2026, 3, 27).toEpochDay(),
            dailyQuotaPeriod(beforeGapResolution, schedule),
        )
        assertEquals(
            LocalDate.of(2026, 3, 27).toEpochDay(),
            dailyQuotaPeriod(boundary - 1, schedule),
        )
        assertEquals(
            LocalDate.of(2026, 3, 28).toEpochDay(),
            dailyQuotaPeriod(boundary, schedule),
        )
        assertEquals(boundary, nextDailyQuotaReset(boundary - 1, schedule))
        assertEquals(
            Instant.parse("2026-03-30T00:30:00Z").toEpochMilli(),
            nextDailyQuotaReset(boundary, schedule),
        )
    }

    @Test
    fun `cost limits accept optional values and strip trailing zeros`() {
        assertNull(parseDailyCostLimit(null))
        assertNull(parseDailyCostLimit("  "))
        assertEquals(BigDecimal("1"), parseDailyCostLimit("1.00000000"))
        assertEquals(BigDecimal("0"), parseDailyCostLimit("0"))
    }

    @Test
    fun `cost limits reject negative or excess precision`() {
        assertFalse(runCatching { parseDailyCostLimit("-0.01") }.isSuccess)
        assertFalse(runCatching { parseDailyCostLimit("0.000000001") }.isSuccess)
        assertFalse(runCatching { parseDailyCostLimit("not-a-number") }.isSuccess)
    }

    @Test
    fun `token accounting falls back to input plus output`() {
        assertEquals(0, quotaTokensFromUsage(null, null, null))
        assertEquals(12, quotaTokensFromUsage(null, 10, 2))
        assertEquals(13, quotaTokensFromUsage(13, 10, 3))
        assertEquals(0, quotaTokensFromUsage(-5, null, null))
    }
}
