package dev.soven.prismllm.api

import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * 管理台使用的五段式 cron：分、时、日、月、周。
 *
 * 支持 `*`、数字、列表、范围和步长；周字段的 0 和 7 都表示周日。
 * 日与周按标准 cron 语义组合：字段以 `*` 开头表示未限制，此时另一字段直接参与匹配；
 * 两者都受限时取并集（任一匹配即可执行）。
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
                // 在本地时间上推进到下一个整点，再用候选自身的偏移解析回时区：
                // 这样夏令时前进时不会跳过紧邻的有效整点（按绝对时刻截断会从 01:00 直接跳到 03:30），
                // 夏令时回拨时本地时间可能折回，下面的单调兜底保证循环仍能终止。
                val previous = candidate
                val nextLocalHour = previous.toLocalDateTime()
                    .truncatedTo(ChronoUnit.HOURS)
                    .plusHours(1)
                candidate = ZonedDateTime.ofLocal(nextLocalHour, after.zone, previous.offset)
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

    private fun matchesDay(time: ZonedDateTime): Boolean {
        val dayOfMonthMatches = time.dayOfMonth in daysOfMonth
        val dayOfWeekMatches = time.dayOfWeek.value % 7 in daysOfWeek
        // 标准 cron：任一方以 * 开头时按交集处理，否则按并集（任一匹配即可执行）。
        // 通配标志只决定组合方式，两个字段解析出的取值集合始终参与匹配，
        // 否则 `*/2` 这类带步长的通配会把步长完全忽略。
        return if (dayOfMonthWildcard || dayOfWeekWildcard) {
            dayOfMonthMatches && dayOfWeekMatches
        } else {
            dayOfMonthMatches || dayOfWeekMatches
        }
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
                // 标准 cron 以字面写法决定日/周的组合方式：以 * 开头（含 */n）按交集，
                // 1-31、0-6 这类显式范围虽覆盖全范围仍属受限写法，按并集。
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
