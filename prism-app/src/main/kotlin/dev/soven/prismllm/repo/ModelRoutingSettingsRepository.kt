package dev.soven.prismllm.repo

import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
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
        return ModelRoutingSettings(
            autoRouteEnabled = row?.get(ModelRoutingSettingsTable.autoRouteEnabled) ?: false,
            schedulerEnabled = row?.get(ModelRoutingSettingsTable.schedulerEnabled) ?: true,
            defaultStrategy = row?.get(ModelRoutingSettingsTable.defaultStrategy)?.let(RoutingStrategy::fromValue)
                ?: RoutingStrategy.ADAPTIVE,
            defaultPriorityMode = row?.get(ModelRoutingSettingsTable.defaultPriorityMode)?.let(RoutingPriorityMode::fromValue)
                ?: RoutingPriorityMode.HARD,
            updatedAt = row?.get(ModelRoutingSettingsTable.updatedAt) ?: 0,
        )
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

    companion object {
        private const val SINGLETON_ID = 1
    }
}
