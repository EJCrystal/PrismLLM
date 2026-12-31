package dev.soven.prismllm.routing.readmodel

const val MAX_MODEL_ROUTE_PREFERRED_CHANNELS = 3

/** A null credential selects every eligible key in the channel. */
data class ModelRouteTarget(val channelId: String, val credentialId: String? = null) {
    fun matches(channelId: String, credentialId: String): Boolean =
        this.channelId == channelId && (this.credentialId == null || this.credentialId == credentialId)
}

/** A specific key can precede its own channel. Each candidate belongs to its first matching slot. */
internal fun List<ModelRouteTarget>.preferredRank(identity: CredentialRouteIdentity): Int? =
    indexOfFirst { it.matches(identity.channelId, identity.credentialId) }.takeIf { it >= 0 }?.plus(1)

/** Ordered preferences and per-model credential policies for a public model. */
data class ModelRoutePinSnapshot(
    val modelId: String,
    val revision: Long,
    val pinnedChannelId: String?,
    val preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    val credentialOverrides: Map<CredentialRouteIdentity, ModelRouteCredentialOverride> = emptyMap(),
    val preferredTargets: List<ModelRouteTarget> = emptyList(),
) {
    fun normalizedPreferredTargets(channelIds: Set<String>): List<ModelRouteTarget> = preferredTargets
        .ifEmpty { preferredChannelIds.ifEmpty { listOfNotNull(pinnedChannelId) }.map { ModelRouteTarget(it) } }
        .filter { it.channelId in channelIds }
        .distinct()
        .take(MAX_MODEL_ROUTE_PREFERRED_CHANNELS)
}

data class ModelRouteCredentialOverride(val weight: Int = 100, val disabled: Boolean = false)

/** Application-owned persistence port for per-model channel pins. */
interface ModelRoutePinReader {
    suspend fun find(modelId: String): ModelRoutePinSnapshot?
    suspend fun list(): List<ModelRoutePinSnapshot>
}

/** Automatically resolved pool of channel credentials that support a public model. */
data class ResolvedModelRouteSnapshot(
    val modelId: String,
    val routeFingerprint: Long,
    val entries: List<CredentialRouteIdentity>,
    val configured: Boolean,
    val pinnedChannelId: String?,
    val preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    val credentialOverrides: Map<CredentialRouteIdentity, ModelRouteCredentialOverride> = emptyMap(),
    val preferredTargets: List<ModelRouteTarget> = preferredChannelIds.map { ModelRouteTarget(it) },
)

enum class CredentialRouteType(val value: String) {
    STATIC("static"),
    ;

    companion object {
        fun fromValue(value: String): CredentialRouteType? = entries.firstOrNull { it.value == value }
    }
}

/** Stable identity of one credential in an automatically built model pool. */
data class CredentialRouteIdentity(
    val channelId: String,
    val credentialType: CredentialRouteType,
    val credentialId: String,
)
