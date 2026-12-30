package dev.soven.prismllm.channel.persistence

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelEgressProxy
import dev.soven.prismllm.channel.domain.ChannelEgressConfigurationException
import dev.soven.prismllm.channel.domain.validateChannelEgress
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelQuotaSettings
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyDisableMode
import dev.soven.prismllm.channel.domain.key.ChannelKeyDisablePolicyCodec
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.crypto.CredentialCipher
import dev.soven.prismllm.shared.crypto.EncryptedCredential
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.shared.domain.DailyResetSchedule
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID

/**
 * 请求覆盖配置会随版本增删字段，读取时忽略不认识的键：
 * 滚动升级期间旧实例可能把已删除的键写回，不能因此让渠道读不出来。
 */
private val requestOverridesJson = Json { ignoreUnknownKeys = true }

/** 新建渠道密钥的输入。凭据已加密。 */
data class NewChannelKey(
    val name: String,
    val credential: EncryptedCredential,
    val state: ChannelKeyState = ChannelKeyState.ACTIVE,
    val models: List<String> = emptyList(),
    val rateLimit: ChannelKeyRateLimitPolicy = ChannelKeyRateLimitPolicy(),
    val egressProxyId: String? = null,
    val quota: ChannelQuotaSettings? = null,
    val quotaCredential: EncryptedCredential? = null,
    val clearQuotaCredential: Boolean = false,
    val autoSyncModels: Boolean = false,
)

/** 更新渠道密钥的输入。credential 与 state 为空时分别保持原凭据和原状态。 */
data class ChannelKeyUpdate(
    val id: String? = null,
    val name: String,
    val credential: EncryptedCredential? = null,
    val state: ChannelKeyState? = null,
    val models: List<String> = emptyList(),
    /** `null` 表示保留该密钥已有的限流规则。 */
    val rateLimit: ChannelKeyRateLimitPolicy? = null,
    val stateVersion: Long? = null,
    val configVersion: Long? = null,
    val egressProxyId: String? = null,
    val clearEgressProxy: Boolean = false,
    val quota: ChannelQuotaSettings? = null,
    val quotaCredential: EncryptedCredential? = null,
    val clearQuotaCredential: Boolean = false,
    val autoSyncModels: Boolean? = null,
)

class ChannelKeyStateChangedException : RuntimeException("密钥状态已变化，请重新打开渠道编辑页面后再保存")
class ChannelKeyConfigChangedException : RuntimeException("密钥配置已变化，请重新打开渠道编辑页面后再保存")
class ChannelModelsChangedException : RuntimeException("渠道配置已变化，请刷新后重新操作")
class ChannelModelProtocolsInvalidException(message: String) : RuntimeException(message)

/**
 * 渠道持久化。渠道密钥只以密文写入，读取时不自动解密。
 *
 * @author 文杰
 * @since 2026-10-21
 */
