package dev.soven.prismllm.proxy

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.shared.domain.GatewayProtocol
import io.ktor.http.encodeURLPathPart

/** Gemini places the model and streaming action in the URL; the other protocols use JSON model/stream. */
fun upstreamRequestUrl(
    baseUrl: String,
    protocol: GatewayProtocol,
    model: String,
    stream: Boolean = false,
): String {
    val base = baseUrl.trimEnd('/')
    if (protocol != GatewayProtocol.GEMINI) return base + requireNotNull(protocol.endpointPath)
    val action = if (stream) "streamGenerateContent" else "generateContent"
    val modelPath = model.removePrefix("models/").encodeURLPathPart()
    return "$base/models/$modelPath:$action" + if (stream) "?alt=sse" else ""
}

fun upstreamRequestUrl(
    channel: ChannelRecord,
    protocol: GatewayProtocol,
    model: String,
    stream: Boolean = false,
): String = upstreamRequestUrl(channel.baseUrlFor(protocol), protocol, model, stream)

fun ChannelRecord.modelListProtocol(): GatewayProtocol? =
    modelListProtocol(protocols, authType, protocolAuthTypes, protocolBaseUrls)

fun ChannelRecord.modelListProtocolCandidates(): List<GatewayProtocol?> =
    modelListProtocolCandidates(protocols, authType, protocolAuthTypes, protocolBaseUrls)

/**
 * The model-list endpoint is protocol-neutral, but its URL and auth headers
 * still need one protocol context. Prefer explicit Gemini/Messages overrides, then
 * legacy special auth, other configured overrides, a protocol with a base URL
 * override, and a single declared protocol.
 */
fun modelListProtocol(
    protocols: List<GatewayProtocol>,
    authType: String,
    protocolAuthTypes: Map<String, String> = emptyMap(),
    protocolBaseUrls: Map<String, String> = emptyMap(),
): GatewayProtocol? {
    val explicitGemini = protocols.firstOrNull {
        it == GatewayProtocol.GEMINI && protocolAuthTypes.containsKey(it.value)
    }
    val explicitMessages = protocols.firstOrNull {
        it == GatewayProtocol.MESSAGES && protocolAuthTypes.containsKey(it.value)
    }
    val explicitOther = protocols.firstOrNull { protocolAuthTypes.containsKey(it.value) }
    val legacySpecial = when (authType) {
        "anthropic" -> GatewayProtocol.MESSAGES
        "google" -> GatewayProtocol.GEMINI
        else -> null
    }
    val overridden = protocols.firstOrNull { protocol ->
        protocolBaseUrls[protocol.value]?.isNotBlank() == true
    }
    return explicitGemini ?: explicitMessages ?: legacySpecial ?: explicitOther ?: overridden ?: protocols.singleOrNull()
}

/**
 * Ordered protocol contexts for the protocol-neutral model-list endpoint.
 * When the preferred protocol has its own base URL override while another
 * protocol still uses the channel base URL, try the channel-base protocols
 * first because /models conventionally lives at the channel root; the
 * preferred context remains available as a fallback.
 */
fun modelListProtocolCandidates(
    protocols: List<GatewayProtocol>,
    authType: String,
    protocolAuthTypes: Map<String, String> = emptyMap(),
    protocolBaseUrls: Map<String, String> = emptyMap(),
): List<GatewayProtocol?> {
    val preferred = modelListProtocol(protocols, authType, protocolAuthTypes, protocolBaseUrls)
    val inherited = protocols.filter { protocolBaseUrls[it.value].isNullOrBlank() }
    val ordered = when {
        preferred == null -> listOf(null) + protocols
        protocolBaseUrls[preferred.value]?.isNotBlank() == true && inherited.isNotEmpty() -> {
            val overridden = protocols.filter { !protocolBaseUrls[it.value].isNullOrBlank() }
            inherited + preferred + overridden.filter { it != preferred }
        }
        else -> listOf(preferred) + protocols.filter { it != preferred }
    }
    return ordered.distinct()
}

fun isGeminiRequestPath(path: String): Boolean =
    path == "/v1beta/models" || path.startsWith("/v1beta/models/") || path.startsWith("/v1/models/")
