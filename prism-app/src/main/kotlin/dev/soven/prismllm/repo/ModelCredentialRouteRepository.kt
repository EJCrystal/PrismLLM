package dev.soven.prismllm.repo

import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import dev.soven.prismllm.routing.readmodel.ModelCredentialRouteReader
import dev.soven.prismllm.routing.readmodel.ModelCredentialRouteSnapshot
import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update

/** One configured ordered route per public model. */
object ModelCredentialRoutes : Table("model_credential_routes") {
    val modelId = varchar("model_id", 200)
    val revision = long("revision")
    val mode = varchar("mode", 16).default("manual")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(modelId)
}

/** Identity rows intentionally have no credential foreign keys so deleted references remain inspectable. */
object ModelCredentialRouteEntries : Table("model_credential_route_entries") {
    val modelId = varchar("model_id", 200).references(ModelCredentialRoutes.modelId, onDelete = ReferenceOption.CASCADE)
    val position = integer("position")
    val channelId = varchar("channel_id", 36)
    val credentialType = varchar("credential_type", 16)
    val credentialId = varchar("credential_id", 36)

    override val primaryKey = PrimaryKey(modelId, position)

    init {
        uniqueIndex(modelId, channelId, credentialType, credentialId)
    }
}

class ModelCredentialRouteRevisionChangedException : RuntimeException("模型凭据顺序已变化，请刷新后再保存")

class ModelCredentialRouteRepository(private val database: Database) : ModelCredentialRouteReader {
    override suspend fun find(modelId: String): ModelCredentialRouteSnapshot? = suspendTransaction(database) {
        findInTransaction(modelId)
    }

    override suspend fun list(): List<ModelCredentialRouteSnapshot> = suspendTransaction(database) {
        listInTransaction()
    }

    private fun requireTransaction() {
        check(TransactionManager.current().db === database) { "model route repository transaction database mismatch" }
    }

    fun referencedCredentialIdsInTransaction(candidateIds: Set<String>): Set<String> {
        requireTransaction()
        if (candidateIds.isEmpty()) return emptySet()
        return ModelCredentialRouteEntries.select(ModelCredentialRouteEntries.credentialId)
            .where { ModelCredentialRouteEntries.credentialId inList candidateIds }
            .map { it[ModelCredentialRouteEntries.credentialId] }.toSet()
    }

    /** Cross-context snapshot reads reuse the caller's transaction without opening another transaction. */
    fun listInTransaction(): List<ModelCredentialRouteSnapshot> {
        requireTransaction()
        // 先读取路由主表行，再按模型附加条目；显式保存的空手动路由也必须在全局列表中出现。
        val routes = ModelCredentialRoutes.selectAll()
            .orderBy(ModelCredentialRoutes.modelId to SortOrder.ASC)
            .toList()
        val entriesByModel = ModelCredentialRouteEntries.selectAll()
            .orderBy(ModelCredentialRouteEntries.modelId to SortOrder.ASC, ModelCredentialRouteEntries.position to SortOrder.ASC)
            .toList()
            .groupBy { it[ModelCredentialRouteEntries.modelId] }
        return routes.map { route ->
            val modelId = route[ModelCredentialRoutes.modelId]
            ModelCredentialRouteSnapshot(
                modelId,
                route[ModelCredentialRoutes.revision],
                entriesByModel[modelId].orEmpty().mapNotNull(::identity),
                mode = ModelRouteMode.fromValue(route[ModelCredentialRoutes.mode]) ?: ModelRouteMode.MANUAL,
            )
        }
    }

    /** Full replacement guarded by the caller's last observed revision. */
    suspend fun save(
        modelId: String,
        expectedRevision: Long,
        entries: List<CredentialRouteIdentity>,
        mode: ModelRouteMode = ModelRouteMode.MANUAL,
        validate: (ModelCredentialRouteSnapshot) -> Unit = {},
    ): ModelCredentialRouteSnapshot = suspendTransaction(database) {
        require(modelId.length in 1..200)
        require(expectedRevision in 0 until Long.MAX_VALUE)
        require(entries.distinct().size == entries.size)
        require(entries.all { it.channelId.length in 1..36 && it.credentialId.length in 1..36 })
        val now = System.currentTimeMillis()
        val inserted = ModelCredentialRoutes.insertIgnore {
            it[ModelCredentialRoutes.modelId] = modelId
            it[revision] = 0
            it[updatedAt] = now
        }.insertedCount > 0
        val current = ModelCredentialRoutes.selectAll()
            .where { ModelCredentialRoutes.modelId eq modelId }
            .forUpdate()
            .single()
        val revision = current[ModelCredentialRoutes.revision]
        if (revision != expectedRevision) throw ModelCredentialRouteRevisionChangedException()

        val currentSnapshot = ModelCredentialRouteSnapshot(modelId, revision, entries(modelId), configured = !inserted)
        validate(currentSnapshot)
        ModelCredentialRouteEntries.deleteWhere { ModelCredentialRouteEntries.modelId eq modelId }
        entries.forEachIndexed { position, entry ->
            ModelCredentialRouteEntries.insert {
                it[ModelCredentialRouteEntries.modelId] = modelId
                it[ModelCredentialRouteEntries.position] = position
                it[channelId] = entry.channelId
                it[credentialType] = entry.credentialType.value
                it[credentialId] = entry.credentialId
            }
        }
        ModelCredentialRoutes.update({ ModelCredentialRoutes.modelId eq modelId }) {
            it[ModelCredentialRoutes.revision] = revision + 1
            it[ModelCredentialRoutes.mode] = mode.value
            it[updatedAt] = now
        }
        ModelCredentialRouteSnapshot(modelId, revision + 1, entries.toList(), mode = mode)
    }

    fun findInTransaction(modelId: String): ModelCredentialRouteSnapshot? {
        requireTransaction()
        // 先读取路由主表行：显式保存的空手动路由没有任何条目行，也必须保留模式与配置状态。
        val route = ModelCredentialRoutes.selectAll()
            .where { ModelCredentialRoutes.modelId eq modelId }
            .singleOrNull()
            ?: return null
        return ModelCredentialRouteSnapshot(
            modelId,
            route[ModelCredentialRoutes.revision],
            entries(modelId),
            mode = ModelRouteMode.fromValue(route[ModelCredentialRoutes.mode]) ?: ModelRouteMode.MANUAL,
        )
    }

    private fun identity(row: ResultRow): CredentialRouteIdentity? {
        val credentialId = row.getOrNull(ModelCredentialRouteEntries.credentialId) ?: return null
        return CredentialRouteIdentity(
            channelId = row[ModelCredentialRouteEntries.channelId],
            credentialType = CredentialRouteType.fromValue(row[ModelCredentialRouteEntries.credentialType]) ?: return null,
            credentialId = credentialId,
        )
    }

    private fun entries(modelId: String): List<CredentialRouteIdentity> =
        ModelCredentialRouteEntries.selectAll()
            .where { ModelCredentialRouteEntries.modelId eq modelId }
            .orderBy(ModelCredentialRouteEntries.position to SortOrder.ASC)
            .mapNotNull(::identity)
}
