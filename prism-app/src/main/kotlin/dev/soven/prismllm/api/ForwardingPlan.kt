package dev.soven.prismllm.api

import dev.soven.prismllm.requestlog.domain.ForwardingDetails
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol

/** 一次尝试共用协议决策和日志描述。 */
internal data class ForwardingPlan(val protocol: GatewayProtocol?, val mode: String, val modelRewritten: Boolean)

internal fun forwardingPlan(
    candidate: RouteCandidate, incoming: GatewayProtocol, model: String, webSocket: Boolean,
): ForwardingPlan {
    val channel = candidate.channel
    val protocol = when {
        incoming in channel.protocols -> incoming
        channel.requestPassthrough -> null
        else -> channel.protocols.firstOrNull { ProtocolConversion.supports(incoming, it) }
    }
    val mode = when {
        webSocket -> "websocket"
        channel.requestPassthrough -> "passthrough"
        protocol != incoming -> "conversion"
        else -> "standard"
    }
    return ForwardingPlan(protocol, mode, model != candidate.upstreamModel)
}

internal fun PreparedUpstreamRequest.describeForwarding(stream: Boolean, socket: Boolean): ForwardingDetails {
    return ForwardingDetails(
        transport = when {
            socket -> "websocket"
            stream -> "sse"
            else -> "http"
        },
        queryHandling = passthrough?.queryHandling ?: "managed",
        bodyHandling = if (passthrough != null) "original" else "serialized",
        forwardedHeaders = passthrough?.forwardedCount,
        filteredHeaders = passthrough?.filteredCount,
        systemPromptApplied = policy?.replacesPrompt,
        overridesConfigured = policy?.configuredOverrides,
    )
}
