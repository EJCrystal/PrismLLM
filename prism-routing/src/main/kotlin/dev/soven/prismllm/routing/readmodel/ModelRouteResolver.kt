package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.channel.domain.ChannelRecord
import java.security.MessageDigest

/** Builds each model pool directly from active channel mappings and key model grants. */
class ModelRouteResolver {
    private data class PoolEntry(
        val identity: CredentialRouteIdentity,
        val channelName: String,
        val credentialName: String,
        val upstreamModels: List<String>,
    )

    fun resolve(
        model: String,
        channels: List<ChannelRecord>,
        pin: ModelRoutePinSnapshot? = null,
    ): ResolvedModelRouteSnapshot? {
        val channelIds = channels.asSequence().map { it.id }.toSet()
        val preferredChannelIds = (pin?.preferredChannelIds?.takeIf { it.isNotEmpty() } ?: listOfNotNull(pin?.pinnedChannelId))
            .filter { it in channelIds }
            .distinct()
            .take(MAX_MODEL_ROUTE_PREFERRED_CHANNELS)
        val preferredRank = preferredChannelIds.withIndex().associate { it.value to it.index }
        val mappedChannels = channels.filter { it.enabled }.mapNotNull { channel ->
            val upstreamModels = channel.modelMappings.asSequence()
                .filter { it.catalogActive && it.publicModelId == model && channel.canForwardModel(it) }
                .map { it.upstreamModel }.distinct().sorted().toList()
            if (upstreamModels.isEmpty()) null else channel to upstreamModels
        }
        if (mappedChannels.isEmpty()) return null

        val entries = mappedChannels
            .flatMap { (channel, upstreamModels) ->
                channel.keys.mapNotNull { key ->
                    val grantedModels = upstreamModels.filter(key::supports)
                    if (grantedModels.isEmpty()) null else PoolEntry(
                        CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, key.id),
                        channel.name, key.name, grantedModels,
                    )
                }
            }
            .distinctBy { it.identity }
            .sortedWith(
                compareBy<PoolEntry> { preferredRank[it.identity.channelId] ?: Int.MAX_VALUE }
                    .thenBy { it.channelName }
                    .thenBy { it.identity.channelId }
                    .thenBy { it.credentialName }
                    .thenBy { it.identity.credentialId },
            )
        val entryIdentities = entries.mapTo(HashSet()) { it.identity }
        val credentialOverrides = pin?.credentialOverrides.orEmpty().filterKeys { it in entryIdentities }

        return ResolvedModelRouteSnapshot(
            modelId = model,
            routeFingerprint = fingerprint(model, preferredChannelIds, credentialOverrides, entries),
            entries = entries.map { it.identity },
            configured = true,
            pinnedChannelId = preferredChannelIds.firstOrNull(),
            preferredChannelIds = preferredChannelIds,
            credentialOverrides = credentialOverrides,
        )
    }

    private fun fingerprint(
        model: String,
        preferredChannelIds: List<String>,
        credentialOverrides: Map<CredentialRouteIdentity, ModelRouteCredentialOverride>,
        entries: List<PoolEntry>,
    ): Long {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.updatePart(model)
        preferredChannelIds.forEach { digest.updatePart(it) }
        entries.forEach { entry ->
            val identity = entry.identity
            digest.updatePart(identity.channelId)
            digest.updatePart(identity.credentialType.value)
            digest.updatePart(identity.credentialId)
            entry.upstreamModels.forEach { digest.updatePart(it) }
        }
        credentialOverrides.entries.sortedWith(compareBy({ it.key.channelId }, { it.key.credentialType.value }, { it.key.credentialId })).forEach { (identity, override) ->
            digest.updatePart(identity.channelId)
            digest.updatePart(identity.credentialType.value)
            digest.updatePart(identity.credentialId)
            digest.updatePart(override.weight.toString())
            digest.updatePart(override.disabled.toString())
        }
        return digest.digest().take(8).fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xff) }
    }

    private fun MessageDigest.updatePart(value: String) {
        update(value.toByteArray(Charsets.UTF_8))
        update(0.toByte())
    }
}
