package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.persistence.ChannelKeys
import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import dev.soven.prismllm.routing.readmodel.MAX_MODEL_ROUTE_PREFERRED_CHANNELS
import dev.soven.prismllm.routing.readmodel.ModelRouteCredentialOverride
import dev.soven.prismllm.routing.readmodel.ModelRoutePinReader
import dev.soven.prismllm.routing.readmodel.ModelRoutePinSnapshot
import dev.soven.prismllm.routing.readmodel.ModelRouteTarget
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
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

object ModelRoutePins : Table("model_route_pins") {
    val modelId = varchar("model_id", 200)
    val preferredTargets = text("preferred_targets").default("[]")
    val preferredChannelIds = text("preferred_channel_ids").default("[]")
    val pinnedChannelId = varchar("pinned_channel_id", 36).references(Channels.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val revision = long("revision")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(modelId)
}

@Serializable
private data class StoredRouteTarget(val channelId: String, val credentialId: String? = null)

object ModelRouteCredentialPolicies : Table("model_route_credential_policies") {
    val modelId = varchar("model_id", 200).references(ModelRoutePins.modelId, onDelete = ReferenceOption.CASCADE)
    val channelId = varchar("channel_id", 36).references(Channels.id, onDelete = ReferenceOption.CASCADE)
    val credentialId = varchar("credential_id", 36).references(ChannelKeys.id, onDelete = ReferenceOption.CASCADE)
    val weight = integer("weight")
    val disabled = bool("disabled")

    override val primaryKey = PrimaryKey(modelId, channelId, credentialId)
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
        val row = ModelRoutePins.selectAll()
            .where { ModelRoutePins.modelId eq modelId }
            .singleOrNull()
            ?: return null
        return row.toSnapshot(policiesInTransaction(modelId))
    }

    fun listInTransaction(): List<ModelRoutePinSnapshot> {
        requireTransaction()
        val policies = policiesByModelInTransaction()
        return ModelRoutePins.selectAll()
            .orderBy(ModelRoutePins.modelId to SortOrder.ASC)
            .map { row -> row.toSnapshot(policies[row[ModelRoutePins.modelId]].orEmpty()) }
    }

    suspend fun save(
        modelId: String,
        pinnedChannelId: String?,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit = {},
    ): ModelRoutePinSnapshot = suspendTransaction(database) {
        saveInTransaction(modelId, pinnedChannelId, expectedRevision, validate)
    }

    suspend fun saveRoute(
        modelId: String,
        preferredChannelIds: List<String>,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit = {},
    ): ModelRoutePinSnapshot = suspendTransaction(database) {
        saveRouteInTransaction(modelId, preferredChannelIds, expectedRevision, validate)
    }

    suspend fun saveCredentialPolicy(
        modelId: String,
        identity: CredentialRouteIdentity,
        weight: Int,
        disabled: Boolean,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit = {},
    ): ModelRoutePinSnapshot = suspendTransaction(database) {
        saveCredentialPolicyInTransaction(modelId, identity, weight, disabled, expectedRevision, validate)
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
        return saveRouteInTransaction(modelId, listOfNotNull(pinnedChannelId), expectedRevision, validate)
    }

    internal fun saveRouteInTransaction(
        modelId: String,
        preferredChannelIds: List<String>,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit = {},
        now: Long = System.currentTimeMillis(),
    ): ModelRoutePinSnapshot = saveTargetsInTransaction(
        modelId, preferredChannelIds.map { ModelRouteTarget(it.trim()) }, expectedRevision, validate, now,
    )

