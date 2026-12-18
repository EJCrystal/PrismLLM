package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.routing.readmodel.ModelRoutePinReader
import dev.soven.prismllm.routing.readmodel.ModelRoutePinSnapshot
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update

object ModelRoutePins : Table("model_route_pins") {
    val modelId = varchar("model_id", 200)
    val pinnedChannelId = varchar("pinned_channel_id", 36).references(Channels.id, onDelete = org.jetbrains.exposed.v1.core.ReferenceOption.SET_NULL).nullable()
    val revision = long("revision")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(modelId)
}

class ModelRoutePinRevisionChangedException : RuntimeException("渠道 pin 已变化，请刷新后再保存")

class ModelRoutePinRepository(private val database: Database) : ModelRoutePinReader {
    override suspend fun find(modelId: String): ModelRoutePinSnapshot? = suspendTransaction(database) {
        findInTransaction(modelId)
    }

    override suspend fun list(): List<ModelRoutePinSnapshot> = suspendTransaction(database) {
        listInTransaction()
    }

    fun findInTransaction(modelId: String): ModelRoutePinSnapshot? {
        requireTransaction()
        return ModelRoutePins.selectAll()
            .where { ModelRoutePins.modelId eq modelId }
            .singleOrNull()
            ?.toSnapshot()
    }

    fun listInTransaction(): List<ModelRoutePinSnapshot> {
        requireTransaction()
        return ModelRoutePins.selectAll()
            .orderBy(ModelRoutePins.modelId to SortOrder.ASC)
            .map { it.toSnapshot() }
    }

    suspend fun save(
        modelId: String,
        pinnedChannelId: String?,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit = {},
    ): ModelRoutePinSnapshot = suspendTransaction(database) {
        saveInTransaction(modelId, pinnedChannelId, expectedRevision, validate)
    }

    internal fun saveInTransaction(
        modelId: String,
        pinnedChannelId: String?,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit,
    ): ModelRoutePinSnapshot {
        requireTransaction()
        require(modelId.length in 1..200)
        require(pinnedChannelId == null || pinnedChannelId.length in 1..36)
        require(expectedRevision >= 0)
        if (pinnedChannelId != null) {
            Channels.select(Channels.id).where { Channels.id eq pinnedChannelId }.forUpdate().singleOrNull()
        }
        val now = System.currentTimeMillis()
        ModelRoutePins.insertIgnore {
            it[ModelRoutePins.modelId] = modelId
            it[ModelRoutePins.pinnedChannelId] = null
            it[revision] = 0
            it[updatedAt] = now
        }
        val current = ModelRoutePins.selectAll()
            .where { ModelRoutePins.modelId eq modelId }
            .forUpdate()
            .single()
        if (current[ModelRoutePins.revision] != expectedRevision) throw ModelRoutePinRevisionChangedException()
        validate(current.toSnapshot())
        ModelRoutePins.update({ ModelRoutePins.modelId eq modelId }) {
            it[ModelRoutePins.pinnedChannelId] = pinnedChannelId
            it[revision] = expectedRevision + 1
            it[updatedAt] = now
        }
        return ModelRoutePinSnapshot(modelId, expectedRevision + 1, pinnedChannelId)
    }

    private fun ResultRow.toSnapshot() = ModelRoutePinSnapshot(
        modelId = this[ModelRoutePins.modelId],
        revision = this[ModelRoutePins.revision],
        pinnedChannelId = this[ModelRoutePins.pinnedChannelId],
    )

    private fun requireTransaction() {
        check(TransactionManager.current().db === database) { "model route pin transaction database mismatch" }
    }
}
