package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.persistence.ChannelRepository
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.routing.readmodel.ModelRouteMatchType
import dev.soven.prismllm.routing.readmodel.ModelRouteSelector
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import dev.soven.prismllm.shared.crypto.CredentialCipher
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("component")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModelRoutingConfigurationRepositoryTest {
    private lateinit var database: TestDatabase
    private lateinit var policies: ModelRoutingPolicyRepository
    private lateinit var settings: ModelRoutingSettingsRepository
    private lateinit var rules: ModelRouteRuleRepository
    private lateinit var channels: ChannelRepository
    private val cipher = CredentialCipher(ByteArray(32) { 13 })

    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        database = TestDatabase(SharedPostgres.newDatabase(), postgres.username, postgres.password)
        policies = ModelRoutingPolicyRepository(database.database)
        settings = ModelRoutingSettingsRepository(database.database)
        rules = ModelRouteRuleRepository(database.database)
        channels = ChannelRepository(database.database, cipher)
    }

    @AfterAll
    fun stop() {
        if (::database.isInitialized) database.close()
    }

    @Test
    fun policySavesStartAtRevisionOneAndRejectStaleRevisions() = runBlocking {
        val model = "policy/" + UUID.randomUUID()
        assertNull(policies.find(model))
        val saved = policies.save(model, RoutingStrategy.ORDERED, RoutingPriorityMode.HARD, 0, 0)
        assertEquals(1L, saved.revision)
        assertEquals(saved, policies.find(model))
        assertFailsWith<ModelRoutingPolicyRevisionChangedException> {
            policies.save(model, RoutingStrategy.WEIGHTED, RoutingPriorityMode.SOFT, 2, 0)
        }
        assertEquals(saved, policies.find(model))
        val updated = policies.save(model, RoutingStrategy.WEIGHTED, RoutingPriorityMode.SOFT, 2, saved.revision)
        assertEquals(2L, updated.revision)
        assertEquals(updated, policies.find(model))
    }

    @Test
    fun concurrentInitialPolicySavesAllowOnlyOneWriterForRevisionZero() = runBlocking {
        val model = "concurrent-policy/" + UUID.randomUUID()
        val start = CompletableDeferred<Unit>()
        val results = coroutineScope {
            val writers = listOf(RoutingStrategy.ORDERED, RoutingStrategy.ROUND_ROBIN).map { strategy ->
                async(Dispatchers.IO) {
                    start.await()
                    runCatching {
                        ModelRoutingPolicyRepository(database.database).save(
                            model, strategy, RoutingPriorityMode.HARD, 0, 0,
                        )
                    }
                }
            }
            start.complete(Unit)
            writers.awaitAll()
        }
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, results.count { it.exceptionOrNull() is ModelRoutingPolicyRevisionChangedException })
        val saved = results.single { it.isSuccess }.getOrThrow()
        assertEquals(1L, saved.revision)
        assertEquals(saved, policies.find(model))
    }

    @Test
    fun initialPolicyConflictRollsBackTheInsertedRow() = runBlocking {
        val model = "invalid-policy/" + UUID.randomUUID()
        assertFailsWith<ModelRoutingPolicyRevisionChangedException> {
            policies.save(model, RoutingStrategy.ORDERED, RoutingPriorityMode.HARD, 0, 1)
        }
        assertNull(policies.find(model))
        assertEquals(1L, policies.save(model, RoutingStrategy.ORDERED, RoutingPriorityMode.HARD, 0, 0).revision)
    }

    @Test
    fun missingRuleReferencesReturnConfigurationErrors() = runBlocking {
        val missing = UUID.randomUUID().toString()
        val channelError = assertFailsWith<GatewayError> {
            rules.saveProfile(null, "profile-" + missing, listOf(ModelRouteSelector.Channel(missing)), 0)
        }
        assertEquals(HttpStatusCode.BadRequest, channelError.status)
        val profileError = assertFailsWith<GatewayError> { rule(missing) }
        assertEquals(HttpStatusCode.BadRequest, profileError.status)
    }

    @Test
    fun explicitProfileIdCannotCreateAMissingProfile() = runBlocking {
        val id = UUID.randomUUID().toString()
        assertFailsWith<ModelRouteProfileRevisionChangedException> {
            rules.saveProfile(id, "profile-" + id, emptyList(), 0)
        }
        assertNull(rules.findProfile(id))
    }

    @Test
    fun staleProfileFormCannotRecreateADeletedProfile() = runBlocking {
        val saved = profile()
        assertEquals(0L, saved.revision)
        rules.deleteProfile(saved.id, saved.revision)
        assertFailsWith<ModelRouteProfileRevisionChangedException> {
            rules.saveProfile(saved.id, saved.name, saved.selectors, saved.revision)
        }
        assertNull(rules.findProfile(saved.id))
    }

    @Test
    fun profileUpdatesRetainRevisionGuarding() = runBlocking {
        val saved = profile()
        val selectors = listOf(ModelRouteSelector.ChannelTag("production"))
        val updated = rules.saveProfile(saved.id, saved.name, selectors, saved.revision)
        assertEquals(1L, updated.revision)
        assertEquals(updated, rules.findProfile(saved.id))
        assertFailsWith<ModelRouteProfileRevisionChangedException> {
            rules.saveProfile(saved.id, saved.name, saved.selectors, saved.revision)
        }
        assertEquals(updated, rules.findProfile(saved.id))
    }

    @Test
    fun settingsUpdateMergesOnlyRequestedFields() = runBlocking {
        settings.save(ModelRoutingSettings(autoRouteEnabled = false, schedulerEnabled = true))
        settings.update { it.copy(autoRouteEnabled = true) }
        val merged = settings.update { it.copy(schedulerEnabled = false) }
        assertTrue(merged.autoRouteEnabled)
        assertFalse(merged.schedulerEnabled)
        val loaded = settings.load()
        assertTrue(loaded.autoRouteEnabled)
        assertFalse(loaded.schedulerEnabled)
    }

    @Test
    fun profileAndRuleDeletesRequireMatchingRevision() = runBlocking {
        val savedProfile = profile()
        assertFailsWith<ModelRouteProfileRevisionChangedException> {
            rules.deleteProfile(savedProfile.id, savedProfile.revision + 1)
        }
        assertEquals(savedProfile, rules.findProfile(savedProfile.id))
        rules.deleteProfile(savedProfile.id, savedProfile.revision)
        assertNull(rules.findProfile(savedProfile.id))

        val owner = profile()
        val savedRule = rule(owner.id)
        assertFailsWith<ModelRouteRuleRevisionChangedException> {
            rules.deleteRule(savedRule.id, savedRule.revision + 1)
        }
        assertEquals(savedRule, rules.findRule(savedRule.id))
        rules.deleteRule(savedRule.id, savedRule.revision)
        assertNull(rules.findRule(savedRule.id))
    }

    @Test
    fun explicitRuleIdCannotCreateAMissingRule() = runBlocking {
        val profile = profile()
        val id = UUID.randomUUID().toString()
        assertFailsWith<ModelRouteRuleRevisionChangedException> {
            rules.saveRule(
                id = id,
                name = "rule-" + id,
                enabled = true,
                priority = 0,
                matchType = ModelRouteMatchType.EXACT,
                modelPattern = "model",
                profileId = profile.id,
                stop = false,
                expectedRevision = 0,
            )
        }
        assertNull(rules.findRule(id))
    }

    @Test
    fun staleRuleFormCannotRecreateADeletedRule() = runBlocking {
        val saved = rule(profile().id)
        assertEquals(0L, saved.revision)
        rules.deleteRule(saved.id, saved.revision)
        assertFailsWith<ModelRouteRuleRevisionChangedException> {
            rules.saveRule(
                id = saved.id,
                name = saved.name,
                enabled = saved.enabled,
                priority = saved.priority,
                matchType = saved.matchType,
                modelPattern = saved.modelPattern,
                profileId = saved.profileId,
                stop = saved.stop,
                expectedRevision = saved.revision,
            )
        }
        assertNull(rules.findRule(saved.id))
    }

    @Test
    fun ruleUpdatesRetainRevisionGuarding() = runBlocking {
        val saved = rule(profile().id)
        val updated = rules.saveRule(
            saved.id, saved.name, false, 1, saved.matchType, saved.modelPattern, saved.profileId, true, saved.revision,
        )
        assertEquals(1L, updated.revision)
        assertEquals(updated, rules.findRule(saved.id))
        assertFailsWith<ModelRouteRuleRevisionChangedException> {
            rules.saveRule(
                saved.id, saved.name, true, 0, saved.matchType, saved.modelPattern, saved.profileId, false, saved.revision,
            )
        }
        assertEquals(updated, rules.findRule(saved.id))
    }

    @Test
    fun profileCreationRejectsMismatchedChannelKeysWithoutPersistingAProfile() = runBlocking {
        val first = channel()
        val second = channel()
        val name = "profile-" + UUID.randomUUID()
        val failure = assertFailsWith<GatewayError> {
            rules.saveProfile(
                id = null,
                name = name,
                selectors = listOf(ModelRouteSelector.ChannelKey(first.id, second.keys.single().id)),
                expectedRevision = 0,
            )
        }
        assertEquals(HttpStatusCode.BadRequest, failure.status)
        assertEquals("invalid_model_route_selector", failure.code)
        assertTrue(rules.listProfiles().none { it.name == name })
        val selectors = listOf(
            ModelRouteSelector.Channel(first.id),
            ModelRouteSelector.ChannelKey(first.id, first.keys.single().id),
            ModelRouteSelector.ChannelTag("production"),
        )
        val saved = rules.saveProfile(null, name, selectors, 0)
        assertEquals(selectors, saved.selectors)
        assertEquals(saved, rules.findProfile(saved.id))
    }

    @Test
    fun invalidChannelKeyUpdatesPreserveThePreviousProfileAndRevision() = runBlocking {
        val first = channel()
        val second = channel()
        val saved = rules.saveProfile(
            id = null,
            name = "profile-" + UUID.randomUUID(),
            selectors = listOf(ModelRouteSelector.ChannelKey(first.id, first.keys.single().id)),
            expectedRevision = 0,
        )
        val invalidSelectors = listOf(
            ModelRouteSelector.ChannelKey(first.id, second.keys.single().id),
            ModelRouteSelector.ChannelKey(first.id, UUID.randomUUID().toString()),
        )
        invalidSelectors.forEach { selector ->
            val failure = assertFailsWith<GatewayError> {
                rules.saveProfile(saved.id, saved.name + "-changed", listOf(selector), saved.revision)
            }
            assertEquals(HttpStatusCode.BadRequest, failure.status)
            assertEquals("invalid_model_route_selector", failure.code)
            assertEquals(saved, rules.findProfile(saved.id))
        }
        val updated = rules.saveProfile(saved.id, saved.name, emptyList(), saved.revision)
        assertEquals(1L, updated.revision)
        assertEquals(updated, rules.findProfile(saved.id))
    }

    private suspend fun profile() = rules.saveProfile(
        id = null,
        name = "profile-" + UUID.randomUUID(),
        selectors = emptyList(),
        expectedRevision = 0,
    )

    private suspend fun rule(profileId: String) = rules.saveRule(
        id = null,
        name = "rule-" + UUID.randomUUID(),
        enabled = true,
        priority = 0,
        matchType = ModelRouteMatchType.EXACT,
        modelPattern = "model",
        profileId = profileId,
        stop = false,
        expectedRevision = 0,
    )

    private suspend fun channel() = channels.create(
        name = "routing-" + UUID.randomUUID(),
        baseUrl = "https://example.invalid/v1",
        keys = listOf(NewChannelKey("key", cipher.encrypt("secret"))),
        authType = "bearer",
        enabled = true,
    )
}
