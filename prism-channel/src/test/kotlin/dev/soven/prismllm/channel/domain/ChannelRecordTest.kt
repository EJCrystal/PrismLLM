package dev.soven.prismllm.channel.domain

import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ChannelRecordTest {
    private fun key(
        id: String,
        priority: Int = 1,
        models: List<String> = listOf("m1"),
        state: ChannelKeyState = ChannelKeyState.ACTIVE,
    ) = ChannelKeyRecord(
        id = id,
        channelId = "channel-1",
        name = id,
        credentialCiphertext = "cipher",
        credentialNonce = "nonce",
        credentialKeyVersion = 1,
        state = state,
        priority = priority,
        models = models,
        createdAt = 0,
        updatedAt = 0,
    )

    private fun channel(keys: List<ChannelKeyRecord> = emptyList()) = ChannelRecord(
        id = "channel-1",
        name = "channel",
        baseUrl = "https://example.invalid",
        authType = "bearer",
        protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
        enabled = true,
        createdAt = 0,
        updatedAt = 0,
        keys = keys,
        modelMappings = listOf(ChannelModelRecord("m1"), ChannelModelRecord("m2")),
    )

    @Test
    fun `credentialsFor filters by model and orders by priority name id`() {
        val channel = channel(listOf(
            key("b"), key("a"), key("c", priority = 0),
            key("d", models = listOf("m2")), key("e", state = ChannelKeyState.MANUAL_DISABLED),
        ))
        assertEquals(listOf("c", "a", "b"), channel.credentialsFor("m1", now = 0).map { it.id })
    }

    @Test
    fun `routableCredentialCount ignores disabled and out-of-catalog keys`() {
        val channel = channel(listOf(
            key("authorized"), key("outside", models = listOf("m3")),
            key("disabled", state = ChannelKeyState.MANUAL_DISABLED),
        ))
        assertEquals(1, channel.routableCredentialCount(now = 0))
    }

    @Test
    fun `protocolsFor inherits channel protocols when absent and intersects overrides`() {
        val multi = channel().copy(
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI),
            modelMappings = listOf(
                ChannelModelRecord("gpt-5"),
                ChannelModelRecord("gemini-4-neon", protocols = listOf(GatewayProtocol.GEMINI)),
                ChannelModelRecord(
                    "stale-override",
                    protocols = listOf(GatewayProtocol.MESSAGES, GatewayProtocol.GEMINI),
                ),
                ChannelModelRecord(
                    "ordered-override",
                    protocols = listOf(GatewayProtocol.GEMINI, GatewayProtocol.CHAT_COMPLETIONS),
                ),
            ),
        )
        assertEquals(listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI), multi.protocolsFor("gpt-5"))
        assertEquals(listOf(GatewayProtocol.GEMINI), multi.protocolsFor("gemini-4-neon"))
        assertEquals(listOf(GatewayProtocol.GEMINI), multi.protocolsFor("stale-override"))
        assertEquals(
            listOf(GatewayProtocol.GEMINI, GatewayProtocol.CHAT_COMPLETIONS),
            multi.protocolsFor("ordered-override"),
        )
        assertEquals(listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI), multi.protocolsFor("unknown"))
        assertFailsWith<IllegalArgumentException> {
            ChannelModelRecord("invalid-empty", protocols = emptyList())
        }
    }
}
