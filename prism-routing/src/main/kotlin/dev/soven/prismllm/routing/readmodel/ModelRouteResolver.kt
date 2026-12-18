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
        val mappedChannels = channels.filter { it.enabled }.mapNotNull { channel ->
            val upstreamModels = channel.modelMappings.asSequence()
                .filter { it.catalogActive && it.publicModelId == model }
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
                compareBy<PoolEntry> { it.identity.channelId != pin?.pinnedChannelId }
                    .thenBy { it.channelName }
                    .thenBy { it.identity.channelId }
                    .thenBy { it.credentialName }
                    .thenBy { it.identity.credentialId },
            )

        return ResolvedModelRouteSnapshot(
            modelId = model,
            routeFingerprint = fingerprint(model, pin?.pinnedChannelId, entries),
            entries = entries.map { it.identity },
            configured = true,
            pinnedChannelId = pin?.pinnedChannelId,
        )
    }

    private fun fingerprint(
        model: String,
        pinnedChannelId: String?,
        entries: List<PoolEntry>,
    ): Long {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.updatePart(model)
        digest.updatePart(pinnedChannelId.orEmpty())
        entries.forEach { entry ->
            val identity = entry.identity
            digest.updatePart(identity.channelId)
            digest.updatePart(identity.credentialType.value)
            digest.updatePart(identity.credentialId)
            entry.upstreamModels.forEach { digest.updatePart(it) }
        }
        return digest.digest().take(8).fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xff) }
    }

    private fun MessageDigest.updatePart(value: String) {
        update(value.toByteArray(Charsets.UTF_8))
        update(0.toByte())
    }
}
