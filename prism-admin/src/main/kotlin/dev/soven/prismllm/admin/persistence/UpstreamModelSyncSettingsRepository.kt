package dev.soven.prismllm.admin.persistence

import dev.soven.prismllm.admin.domain.UpstreamModelSyncSettingsRecord
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.upsert

/** 持久化上游模型目录的定时同步表达式。 */
class UpstreamModelSyncSettingsRepository(
    private val database: Database,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun load(): UpstreamModelSyncSettingsRecord = suspendTransaction(database) {
        UpstreamModelSyncSettingsTable.selectAll()
            .where { UpstreamModelSyncSettingsTable.id eq SINGLETON_ID }
            .singleOrNull()
            ?.let {
                UpstreamModelSyncSettingsRecord(
                    cronExpression = it[UpstreamModelSyncSettingsTable.cronExpression],
                    updatedAt = it[UpstreamModelSyncSettingsTable.updatedAt],
                )
            }
            ?: UpstreamModelSyncSettingsRecord(DEFAULT_CRON_EXPRESSION, 0)
    }

    suspend fun save(cronExpression: String): UpstreamModelSyncSettingsRecord = suspendTransaction(database) {
        val updatedAt = nowMs()
        UpstreamModelSyncSettingsTable.upsert(UpstreamModelSyncSettingsTable.id) {
            it[id] = SINGLETON_ID
            it[UpstreamModelSyncSettingsTable.cronExpression] = cronExpression
            it[UpstreamModelSyncSettingsTable.updatedAt] = updatedAt
        }
        UpstreamModelSyncSettingsRecord(cronExpression, updatedAt)
    }

    companion object {
        const val DEFAULT_CRON_EXPRESSION = "*/5 * * * *"
        private const val SINGLETON_ID = 1
    }
}
