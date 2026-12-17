package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelRouteResolverTest {
    private val resolver = ModelRouteResolver()

    private fun key(channelId: String, id: String, priority: Int = 1) = ChannelKeyRecord(
        id = id,
        channelId = channelId,
        name = id,
        credentialCiphertext = "cipher",
        credentialNonce = "nonce",
        credentialKeyVersion = 1,
        state = ChannelKeyState.ACTIVE,
        priority = priority,
        models = listOf("upstream"),
        createdAt = 0,
        updatedAt = 0,
    )

    private fun channel(
        id: String,
        priority: Int = 1,
        tags: List<String> = emptyList(),
        keys: List<ChannelKeyRecord> = listOf(key(id, "$id-key")),
    ) = ChannelRecord(
        id = id,
        name = id,
        baseUrl = "https://example.invalid",
        authType = "bearer",
        protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
        enabled = true,
        createdAt = 0,
        updatedAt = 0,
        modelMappings = listOf(ChannelModelRecord("upstream", "model-a")),
        priority = priority,
        keys = keys,
        tags = tags,
    )

    @Test
    fun `auto route orders channels and keys by priority`() {
        val a = channel("a", priority = 1, keys = listOf(key("a", "a-2", 2), key("a", "a-1", 1)))
        val b = channel("b", priority = 2)
        val route = resolver.resolve("model-a", listOf(b, a), null, ModelRoutingSettings(autoRouteEnabled = true))
        assertEquals(listOf("a-1", "a-2", "b-key"), route!!.entries.map { it.credentialId })
        assertEquals(ModelRouteMode.AUTO, route.mode)
        assertEquals(ModelRouteSource.AUTO, route.source)
    }

    @Test
    fun `manual route wins over auto route`() {
        val a = channel("a")
        val b = channel("b")
        val manual = ModelCredentialRouteSnapshot(
            "model-a", 3,
            listOf(CredentialRouteIdentity("b", CredentialRouteType.STATIC, "b-key")),
        )
        val route = resolver.resolve("model-a", listOf(a, b), manual, ModelRoutingSettings(autoRouteEnabled = true))
        assertEquals(listOf("b-key"), route!!.entries.map { it.credentialId })
        assertEquals(ModelRouteMode.MANUAL, route.mode)
    }

    @Test
    fun matchedEmptyProfileDoesNotExpandTheGlobalAutoRoute() {
        val channel = channel("a")
        val profile = ModelRouteProfile("p", "restricted", emptyList(), 1)
        val rule = ModelRouteRule("r", "restricted", true, 0, ModelRouteMatchType.EXACT, "model-a", "p", true, 1)
        val route = resolver.resolve(
            "model-a", listOf(channel), null, ModelRoutingSettings(autoRouteEnabled = true),
            listOf(rule), mapOf("p" to profile),
        )!!
        assertEquals(emptyList(), route.entries)
        assertEquals(true, route.configured)
        assertEquals(ModelRouteMode.RULES, route.mode)
        assertEquals(ModelRouteSource.RULE, route.source)
    }

    @Test
    fun emptyRulesModeDoesNotFallBackToAutomaticRoutes() {
        val channel = channel("a")
        val manual = ModelCredentialRouteSnapshot("model-a", 1, emptyList(), mode = ModelRouteMode.RULES)
        val route = resolver.resolve("model-a", listOf(channel), manual, ModelRoutingSettings(autoRouteEnabled = true))
        assertEquals(emptyList(), route!!.entries)
        assertEquals(ModelRouteMode.RULES, route.mode)
        assertEquals(ModelRouteSource.RULE, route.source)
    }

    @Test
    fun effectiveRouteFingerprintChangesWithProfileSelectors() {
        val a = channel("a")
        val b = channel("b")
        val profile = ModelRouteProfile("p", "p", listOf(ModelRouteSelector.Channel("a")), 1)
        val changed = profile.copy(selectors = listOf(ModelRouteSelector.Channel("b")))
        val rule = ModelRouteRule("r", "r", true, 0, ModelRouteMatchType.EXACT, "model-a", "p", true, 1)
        val manual = ModelCredentialRouteSnapshot("model-a", 1, emptyList(), mode = ModelRouteMode.RULES)
        val initial = resolver.resolve("model-a", listOf(a, b), manual, ModelRoutingSettings(), listOf(rule), mapOf("p" to profile))!!
        val updated = resolver.resolve("model-a", listOf(a, b), manual, ModelRoutingSettings(), listOf(rule), mapOf("p" to changed))!!
        assertEquals(listOf("a-key"), initial.entries.map { it.credentialId })
        assertEquals(listOf("b-key"), updated.entries.map { it.credentialId })
        assertNotEquals(initial.routeFingerprint, updated.routeFingerprint)
    }

    @Test
    fun `disabled route stops the model`() {
        val manual = ModelCredentialRouteSnapshot("model-a", 1, emptyList(), mode = ModelRouteMode.DISABLED)
        assertNull(resolver.resolve("model-a", listOf(channel("a")), manual, ModelRoutingSettings(autoRouteEnabled = true)))
    }

    @Test
    fun `rules expand channel key and tag selectors and stop lower rules`() {
        val c1 = channel("c1")
        val c2 = channel("c2", keys = listOf(key("c2", "c2-key")))
        val c3 = channel("c3", tags = listOf("prod"))
        val profile = ModelRouteProfile(
            "p1", "primary",
            listOf(
                ModelRouteSelector.Channel("c1"),
                ModelRouteSelector.ChannelKey("c2", "c2-key"),
                ModelRouteSelector.ChannelTag("prod"),
            ),
            1,
        )
        val stopRule = ModelRouteRule("r1", "exact", true, 0, ModelRouteMatchType.EXACT, "model-a", "p1", true, 1)
        val lowerRule = ModelRouteRule("r2", "prefix", true, 10, ModelRouteMatchType.PREFIX, "model", "p2", false, 1)
        val p2 = ModelRouteProfile("p2", "lower", listOf(ModelRouteSelector.Channel("c1")), 1)
        val manual = ModelCredentialRouteSnapshot("model-a", 1, emptyList(), mode = ModelRouteMode.RULES)
        val route = resolver.resolveDetailed(
            "model-a", listOf(c1, c2, c3), manual, ModelRoutingSettings(),
            rules = listOf(lowerRule, stopRule), profiles = mapOf("p1" to profile, "p2" to p2),
        )
        assertEquals(listOf("c1-key", "c2-key", "c3-key"), route!!.entries.map { it.identity.credentialId })
        assertEquals(listOf("r1"), route.matchedRuleIds)
    }

    @Test
    fun `glob and regex match model families`() {
        val channel = channel("a")
        val profile = ModelRouteProfile("p", "p", listOf(ModelRouteSelector.Channel("a")), 1)
        val globRule = ModelRouteRule("g", "glob", true, 0, ModelRouteMatchType.GLOB, "model-*", "p", true, 1)
        val glob = resolver.resolve(
            "model-a", listOf(channel), null, ModelRoutingSettings(),
            rules = listOf(globRule), profiles = mapOf("p" to profile),
        )
        assertEquals(listOf("a-key"), glob!!.entries.map { it.credentialId })

        val regexRule = ModelRouteRule("r", "regex", true, 0, ModelRouteMatchType.REGEX, "^model-[a-z]$", "p", true, 1)
        val regex = resolver.resolve(
            "model-a", listOf(channel), null, ModelRoutingSettings(),
            rules = listOf(regexRule), profiles = mapOf("p" to profile),
        )
        assertEquals(listOf("a-key"), regex!!.entries.map { it.credentialId })
    }

    @Test
    fun `augment keeps manual entries first and appends rule entries`() {
        val a = channel("a")
        val b = channel("b")
        val profile = ModelRouteProfile("p", "p", listOf(ModelRouteSelector.Channel("b")), 1)
        val rule = ModelRouteRule("r", "r", true, 0, ModelRouteMatchType.EXACT, "model-a", "p", true, 1)
        val manual = ModelCredentialRouteSnapshot(
            "model-a", 1,
            listOf(CredentialRouteIdentity("a", CredentialRouteType.STATIC, "a-key")),
            mode = ModelRouteMode.AUGMENT,
        )
        val route = resolver.resolve(
            "model-a", listOf(a, b), manual, ModelRoutingSettings(),
            rules = listOf(rule), profiles = mapOf("p" to profile),
        )
        assertEquals(listOf("a-key", "b-key"), route!!.entries.map { it.credentialId })
    }

    @Test
    fun `decision records rule profile selector provenance and stops lower rules`() {
        val c1 = channel("c1")
        val c2 = channel("c2")
        val c3 = channel("c3", tags = listOf("prod"))
        val profile = ModelRouteProfile(
            "p1", "primary",
            listOf(
                ModelRouteSelector.Channel("c1"),
                ModelRouteSelector.ChannelKey("c2", "c2-key"),
                ModelRouteSelector.ChannelTag("prod"),
            ),
            1,
        )
        val stopRule = ModelRouteRule("r1", "exact", true, 0, ModelRouteMatchType.EXACT, "model-a", "p1", true, 1)
        val lowerRule = ModelRouteRule("r2", "lower", true, 10, ModelRouteMatchType.PREFIX, "model", "p2", false, 1)
        val p2 = ModelRouteProfile("p2", "lower", listOf(ModelRouteSelector.Channel("c1")), 1)
        val route = resolver.resolveDetailed(
            "model-a", listOf(c3, c2, c1), null, ModelRoutingSettings(autoRouteEnabled = true),
            rules = listOf(lowerRule, stopRule), profiles = mapOf("p1" to profile, "p2" to p2),
        )!!
        val decision = route.decision!!

        assertEquals(ModelRouteMode.RULES, decision.mode)
        assertEquals(ModelRouteSource.RULE, decision.source)
        assertEquals(ModelRouteDecisionModeSource.MATCHED_RULE, decision.modeSource)
        assertFalse(decision.explicitMode)
        assertTrue(decision.rulesApplied)
        assertFalse(decision.manualApplied)
        assertFalse(decision.autoApplied)
        assertTrue(decision.autoRouteEnabled)
        assertEquals(0L, decision.routeRevision)
        assertEquals(route.effectiveRevision, decision.effectiveRevision)
        assertEquals(3, decision.ruleEntryCount)
        assertEquals(3, decision.finalEntryCount)
        assertEquals(0, decision.deduplicatedCount)

        val rule = decision.matchedRules.single()
        assertEquals("r1", rule.id)
        assertEquals("exact", rule.name)
        assertEquals("primary", rule.profileName)
        assertTrue(rule.stop)
        assertTrue(rule.stopped)
        assertEquals(3, rule.expandedEntries)
        assertEquals(
            listOf(ModelRouteSelectorType.CHANNEL, ModelRouteSelectorType.CHANNEL_KEY, ModelRouteSelectorType.CHANNEL_TAG),
            rule.selectors.map { it.type },
        )
        assertEquals(listOf("c1", "c2", null), rule.selectors.map { it.channelId })
        assertEquals(listOf(null, "c2-key", null), rule.selectors.map { it.keyId })
        assertEquals(listOf(null, null, "prod"), rule.selectors.map { it.tag })
        assertEquals(listOf(1, 1, 1), rule.selectors.map { it.expandedEntries })

        assertEquals(listOf("c1-key", "c2-key", "c3-key"), decision.entries.map { it.identity.credentialId })
        assertEquals(listOf("p1", "p1", "p1"), decision.entries.map { it.profileId })
        assertEquals(listOf("primary", "primary", "primary"), decision.entries.map { it.profileName })
        assertEquals(
            listOf(ModelRouteSelectorType.CHANNEL, ModelRouteSelectorType.CHANNEL_KEY, ModelRouteSelectorType.CHANNEL_TAG),
            decision.entries.map { it.selectorType },
        )
        assertFalse(decision.toString().contains("cipher"))
        assertFalse(decision.toString().contains("nonce"))
        assertFalse(decision.toString().contains("example.invalid"))
    }

    @Test
    fun `augment decision records applied counts and deduplication`() {
        val a = channel("a")
        val b = channel("b")
        val profile = ModelRouteProfile(
            "p", "shared",
            listOf(ModelRouteSelector.Channel("a"), ModelRouteSelector.Channel("b")),
            1,
        )
        val rule = ModelRouteRule("r", "rule", true, 0, ModelRouteMatchType.EXACT, "model-a", "p", true, 1)
        val manual = ModelCredentialRouteSnapshot(
            "model-a", 2,
            listOf(CredentialRouteIdentity("a", CredentialRouteType.STATIC, "a-key")),
            mode = ModelRouteMode.AUGMENT,
        )
        val route = resolver.resolveDetailed(
            "model-a", listOf(a, b), manual, ModelRoutingSettings(),
            rules = listOf(rule), profiles = mapOf("p" to profile),
        )!!
        val decision = route.decision!!

        assertEquals(ModelRouteMode.AUGMENT, decision.mode)
        assertEquals(ModelRouteSource.MANUAL, decision.source)
        assertEquals(ModelRouteDecisionModeSource.EXPLICIT, decision.modeSource)
        assertTrue(decision.explicitMode)
        assertTrue(decision.manualApplied)
        assertTrue(decision.rulesApplied)
        assertFalse(decision.autoApplied)
        assertEquals(1, decision.manualEntryCount)
        assertEquals(2, decision.ruleEntryCount)
        assertEquals(0, decision.autoEntryCount)
        assertEquals(2, decision.finalEntryCount)
        assertEquals(1, decision.deduplicatedCount)
        assertEquals(2L, decision.routeRevision)
        assertEquals(listOf("a-key", "b-key"), decision.entries.map { it.identity.credentialId })
        assertEquals(listOf(ModelRouteSource.MANUAL, ModelRouteSource.RULE), decision.entries.map { it.origin })
        assertEquals(listOf(null, "r"), decision.entries.map { it.ruleId })
        assertEquals(listOf(null, "p"), decision.entries.map { it.profileId })
    }

    @Test
    fun `manual mode records matching rules as not applied`() {
        val a = channel("a")
        val b = channel("b")
        val profile = ModelRouteProfile("p", "p", listOf(ModelRouteSelector.Channel("b")), 1)
        val rule = ModelRouteRule("r", "rule", true, 0, ModelRouteMatchType.EXACT, "model-a", "p", true, 1)
        val manual = ModelCredentialRouteSnapshot(
            "model-a", 4,
            listOf(CredentialRouteIdentity("a", CredentialRouteType.STATIC, "a-key")),
            mode = ModelRouteMode.MANUAL,
        )
        val route = resolver.resolveDetailed(
            "model-a", listOf(a, b), manual, ModelRoutingSettings(autoRouteEnabled = true),
            rules = listOf(rule), profiles = mapOf("p" to profile),
        )!!
        val decision = route.decision!!

        assertEquals(ModelRouteMode.MANUAL, decision.mode)
        assertEquals(ModelRouteDecisionModeSource.EXPLICIT, decision.modeSource)
        assertTrue(decision.manualApplied)
        assertFalse(decision.rulesApplied)
        assertFalse(decision.autoApplied)
        assertEquals(1, decision.manualEntryCount)
        assertEquals(0, decision.ruleEntryCount)
        assertEquals(0, decision.autoEntryCount)
        assertEquals(listOf("r"), decision.matchedRules.map { it.id })
        assertEquals(listOf("a-key"), decision.entries.map { it.identity.credentialId })
        assertEquals(ModelRouteSource.MANUAL, decision.entries.single().origin)
        assertTrue(decision.autoRouteEnabled)
    }

    @Test
    fun `global auto decision records candidate order and source`() {
        val a = channel("a", priority = 1, keys = listOf(key("a", "a-2", 2), key("a", "a-1", 1)))
        val b = channel("b", priority = 2)
        val route = resolver.resolveDetailed(
            "model-a", listOf(b, a), null, ModelRoutingSettings(autoRouteEnabled = true),
        )!!
        val decision = route.decision!!

        assertEquals(ModelRouteMode.AUTO, decision.mode)
        assertEquals(ModelRouteSource.AUTO, decision.source)
        assertEquals(ModelRouteDecisionModeSource.GLOBAL_AUTO, decision.modeSource)
        assertFalse(decision.explicitMode)
        assertFalse(decision.manualApplied)
        assertFalse(decision.rulesApplied)
        assertTrue(decision.autoApplied)
        assertEquals(3, decision.autoEntryCount)
        assertEquals(3, decision.finalEntryCount)
        assertEquals(0, decision.deduplicatedCount)
        assertEquals(listOf("a-1", "a-2", "b-key"), decision.entries.map { it.identity.credentialId })
        assertTrue(decision.entries.all { it.origin == ModelRouteSource.AUTO && it.ruleId == null && it.profileId == null })
    }
}
