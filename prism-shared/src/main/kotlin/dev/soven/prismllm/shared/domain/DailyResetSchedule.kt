package dev.soven.prismllm.shared.domain

import java.math.BigDecimal
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val RESET_TIME_PATTERN = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
private val RESET_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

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
): Long {
    val zone = schedule.timezone
    val localDate = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
    val boundary = localDate.atTime(schedule.time).atZone(zone).toInstant().toEpochMilli()
    val startDate = if (epochMillis < boundary) localDate.minusDays(1) else localDate
    return startDate.toEpochDay()
}

/** 下一次重置的毫秒时间戳；与 [dailyQuotaPeriod] 使用同一窗口边界。 */
fun nextDailyQuotaReset(
    epochMillis: Long,
    schedule: DailyResetSchedule = DailyResetSchedule(),
): Long {
    val zone = schedule.timezone
    val localDate = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
    val boundary = localDate.atTime(schedule.time).atZone(zone).toInstant().toEpochMilli()
    val startDate = if (epochMillis < boundary) localDate.minusDays(1) else localDate
    return startDate.plusDays(1).atTime(schedule.time).atZone(zone).toInstant().toEpochMilli()
}

/**
 * 每日价格上限校验。金额为非负有限小数，最多保留 8 位。
 */
fun parseDailyCostLimit(value: String?): BigDecimal? {
    if (value == null || value.isBlank()) return null
    val amount = value.trim().toBigDecimalOrNull() ?: throw IllegalArgumentException("每日费用上限必须是数字")
    if (amount.signum() < 0 || amount.scale() > 8) throw IllegalArgumentException("每日费用上限必须是非负数字，最多 8 位小数")
    return amount.stripTrailingZeros()
}
