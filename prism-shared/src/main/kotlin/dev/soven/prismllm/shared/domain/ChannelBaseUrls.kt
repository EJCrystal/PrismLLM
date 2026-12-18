package dev.soven.prismllm.shared.domain

/**
 * Resolves the base URL for one outbound protocol.
 * An absent or blank protocol override deliberately falls back to the legacy channel-level value.
 */
fun effectiveBaseUrl(
    channelBaseUrl: String,
    protocolBaseUrls: Map<String, String> = emptyMap(),
    protocol: GatewayProtocol? = null,
): String = protocol?.value?.let { protocolBaseUrls[it]?.trim()?.takeIf(String::isNotEmpty) } ?: channelBaseUrl
