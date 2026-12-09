package dev.soven.prismllm.api

import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * 管理台使用的五段式 cron：分、时、日、月、周。
 *
 * 支持 `*`、数字、列表、范围和步长；周字段的 0 和 7 都表示周日。
 * 日与周按标准 cron 语义组合：字段以 `*` 开头表示未限制，两者都受限时取并集（任一匹配即可执行），
 * 只有一方受限时取交集。
 */
internal class CronExpression private constructor(
    private val minutes: Set<Int>,
    private val hours: Set<Int>,
    private val daysOfMonth: Set<Int>,
    private val months: Set<Int>,
    private val daysOfWeek: Set<Int>,
    private val dayOfMonthWildcard: Boolean,
    private val dayOfWeekWildcard: Boolean,
) {

    fun matches(time: ZonedDateTime): Boolean =
        time.minute in minutes &&
            time.hour in hours &&
            time.monthValue in months &&
            matchesDay(time)

    /** 返回严格晚于 [after] 的下一次执行时间；表达式没有可执行时间时返回 null。 */
    fun nextAfter(after: ZonedDateTime): ZonedDateTime? {
        var candidate = after.withSecond(0).withNano(0).plusMinutes(1)
        val limit = after.plusYears(LOOKAHEAD_YEARS)
        while (!candidate.isAfter(limit)) {
            if (candidate.monthValue !in months) {
                candidate = candidate.toLocalDate()
                    .withDayOfMonth(1)
                    .plusMonths(1)
                    .atStartOfDay(after.zone)
                continue
            }
            if (!matchesDay(candidate)) {
                candidate = candidate.toLocalDate().plusDays(1).atStartOfDay(after.zone)
                continue
            }
            if (candidate.hour !in hours) {
                // 调时区回拨时，按本地时间进位会折回同一个时间点（例如 01:30+10:30 反复不变），
                // 因此按绝对时刻前进并强制严格单调，保证循环一定能越过 8 年上限而终止。
                val previous = candidate
                val nextHour = previous.truncatedTo(ChronoUnit.HOURS).toInstant().plus(1, ChronoUnit.HOURS)
                candidate = nextHour.atZone(after.zone)
                if (!candidate.isAfter(previous)) {
                    candidate = previous.toInstant().plusSeconds(60).atZone(after.zone)
                }
                continue
            }
            if (candidate.minute !in minutes) {
                candidate = candidate.plusMinutes(1)
                continue
            }
            return candidate
        }
        return null
    }

    private fun matchesDay(time: ZonedDateTime): Boolean = when {
        dayOfMonthWildcard && dayOfWeekWildcard -> true
        dayOfMonthWildcard -> time.dayOfWeek.value % 7 in daysOfWeek
        dayOfWeekWildcard -> time.dayOfMonth in daysOfMonth
        else -> time.dayOfMonth in daysOfMonth || time.dayOfWeek.value % 7 in daysOfWeek
    }

    companion object {
        const val DEFAULT_EXPRESSION = "*/5 * * * *"
        private const val LOOKAHEAD_YEARS = 8L

        fun parse(expression: String): CronExpression {
            val fields = expression.trim().split(WHITESPACE)
            if (fields.size != 5) {
                throw IllegalArgumentException("cron 表达式必须包含 5 个字段（分 时 日 月 周），当前为 ${fields.size} 个")
            }
            return CronExpression(
                minutes = parseField(fields[0], "分", 0, 59),
                hours = parseField(fields[1], "时", 0, 23),
                daysOfMonth = parseField(fields[2], "日", 1, 31),
                months = parseField(fields[3], "月", 1, 12),
                daysOfWeek = parseField(fields[4], "周", 0, 7, normalize = { if (it == 7) 0 else it }),
                // 标准 cron 只把字面以 * 开头的字段视为未限制：*/1、1-31、0-6 都算受限。
                dayOfMonthWildcard = fields[2].startsWith("*"),
                dayOfWeekWildcard = fields[4].startsWith("*"),
            )
        }

        private fun parseField(
            text: String,
            name: String,
            min: Int,
            max: Int,
            normalize: (Int) -> Int = { it },
        ): Set<Int> {
            if (text.isBlank()) throw IllegalArgumentException("${name}字段不能为空")
            val values = linkedSetOf<Int>()
            for (part in text.split(',')) {
                if (part.isEmpty()) throw IllegalArgumentException("${name}字段存在空列表项")
                val slash = part.indexOf('/')
                if (slash >= 0 && slash != part.lastIndexOf('/')) {
                    throw IllegalArgumentException("${name}字段 \"$part\" 只能包含一个步长分隔符 /")
                }
                val base = if (slash >= 0) part.substring(0, slash) else part
                val stepText = if (slash >= 0) part.substring(slash + 1) else null
                if (base.isEmpty()) throw IllegalArgumentException("${name}字段 \"$part\" 缺少起始值")
                if (stepText != null && stepText.isEmpty()) {
                    throw IllegalArgumentException("${name}字段 \"$part\" 缺少步长")
                }
                val step = stepText?.let {
                    it.toIntOrNull()?.takeIf { value -> value > 0 }
                        ?: throw IllegalArgumentException("${name}字段 \"$part\" 的步长必须是正整数")
                } ?: 1

                val start: Int
                val end: Int
                if (base == "*") {
                    start = min
                    end = max
                } else if ('-' in base) {
                    val range = base.split('-')
                    if (range.size != 2) throw IllegalArgumentException("${name}字段 \"$part\" 的范围格式无效")
                    start = parseValue(range[0], name, min, max)
                    end = parseValue(range[1], name, min, max)
                    if (start > end) throw IllegalArgumentException("${name}字段 \"$part\" 的起始值不能大于结束值")
                } else {
                    start = parseValue(base, name, min, max)
                    end = if (stepText != null) max else start
                }

                var value = start.toLong()
                while (value <= end) {
                    values += normalize(value.toInt())
                    value += step
                }
            }
            if (values.isEmpty()) throw IllegalArgumentException("${name}字段没有可用取值")
            return values
        }

        private fun parseValue(text: String, name: String, min: Int, max: Int): Int {
            val value = text.toIntOrNull()
                ?: throw IllegalArgumentException("${name}字段 \"$text\" 必须是整数")
            if (value !in min..max) {
                throw IllegalArgumentException("${name}字段 \"$text\" 超出范围 $min..$max")
            }
            return value
        }

        private val WHITESPACE = Regex("\\s+")
    }
}
