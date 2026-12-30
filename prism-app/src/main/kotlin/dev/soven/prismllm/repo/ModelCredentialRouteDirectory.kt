package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.persistence.ChannelKeyModels
import dev.soven.prismllm.channel.persistence.ChannelKeys
import dev.soven.prismllm.channel.persistence.ChannelModels
import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import dev.soven.prismllm.shared.domain.GatewayProtocol
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction

/** Only public configuration metadata; credential/token columns are never read. */
internal data class ModelRouteCredentialMetadata(
    val identity: CredentialRouteIdentity,
    val channelName: String,
    val credentialName: String,
    val upstreamModels: List<String>,
    val protocols: List<String>,
    val selectable: Boolean,
    val reason: String?,
    val routeWeight: Int = 100,
    val routeDisabled: Boolean = false,
    val credentialState: String? = null,
)

internal data class ModelRoutePreferredChannelMetadata(
    val channelId: String,
    val channelName: String,
    val enabled: Boolean,
    val totalKeys: Int,
    val reason: String?,
)

internal data class ModelRouteChannel(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val protocols: List<GatewayProtocol>,
    val mappings: Map<String, List<String>>,
    val modelProtocols: Map<String, List<GatewayProtocol>> = emptyMap(),
) {
    fun protocolsFor(upstreamModel: String): List<GatewayProtocol> {
        val override = modelProtocols[upstreamModel] ?: return protocols
        val allowed = protocols.toSet()
        return override.filter { it in allowed }.distinct()
    }
}

internal data class ModelRouteCredential(
    val identity: CredentialRouteIdentity,
    val name: String,
    val state: ChannelKeyState,
    val routable: Boolean,
    val models: Set<String>,
) {
    fun supports(model: String): Boolean = model in models
}

internal class ModelCredentialRouteDirectorySnapshot(
    private val channels: Map<String, ModelRouteChannel>,
    private val credentials: Map<CredentialRouteIdentity, ModelRouteCredential>,
) {
    val modelIds: Set<String> = channels.values.flatMap { it.mappings.keys }.toSet()
    val channelIds: Set<String> = channels.keys

    fun available(modelId: String, overrides: Map<CredentialRouteIdentity, dev.soven.prismllm.routing.readmodel.ModelRouteCredentialOverride> = emptyMap()): List<ModelRouteCredentialMetadata> = credentials.keys
        .map { identity -> metadata(modelId, identity, overrides[identity]) }
        .filter { it.upstreamModels.isNotEmpty() }
        .sortedWith(compareBy({ it.channelName }, { it.credentialName }, { it.identity.credentialType.value }, { it.identity.credentialId }))

    /** 保留失去模型授权的首选渠道。已入池的密钥各自报告停用状态和路由策略。 */
    fun preferredChannels(
        modelId: String,
        preferredChannelIds: List<String>,
        candidates: List<ModelRouteCredentialMetadata>,
    ): List<ModelRoutePreferredChannelMetadata> {
        if (preferredChannelIds.isEmpty()) return emptyList()
        val keyCounts = credentials.keys.groupingBy { it.channelId }.eachCount()
        val candidateChannels = candidates.mapTo(HashSet()) { it.identity.channelId }
        return preferredChannelIds.map { id ->
            val channel = channels.getValue(id)
            val totalKeys = keyCounts[id] ?: 0
            val reason = when {
                !channel.enabled -> "channel_disabled"
                channel.mappings[modelId].isNullOrEmpty() -> "model_unmapped"
                totalKeys == 0 -> "credential_missing"
                id !in candidateChannels -> "model_unsupported"
                else -> null
            }
            ModelRoutePreferredChannelMetadata(id, channel.name, channel.enabled, totalKeys, reason)
        }
    }

    private fun metadata(modelId: String, identity: CredentialRouteIdentity, override: dev.soven.prismllm.routing.readmodel.ModelRouteCredentialOverride?): ModelRouteCredentialMetadata {
        val channel = channels[identity.channelId]
        val credential = credentials[identity]
        val upstreamModels = channel?.mappings?.get(modelId).orEmpty()
            .filter { credential?.supports(it) == true }.distinct().sorted()
        val protocols = when {
            channel == null -> emptyList()
            upstreamModels.isEmpty() -> channel.protocols.map { it.value }
            else -> upstreamModels.flatMap { channel.protocolsFor(it) }.distinct().map { it.value }
        }
        val baseReason = when {
            channel == null -> "channel_missing"
            credential == null -> "credential_missing"
            !channel.enabled -> "channel_disabled"
            !credential.routable -> "credential_disabled"
            upstreamModels.isEmpty() -> "model_unsupported"
            protocols.isEmpty() -> "protocol_unsupported"
            else -> null
        }
        val routeDisabled = override?.disabled == true
        val reason = baseReason ?: if (routeDisabled) "route_disabled" else null
        return ModelRouteCredentialMetadata(
            identity = identity,
            channelName = channel?.name ?: identity.channelId,
            credentialName = credential?.name ?: identity.credentialId,
            upstreamModels = upstreamModels,
            protocols = protocols,
            selectable = reason == null,
            reason = reason,
            routeWeight = override?.weight ?: 100,
            routeDisabled = routeDisabled,
            credentialState = credential?.state?.value,
        )
    }
}

