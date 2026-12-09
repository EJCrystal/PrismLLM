package dev.soven.prismllm.api

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

@Tag("unit")
class CronExpressionTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun `default expression runs at the next five-minute boundary`() {
        val expression = CronExpression.parse(CronExpression.DEFAULT_EXPRESSION)
        val start = ZonedDateTime.of(2026, 1, 1, 12, 2, 30, 0, zone)

        assertEquals(ZonedDateTime.of(2026, 1, 1, 12, 5, 0, 0, zone), expression.nextAfter(start))
        assertTrue(expression.matches(ZonedDateTime.of(2026, 1, 1, 12, 5, 0, 0, zone)))
        assertFalse(expression.matches(ZonedDateTime.of(2026, 1, 1, 12, 4, 0, 0, zone)))
    }

    @Test
    fun `daily expression advances to the next day after its time has passed`() {
        val expression = CronExpression.parse("0 3 * * *")
        val start = ZonedDateTime.of(2026, 1, 1, 12, 2, 0, 0, zone)

        assertEquals(ZonedDateTime.of(2026, 1, 2, 3, 0, 0, 0, zone), expression.nextAfter(start))
    }

    @Test
    fun `monthly expression skips to the first day of the next month`() {
        val expression = CronExpression.parse("0 0 1 * *")
        val start = ZonedDateTime.of(2026, 1, 15, 10, 30, 0, 0, zone)

        assertEquals(ZonedDateTime.of(2026, 2, 1, 0, 0, 0, 0, zone), expression.nextAfter(start))
    }

    @Test
    fun `day of month and day of week are combined with OR semantics`() {
        val expression = CronExpression.parse("0 0 1 * 1")
        val start = ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, zone)

        assertEquals(ZonedDateTime.of(2026, 1, 5, 0, 0, 0, 0, zone), expression.nextAfter(start))
    }

    @Test
    fun `both Sunday spellings match`() {
        val expression = CronExpression.parse("0 0 * * 7")
        val sunday = ZonedDateTime.of(2026, 1, 4, 0, 0, 0, 0, zone)

        assertTrue(expression.matches(sunday))
        assertEquals(sunday, expression.nextAfter(sunday.minusMinutes(1)))
    }

    @Test
    fun `explicit full ranges count as restricted day fields`() {
        // 1-31 与 0-6 的取值集合和 * 相同，但写法上仍是受限字段，按标准 cron 两者取并集。
        val explicitDay = CronExpression.parse("0 0 1-31 * 1")
        assertTrue(explicitDay.matches(ZonedDateTime.of(2026, 1, 15, 0, 0, 0, 0, zone)), "日字段显式写全后应在任意一天执行")
        assertTrue(explicitDay.matches(ZonedDateTime.of(2026, 1, 5, 0, 0, 0, 0, zone)))

        val explicitWeek = CronExpression.parse("0 0 1 * 0-6")
        assertTrue(explicitWeek.matches(ZonedDateTime.of(2026, 1, 16, 0, 0, 0, 0, zone)), "周字段显式写全后应在任意一天执行")

        // 以 * 开头仍是标准通配：日字段不限，只按周字段过滤。
        val stepped = CronExpression.parse("0 0 */1 * 1")
        assertTrue(stepped.matches(ZonedDateTime.of(2026, 1, 5, 0, 0, 0, 0, zone)))
        assertFalse(stepped.matches(ZonedDateTime.of(2026, 1, 15, 0, 0, 0, 0, zone)), "*/1 是通配写法，应按周字段过滤")
    }

    @Test
    fun `hourly stepping does not stall across DST cash change`() {
        // Lord Howe 在 2026-04-05 回拨 30 分钟：01:30+11:00 变成 01:30+10:30。
        // 旧实现在这里会反复得到同一个本地时间而不前进。
        val lordHowe = ZoneId.of("Australia/Lord_Howe")
        val expression = CronExpression.parse("0 3 * * *")
        val after = ZonedDateTime.of(2026, 4, 5, 1, 0, 0, 0, lordHowe)

        val next = expression.nextAfter(after)
        assertTrue(next != null && next.isAfter(after), "夏令时切换后必须严格前进，实际为 $next")
        assertEquals(3, next!!.hour)
        assertEquals(0, next.minute)
    }

    @Test
    fun `large step values do not overflow`() {
        val expression = CronExpression.parse("59/2147483647 * * * *")

        assertTrue(expression.matches(ZonedDateTime.of(2026, 1, 1, 12, 59, 0, 0, zone)))
        assertFalse(expression.matches(ZonedDateTime.of(2026, 1, 1, 12, 1, 0, 0, zone)), "步长溢出不应把每个奇数分钟都当成命中")
    }

    @Test
    fun `expression without a future occurrence is rejected`() {
        val expression = CronExpression.parse("0 0 31 2 *")

        assertNull(expression.nextAfter(ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, zone)))
    }

    @Test
    fun `invalid expressions carry a field-specific message`() {
        assertFailsWith<IllegalArgumentException> {
            CronExpression.parse("* * * *")
        }.message!!.also { assertTrue(it.contains("5 个字段")) }

        assertFailsWith<IllegalArgumentException> {
            CronExpression.parse("60 * * * *")
        }.message!!.also { assertTrue(it.contains("分字段")) }

        assertFailsWith<IllegalArgumentException> {
            CronExpression.parse("*/0 * * * *")
        }.message!!.also { assertTrue(it.contains("步长")) }

        assertFailsWith<IllegalArgumentException> {
            CronExpression.parse("0 0 31 13 *")
        }.message!!.also { assertTrue(it.contains("月字段")) }

        assertFailsWith<IllegalArgumentException> {
            CronExpression.parse("0 0 * * 8")
        }.message!!.also { assertTrue(it.contains("周字段")) }
    }
}
