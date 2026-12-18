package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.persistence.ChannelKeyModels
import dev.soven.prismllm.channel.persistence.ChannelKeys
import dev.soven.prismllm.channel.persistence.ChannelModels
import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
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
)

internal data class ModelRouteChannel(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val protocols: List<GatewayProtocol>,
    val mappings: Map<String, List<String>>,
)

internal data class ModelRouteCredential(
    val identity: CredentialRouteIdentity,
    val name: String,
    val routable: Boolean,
    val models: Set<String>,
) {
    fun supports(model: String): Boolean = model in models
}

internal class ModelCredentialRouteDirectorySnapshot(
    private val channels: Map<String, ModelRouteChannel>,
    private val credentials: Map<CredentialRouteIdentity, ModelRouteCredential>,
    private val excludedChannelIds: Set<String>,
) {
    val modelIds: Set<String> = channels.values.filter { it.enabled }.flatMap { it.mappings.keys }.toSet()

    fun isExcludedChannel(channelId: String): Boolean = channelId in excludedChannelIds

    fun available(modelId: String): List<ModelRouteCredentialMetadata> = credentials.keys
        .map { metadata(modelId, it) }
        .filter { it.upstreamModels.isNotEmpty() }
        .sortedWith(compareBy({ it.channelName }, { it.credentialName }, { it.identity.credentialType.value }, { it.identity.credentialId }))

    fun metadata(modelId: String, identity: CredentialRouteIdentity): ModelRouteCredentialMetadata {
        val channel = channels[identity.channelId]
        val credential = credentials[identity]
        val upstreamModels = channel?.mappings?.get(modelId).orEmpty()
            .filter { credential?.supports(it) == true }.distinct().sorted()
        val protocols = channel?.protocols.orEmpty()
            .map { it.value }
        val reason = when {
            channel == null -> "channel_missing"
            credential == null -> "credential_missing"
            !channel.enabled -> "channel_disabled"
            !credential.routable -> "credential_disabled"
            upstreamModels.isEmpty() -> "model_unsupported"
            protocols.isEmpty() -> "protocol_unsupported"
            else -> null
        }
        return ModelRouteCredentialMetadata(
            identity = identity,
            channelName = channel?.name ?: identity.channelId,
            credentialName = credential?.name ?: identity.credentialId,
            upstreamModels = upstreamModels,
            protocols = protocols,
            selectable = reason == null,
            reason = reason,
        )
    }
}

/** Cross-context metadata projection owned by the application, not the routing module. */
internal class ModelCredentialRouteDirectory(private val database: Database) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun load(): ModelCredentialRouteDirectorySnapshot = suspendTransaction(database) { loadInTransaction() }

    /** Called by save validation in the route transaction; lock parent channels before credential rows. */
    fun loadInTransaction(lock: Collection<CredentialRouteIdentity> = emptyList()): ModelCredentialRouteDirectorySnapshot {
        check(TransactionManager.current().db === database) { "model route directory transaction database mismatch" }
        if (lock.isNotEmpty()) {
            Channels.select(Channels.id).where { Channels.id inList lock.map { it.channelId }.distinct().sorted() }
                .orderBy(Channels.id).forUpdate().toList()
            ChannelKeys.select(ChannelKeys.id).where {
                ChannelKeys.id inList lock.filter { it.credentialType == CredentialRouteType.STATIC }.map { it.credentialId }.sorted()
            }.orderBy(ChannelKeys.id).forUpdate().toList()
        }
        val mappings = ChannelModels.select(
            ChannelModels.channelId, ChannelModels.upstreamModel, ChannelModels.canonicalModelId, ChannelModels.catalogActive,
        ).filter { it[ChannelModels.catalogActive] }.groupBy { it[ChannelModels.channelId] }
        val channels = Channels.select(Channels.id, Channels.name, Channels.enabled, Channels.protocols)
            .where { Channels.kind eq "custom" }.associate { row ->
            val id = row[Channels.id]
            id to ModelRouteChannel(
                id = id,
                name = row[Channels.name],
                enabled = row[Channels.enabled],
                protocols = row[Channels.protocols].split(',').mapNotNull { GatewayProtocol.fromValue(it.trim()) }.distinct(),
                mappings = mappings[id].orEmpty().groupBy(
                    { it[ChannelModels.canonicalModelId] ?: it[ChannelModels.upstreamModel] },
                    { it[ChannelModels.upstreamModel] },
                ),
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
                    routable = state.isRoutableAt(row[ChannelKeys.autoDisableUntil], row[ChannelKeys.probeUntil], now),
                    models = keyModels[id].orEmpty().map { it[ChannelKeyModels.upstreamModel] }.toSet(),
                )
            }.toMutableList()
        val excludedChannelIds = Channels.select(Channels.id).where { Channels.kind neq "custom" }.map { it[Channels.id] }.toSet()
        return ModelCredentialRouteDirectorySnapshot(channels, credentials.associateBy { it.identity }, excludedChannelIds)
    }
}
