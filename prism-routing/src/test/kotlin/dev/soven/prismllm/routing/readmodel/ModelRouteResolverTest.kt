package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.routing.domain.candidate.RoutingAccessScope
import dev.soven.prismllm.routing.domain.candidate.RoutingAllowedChannelKey
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.coroutines.runBlocking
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
    fun exactKeyAndChannelPreferencesShareOneRankAcrossAliasesAndPreserveScopedFallbacks() = runBlocking {
        val first = channel(
            "a",
            mappings = listOf(ChannelModelRecord("upstream", "model-a"), ChannelModelRecord("alias", "model-a")),
            keys = listOf(key("a", "paid", "upstream"), key("a", "gift", "upstream", "alias")),
        )
        val channels = listOf(first, channel("b"), channel("c"))
        val targets = listOf(ModelRouteTarget("a", "gift"), ModelRouteTarget("b", "b-key"), ModelRouteTarget("a"))
        val pin = ModelRoutePinSnapshot("model-a", 1, "a", preferredTargets = targets)
        val route = resolver.resolve("model-a", channels, pin)!!
        assertEquals(targets, route.preferredTargets)
        assertEquals(listOf("a", "b"), route.preferredChannelIds)
        assertEquals(listOf("gift", "b-key", "paid", "c-key"), route.entries.map { it.credentialId })

        val catalog = UpstreamModelCatalog { RoutingConfigurationSnapshot(channels, listOf(route)) }
        val all = catalog.resolve("model-a", GatewayProtocol.CHAT_COMPLETIONS)
        assertEquals(listOf(1, 1, 2, 3, null), all.candidates.map { it.preferredRank })
        assertEquals(all.candidates, catalog.findConfiguredRouteCandidates("model-a"))
        val denied = RoutingAccessScope(deniedChannelKeys = setOf(RoutingAllowedChannelKey("a", "gift")))
        val allowed = catalog.resolve("model-a", GatewayProtocol.CHAT_COMPLETIONS, scope = denied)
        assertEquals(listOf(2, 3, null), allowed.candidates.map { it.preferredRank })
        val onlyGift = resolver.resolve("model-a", channels, pin.copy(preferredTargets = targets.take(1)))!!
        val giftCatalog = UpstreamModelCatalog { RoutingConfigurationSnapshot(channels, listOf(onlyGift)) }
        val fallback = giftCatalog.resolve("model-a", GatewayProtocol.CHAT_COMPLETIONS, scope = denied)
        assertEquals(null, fallback.pinnedChannelId)
        assertEquals(emptyList(), fallback.preferredChannelIds)
        assertEquals(Int.MAX_VALUE, fallback.candidates.single { it.credential.id == "paid" }.preferenceOrder(fallback.preferredChannelIds))
    }

    @Test
    fun legacyCopyRecomputesPreferencesFromTheUpdatedChannelOrder() {
        val before = ModelRoutePinSnapshot("model-a", 1, "a")
        val after = before.copy(pinnedChannelId = "b", preferredChannelIds = listOf("b"))
        assertEquals(listOf(ModelRouteTarget("b")), after.normalizedPreferredTargets(setOf("a", "b")))
    }

    @Test
    fun onlyTheExactKeyGetsPriorityAndTheFingerprintTracksItsIdentityEvenWhenPoolOrderIsUnchanged() {
        val channels = listOf(channel("a", keys = listOf(key("a", "a1", "upstream"), key("a", "a2", "upstream"))))
        fun resolve(vararg targets: ModelRouteTarget) = resolver.resolve(
            "model-a", channels, ModelRoutePinSnapshot("model-a", 1, "a", preferredTargets = targets.toList()),
        )!!
        val exact = resolve(ModelRouteTarget("a", "a1"))
        val group = resolve(ModelRouteTarget("a"))
        val twoKeys = resolve(ModelRouteTarget("a", "a1"), ModelRouteTarget("a", "a2"))

        assertEquals(group.entries, exact.entries)
        assertEquals(twoKeys.entries, exact.entries)
        assertEquals(listOf(1, null), exact.entries.map { exact.preferredTargets.preferredRank(it) })
        assertEquals(listOf(1, 2), twoKeys.entries.map { twoKeys.preferredTargets.preferredRank(it) })
        assertNotEquals(group.routeFingerprint, exact.routeFingerprint)
        assertNotEquals(twoKeys.routeFingerprint, exact.routeFingerprint)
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