/** Cross-context metadata projection owned by the application, not the routing module. */
internal class ModelCredentialRouteDirectory(private val database: Database) {
    suspend fun load(): ModelCredentialRouteDirectorySnapshot = suspendTransaction(database) { loadInTransaction() }

    fun loadInTransaction(): ModelCredentialRouteDirectorySnapshot {
        check(TransactionManager.current().db === database) { "model route directory transaction database mismatch" }
        val mappings = ChannelModels.select(
            ChannelModels.channelId, ChannelModels.upstreamModel, ChannelModels.canonicalModelId,
            ChannelModels.catalogActive, ChannelModels.protocols,
        ).filter { it[ChannelModels.catalogActive] }.groupBy { it[ChannelModels.channelId] }
        val channels = Channels.select(Channels.id, Channels.name, Channels.enabled, Channels.protocols, Channels.requestPassthrough)
            .where { Channels.kind eq "custom" }.associate { row ->
            val id = row[Channels.id]
            val channelMappings = mappings[id].orEmpty().filter { mapping ->
                val canonical = mapping[ChannelModels.canonicalModelId]
                !row[Channels.requestPassthrough] || canonical == null || canonical == mapping[ChannelModels.upstreamModel]
            }
            id to ModelRouteChannel(
                id = id,
                name = row[Channels.name],
                enabled = row[Channels.enabled],
                protocols = row[Channels.protocols].split(',').mapNotNull { GatewayProtocol.fromValue(it.trim()) }.distinct(),
                mappings = channelMappings.groupBy(
                    { it[ChannelModels.canonicalModelId] ?: it[ChannelModels.upstreamModel] },
                    { it[ChannelModels.upstreamModel] },
                ),
                modelProtocols = channelMappings.mapNotNull { m ->
                    GatewayProtocol.parseOrNull(m[ChannelModels.protocols])?.let { m[ChannelModels.upstreamModel] to it }
                }.toMap(),
            )
        }
        val keyModels = ChannelKeyModels.selectAll().groupBy { it[ChannelKeyModels.keyId] }
        val now = System.currentTimeMillis()
        val credentials = ChannelKeys.select(
            ChannelKeys.id, ChannelKeys.channelId, ChannelKeys.name, ChannelKeys.state,
            ChannelKeys.autoDisableUntil, ChannelKeys.probeUntil,
        )
            .map { row ->
                val id = row[ChannelKeys.id]
                val state = ChannelKeyState.fromValue(row[ChannelKeys.state])
                    ?: throw IllegalStateException("未知的渠道密钥状态")
                ModelRouteCredential(
                    identity = CredentialRouteIdentity(row[ChannelKeys.channelId], CredentialRouteType.STATIC, id),
                    name = row[ChannelKeys.name],
                    state = state,
                    routable = state.isRoutableAt(row[ChannelKeys.autoDisableUntil], row[ChannelKeys.probeUntil], now),
                    models = keyModels[id].orEmpty().map { it[ChannelKeyModels.upstreamModel] }.toSet(),
                )
            }
        return ModelCredentialRouteDirectorySnapshot(channels, credentials.associateBy { it.identity })
    }
}
