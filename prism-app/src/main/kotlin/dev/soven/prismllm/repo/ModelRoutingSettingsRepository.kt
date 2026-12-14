package dev.soven.prismllm.repo

import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert

/** Singleton switch for models without an explicit route. */
object ModelRoutingSettingsTable : Table("model_routing_settings") {
    val id = integer("id")
    val autoRouteEnabled = bool("auto_route_enabled")
    val schedulerEnabled = bool("scheduler_enabled")
    val defaultStrategy = varchar("default_strategy", 16)
    val defaultPriorityMode = varchar("default_priority_mode", 16)
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

class ModelRoutingSettingsRepository(
    private val database: Database,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun load(): ModelRoutingSettings = suspendTransaction(database) { loadInTransaction() }

    fun loadInTransaction(): ModelRoutingSettings {
        check(TransactionManager.current().db === database) { "model routing settings transaction database mismatch" }
        val row = ModelRoutingSettingsTable.selectAll()
            .where { ModelRoutingSettingsTable.id eq SINGLETON_ID }
            .singleOrNull()
        return row?.toSettings() ?: ModelRoutingSettings()
    }

    /**
     * 在单例行锁内读取、合并并保存，避免两个只提交部分字段的请求互相覆盖。
     */
    suspend fun update(transform: (ModelRoutingSettings) -> ModelRoutingSettings): ModelRoutingSettings =
        suspendTransaction(database) {
            ModelRoutingSettingsTable.insertIgnore {
                it[id] = SINGLETON_ID
                it[autoRouteEnabled] = false
                it[schedulerEnabled] = true
                it[defaultStrategy] = RoutingStrategy.ADAPTIVE.value
                it[defaultPriorityMode] = RoutingPriorityMode.HARD.value
                it[updatedAt] = 0
            }
            val current = ModelRoutingSettingsTable.selectAll()
                .where { ModelRoutingSettingsTable.id eq SINGLETON_ID }
                .forUpdate()
                .single()
                .toSettings()
            val updated = transform(current)
            val updatedAt = nowMs()
            ModelRoutingSettingsTable.update({ ModelRoutingSettingsTable.id eq SINGLETON_ID }) {
                it[autoRouteEnabled] = updated.autoRouteEnabled
                it[schedulerEnabled] = updated.schedulerEnabled
                it[defaultStrategy] = updated.defaultStrategy.value
                it[defaultPriorityMode] = updated.defaultPriorityMode.value
                it[ModelRoutingSettingsTable.updatedAt] = updatedAt
            }
            updated.copy(updatedAt = updatedAt)
        }

    suspend fun save(settings: ModelRoutingSettings): ModelRoutingSettings = suspendTransaction(database) {
        val updatedAt = nowMs()
        ModelRoutingSettingsTable.upsert(ModelRoutingSettingsTable.id) {
            it[id] = SINGLETON_ID
            it[autoRouteEnabled] = settings.autoRouteEnabled
            it[schedulerEnabled] = settings.schedulerEnabled
            it[defaultStrategy] = settings.defaultStrategy.value
            it[defaultPriorityMode] = settings.defaultPriorityMode.value
            it[ModelRoutingSettingsTable.updatedAt] = updatedAt
        }
        settings.copy(updatedAt = updatedAt)
    }

    private fun ResultRow.toSettings() = ModelRoutingSettings(
        autoRouteEnabled = this[ModelRoutingSettingsTable.autoRouteEnabled],
        schedulerEnabled = this[ModelRoutingSettingsTable.schedulerEnabled],
        defaultStrategy = this[ModelRoutingSettingsTable.defaultStrategy].let(RoutingStrategy::fromValue)
            ?: RoutingStrategy.ADAPTIVE,
        defaultPriorityMode = this[ModelRoutingSettingsTable.defaultPriorityMode].let(RoutingPriorityMode::fromValue)
            ?: RoutingPriorityMode.HARD,
        updatedAt = this[ModelRoutingSettingsTable.updatedAt],
    )

    companion object {
        private const val SINGLETON_ID = 1
    }
}