    internal fun saveTargetsInTransaction(
        modelId: String,
        preferredTargets: List<ModelRouteTarget>,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit = {},
        now: Long = System.currentTimeMillis(),
    ): ModelRoutePinSnapshot {
        requireTransaction()
        require(modelId.length in 1..200)
        require(expectedRevision >= 0)
        require(preferredTargets.size <= MAX_MODEL_ROUTE_PREFERRED_CHANNELS)
        require(preferredTargets.distinct().size == preferredTargets.size)
        val wholeChannels = mutableSetOf<String>()
        for ((channelId, credentialId) in preferredTargets) {
            require(channelId.length in 1..36 && channelId.none(Char::isISOControl))
            require(channelId !in wholeChannels) { "渠道内指定密钥须排在整个渠道之前" }
            if (credentialId == null) wholeChannels.add(channelId)
            else require(credentialId.length in 1..36 && credentialId.none(Char::isISOControl))
        }

        // 与渠道编辑统一锁顺序，先渠道、再密钥、最后模型，避免删除后写回失效的密钥顺位。
        val channelIds = preferredTargets.map { it.channelId }.distinct()
        val channels = Channels.select(Channels.id).where { Channels.id inList channelIds }
            .orderBy(Channels.id).forUpdate().map { it[Channels.id] }
        val keyIds = preferredTargets.mapNotNull { it.credentialId }
        val keys = if (keyIds.isEmpty()) emptyList() else ChannelKeys.select(ChannelKeys.channelId, ChannelKeys.id)
            .where { ChannelKeys.id inList keyIds }.orderBy(ChannelKeys.id).forUpdate()
            .map { ModelRouteTarget(it[ChannelKeys.channelId], it[ChannelKeys.id]) }
        ModelRoutePins.insertIgnore {
            it[ModelRoutePins.modelId] = modelId
            it[ModelRoutePins.preferredChannelIds] = "[]"
            it[ModelRoutePins.pinnedChannelId] = null
            it[revision] = 0
            it[updatedAt] = now
        }
        val current = ModelRoutePins.selectAll()
            .where { ModelRoutePins.modelId eq modelId }
            .forUpdate()
            .single()
        if (current[ModelRoutePins.revision] != expectedRevision) throw ModelRoutePinRevisionChangedException()
        val existing = current.toSnapshot(policiesInTransaction(modelId))
        validate(existing)
        require(channels.size == channelIds.size && keys.size == keyIds.size && preferredTargets.containsAll(keys)) {
            "首选渠道或密钥不存在"
        }
        val nextRevision = expectedRevision + 1
        ModelRoutePins.update({ ModelRoutePins.modelId eq modelId }) {
            it[ModelRoutePins.preferredTargets] = Json.encodeToString(preferredTargets.map { target ->
                StoredRouteTarget(target.channelId, target.credentialId)
            })
            it[ModelRoutePins.preferredChannelIds] = Json.encodeToString(channelIds)
            it[ModelRoutePins.pinnedChannelId] = channelIds.firstOrNull()
            it[revision] = nextRevision
            it[updatedAt] = now
        }
        return ModelRoutePinSnapshot(
            modelId = modelId,
            revision = nextRevision,
            pinnedChannelId = channelIds.firstOrNull(),
            preferredChannelIds = channelIds,
            preferredTargets = preferredTargets,
            credentialOverrides = existing.credentialOverrides,
        )
    }

