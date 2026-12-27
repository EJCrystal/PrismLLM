package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelRouteResolverTest {
    private val resolver = ModelRouteResolver()

    @Test
    fun onlyExactMappingsOnPassthroughChannelsParticipateInMixedPools() {
        val standard = channel("standard")
        val native = channel("native").copy(requestPassthrough = true)
        assertNull(resolver.resolve("model-a", listOf(native)))
        val mixed = resolver.resolve("model-a", listOf(native, standard))
        assertEquals(listOf("standard"), mixed?.entries?.map { it.channelId })
        val exact = native.copy(modelMappings = listOf(ChannelModelRecord("upstream")))
        assertEquals(listOf("native"), resolver.resolve("upstream", listOf(exact))?.entries?.map { it.channelId })
    }

    @Test
    fun buildsPoolFromEnabledMappingsAndKeyModelGrants() {
        val first = channel("a", name = "Alpha", keys = listOf(key("a", "a-key", "upstream"), key("a", "wrong-key", "other")))
        val second = channel("b", name = "Beta", mapping = ChannelModelRecord("upstream-b", "model-a"), keys = listOf(key("b", "b-key", "upstream-b")))
        val disabled = channel("c", enabled = false)
        val inactive = channel("d", mapping = ChannelModelRecord("upstream", "model-a", catalogActive = false))

        val route = resolver.resolve("model-a", listOf(disabled, second, inactive, first))

        assertEquals(listOf("a-key", "b-key"), route?.entries?.map { it.credentialId })
        assertTrue(route?.configured == true)
        assertEquals(null, route?.pinnedChannelId)
    }

    @Test
    fun aCredentialIsOnlyOnePoolEntryWhenItSupportsSeveralAliases() {
        val multiModel = channel(
            "a",
            mappings = listOf(ChannelModelRecord("upstream", "model-a"), ChannelModelRecord("alias", "model-a")),
            keys = listOf(key("a", "a-key", "upstream", "alias")),
        )

        val route = resolver.resolve("model-a", listOf(multiModel))

        assertEquals(1, route?.entries?.size)
        assertEquals("a-key", route?.entries?.single()?.credentialId)
    }

    @Test
    fun pinnedChannelIsFirstAndChangesTheEffectiveFingerprint() {
        val first = channel("a", name = "Alpha")
        val second = channel("b", name = "Beta")
        val channels = listOf(second, first)
        val automatic = resolver.resolve("model-a", channels)!!
        val pinned = resolver.resolve("model-a", channels, ModelRoutePinSnapshot("model-a", 1, "b"))!!

        assertEquals(listOf("a-key", "b-key"), automatic.entries.map { it.credentialId })
        assertEquals(listOf("b-key", "a-key"), pinned.entries.map { it.credentialId })
        assertNotEquals(automatic.routeFingerprint, pinned.routeFingerprint)
        assertEquals("b", pinned.pinnedChannelId)
    }

    @Test
    fun threePreferredChannelsKeepTheirOrderAndChangeTheFingerprint() {
        val first = channel("a", name = "Alpha")
        val second = channel("b", name = "Beta")
        val third = channel("c", name = "Gamma")
        val fourth = channel("d", name = "Delta")
        val channels = listOf(first, second, third, fourth)

        val preferred = resolver.resolve(
            "model-a",
            channels,
            ModelRoutePinSnapshot("model-a", 1, "d", listOf("d", "b", "a", "c")),
        )!!
        val reordered = resolver.resolve(
            "model-a",
            channels,
            ModelRoutePinSnapshot("model-a", 1, "b", listOf("b", "d", "a")),
        )!!

        assertEquals(listOf("d", "b", "a"), preferred.preferredChannelIds)
        assertEquals(listOf("d-key", "b-key", "a-key", "c-key"), preferred.entries.map { it.credentialId })
        assertEquals("d", preferred.pinnedChannelId)
        assertNotEquals(preferred.routeFingerprint, reordered.routeFingerprint)
    }

    @Test
    fun deletedPreferredChannelsAreIgnoredAndCredentialPoliciesAffectTheFingerprint() {
        val first = channel("a", name = "Alpha")
        val second = channel("b", name = "Beta")
        val channels = listOf(first, second)
        val identity = CredentialRouteIdentity("b", CredentialRouteType.STATIC, "b-key")
        val missing = CredentialRouteIdentity("missing", CredentialRouteType.STATIC, "missing-key")

        val automatic = resolver.resolve("model-a", channels)!!
        val routed = resolver.resolve(
            "model-a",
            channels,
            ModelRoutePinSnapshot(
                modelId = "model-a",
                revision = 1,
                pinnedChannelId = null,
                preferredChannelIds = listOf("missing", "b"),
                credentialOverrides = mapOf(
                    identity to ModelRouteCredentialOverride(weight = 25, disabled = true),
                    missing to ModelRouteCredentialOverride(weight = 1),
                ),
            ),
        )!!

        assertEquals(listOf("b"), routed.preferredChannelIds)
        assertEquals("b", routed.pinnedChannelId)
        assertEquals(mapOf(identity to ModelRouteCredentialOverride(25, true)), routed.credentialOverrides)
        assertNotEquals(automatic.routeFingerprint, routed.routeFingerprint)

        val reweighted = resolver.resolve(
            "model-a",
            channels,
            ModelRoutePinSnapshot(
                modelId = "model-a",
                revision = 2,
                pinnedChannelId = null,
                preferredChannelIds = listOf("b"),
                credentialOverrides = mapOf(identity to ModelRouteCredentialOverride(weight = 50, disabled = true)),
            ),
        )!!
        assertNotEquals(routed.routeFingerprint, reweighted.routeFingerprint)
    }

    @Test
    fun missingModelMappingDoesNotCreateAPool() {
        assertNull(resolver.resolve("not-configured", listOf(channel("a"))))
    }

    @Test
    fun fingerprintTracksGrantedAliasesButNotInputOrderOrInactiveMappings() {
        val primary = ChannelModelRecord("upstream", "model-a")
        val alias = ChannelModelRecord("alias", "model-a")
        val inactive = ChannelModelRecord("inactive", "model-a", catalogActive = false)
        val original = channel("a", mappings = listOf(primary, alias), keys = listOf(key("a", "a-key", "upstream", "alias")))
        val other = channel("b")

        val fingerprint = resolver.resolve("model-a", listOf(original, other))?.routeFingerprint
        val reordered = original.copy(modelMappings = listOf(inactive, alias, primary))
        assertEquals(fingerprint, resolver.resolve("model-a", listOf(other, reordered))?.routeFingerprint)

        val reduced = original.copy(keys = listOf(key("a", "a-key", "upstream")))
        assertNotEquals(fingerprint, resolver.resolve("model-a", listOf(reduced, other))?.routeFingerprint)
    }

    private fun key(channelId: String, id: String, vararg models: String) = ChannelKeyRecord(
        id = id,
        channelId = channelId,
        name = id,
        credentialCiphertext = "cipher",
        credentialNonce = "nonce",
        credentialKeyVersion = 1,
        state = ChannelKeyState.ACTIVE,
        models = models.toList(),
        createdAt = 0,
        updatedAt = 0,
    )

    private fun channel(
        id: String,
        name: String = id,
        enabled: Boolean = true,
        mapping: ChannelModelRecord = ChannelModelRecord("upstream", "model-a"),
        mappings: List<ChannelModelRecord> = listOf(mapping),
        keys: List<ChannelKeyRecord> = listOf(key(id, "$id-key", "upstream")),
    ) = ChannelRecord(
        id = id,
        name = name,
        baseUrl = "https://example.invalid",
        authType = "bearer",
        protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
        enabled = enabled,
        createdAt = 0,
        updatedAt = 0,
        modelMappings = mappings,
        keys = keys,
    )
}
