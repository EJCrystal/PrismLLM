package dev.soven.prismllm.requestlog.domain

import dev.soven.prismllm.shared.domain.DailyResetSchedule
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule

/** 请求日志保留期与清理批次配置。 */
data class RetentionPolicy(
    val retentionDays: Int = 30,
    val batchSize: Int = 5_000,
    val cleanupEnabled: Boolean = true,
    val cleanupIntervalMs: Long = 60 * 60 * 1000L,
    /** 未指定每日时刻时，沿用部署配置的间隔清理。 */
    val dailyCleanup: DailyResetSchedule? = null,
) {
    init {
        require(retentionDays in 1..3650) { "请求日志保留天数必须在 1..3650 之间" }
        require(batchSize in 100..100_000) { "清理批次大小必须在 100..100000 之间" }
        require(cleanupIntervalMs >= 60_000) { "清理间隔不能小于 60000 毫秒" }
    }

    val dailyCleanupTime: String? get() = dailyCleanup?.timeText
    val dailyCleanupTimezone: String? get() = dailyCleanup?.timezoneId

    /** 省略的设置沿用当前值，显式清空每日时刻则恢复间隔清理。 */
    fun withCleanupSettings(
        cleanupEnabled: Boolean,
        retentionDays: Int?,
        dailyCleanupTime: String?,
        dailyCleanupTimezone: String?,
    ): RetentionPolicy {
        require(dailyCleanupTimezone == null || (!dailyCleanupTime.isNullOrBlank() && dailyCleanupTimezone.isNotBlank()))
        val schedule = when (dailyCleanupTime) {
            null -> dailyCleanup
            "" -> null
            else -> {
                require(dailyCleanupTime.isNotBlank())
                parseDailyResetSchedule(dailyCleanupTimezone ?: this.dailyCleanupTimezone, dailyCleanupTime)
            }
        }
        return copy(
            cleanupEnabled = cleanupEnabled,
            retentionDays = retentionDays ?: this.retentionDays,
            dailyCleanup = schedule,
        )
    }
}

data class CleanupResult(
    val deleted: Long,
    val cutoff: Long,
)

/** 从清理时刻往回保留指定数量的完整 24 小时。 */
fun retentionCutoff(now: Long, retentionDays: Int): Long =
    now - retentionDays * 86_400_000L
