package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpstreamModelCatalogProtocolOverrideTest {
    private fun key(id: String, models: List<String>) = ChannelKeyRecord(
        id = id,
        channelId = "ch-1",
        name = id,
        credentialCiphertext = "cipher",
        credentialNonce = "nonce",
        credentialKeyVersion = 1,
        state = ChannelKeyState.ACTIVE,
        priority = 1,
        models = models,
        createdAt = 0,
        updatedAt = 0,
    )

    @Test
    fun `resolve and listDirectModels apply per model protocol override`() = runBlocking {
        val channel = ChannelRecord(
            id = "ch-1",
            name = "AnyRouter",
            baseUrl = "https://anyrouter.example/v1",
            authType = "bearer",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI),
            enabled = true,
            createdAt = 0,
            updatedAt = 0,
            keys = listOf(key("k-1", listOf("gemini-4-neon", "gpt-5", "ordered-model"))),
            modelMappings = listOf(
                ChannelModelRecord("gemini-4-neon", protocols = listOf(GatewayProtocol.GEMINI)),
                ChannelModelRecord("gpt-5"),
                ChannelModelRecord(
                    "ordered-model",
                    protocols = listOf(GatewayProtocol.GEMINI, GatewayProtocol.CHAT_COMPLETIONS),
                ),
            ),
        )
        val routes = listOf(
            ResolvedModelRouteSnapshot(
                modelId = "gemini-4-neon",
                routeFingerprint = 1L,
                entries = listOf(CredentialRouteIdentity("ch-1", CredentialRouteType.STATIC, "k-1")),
                configured = true,
                pinnedChannelId = null,
            ),
            ResolvedModelRouteSnapshot(
                modelId = "gpt-5",
                routeFingerprint = 2L,
                entries = listOf(CredentialRouteIdentity("ch-1", CredentialRouteType.STATIC, "k-1")),
                configured = true,
                pinnedChannelId = null,
            ),
            ResolvedModelRouteSnapshot(
                modelId = "ordered-model",
                routeFingerprint = 3L,
                entries = listOf(CredentialRouteIdentity("ch-1", CredentialRouteType.STATIC, "k-1")),
                configured = true,
                pinnedChannelId = null,
            ),
        )
        val catalog = UpstreamModelCatalog(object : RoutingConfigurationReader {
            override suspend fun read(modelId: String?) = RoutingConfigurationSnapshot(listOf(channel), routes)
        })

        val geminiResolved = catalog.resolve("gemini-4-neon", GatewayProtocol.CHAT_COMPLETIONS, now = 0)
        assertTrue(geminiResolved.protocolReachable)
        assertEquals(1, geminiResolved.candidates.size)
        assertEquals(listOf(GatewayProtocol.GEMINI), geminiResolved.candidates.single().channel.protocols)

        val chatResolved = catalog.resolve("gpt-5", GatewayProtocol.CHAT_COMPLETIONS, now = 0)
        assertEquals(
            listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI),
            chatResolved.candidates.single().channel.protocols,
        )

        val orderedResolved = catalog.resolve("ordered-model", GatewayProtocol.CHAT_COMPLETIONS, now = 0)
        assertEquals(
            listOf(GatewayProtocol.GEMINI, GatewayProtocol.CHAT_COMPLETIONS),
            orderedResolved.candidates.single().channel.protocols,
        )

        val direct = catalog.listDirectModels().associateBy { it.publicId }
        assertEquals(listOf(GatewayProtocol.GEMINI), direct.getValue("gemini-4-neon").channel.protocols)
        assertEquals(
            listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI),
            direct.getValue("gpt-5").channel.protocols,
        )
        assertEquals(
            listOf(GatewayProtocol.GEMINI, GatewayProtocol.CHAT_COMPLETIONS),
            direct.getValue("ordered-model").channel.protocols,
        )
    }
}
