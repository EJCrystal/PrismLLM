package dev.soven.prismllm.routing.readmodel

/** Optional channel preference for a public model. */
data class ModelRoutePinSnapshot(
    val modelId: String,
    val revision: Long,
    val pinnedChannelId: String?,
)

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
