package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.persistence.ChannelKeys
import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.routing.readmodel.ModelRouteMatchType
import dev.soven.prismllm.routing.readmodel.ModelRouteProfile
import dev.soven.prismllm.routing.readmodel.ModelRouteRule
import dev.soven.prismllm.routing.readmodel.ModelRouteSelector
import dev.soven.prismllm.shared.error.badRequest
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID

object ModelRouteProfiles : Table("model_route_profiles") {
    val id = varchar("id", 36)
    val name = varchar("name", 100).uniqueIndex()
    val revision = long("revision")
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

object ModelRouteProfileEntries : Table("model_route_profile_entries") {
    val profileId = varchar("profile_id", 36).references(ModelRouteProfiles.id, onDelete = ReferenceOption.CASCADE)
    val position = integer("position")
    val selectorType = varchar("selector_type", 16)
    val channelId = varchar("channel_id", 36).nullable()
    val keyId = varchar("key_id", 36).nullable()
    val tag = varchar("tag", 64).nullable()

    override val primaryKey = PrimaryKey(profileId, position)
}

object ModelRouteRules : Table("model_route_rules") {
    val id = varchar("id", 36)
    val name = varchar("name", 100).uniqueIndex()
    val enabled = bool("enabled")
    val priority = integer("priority")
    val matchType = varchar("match_type", 16)
    val modelPattern = varchar("model_pattern", 200)
    val profileId = varchar("profile_id", 36).references(ModelRouteProfiles.id, onDelete = ReferenceOption.RESTRICT)
    val stop = bool("stop")
    val revision = long("revision")
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

class ModelRouteProfileRevisionChangedException : RuntimeException("路由模板已变化，请刷新后重试")
class ModelRouteRuleRevisionChangedException : RuntimeException("路由规则已变化，请刷新后重试")
class ModelRouteProfileInUseException : RuntimeException("路由模板仍被规则引用")

class ModelRouteRuleRepository(
    private val database: Database,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun listProfiles(): List<ModelRouteProfile> = suspendTransaction(database) { listProfilesInTransaction() }

    fun listProfilesInTransaction(): List<ModelRouteProfile> {
        requireTransaction()
        val entries = ModelRouteProfileEntries.selectAll()
            .orderBy(ModelRouteProfileEntries.profileId to SortOrder.ASC, ModelRouteProfileEntries.position to SortOrder.ASC)
            .groupBy { it[ModelRouteProfileEntries.profileId] }
        return ModelRouteProfiles.selectAll().orderBy(ModelRouteProfiles.name to SortOrder.ASC).map { row ->
            val id = row[ModelRouteProfiles.id]
            ModelRouteProfile(
                id = id,
                name = row[ModelRouteProfiles.name],
                selectors = entries[id].orEmpty().mapNotNull(::selector),
                revision = row[ModelRouteProfiles.revision],
            )
        }
    }

    suspend fun findProfile(id: String): ModelRouteProfile? = suspendTransaction(database) {
        listProfilesInTransaction().firstOrNull { it.id == id }
    }

    suspend fun saveProfile(
        id: String?,
        name: String,
        selectors: List<ModelRouteSelector>,
        expectedRevision: Long,
    ): ModelRouteProfile = suspendTransaction(database) {
        val now = nowMs()
        val profileId = id ?: UUID.randomUUID().toString()
        val existing = ModelRouteProfiles.selectAll().where { ModelRouteProfiles.id eq profileId }.forUpdate().singleOrNull()
        if (id != null && existing == null) throw ModelRouteProfileRevisionChangedException()
        if (existing != null && existing[ModelRouteProfiles.revision] != expectedRevision) {
            throw ModelRouteProfileRevisionChangedException()
        }
        val channelIds = selectors.filterIsInstance<ModelRouteSelector.Channel>().map { it.channelId }.distinct()
        if (channelIds.isNotEmpty()) {
            val channels = Channels.select(Channels.id).where { Channels.id inList channelIds }
                .orderBy(Channels.id).forUpdate().toList()
            if (channels.size != channelIds.size) {
                throw badRequest("invalid_model_route_selector", "所选渠道不存在或已被删除")
            }
        }
        selectors.filterIsInstance<ModelRouteSelector.ChannelKey>().forEach { selector ->
            val key = ChannelKeys.select(ChannelKeys.id)
                .where { (ChannelKeys.channelId eq selector.channelId) and (ChannelKeys.id eq selector.keyId) }
                .forUpdate()
                .singleOrNull()
            if (key == null) {
                throw badRequest("invalid_model_route_selector", "密钥不属于所选渠道或已被删除")
            }
        }
        if (existing == null) {
            if (expectedRevision != 0L) throw ModelRouteProfileRevisionChangedException()
            ModelRouteProfiles.insert {
                it[ModelRouteProfiles.id] = profileId
                it[ModelRouteProfiles.name] = name
                it[revision] = 0
                it[createdAt] = now
                it[updatedAt] = now
            }
        } else {
            ModelRouteProfiles.update({ ModelRouteProfiles.id eq profileId }) {
                it[ModelRouteProfiles.name] = name
                it[revision] = expectedRevision + 1
                it[updatedAt] = now
            }
        }
        ModelRouteProfileEntries.deleteWhere { ModelRouteProfileEntries.profileId eq profileId }
        selectors.forEachIndexed { position, selector ->
            ModelRouteProfileEntries.insert {
                it[ModelRouteProfileEntries.profileId] = profileId
                it[ModelRouteProfileEntries.position] = position
                when (selector) {
                    is ModelRouteSelector.Channel -> {
                        it[ModelRouteProfileEntries.selectorType] = "channel"
                        it[ModelRouteProfileEntries.channelId] = selector.channelId
                    }
                    is ModelRouteSelector.ChannelKey -> {
                        it[ModelRouteProfileEntries.selectorType] = "channel_key"
                        it[ModelRouteProfileEntries.channelId] = selector.channelId
                        it[ModelRouteProfileEntries.keyId] = selector.keyId
                    }
                    is ModelRouteSelector.ChannelTag -> {
                        it[ModelRouteProfileEntries.selectorType] = "channel_tag"
                        it[ModelRouteProfileEntries.tag] = selector.tag
                    }
                }
            }
        }
        val revision = if (existing == null) 0L else expectedRevision + 1
        ModelRouteProfile(profileId, name, selectors, revision)
    }

    suspend fun deleteProfile(id: String, expectedRevision: Long) = suspendTransaction(database) {
        val existing = ModelRouteProfiles.selectAll()
            .where { ModelRouteProfiles.id eq id }
            .forUpdate()
            .singleOrNull()
            ?: throw ModelRouteProfileRevisionChangedException()
        if (existing[ModelRouteProfiles.revision] != expectedRevision) {
            throw ModelRouteProfileRevisionChangedException()
        }
        if (ModelRouteRules.selectAll().where { ModelRouteRules.profileId eq id }.any()) {
            throw ModelRouteProfileInUseException()
        }
        ModelRouteProfiles.deleteWhere { ModelRouteProfiles.id eq id }
    }

    suspend fun listRules(): List<ModelRouteRule> = suspendTransaction(database) { listRulesInTransaction() }

    fun listRulesInTransaction(): List<ModelRouteRule> {
        requireTransaction()
        return ModelRouteRules.selectAll()
            .orderBy(ModelRouteRules.priority to SortOrder.ASC, ModelRouteRules.id to SortOrder.ASC)
            .map { row ->
                ModelRouteRule(
                    id = row[ModelRouteRules.id],
                    name = row[ModelRouteRules.name],
                    enabled = row[ModelRouteRules.enabled],
                    priority = row[ModelRouteRules.priority],
                    matchType = ModelRouteMatchType.fromValue(row[ModelRouteRules.matchType]) ?: ModelRouteMatchType.EXACT,
                    modelPattern = row[ModelRouteRules.modelPattern],
                    profileId = row[ModelRouteRules.profileId],
                    stop = row[ModelRouteRules.stop],
                    revision = row[ModelRouteRules.revision],
                )
            }
    }

    suspend fun findRule(id: String): ModelRouteRule? = suspendTransaction(database) {
        listRulesInTransaction().firstOrNull { it.id == id }
    }

    suspend fun saveRule(
        id: String?,
        name: String,
        enabled: Boolean,
        priority: Int,
        matchType: ModelRouteMatchType,
        modelPattern: String,
        profileId: String,
        stop: Boolean,
        expectedRevision: Long,
    ): ModelRouteRule = suspendTransaction(database) {
        val now = nowMs()
        val ruleId = id ?: UUID.randomUUID().toString()
        val existing = ModelRouteRules.selectAll().where { ModelRouteRules.id eq ruleId }.forUpdate().singleOrNull()
        if (id != null && existing == null) throw ModelRouteRuleRevisionChangedException()
        if (existing != null && existing[ModelRouteRules.revision] != expectedRevision) {
            throw ModelRouteRuleRevisionChangedException()
        }
        val profile = ModelRouteProfiles.select(ModelRouteProfiles.id)
            .where { ModelRouteProfiles.id eq profileId }.forUpdate().singleOrNull()
        if (profile == null) throw badRequest("invalid_model_route_profile", "所选路由模板不存在或已被删除")
        if (existing == null) {
            if (expectedRevision != 0L) throw ModelRouteRuleRevisionChangedException()
            ModelRouteRules.insert {
                it[ModelRouteRules.id] = ruleId
                it[ModelRouteRules.name] = name
                it[ModelRouteRules.enabled] = enabled
                it[ModelRouteRules.priority] = priority
                it[ModelRouteRules.matchType] = matchType.value
                it[ModelRouteRules.modelPattern] = modelPattern
                it[ModelRouteRules.profileId] = profileId
                it[ModelRouteRules.stop] = stop
                it[revision] = 0
                it[createdAt] = now
                it[updatedAt] = now
            }
        } else {
            ModelRouteRules.update({ ModelRouteRules.id eq ruleId }) {
                it[ModelRouteRules.name] = name
                it[ModelRouteRules.enabled] = enabled
                it[ModelRouteRules.priority] = priority
                it[ModelRouteRules.matchType] = matchType.value
                it[ModelRouteRules.modelPattern] = modelPattern
                it[ModelRouteRules.profileId] = profileId
                it[ModelRouteRules.stop] = stop
                it[revision] = expectedRevision + 1
                it[updatedAt] = now
            }
        }
        val revision = if (existing == null) 0L else expectedRevision + 1
        ModelRouteRule(ruleId, name, enabled, priority, matchType, modelPattern, profileId, stop, revision)
    }

    suspend fun deleteRule(id: String, expectedRevision: Long) = suspendTransaction(database) {
        val existing = ModelRouteRules.selectAll()
            .where { ModelRouteRules.id eq id }
            .forUpdate()
            .singleOrNull()
            ?: throw ModelRouteRuleRevisionChangedException()
        if (existing[ModelRouteRules.revision] != expectedRevision) {
            throw ModelRouteRuleRevisionChangedException()
        }
        ModelRouteRules.deleteWhere { ModelRouteRules.id eq id }
    }

    private fun selector(row: org.jetbrains.exposed.v1.core.ResultRow): ModelRouteSelector? = when (row[ModelRouteProfileEntries.selectorType]) {
        "channel" -> row[ModelRouteProfileEntries.channelId]?.let { ModelRouteSelector.Channel(it) }
        "channel_key" -> {
            val channelId = row[ModelRouteProfileEntries.channelId]
            val keyId = row[ModelRouteProfileEntries.keyId]
            if (channelId != null && keyId != null) ModelRouteSelector.ChannelKey(channelId, keyId) else null
        }
        "channel_tag" -> row[ModelRouteProfileEntries.tag]?.let { ModelRouteSelector.ChannelTag(it) }
        else -> null
    }

    private fun requireTransaction() {
        check(TransactionManager.current().db === database) { "model route rule transaction database mismatch" }
    }
}