class ChannelRepository(
    private val database: Database,
    private val credentialCipher: CredentialCipher,
    private val keyStateObserver: KeyStateObserver = KeyStateObserver {},
    private val includeEgressConfiguration: Boolean = true,
    private val validateEgressUrl: (String) -> Unit = {},
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val channelReadColumns = if (includeEgressConfiguration) Channels.columns else Channels.columns -
        setOf(Channels.egressProxies, Channels.protocolBaseUrls, Channels.requestPassthrough,
            Channels.requestPassthroughHeaders, Channels.responsesWebSocket)

    private fun channelRows() = Channels.select(channelReadColumns).where { Channels.isCustom() }

    /** Health overview needs only channel identities and enabled state, never credentials or relations. */
    suspend fun listHealthChannels(): Map<String, Boolean> = suspendTransaction(database) {
        Channels.select(Channels.id, Channels.enabled).where { Channels.isCustom() }.toList()
            .associate { row -> row[Channels.id] to row[Channels.enabled] }
    }

    suspend fun listNames(): Map<String, String> = suspendTransaction(database) {
        Channels.select(Channels.id, Channels.name).where { Channels.isCustom() }.associate { it[Channels.id] to it[Channels.name] }
    }

    suspend fun list(): List<ChannelRecord> = suspendTransaction(database) {
        listInTransaction()
    }

    /** 跨上下文配置快照读取；沿用调用方事务，不开启嵌套事务。 */
    fun listInTransaction(modelId: String? = null, preferredChannelIds: List<String> = emptyList()): List<ChannelRecord> {
        requireTransaction()
        val query = channelRows()
        if (modelId != null) {
            val ids = ChannelModels.select(ChannelModels.channelId).where {
                (ChannelModels.catalogActive eq true) and (
                    (ChannelModels.canonicalModelId eq modelId) or
                        (ChannelModels.canonicalModelId.isNull() and (ChannelModels.upstreamModel eq modelId))
                )
            }.mapTo(preferredChannelIds.toMutableSet()) { it[ChannelModels.channelId] }
            // 保留停用渠道供诊断。即使首选渠道暂时没有映射，它仍参与路由指纹计算。
            if (ids.isEmpty()) return emptyList()
            query.andWhere { Channels.id inList ids }
        }
        val rows = query.orderBy(Channels.name).toList()
        val ids = rows.map { it[Channels.id] }
        val modelsByChannel = loadChannelModelMappingsInTransaction(ids, includeProtocols = includeEgressConfiguration)
        val keysByChannel = loadChannelKeysInTransaction(ids, includeEgressConfiguration)
        val proxies = if (includeEgressConfiguration) loadEgressByChannel(ids.associateWith { keysByChannel[it].orEmpty() }) else emptyMap()
        return rows.map { row ->
            toRecord(row).copy(
                modelMappings = modelsByChannel[row[Channels.id]].orEmpty(),
                keys = keysByChannel[row[Channels.id]].orEmpty(),
                egressProxies = proxies[row[Channels.id]].orEmpty(),
            )
        }
    }

    suspend fun find(id: String): ChannelRecord? = suspendTransaction(database) {
        channelRows().andWhere { Channels.id eq id }.singleOrNull()?.let(::toRecordWithRelations)
    }

    /** 应用层跨仓储协调的唯一事务边界；InTransaction 方法不再开启嵌套事务。 */
    suspend fun <T> inTransaction(block: () -> T): T = suspendTransaction(database) { block() }

    private fun requireTransaction() {
        check(TransactionManager.current().db === database) { "channel repository transaction database mismatch" }
    }

    fun findInTransaction(id: String): ChannelRecord? {
        requireTransaction()
        return channelRows().andWhere { Channels.id eq id }.singleOrNull()?.let(::toRecordWithRelations)
    }

    suspend fun findByName(name: String): ChannelRecord? = suspendTransaction(database) {
        channelRows().andWhere { Channels.name eq name }.singleOrNull()?.let(::toRecordWithRelations)
    }

    suspend fun create(
        name: String,
        baseUrl: String,
        keys: List<NewChannelKey>,
        authType: String,
        protocols: List<GatewayProtocol> = GatewayProtocol.default,
        enabled: Boolean,
        modelMappings: List<ChannelModelRecord> = emptyList(),
        requestOverrides: UpstreamRequestOverrides = UpstreamRequestOverrides(),
        quota: ChannelQuotaSettings = ChannelQuotaSettings(),
        quotaCredential: EncryptedCredential? = null,
        protocolAuthTypes: Map<String, String> = emptyMap(),
        protocolBaseUrls: Map<String, String> = emptyMap(),
        egressProxies: List<ChannelEgressProxy> = emptyList(),
        requestPassthrough: Boolean = false,
        requestPassthroughHeaders: List<String> = emptyList(),
        responsesWebSocket: Boolean = false,
    ): ChannelRecord = suspendTransaction(database) {
        if (egressProxies.isNotEmpty()) validateChannelEgress(egressProxies, keys.map { it.egressProxyId })
        val storedProtocols = protocols.distinct()
        require(storedProtocols.isNotEmpty()) { "channel requires at least one protocol" }
        val now = nowMs()
        val id = UUID.randomUUID().toString()
        Channels.insert {
            it[Channels.id] = id
            it[Channels.name] = name
            it[Channels.baseUrl] = baseUrl
            it[Channels.authType] = authType
            it[Channels.protocolAuthTypes] = Json.encodeToString(protocolAuthTypes)
            it[Channels.protocolBaseUrls] = Json.encodeToString(protocolBaseUrls)
            it[Channels.protocols] = storedProtocols.joinToString(",") { protocol -> protocol.value }
            it[Channels.enabled] = enabled
            it[Channels.requestOverrides] = Json.encodeToString(requestOverrides)
            it[Channels.requestPassthrough] = requestPassthrough
            it[Channels.requestPassthroughHeaders] = Json.encodeToString(requestPassthroughHeaders)
            it[Channels.responsesWebSocket] = responsesWebSocket
            it[Channels.quotaSettings] = Json.encodeToString(quota)
            it.setQuotaCredential(quotaCredential, clear = false)
            if (modelMappings.isNotEmpty()) it[modelMappingRevision] = 1L
            it[createdAt] = now
            it[updatedAt] = now
        }
        val imported = saveLegacyProxies(id, egressProxies, creating = true).ids
        saveModels(id, emptyList(), modelMappings, now)
        saveKeys(id, keys.map { key ->
            ChannelKeyUpdate(
                name = key.name,
                credential = key.credential,
                state = key.state,
                models = key.models,
                rateLimit = key.rateLimit,
                egressProxyId = imported[key.egressProxyId] ?: key.egressProxyId,
                quota = key.quota,
                quotaCredential = key.quotaCredential,
                clearQuotaCredential = key.clearQuotaCredential,
                autoSyncModels = key.autoSyncModels,
            )
        }, now)
        Channels.selectAll().where { Channels.id eq id }.single().let(::toRecordWithRelations)
    }

    /** 行内开关只写渠道状态和版本。校验及更新共享完整表单、模型同步使用的父行锁。 */
    suspend fun updateEnabled(id: String, enabled: Boolean, expectedRevision: Long): ChannelRecord? = suspendTransaction(database) {
        val row = channelRows().andWhere { Channels.id eq id }.forUpdate().singleOrNull()
            ?: return@suspendTransaction null
        if (row[Channels.modelMappingRevision] != expectedRevision) throw ChannelModelsChangedException()
        if (row[Channels.enabled] == enabled) return@suspendTransaction toRecordWithRelations(row)
        val now = nowMs()
        val revision = updateLockedChannel(row, now, changed = true) { it[Channels.enabled] = enabled }
        toRecordWithRelations(row).copy(enabled = enabled, modelMappingRevision = revision, updatedAt = now)
    }

    suspend fun update(
        id: String,
        name: String,
        baseUrl: String,
        keys: List<ChannelKeyUpdate>? = null,
        authType: String?,
        protocols: List<GatewayProtocol>? = null,
        enabled: Boolean,
        modelMappings: List<ChannelModelRecord>? = null,
        requestOverrides: UpstreamRequestOverrides? = null,
        quota: ChannelQuotaSettings? = null,
        quotaCredential: EncryptedCredential? = null,
        clearQuotaCredential: Boolean = false,
        protocolAuthTypes: Map<String, String>? = null,
        protocolBaseUrls: Map<String, String>? = null,
        egressProxies: List<ChannelEgressProxy>? = null,
        expectedModelMappingRevision: Long? = null,
        requestPassthrough: Boolean? = null,
        requestPassthroughHeaders: List<String>? = null,
        responsesWebSocket: Boolean? = null,
    ): ChannelRecord? = suspendTransaction(database) {
        val now = nowMs()
        val existingChannel = channelRows()
            .andWhere { Channels.id eq id }
            .forUpdate()
            .singleOrNull() ?: return@suspendTransaction null
        if (expectedModelMappingRevision != null && existingChannel[Channels.modelMappingRevision] != expectedModelMappingRevision) {
            throw ChannelModelsChangedException()
        }
        val storedProtocols = protocols?.distinct()
        if (storedProtocols != null) require(storedProtocols.isNotEmpty()) { "channel requires at least one protocol" }
        val current = toRecord(existingChannel)
        val effectiveProtocols = storedProtocols ?: current.protocols
        val channelChanged = enabled != current.enabled || name != current.name || baseUrl != current.baseUrl ||
            current.quotaChanged(quota, quotaCredential, clearQuotaCredential) ||
            effectiveProtocols != current.protocols || (authType != null && authType != current.authType) ||
            (protocolAuthTypes != null && protocolAuthTypes != current.protocolAuthTypes) ||
            (protocolBaseUrls != null && protocolBaseUrls != current.protocolBaseUrls) ||
            (requestOverrides != null && requestOverrides != current.requestOverrides) ||
            (requestPassthrough != null && requestPassthrough != current.requestPassthrough) ||
            (responsesWebSocket != null && responsesWebSocket != current.responsesWebSocket) ||
            (requestPassthroughHeaders != null && requestPassthroughHeaders != current.requestPassthroughHeaders)
        val previousMappings = if (modelMappings != null || storedProtocols != null) modelsForInTransaction(id) else null
        val desiredMappings = previousMappings?.let { previous ->
            val submitted = modelMappings ?: previous
            validateModelProtocols(submitted.filter { it.catalogActive }, effectiveProtocols)
            // 提交的映射优先，其余休眠映射继续保留并裁去已经关闭的协议。
            val mappings = if (modelMappings == null) previous else submitted + previous.filterNot { it.catalogActive }
            mappings.map { if (it.catalogActive) it else pruneDormantProtocols(it, effectiveProtocols) }
        }
        val imported = egressProxies?.let {
            val existingBindings = ChannelKeys.select(ChannelKeys.id, ChannelKeys.egressProxyId)
                .where { ChannelKeys.channelId eq id }
                .associate { it[ChannelKeys.id] to it[ChannelKeys.egressProxyId] }
            val assignments = keys?.map { key ->
                if (key.clearEgressProxy) null else key.egressProxyId ?: existingBindings[key.id]
            } ?: existingBindings.values.toList()
            validateChannelEgress(egressProxies, assignments)
            saveLegacyProxies(id, egressProxies, creating = false)
        }
        val mappingsChanged = desiredMappings != null && saveModels(id, previousMappings.orEmpty(), desiredMappings, now)
        var advanceRevision = channelChanged || mappingsChanged || imported?.changed == true
        if (keys != null) {
            val updates = if (imported == null) keys else keys.map { key ->
                imported.ids[key.egressProxyId]?.let { key.copy(egressProxyId = it) } ?: key
            }
            saveKeys(id, updates, now)
            // 即使未提交协议和模型映射，保存密钥池也必须使其他管理员的旧表单失效。
            advanceRevision = true
        }
        updateLockedChannel(existingChannel, now, changed = advanceRevision) {
            it[Channels.name] = name
            it[Channels.baseUrl] = baseUrl
            if (authType != null) it[Channels.authType] = authType
            protocolAuthTypes?.let { value -> it[Channels.protocolAuthTypes] = Json.encodeToString(value) }
            protocolBaseUrls?.let { value -> it[Channels.protocolBaseUrls] = Json.encodeToString(value) }
            storedProtocols?.let { values ->
                it[Channels.protocols] = values.joinToString(",") { protocol -> protocol.value }
            }
            it[Channels.enabled] = enabled
            if (requestOverrides != null) it[Channels.requestOverrides] = Json.encodeToString(requestOverrides)
            if (requestPassthrough != null) it[Channels.requestPassthrough] = requestPassthrough
            if (requestPassthroughHeaders != null) it[Channels.requestPassthroughHeaders] = Json.encodeToString(requestPassthroughHeaders)
            if (responsesWebSocket != null) it[Channels.responsesWebSocket] = responsesWebSocket
            if (quota != null) it[Channels.quotaSettings] = Json.encodeToString(quota)
            it.setQuotaCredential(quotaCredential, clearQuotaCredential)
        }
        Channels.selectAll().where { Channels.id eq id }.single().let(::toRecordWithRelations)
    }

    fun syncKeyModelsInTransaction(
        source: ChannelRecord,
        key: ChannelKeyRecord,
        fetchedModels: Set<String>,
    ): Boolean {
        requireTransaction()
        require(fetchedModels.isNotEmpty())
        val locked = channelRows().andWhere { Channels.id eq source.id }.forUpdate().singleOrNull() ?: return false
        val channel = toRecordWithRelations(locked)
        if (!channel.enabled || channel.baseUrl != source.baseUrl ||
            channel.protocols != source.protocols || channel.authType != source.authType ||
            channel.protocolAuthTypes != source.protocolAuthTypes || channel.protocolBaseUrls != source.protocolBaseUrls ||
            channel.requestOverrides != source.requestOverrides ||
            channel.egressProxies != source.egressProxies
        ) return false
        val row = ChannelKeys.selectAll().where { ChannelKeys.id eq key.id }.forUpdate().singleOrNull() ?: return false
        val current = channel.keys.firstOrNull { it.id == key.id } ?: return false
        if (row[ChannelKeys.state] != ChannelKeyState.ACTIVE.value || row[ChannelKeys.stateVersion] != key.stateVersion ||
            !current.autoSyncModels || current.updatedAt != key.updatedAt || current.modelsSyncedAt != key.modelsSyncedAt ||
            current.models != key.models
        ) return false

        val now = System.currentTimeMillis()
        if (fetchedModels != current.models.toSet()) {
            val stillAuthorized = channel.keys.filter { it.id != key.id }.flatMap { it.models }.toSet() + fetchedModels
            val removed = current.models.toSet() - stillAuthorized
            val previous = channel.modelMappings.associateBy { it.upstreamModel }
            val mappings = channel.modelMappings.mapNotNull { mapping ->
                when {
                    mapping.upstreamModel in fetchedModels -> mapping.copy(catalogActive = true)
                    mapping.upstreamModel !in removed -> mapping
                    mapping.canonicalModelId != null || mapping.mappingSource != null || mapping.protocols != null -> mapping.copy(catalogActive = false)
                    else -> null
                }
            } + (fetchedModels - previous.keys).map { ChannelModelRecord(it) }
            saveModels(channel.id, channel.modelMappings, mappings, now)
            updateLockedChannel(locked, now, changed = true)
            replaceKeyModels(key.id, fetchedModels, now)
        }
        ChannelKeys.update({ ChannelKeys.id eq key.id }) { it[modelsSyncedAt] = now }
        return true
    }

    suspend fun replaceModels(id: String, modelMappings: List<ChannelModelRecord>): Boolean = suspendTransaction(database) {
        val channel = channelRows().andWhere { Channels.id eq id }.forUpdate().singleOrNull()
            ?: return@suspendTransaction false
        val now = System.currentTimeMillis()
        if (saveModels(id, modelsForInTransaction(id), modelMappings, now)) updateLockedChannel(channel, now, changed = true)
        true
    }

    suspend fun delete(id: String): Boolean = suspendTransaction(database) {
        Channels.deleteWhere { (Channels.id eq id) and Channels.isCustom() } > 0
    }

    suspend fun updateQuota(
        id: String,
        settings: ChannelQuotaSettings,
        credential: EncryptedCredential? = null,
        clearCredential: Boolean = false,
    ): ChannelRecord? = suspendTransaction(database) {
        val locked = Channels.select(channelReadColumns)
            .where { (Channels.id eq id) and Channels.isCustom() }
            .forUpdate().singleOrNull() ?: return@suspendTransaction null
        val channel = toRecordWithRelations(locked)
        val now = System.currentTimeMillis()
        val changed = channel.quotaChanged(settings, credential, clearCredential)
        val revision = updateLockedChannel(locked, now, changed) {
            it[Channels.quotaSettings] = Json.encodeToString(settings)
            it.setQuotaCredential(credential, clearCredential)
        }
        channel.copy(
            quota = settings, quotaCredential = if (clearCredential) null else credential ?: channel.quotaCredential,
            modelMappingRevision = revision, updatedAt = now,
        )
    }

    suspend fun modelsFor(channelId: String): Set<String> = suspendTransaction(database) {
        ChannelModels.selectAll()
            .where { (ChannelModels.channelId eq channelId) and (ChannelModels.catalogActive eq true) }
            .map { it[ChannelModels.upstreamModel] }
            .toSet()
    }

    suspend fun updateKeyQuota(
        channelId: String,
        keyId: String,
        settings: ChannelQuotaSettings,
        credential: EncryptedCredential? = null,
        clearCredential: Boolean = false,
    ): ChannelRecord? = suspendTransaction(database) {
        require(credential == null || !clearCredential)
        // 与整渠道编辑共用父行锁，避免密钥删除/替换时留下悬空配置或覆盖其他账户。
        val channel = channelRows().andWhere { Channels.id eq channelId }.forUpdate().singleOrNull()
            ?: return@suspendTransaction null
        ChannelKeys.selectAll().where { (ChannelKeys.id eq keyId) and (ChannelKeys.channelId eq channelId) }
            .forUpdate().singleOrNull() ?: return@suspendTransaction null
        val now = System.currentTimeMillis()
        val changed = saveKeyQuota(keyId, settings, credential, clearCredential, now)
        val revision = updateLockedChannel(channel, now, changed)
        toRecordWithRelations(channel).copy(updatedAt = now, modelMappingRevision = revision)
    }

    private fun saveKeyQuota(
        keyId: String,
        settings: ChannelQuotaSettings,
        credential: EncryptedCredential?,
        clearCredential: Boolean,
        now: Long,
    ): Boolean {
        require(credential == null || !clearCredential)
        val previous = ChannelKeyQuotaSettings.selectAll().where { ChannelKeyQuotaSettings.keyId eq keyId }.singleOrNull()
        val before = previous?.let { Json.decodeFromString<ChannelQuotaSettings>(it[ChannelKeyQuotaSettings.settings]) }
        val providerChanged = before != null && before.providerId != settings.providerId
        val beforeCredential = previous?.keyQuotaCredential()
        val changed = settings != before || (credential != null && credential != beforeCredential) ||
            (clearCredential && beforeCredential != null)
        fun UpdateBuilder<*>.setValues() {
            this[ChannelKeyQuotaSettings.settings] = Json.encodeToString(settings)
            this[ChannelKeyQuotaSettings.updatedAt] = now
            if (credential != null || clearCredential || providerChanged) {
                this[ChannelKeyQuotaSettings.credentialCiphertext] = credential?.ciphertext.orEmpty()
                this[ChannelKeyQuotaSettings.credentialNonce] = credential?.nonce.orEmpty()
                this[ChannelKeyQuotaSettings.credentialKeyVersion] = credential?.keyVersion ?: CredentialCipher.CURRENT_KEY_VERSION
            }
        }
        if (previous == null) ChannelKeyQuotaSettings.insert {
            it[ChannelKeyQuotaSettings.keyId] = keyId
            it.setValues()
        } else ChannelKeyQuotaSettings.update({ ChannelKeyQuotaSettings.keyId eq keyId }) { it.setValues() }
        return changed
    }

    private fun saveModels(
        channelId: String,
        previousMappings: List<ChannelModelRecord>,
        modelMappings: List<ChannelModelRecord>,
        now: Long,
    ): Boolean {
        val previous = previousMappings.associateBy { it.upstreamModel }
        val desired = modelMappings.distinctBy { it.upstreamModel }.associateBy { it.upstreamModel }
        if (previous == desired) return false
        (previous.keys - desired.keys).forEach { model ->
            ChannelModels.deleteWhere {
                (ChannelModels.channelId eq channelId) and (ChannelModels.upstreamModel eq model)
            }
        }
        desired.values.forEach { mapping ->
            if (previous[mapping.upstreamModel] == mapping) return@forEach
            fun UpdateBuilder<*>.setMapping() {
                this[ChannelModels.canonicalModelId] = mapping.canonicalModelId
                this[ChannelModels.mappingSource] = mapping.mappingSource
                this[ChannelModels.catalogActive] = mapping.catalogActive
                this[ChannelModels.protocols] = mapping.protocols
                    ?.distinct()
                    ?.takeIf { it.isNotEmpty() }
                    ?.joinToString(",") { it.value }
            }
            if (mapping.upstreamModel in previous) {
                ChannelModels.update({
                    (ChannelModels.channelId eq channelId) and (ChannelModels.upstreamModel eq mapping.upstreamModel)
                }) { it.setMapping() }
            } else {
                ChannelModels.insert {
                    it[ChannelModels.channelId] = channelId
                    it[upstreamModel] = mapping.upstreamModel
                    it.setMapping()
                    it[createdAt] = now
                }
            }
        }
        pruneKeyModels(channelId, desired.values.filter { it.catalogActive }.map { it.upstreamModel }.toSet())
        return true
    }

    /** 调用方已锁定渠道行。一次事务中任何配置变化都只在这里递增一次版本。 */
    private fun updateLockedChannel(
        locked: ResultRow,
        now: Long,
        changed: Boolean,
        write: (UpdateBuilder<*>) -> Unit = {},
    ): Long {
        val revision = locked[Channels.modelMappingRevision] + if (changed) 1L else 0L
        val updated = Channels.update({ (Channels.id eq locked[Channels.id]) and Channels.isCustom() }) {
            write(it)
            if (changed) it[modelMappingRevision] = revision
            it[updatedAt] = now
        }
        check(updated == 1) { "Expected to update one locked custom channel" }
        return revision
    }

    /** 渠道目录收缩时同步清理密钥上已不存在的模型引用。 */
    private fun pruneKeyModels(channelId: String, allowedModels: Set<String>) {
        val keyIds = ChannelKeys.select(ChannelKeys.id)
            .where { ChannelKeys.channelId eq channelId }
            .map { it[ChannelKeys.id] }
        keyIds.forEach { keyId ->
            if (allowedModels.isEmpty()) {
                ChannelKeyModels.deleteWhere { ChannelKeyModels.keyId eq keyId }
            } else {
                ChannelKeyModels.deleteWhere {
                    (ChannelKeyModels.keyId eq keyId) and (ChannelKeyModels.upstreamModel notInList allowedModels)
                }
            }
        }
    }

    /** 按 id 覆盖密钥集合；未出现在列表中的密钥会被删除。 */
    private fun saveKeys(channelId: String, keys: List<ChannelKeyUpdate>, now: Long) {
        val proxyUrls = lockProxyUrls(keys.mapNotNull { it.egressProxyId }.toSet())
        val existing = ChannelKeys.selectAll()
            .where { ChannelKeys.channelId eq channelId }
            .orderBy(ChannelKeys.id).forUpdate()
            .associateBy { it[ChannelKeys.id] }
        keys.mapNotNull { key -> key.egressProxyId?.takeUnless { it == existing[key.id]?.get(ChannelKeys.egressProxyId) } }
            .distinct().forEach { validateEgressUrl(proxyUrls.getValue(it)) }
        val allowedModels = ChannelModels.selectAll()
            .where { (ChannelModels.channelId eq channelId) and (ChannelModels.catalogActive eq true) }
            .map { it[ChannelModels.upstreamModel] }
            .toSet()
        val keptIds = mutableSetOf<String>()
        keys.forEach { key ->
            if (key.clearEgressProxy && key.egressProxyId != null) {
                throw ChannelEgressConfigurationException("不能同时绑定和清除密钥出口代理")
            }
            val keyId = when {
                key.id == null -> UUID.randomUUID().toString()
                key.id in existing -> key.id
                else -> throw IllegalArgumentException("channel key not found: ${key.id}")
            }
            keptIds += keyId
            if (keyId in existing) {
                val previous = existing.getValue(keyId)
                if (key.stateVersion != null && key.stateVersion != previous[ChannelKeys.stateVersion]) {
                    throw ChannelKeyStateChangedException()
                }
                if (key.configVersion != null && key.configVersion != previous[ChannelKeys.configVersion]) {
                    throw ChannelKeyConfigChangedException()
                }
                val previousState = ChannelKeyState.fromValue(previous[ChannelKeys.state])
                    ?: throw IllegalStateException("未知的渠道密钥状态: ${previous[ChannelKeys.state]}")
                // 自动停用状态只能由系统写入；保留 AUTO_PERMANENT 来源，人工恢复直接提交 ACTIVE。
                val targetState = when {
                    previousState == ChannelKeyState.AUTO_PERMANENT && key.state == ChannelKeyState.MANUAL_DISABLED ->
                        ChannelKeyState.AUTO_PERMANENT
                    else -> key.state ?: previousState
                }
                val stateChanged = targetState != previousState
                val resetHealth = key.credential != null || stateChanged
                val nextProxyId = if (key.clearEgressProxy) null else key.egressProxyId ?: previous[ChannelKeys.egressProxyId]
                ChannelKeys.update({
                    (ChannelKeys.id eq keyId) and (ChannelKeys.configVersion eq previous[ChannelKeys.configVersion])
                }) {
                    it[name] = key.name
                    it[egressProxyId] = nextProxyId
                    key.autoSyncModels?.let { value -> it[autoSyncModels] = value }
                    if (key.credential != null || nextProxyId != previous[ChannelKeys.egressProxyId] ||
                        (key.autoSyncModels != null && key.autoSyncModels != previous[ChannelKeys.autoSyncModels])
                    ) it[modelsSyncedAt] = null
                    key.credential?.let { credential ->
                        it[credentialCiphertext] = credential.ciphertext
                        it[credentialNonce] = credential.nonce
                        it[credentialKeyVersion] = credential.keyVersion
                    }
                    it[state] = targetState.value
                    it[updatedAt] = now
                    it[configVersion] = previous[ChannelKeys.configVersion] + 1
                    if (resetHealth) {
                        it[stateVersion] = previous[ChannelKeys.stateVersion] + 1
                        if (stateChanged) {
                            // 仅在状态实际变化时清空自动停用元数据；
                            // 仅换凭据且未改状态时保留停用元数据与临时停用到期时间。
                            it[autoDisabledAt] = null
                            it[autoDisableReason] = null
                            it[autoDisableUntil] = null
                            it[probeUntil] = null
                        }
                    }
                }
                if (resetHealth) ChannelKeyHealth.deleteWhere { ChannelKeyHealth.keyId eq keyId }
                if (stateChanged) {
                    val channelName = Channels.select(Channels.name).where { Channels.id eq channelId }.single()[Channels.name]
                    keyStateObserver.changed(KeyStateChange(
                        channelId, channelName, keyId, key.name, previousState, targetState,
                        if (targetState == ChannelKeyState.ACTIVE) "manual_recovery" else "manual_disable", now,
                    ))
                }
            } else {
                val credential = key.credential
                    ?: throw IllegalArgumentException("new channel key requires credential")
                ChannelKeys.insert {
                    it[id] = keyId
                    it[ChannelKeys.channelId] = channelId
                    it[name] = key.name
                    it[egressProxyId] = key.egressProxyId
                    it[credentialCiphertext] = credential.ciphertext
                    it[credentialNonce] = credential.nonce
                    it[credentialKeyVersion] = credential.keyVersion
                    it[state] = (key.state ?: ChannelKeyState.ACTIVE).value
                    it[autoSyncModels] = key.autoSyncModels ?: false
                    it[configVersion] = 0
                    it[createdAt] = now
                    it[updatedAt] = now
                }
            }
            val distinctModels = key.models.toSet()
            distinctModels.forEach { model ->
                require(model in allowedModels) { "channel key references unknown model: $model" }
            }
            replaceKeyModels(keyId, distinctModels, now)
            key.rateLimit?.let { saveRateLimit(keyId, it, now) }
            key.quota?.let { saveKeyQuota(keyId, it, key.quotaCredential, key.clearQuotaCredential, now) }
        }
        (existing.keys - keptIds).forEach { staleId ->
            ChannelKeys.deleteWhere { ChannelKeys.id eq staleId }
        }
    }

    private fun replaceKeyModels(keyId: String, models: Set<String>, now: Long) {
        ChannelKeyModels.deleteWhere { ChannelKeyModels.keyId eq keyId }
        models.forEach { model ->
            ChannelKeyModels.insert {
                it[ChannelKeyModels.keyId] = keyId
                it[upstreamModel] = model
                it[createdAt] = now
            }
        }
    }

    private fun saveRateLimit(keyId: String, policy: ChannelKeyRateLimitPolicy, now: Long) {
        val previousSchedule = ChannelKeyRateLimits.selectAll()
            .where { ChannelKeyRateLimits.keyId eq keyId }
            .singleOrNull()
            ?.let { row ->
                parseDailyResetSchedule(row[ChannelKeyRateLimits.dailyResetTimezone], row[ChannelKeyRateLimits.dailyResetTime])
            }
        val previousRevision = ChannelKeys.select(ChannelKeys.quotaResetRevision)
            .where { ChannelKeys.id eq keyId }
            .single()[ChannelKeys.quotaResetRevision]
        val resetRevision = if (previousSchedule != null && previousSchedule != policy.resetSchedule) {
            val previousPeriod = dailyQuotaPeriod(now, previousSchedule)
            val nextPeriod = dailyQuotaPeriod(now, policy.resetSchedule)
            if (previousPeriod != nextPeriod) previousRevision + 1 else previousRevision
        } else {
            previousRevision
        }
        ChannelKeys.update({ ChannelKeys.id eq keyId }) {
            it[quotaResetRevision] = resetRevision
        }
        ChannelKeyRateLimits.deleteWhere { ChannelKeyRateLimits.keyId eq keyId }
        if (policy.enabled || policy.hasAnyLimit || policy.resetSchedule != DailyResetSchedule()) {
            ChannelKeyRateLimits.insert {
                it[ChannelKeyRateLimits.keyId] = keyId
                it[enabled] = policy.enabled
                it[requestsPerMinute] = policy.requestsPerMinute
                it[maxConcurrentRequests] = policy.maxConcurrentRequests
                it[dailyRequestLimit] = policy.dailyRequestLimit
                it[dailyTokenLimit] = policy.dailyTokenLimit
                it[dailyUsdLimit] = policy.dailyUsdLimit
                it[dailyResetTimezone] = policy.resetSchedule.timezoneId
                it[dailyResetTime] = policy.resetSchedule.timeText
                it[updatedAt] = now
            }
        }
    }

    private fun toRecordWithRelations(row: ResultRow): ChannelRecord {
        val id = row[Channels.id]
        val keys = keysForInTransaction(id)
        return toRecord(row).copy(
            modelMappings = modelsForInTransaction(id),
            keys = keys,
            egressProxies = if (includeEgressConfiguration) loadEgressByChannel(mapOf(id to keys))[id].orEmpty() else emptyList(),
        )
    }

    private fun modelsForInTransaction(channelId: String): List<ChannelModelRecord> =
        loadChannelModelMappingsInTransaction(listOf(channelId), includeProtocols = includeEgressConfiguration)[channelId].orEmpty()

    private fun keysForInTransaction(channelId: String): List<ChannelKeyRecord> =
        loadChannelKeysInTransaction(listOf(channelId), includeEgressConfiguration)[channelId].orEmpty()

    private fun toRecord(row: ResultRow) = ChannelRecord(
        id = row[Channels.id],
        name = row[Channels.name],
        baseUrl = row[Channels.baseUrl],
        authType = row[Channels.authType],
        protocolAuthTypes = Json.decodeFromString<Map<String, String>>(row[Channels.protocolAuthTypes]),
        protocolBaseUrls = row.getOrNull(Channels.protocolBaseUrls)
            ?.let { Json.decodeFromString<Map<String, String>>(it) }
            .orEmpty(),
        protocols = GatewayProtocol.parse(row[Channels.protocols]),
        enabled = row[Channels.enabled],
        createdAt = row[Channels.createdAt],
        updatedAt = row[Channels.updatedAt],
        requestOverrides = requestOverridesJson.decodeFromString<UpstreamRequestOverrides>(row[Channels.requestOverrides]),
        requestPassthrough = row.getOrNull(Channels.requestPassthrough) ?: false,
        responsesWebSocket = row.getOrNull(Channels.responsesWebSocket) ?: false,
        requestPassthroughHeaders = row.getOrNull(Channels.requestPassthroughHeaders)?.let {
            Json.decodeFromString<List<String>>(it)
        }.orEmpty(),
        quota = Json.decodeFromString<ChannelQuotaSettings>(row[Channels.quotaSettings]),
        quotaCredential = row[Channels.quotaCredentialCiphertext].takeIf { it.isNotEmpty() }?.let {
            EncryptedCredential(it, row[Channels.quotaCredentialNonce], row[Channels.quotaCredentialKeyVersion])
        },
        keyDisableMode = ChannelKeyDisableMode.of(ChannelKeyDisablePolicyCodec.decode(row[Channels.keyDisablePolicy])),
        modelMappingRevision = row[Channels.modelMappingRevision],
    )

    private fun ChannelRecord.quotaChanged(settings: ChannelQuotaSettings?, credential: EncryptedCredential?, clear: Boolean) =
        (settings != null && settings != quota) || (credential != null && credential != quotaCredential) ||
            (clear && quotaCredential != null)

    private fun UpdateBuilder<*>.setQuotaCredential(credential: EncryptedCredential?, clear: Boolean) {
        require(credential == null || !clear) { "cannot replace and clear quota credential together" }
        if (credential != null || clear) {
            this[Channels.quotaCredentialCiphertext] = credential?.ciphertext.orEmpty()
            this[Channels.quotaCredentialNonce] = credential?.nonce.orEmpty()
            this[Channels.quotaCredentialKeyVersion] = credential?.keyVersion ?: CredentialCipher.CURRENT_KEY_VERSION
        }
    }
}

