package dev.soven.prismllm.shared.domain

import java.math.BigDecimal
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val RESET_TIME_PATTERN = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
private val RESET_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
/** 与 `numeric(18, 8)` 存储范围对齐：最多 10 位整数、8 位小数。 */
val MAX_DAILY_COST_LIMIT: BigDecimal = BigDecimal("10000000000")

/**
 * 每日额度重置规则：按指定时区的本地时刻重置，默认 UTC 00:00。
 * 调用方密钥与渠道密钥共用同一份规则与周期计算。
 */
data class DailyResetSchedule(
    val timezone: ZoneId = ZoneId.of("UTC"),
    val time: LocalTime = LocalTime.MIDNIGHT,
) {
    val timezoneId: String get() = timezone.id
    val timeText: String get() = time.format(RESET_TIME_FORMAT)
}

/**
 * 解析管理面提交的时区与重置时刻；空白或 null 使用默认 UTC 00:00。
 */
fun parseDailyResetSchedule(timezone: String?, time: String?): DailyResetSchedule {
    val zone = timezone?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
        if (raw.length > 64) throw IllegalArgumentException("每日重置时区名称不能超过 64 个字符")
        try {
            ZoneId.of(raw)
        } catch (_: DateTimeException) {
            throw IllegalArgumentException("每日重置时区无效")
        }
    } ?: ZoneId.of("UTC")
    val resetTime = time?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
        if (!RESET_TIME_PATTERN.matches(raw)) {
            throw IllegalArgumentException("每日重置时间必须是 HH:mm 格式")
        }
        LocalTime.parse(raw, RESET_TIME_FORMAT)
    } ?: LocalTime.MIDNIGHT
    return DailyResetSchedule(zone, resetTime)
}

/**
 * 每日额度周期编号：按重置规则算出当前窗口开始日期，取该日期的 epoch day。
 * 默认 UTC 00:00 时与原有 UTC 自然日编号完全一致。
 */
fun dailyQuotaPeriod(
    epochMillis: Long,
    schedule: DailyResetSchedule = DailyResetSchedule(),
): Long = quotaWindowStartDate(epochMillis, schedule).toEpochDay()

/** 下一次重置的毫秒时间戳；与 [dailyQuotaPeriod] 使用同一窗口边界。 */
fun nextDailyQuotaReset(
    epochMillis: Long,
    schedule: DailyResetSchedule = DailyResetSchedule(),
): Long = schedule.nextOccurrenceAfter(epochMillis)

/** 按当地日历计算下一个执行时刻，夏令时切换时一天不一定是 24 小时。 */
fun DailyResetSchedule.nextOccurrenceAfter(epochMillis: Long): Long {
    var nextDate = quotaWindowStartDate(epochMillis, this).plusDays(1)
    while (true) {
        val boundary = nextDate.atTime(time).atZone(timezone).toInstant().toEpochMilli()
        if (boundary > epochMillis) return boundary
        nextDate = nextDate.plusDays(1)
    }
}

/**
 * 找到不晚于当前时刻的最近一次窗口开始日期。
 * 夏令时缺口可能把某日的 23:30 解析到次日 00:30，不能固定只回退一天。
 */
private fun quotaWindowStartDate(epochMillis: Long, schedule: DailyResetSchedule): LocalDate {
    val zone = schedule.timezone
    var candidate = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
    while (true) {
        val boundary = candidate.atTime(schedule.time).atZone(zone).toInstant().toEpochMilli()
        if (boundary <= epochMillis) return candidate
        candidate = candidate.minusDays(1)
    }
}

/**
 * 每日价格上限校验。金额为非负有限小数，最多保留 8 位。
 */
fun parseDailyCostLimit(value: String?): BigDecimal? {
    if (value == null || value.isBlank()) return null
    val amount = value.trim().toBigDecimalOrNull() ?: throw IllegalArgumentException("每日费用上限必须是数字")
    if (amount.signum() < 0 || amount.scale() > 8 || amount >= MAX_DAILY_COST_LIMIT) {
        throw IllegalArgumentException("每日费用上限必须是非负数字，最多 8 位小数且小于 10000000000")
    }
    return amount.stripTrailingZeros()
}
