package dev.soven.prismllm.api

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
