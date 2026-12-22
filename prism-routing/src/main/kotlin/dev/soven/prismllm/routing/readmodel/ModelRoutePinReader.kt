package dev.soven.prismllm.routing.readmodel

const val MAX_MODEL_ROUTE_PREFERRED_CHANNELS = 3

/** Ordered channel preferences and per-model credential policies for a public model. */
data class ModelRoutePinSnapshot(
    val modelId: String,
    val revision: Long,
    val pinnedChannelId: String?,
    val preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    val credentialOverrides: Map<CredentialRouteIdentity, ModelRouteCredentialOverride> = emptyMap(),
)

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
