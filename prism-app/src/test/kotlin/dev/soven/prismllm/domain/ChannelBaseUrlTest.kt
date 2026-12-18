package dev.soven.prismllm.domain

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.effectiveBaseUrl
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

@Tag("unit")
class ChannelBaseUrlTest {
    @Test
    fun `protocol override wins and missing or blank entries inherit channel base url`() {
        val overrides = mapOf(
            GatewayProtocol.GEMINI.value to " https://anyrouter.top/v1beta ",
            GatewayProtocol.RESPONSES.value to "  ",
        )

        assertEquals(
            "https://anyrouter.top/v1beta",
            effectiveBaseUrl("https://anyrouter.top/v1", overrides, GatewayProtocol.GEMINI),
        )
        assertEquals(
            "https://anyrouter.top/v1",
            effectiveBaseUrl("https://anyrouter.top/v1", overrides, GatewayProtocol.RESPONSES),
        )
        assertEquals(
            "https://anyrouter.top/v1",
            effectiveBaseUrl("https://anyrouter.top/v1", overrides, GatewayProtocol.CHAT_COMPLETIONS),
        )
        assertEquals(
            "https://anyrouter.top/v1",
            effectiveBaseUrl("https://anyrouter.top/v1", overrides),
        )
    }

    @Test
    fun `channel resolves base url for each protocol without changing legacy behavior`() {
        val channel = ChannelRecord(
            id = "channel",
            name = "channel",
            baseUrl = "https://anyrouter.top/v1",
            authType = "bearer",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI),
            enabled = true,
            createdAt = 0,
            updatedAt = 0,
            protocolBaseUrls = mapOf(GatewayProtocol.GEMINI.value to "https://anyrouter.top/v1beta"),
        )

        assertEquals("https://anyrouter.top/v1beta", channel.baseUrlFor(GatewayProtocol.GEMINI))
        assertEquals("https://anyrouter.top/v1", channel.baseUrlFor(GatewayProtocol.CHAT_COMPLETIONS))
        assertEquals("https://anyrouter.top/v1", channel.baseUrlFor(null))
        assertEquals(
            "https://anyrouter.top/v1",
            channel.copy(protocolBaseUrls = emptyMap()).baseUrlFor(GatewayProtocol.GEMINI),
        )
    }
}
