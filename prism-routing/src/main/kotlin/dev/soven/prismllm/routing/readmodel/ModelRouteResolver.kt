package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.channel.domain.ChannelRecord
import java.security.MessageDigest

/** Builds each model pool directly from active channel mappings and key model grants. */
class ModelRouteResolver {
    fun resolve(
        model: String,
        channels: List<ChannelRecord>,
        pin: ModelRoutePinSnapshot? = null,
    ): ResolvedModelRouteSnapshot? {
        val mappedChannels = channels.filter { channel ->
            channel.enabled && channel.modelMappings.any { it.catalogActive && it.publicModelId == model }
        }
        if (mappedChannels.isEmpty()) return null

        val entries = mappedChannels
            .flatMap { channel ->
                val upstreamModels = channel.modelMappings
                    .filter { it.catalogActive && it.publicModelId == model }
                    .map { it.upstreamModel }
                    .toSet()
                channel.keys.asSequence()
                    .filter { key -> upstreamModels.any(key::supports) }
                    .map { key ->
                        CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, key.id)
                    }
                    .toList()
            }
            .distinct()
            .sortedWith(
                compareBy<CredentialRouteIdentity> { it.channelId != pin?.pinnedChannelId }
                    .thenBy { identity -> channels.first { it.id == identity.channelId }.name }
                    .thenBy { it.channelId }
                    .thenBy { identity ->
                        channels.first { it.id == identity.channelId }.keys.first { it.id == identity.credentialId }.name
                    }
                    .thenBy { it.credentialId },
            )

        return ResolvedModelRouteSnapshot(
            modelId = model,
            routeFingerprint = fingerprint(model, pin?.pinnedChannelId, mappedChannels, entries),
            entries = entries,
            configured = true,
            pinnedChannelId = pin?.pinnedChannelId,
        )
    }

    private fun fingerprint(
        model: String,
        pinnedChannelId: String?,
        channels: List<ChannelRecord>,
        entries: List<CredentialRouteIdentity>,
    ): Long {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.updatePart(model)
        digest.updatePart(pinnedChannelId.orEmpty())
        entries.forEach { identity ->
            digest.updatePart(identity.channelId)
            digest.updatePart(identity.credentialType.value)
            digest.updatePart(identity.credentialId)
            val channel = channels.first { it.id == identity.channelId }
            channel.modelMappings.asSequence()
                .filter { it.catalogActive && it.publicModelId == model }
                .map { it.upstreamModel }
                .filter { upstream -> channel.keys.first { it.id == identity.credentialId }.supports(upstream) }
                .distinct()
                .sorted()
                .forEach { digest.updatePart(it) }
        }
        return digest.digest().take(8).fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xff) }
    }

    private fun MessageDigest.updatePart(value: String) {
        update(value.toByteArray(Charsets.UTF_8))
        update(0.toByte())
    }
}
