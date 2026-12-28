package dev.soven.prismllm.api

import dev.soven.prismllm.requestlog.domain.ForwardingDetails
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol

/** 一次尝试共用协议决策和日志描述。 */
internal data class ForwardingPlan(val protocol: GatewayProtocol?, val mode: String, val modelRewritten: Boolean)

internal fun forwardingPlan(
    candidate: RouteCandidate, incoming: GatewayProtocol, model: String, search: Boolean, webSocket: Boolean,
): ForwardingPlan {
    val channel = candidate.channel
    val protocol = when {
        search -> GatewayProtocol.CHAT_COMPLETIONS
        incoming in channel.protocols -> incoming
        channel.requestPassthrough -> null
        else -> channel.protocols.firstOrNull { ProtocolConversion.supports(incoming, it) }
    }
    val mode = when {
        webSocket -> "websocket"
        channel.requestPassthrough -> "passthrough"
        search -> "search"
        protocol != incoming -> "conversion"
        else -> "standard"
    }
    return ForwardingPlan(protocol, mode, model != candidate.upstreamModel)
}

internal fun PreparedUpstreamRequest?.describeForwarding(stream: Boolean, socket: Boolean): ForwardingDetails {
    val native = this?.passthrough
    return ForwardingDetails(
        transport = when { socket -> "websocket"; this == null -> "http"; stream -> "sse"; else -> "http" },
        queryHandling = native?.queryHandling ?: "managed",
        bodyHandling = when { this == null -> "search"; native != null -> "original"; else -> "serialized" },
        forwardedHeaders = native?.forwardedCount,
        filteredHeaders = native?.filteredCount,
        systemPromptApplied = this?.policy?.replacesPrompt,
        overridesConfigured = this?.policy?.configuredOverrides,
    )
}
