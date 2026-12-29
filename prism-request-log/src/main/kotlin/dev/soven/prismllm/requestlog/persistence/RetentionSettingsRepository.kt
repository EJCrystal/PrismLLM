package dev.soven.prismllm.requestlog.persistence

import dev.soven.prismllm.requestlog.domain.RetentionPolicy
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.upsert

/** 持久化请求日志设置，管理面修改后重启仍然生效。 */
class RetentionSettingsRepository(private val database: Database) {
    @Volatile
    private var cachedRequestBodyLoggingEnabled = false

    @Volatile
    private var cachedRequestBodyLogLimitKiB = DEFAULT_REQUEST_BODY_LOG_LIMIT_KIB

    suspend fun loadCleanupPolicy(defaults: RetentionPolicy): RetentionPolicy? = suspendTransaction(database) {
        RetentionSettings.selectAll()
            .where { RetentionSettings.id eq SINGLETON_ID }
            .singleOrNull()
            ?.let { row ->
                defaults.withCleanupSettings(
                    cleanupEnabled = row[RetentionSettings.cleanupEnabled],
                    retentionDays = row[RetentionSettings.retentionDays],
                    dailyCleanupTime = row[RetentionSettings.dailyCleanupTime],
                    dailyCleanupTimezone = row[RetentionSettings.dailyCleanupTimezone],
                )
            }
    }

    suspend fun loadRequestBodyLoggingEnabled(): Boolean? {
        val settings = suspendTransaction(database) {
            RetentionSettings.selectAll()
                .where { RetentionSettings.id eq SINGLETON_ID }
                .singleOrNull()
                ?.let {
                    it[RetentionSettings.requestBodyLoggingEnabled] to it[RetentionSettings.requestBodyLogLimitKiB]
                }
        }
        cachedRequestBodyLoggingEnabled = settings?.first ?: false
        cachedRequestBodyLogLimitKiB = settings?.second ?: DEFAULT_REQUEST_BODY_LOG_LIMIT_KIB
        return settings?.first
    }

    fun isRequestBodyLoggingEnabled(): Boolean = cachedRequestBodyLoggingEnabled

    fun requestBodyLogLimitBytes(): Int = cachedRequestBodyLogLimitKiB * 1024

    suspend fun saveSettings(
        policy: RetentionPolicy,
        requestBodyLoggingEnabled: Boolean,
        requestBodyLogLimitKiB: Int? = null,
        updateRetentionDays: Boolean = false,
    ) {
        val limitKiB = requestBodyLogLimitKiB ?: cachedRequestBodyLogLimitKiB
        require(limitKiB in MIN_REQUEST_BODY_LOG_LIMIT_KIB..MAX_REQUEST_BODY_LOG_LIMIT_KIB)
        suspendTransaction(database) {
            RetentionSettings.upsert(RetentionSettings.id) {
                it[id] = SINGLETON_ID
                it[RetentionSettings.cleanupEnabled] = policy.cleanupEnabled
                // 仅修改开关的客户端不应把环境变量中的默认天数固化到数据库。
                if (updateRetentionDays) it[RetentionSettings.retentionDays] = policy.retentionDays
                it[RetentionSettings.dailyCleanupTime] = policy.dailyCleanupTime
                it[RetentionSettings.dailyCleanupTimezone] = policy.dailyCleanupTimezone
                it[RetentionSettings.requestBodyLoggingEnabled] = requestBodyLoggingEnabled
                it[RetentionSettings.requestBodyLogLimitKiB] = limitKiB
                it[updatedAt] = System.currentTimeMillis()
            }
        }
        cachedRequestBodyLoggingEnabled = requestBodyLoggingEnabled
        cachedRequestBodyLogLimitKiB = limitKiB
    }

    private companion object {
        const val SINGLETON_ID = 1
        const val DEFAULT_REQUEST_BODY_LOG_LIMIT_KIB = 64
        const val MIN_REQUEST_BODY_LOG_LIMIT_KIB = 64
        const val MAX_REQUEST_BODY_LOG_LIMIT_KIB = 2_048
    }
}