/** Batch-loads channel model mappings inside the caller's transaction. */
internal fun loadChannelModelMappingsInTransaction(
    channelIds: Collection<String>,
    includeProtocols: Boolean = true,
): Map<String, List<ChannelModelRecord>> {
    if (channelIds.isEmpty()) return emptyMap()
    val columns = if (includeProtocols) ChannelModels.columns else ChannelModels.columns - ChannelModels.protocols
    return ChannelModels.select(columns)
        .where { ChannelModels.channelId inList channelIds }
        .groupBy { it[ChannelModels.channelId] }
        .mapValues { (_, rows) ->
            rows.map {
                ChannelModelRecord(
                    upstreamModel = it[ChannelModels.upstreamModel],
                    canonicalModelId = it[ChannelModels.canonicalModelId],
                    mappingSource = it[ChannelModels.mappingSource],
                    catalogActive = it[ChannelModels.catalogActive],
                    protocols = GatewayProtocol.parseOrNull(it.getOrNull(ChannelModels.protocols)),
                )
            }.sortedBy { it.upstreamModel }
        }
}

internal fun ResultRow.toRateLimitPolicy(resetRevision: Long) = ChannelKeyRateLimitPolicy(
    enabled = this[ChannelKeyRateLimits.enabled],
    requestsPerMinute = this[ChannelKeyRateLimits.requestsPerMinute],
    maxConcurrentRequests = this[ChannelKeyRateLimits.maxConcurrentRequests],
    dailyRequestLimit = getOrNull(ChannelKeyRateLimits.dailyRequestLimit),
    dailyTokenLimit = getOrNull(ChannelKeyRateLimits.dailyTokenLimit),
    dailyUsdLimit = getOrNull(ChannelKeyRateLimits.dailyUsdLimit),
    resetSchedule = parseDailyResetSchedule(
        getOrNull(ChannelKeyRateLimits.dailyResetTimezone),
        getOrNull(ChannelKeyRateLimits.dailyResetTime),
    ),
    resetRevision = resetRevision,
)

