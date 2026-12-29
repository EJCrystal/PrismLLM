package dev.soven.prismllm.requestlog.persistence

import org.jetbrains.exposed.v1.core.Table

/**
 * 请求日志保留策略的运行期设置。数据库中的值覆盖启动环境变量。
 */
object RetentionSettings : Table("retention_settings") {
    val id = integer("id")
    val cleanupEnabled = bool("cleanup_enabled")
    val retentionDays = integer("retention_days").nullable()
    val dailyCleanupTime = varchar("daily_cleanup_time", 5).nullable()
    val dailyCleanupTimezone = varchar("daily_cleanup_timezone", 64).nullable()
    val requestBodyLoggingEnabled = bool("request_body_logging_enabled").default(false)
    val requestBodyLogLimitKiB = integer("request_body_log_limit_kib").default(64)
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}