    internal fun saveCredentialPolicyInTransaction(
        modelId: String,
        identity: CredentialRouteIdentity,
        weight: Int,
        disabled: Boolean,
        expectedRevision: Long,
        validate: (ModelRoutePinSnapshot) -> Unit = {},
        now: Long = System.currentTimeMillis(),
    ): ModelRoutePinSnapshot {
        requireTransaction()
        require(modelId.length in 1..200)
        require(identity.credentialType == CredentialRouteType.STATIC)
        require(identity.channelId.length in 1..36 && identity.channelId.none(Char::isISOControl))
        require(identity.credentialId.length in 1..36 && identity.credentialId.none(Char::isISOControl))
        require(weight in 1..100)
        require(expectedRevision >= 0)
        Channels.select(Channels.id).where { Channels.id eq identity.channelId }.forUpdate().singleOrNull()
        ChannelKeys.select(ChannelKeys.id).where { ChannelKeys.id eq identity.credentialId }.forUpdate().singleOrNull()
        ModelRoutePins.insertIgnore {
            it[ModelRoutePins.modelId] = modelId
            it[ModelRoutePins.preferredChannelIds] = "[]"
            it[ModelRoutePins.pinnedChannelId] = null
            it[revision] = 0
            it[updatedAt] = now
        }
        val row = ModelRoutePins.selectAll()
            .where { ModelRoutePins.modelId eq modelId }
            .forUpdate()
            .single()
        if (row[ModelRoutePins.revision] != expectedRevision) throw ModelRoutePinRevisionChangedException()
        val existing = row.toSnapshot(policiesInTransaction(modelId))
        validate(existing)
        ModelRouteCredentialPolicies.deleteWhere {
            (ModelRouteCredentialPolicies.modelId eq modelId) and
                (ModelRouteCredentialPolicies.channelId eq identity.channelId) and
                (ModelRouteCredentialPolicies.credentialId eq identity.credentialId)
        }
        if (weight != 100 || disabled) {
            ModelRouteCredentialPolicies.insert {
                it[ModelRouteCredentialPolicies.modelId] = modelId
                it[ModelRouteCredentialPolicies.channelId] = identity.channelId
                it[ModelRouteCredentialPolicies.credentialId] = identity.credentialId
                it[ModelRouteCredentialPolicies.weight] = weight
                it[ModelRouteCredentialPolicies.disabled] = disabled
            }
        }
        val nextRevision = expectedRevision + 1
        ModelRoutePins.update({ ModelRoutePins.modelId eq modelId }) {
            it[revision] = nextRevision
            it[updatedAt] = now
        }
        return existing.copy(
            revision = nextRevision,
            credentialOverrides = policiesInTransaction(modelId),
        )
    }

    private fun policiesInTransaction(modelId: String): Map<CredentialRouteIdentity, ModelRouteCredentialOverride> =
        ModelRouteCredentialPolicies.selectAll()
            .where { ModelRouteCredentialPolicies.modelId eq modelId }
            .associate { row -> row.toOverride() }

    private fun policiesByModelInTransaction(): Map<String, Map<CredentialRouteIdentity, ModelRouteCredentialOverride>> =
        ModelRouteCredentialPolicies.selectAll()
            .groupBy { it[ModelRouteCredentialPolicies.modelId] }
            .mapValues { (_, rows) -> rows.associate { row -> row.toOverride() } }

    private fun ResultRow.toOverride(): Pair<CredentialRouteIdentity, ModelRouteCredentialOverride> =
        CredentialRouteIdentity(
            this[ModelRouteCredentialPolicies.channelId],
            CredentialRouteType.STATIC,
            this[ModelRouteCredentialPolicies.credentialId],
        ) to ModelRouteCredentialOverride(
            weight = this[ModelRouteCredentialPolicies.weight],
            disabled = this[ModelRouteCredentialPolicies.disabled],
        )

    private fun ResultRow.toSnapshot(
        credentialOverrides: Map<CredentialRouteIdentity, ModelRouteCredentialOverride>,
    ): ModelRoutePinSnapshot {
        val targets = Json.decodeFromString<List<StoredRouteTarget>>(this[ModelRoutePins.preferredTargets])
            .map { ModelRouteTarget(it.channelId, it.credentialId) }
        val channelIds = targets.map { it.channelId }.distinct()
        return ModelRoutePinSnapshot(
            modelId = this[ModelRoutePins.modelId],
            revision = this[ModelRoutePins.revision],
            pinnedChannelId = channelIds.firstOrNull(),
            preferredChannelIds = channelIds,
            preferredTargets = targets,
            credentialOverrides = credentialOverrides,
        )
    }

    private fun requireTransaction() {
        check(TransactionManager.current().db === database) { "model route pin transaction database mismatch" }
    }
}