private fun ResultRow.keyQuotaCredential(): EncryptedCredential? =
    this[ChannelKeyQuotaSettings.credentialCiphertext].takeIf { it.isNotEmpty() }?.let { ciphertext ->
        EncryptedCredential(ciphertext, this[ChannelKeyQuotaSettings.credentialNonce], this[ChannelKeyQuotaSettings.credentialKeyVersion])
    }

/** Batch-loads channel keys and their model sets inside the caller's transaction. */
internal fun loadChannelKeysInTransaction(
    channelIds: Collection<String>,
    includeEgressConfiguration: Boolean = true,
): Map<String, List<ChannelKeyRecord>> {
    if (channelIds.isEmpty()) return emptyMap()
    val columns = if (includeEgressConfiguration) {
        ChannelKeys.columns
    } else {
        // 旧迁移库（V73 回归）尚无 egress、每日额度重置代次与配置版本列；兼容读取时剔除。
        ChannelKeys.columns - setOf(
            ChannelKeys.egressProxyId,
            ChannelKeys.autoSyncModels,
            ChannelKeys.modelsSyncedAt,
            ChannelKeys.quotaResetRevision,
            ChannelKeys.configVersion,
        )
    }
    val keyRows = ChannelKeys.select(columns)
        .where { ChannelKeys.channelId inList channelIds }
        .orderBy(ChannelKeys.name to SortOrder.ASC, ChannelKeys.id to SortOrder.ASC)
        .toList()
    if (keyRows.isEmpty()) return emptyMap()
    val resetRevisions = if (includeEgressConfiguration) {
        keyRows.associate { it[ChannelKeys.id] to it[ChannelKeys.quotaResetRevision] }
    } else {
        emptyMap()
    }
    val modelsByKey = ChannelKeyModels.selectAll()
        .where { ChannelKeyModels.keyId inList keyRows.map { it[ChannelKeys.id] } }
        .groupBy { it[ChannelKeyModels.keyId] }
        .mapValues { (_, rows) -> rows.map { it[ChannelKeyModels.upstreamModel] }.sorted() }
    val rateLimitColumns = if (includeEgressConfiguration) {
        ChannelKeyRateLimits.columns
    } else {
        // 旧版本迁移库（V73 回归）尚无每日额度列，保持仅读原始 RPM/并发字段。
        ChannelKeyRateLimits.columns - setOf(
            ChannelKeyRateLimits.dailyRequestLimit,
            ChannelKeyRateLimits.dailyTokenLimit,
            ChannelKeyRateLimits.dailyUsdLimit,
            ChannelKeyRateLimits.dailyResetTimezone,
            ChannelKeyRateLimits.dailyResetTime,
        )
    }
    val rateLimitsByKey = ChannelKeyRateLimits.select(rateLimitColumns)
        .where { ChannelKeyRateLimits.keyId inList keyRows.map { it[ChannelKeys.id] } }
        .associate { row ->
            val keyId = row[ChannelKeyRateLimits.keyId]
            keyId to row.toRateLimitPolicy(resetRevisions[keyId] ?: 0)
        }
    val quotasByKey = ChannelKeyQuotaSettings.selectAll()
        .where { ChannelKeyQuotaSettings.keyId inList keyRows.map { it[ChannelKeys.id] } }
        .associateBy { it[ChannelKeyQuotaSettings.keyId] }
    return keyRows.groupBy { it[ChannelKeys.channelId] }.mapValues { (_, rows) ->
        rows.map { row ->
            val quotaRow = quotasByKey[row[ChannelKeys.id]]
            ChannelKeyRecord(
                id = row[ChannelKeys.id],
                channelId = row[ChannelKeys.channelId],
                name = row[ChannelKeys.name],
                credentialCiphertext = row[ChannelKeys.credentialCiphertext],
                credentialNonce = row[ChannelKeys.credentialNonce],
                credentialKeyVersion = row[ChannelKeys.credentialKeyVersion],
                state = ChannelKeyState.fromValue(row[ChannelKeys.state])
                    ?: throw IllegalStateException("未知的渠道密钥状态: ${row[ChannelKeys.state]}"),
                models = modelsByKey[row[ChannelKeys.id]].orEmpty(),
                rateLimit = rateLimitsByKey[row[ChannelKeys.id]] ?: ChannelKeyRateLimitPolicy(),
                egressProxyId = row.getOrNull(ChannelKeys.egressProxyId),
                autoSyncModels = row.getOrNull(ChannelKeys.autoSyncModels) ?: false,
                modelsSyncedAt = row.getOrNull(ChannelKeys.modelsSyncedAt),
                createdAt = row[ChannelKeys.createdAt],
                updatedAt = row[ChannelKeys.updatedAt],
                stateVersion = row[ChannelKeys.stateVersion],
                autoDisabledAt = row[ChannelKeys.autoDisabledAt],
                autoDisableReason = row[ChannelKeys.autoDisableReason],
                autoDisableUntil = row[ChannelKeys.autoDisableUntil],
                probeUntil = row[ChannelKeys.probeUntil],
                configVersion = row.getOrNull(ChannelKeys.configVersion) ?: 0,
                quota = quotaRow?.let { Json.decodeFromString<ChannelQuotaSettings>(it[ChannelKeyQuotaSettings.settings]) },
                quotaCredential = quotaRow?.keyQuotaCredential(),
            )
        }
    }
}

private fun validateModelProtocols(
    mappings: List<ChannelModelRecord>,
    allowedProtocols: List<GatewayProtocol>,
) {
    val allowed = allowedProtocols.toSet()
    for (mapping in mappings) {
        val override = mapping.protocols ?: continue
        val unsupported = override.filterNot { it in allowed }
        if (unsupported.isNotEmpty()) {
            throw ChannelModelProtocolsInvalidException(
                "模型「${mapping.upstreamModel}」的协议覆盖包含渠道未启用的协议: ${unsupported.joinToString(", ") { it.value }}",
            )
        }
    }
}

private fun pruneDormantProtocols(
    mapping: ChannelModelRecord,
    allowedProtocols: List<GatewayProtocol>,
): ChannelModelRecord {
    val override = mapping.protocols ?: return mapping
    val allowed = allowedProtocols.toSet()
    val kept = override.filter { it in allowed }.distinct().takeIf { it.isNotEmpty() }
    return mapping.copy(protocols = kept)
}
