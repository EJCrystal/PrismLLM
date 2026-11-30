package dev.soven.prismllm.requestlog.persistence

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

    suspend fun loadCleanupEnabled(): Boolean? = suspendTransaction(database) {
        RetentionSettings.selectAll()
            .where { RetentionSettings.id eq SINGLETON_ID }
            .singleOrNull()
            ?.get(RetentionSettings.cleanupEnabled)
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
        cleanupEnabled: Boolean,
        requestBodyLoggingEnabled: Boolean,
        requestBodyLogLimitKiB: Int? = null,
    ) {
        val limitKiB = requestBodyLogLimitKiB ?: cachedRequestBodyLogLimitKiB
        require(limitKiB in MIN_REQUEST_BODY_LOG_LIMIT_KIB..MAX_REQUEST_BODY_LOG_LIMIT_KIB)
        suspendTransaction(database) {
            RetentionSettings.upsert(RetentionSettings.id) {
                it[id] = SINGLETON_ID
                it[RetentionSettings.cleanupEnabled] = cleanupEnabled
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
