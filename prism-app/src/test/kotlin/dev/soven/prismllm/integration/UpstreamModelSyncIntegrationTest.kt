package dev.soven.prismllm.integration

import dev.soven.prismllm.api.syncUpstreamModelsOnce
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.persistence.ChannelModelsChangedException
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.oauth.domain.OAuthAccountModelCatalogEntry
import dev.soven.prismllm.oauth.persistence.NewOAuthAccount
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.OAuthProvider
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("integration")
@Tag("shard-4")
@Tag("channel")
class UpstreamModelSyncIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun syncChangesOnlyTheOptedInKeyAndRetainsAliasesAndRoutes() = runBlocking {
        val channel = app.channelRepository.create(
            name = "catalog-sync",
            baseUrl = "${fake.baseUrl}/catalog-sync/v1",
            keys = listOf(
                NewChannelKey("follow", app.credentialCipher.encrypt("sync-key"), models = listOf("retired", "shared"), autoSyncModels = true),
                NewChannelKey("manual", app.credentialCipher.encrypt("manual-key"), models = listOf("shared")),
                NewChannelKey("paused", app.credentialCipher.encrypt("paused-key"), state = ChannelKeyState.MANUAL_DISABLED,
                    models = listOf("paused-only"), autoSyncModels = true),
            ),
            authType = "bearer",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            modelMappings = listOf(ChannelModelRecord("retired", "team-model", "manual"), ChannelModelRecord("shared"), ChannelModelRecord("paused-only")),
            enabled = true,
        )
        val originalKey = channel.keys.single { it.name == "follow" }
        configureModelRoute("team-model", channel to originalKey)
        assertEquals(listOf("team-model"), app.modelCatalog.listEnabledModels())

        fake.modelListBodies["catalog-sync"] = """{"data":[{"id":"new-model"}]}"""
        syncUpstreamModelsOnce(app)
        val updated = assertNotNull(app.channelRepository.find(channel.id))
        val updatedKey = updated.keys.single { it.name == "follow" }
        assertEquals(listOf("Bearer sync-key"), fake.modelRequests.map { it.authorization })
        assertEquals(listOf("new-model"), updatedKey.models)
        assertNotNull(updatedKey.modelsSyncedAt)
        assertEquals(listOf("shared"), updated.keys.single { it.name == "manual" }.models)
        assertEquals(listOf("paused-only"), updated.keys.single { it.name == "paused" }.models)
        assertEquals(setOf("new-model", "shared", "paused-only"), updated.models.toSet())
        assertEquals(ChannelModelRecord("retired", "team-model", "manual", catalogActive = false),
            updated.modelMappings.single { it.upstreamModel == "retired" })
        assertTrue(app.modelCatalog.listEnabledModels().isEmpty())

        for (badCatalog in listOf("""{"data":[]}""", """{"data":[{"id":"wrong"},{"id":7}]}""")) {
            fake.modelListBodies["catalog-sync"] = badCatalog
            syncUpstreamModelsOnce(app)
            assertEquals(updated, app.channelRepository.find(channel.id))
        }
        assertFalse(app.channelRepository.inTransaction {
            app.channelRepository.syncKeyModelsInTransaction(channel, originalKey, setOf("late-model")) { false }
        })
        assertFailsWith<ChannelModelsChangedException> {
            app.channelRepository.update(
                channel.id, channel.name, channel.baseUrl, authType = null, enabled = true,
                modelMappings = channel.modelMappings, expectedModelMappingRevision = channel.modelMappingRevision,
            )
        }

        fake.modelListBodies["catalog-sync"] = """{"data":[{"id":"retired"}]}"""
        syncUpstreamModelsOnce(app)
        assertEquals(listOf("team-model"), app.modelCatalog.listEnabledModels())
        assertEquals("retired", app.modelCatalog.findCandidates("team-model", GatewayProtocol.CHAT_COMPLETIONS).single().upstreamModel)
    }

    @Test
    fun refreshImmediatelyWithNoInitialModelsAndRejectRequestsAfterOptOut() = testApplication {
        application { app.install(this) }
        val session = app.sessions.create("admin")
        val baseUrl = "${fake.baseUrl}/catalog-toggle/v1"
        val created = client.post("/admin/api/channels") {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"toggle","baseUrl":"$baseUrl","keys":[{"name":"follow","credential":"sync-key","autoSyncModels":true}],"modelMappings":[]}""")
        }
        val body = created.bodyAsText()
        assertEquals(HttpStatusCode.Created, created.status, body)
        val id = Json.parseToJsonElement(body).jsonObject.getValue("id").jsonPrimitive.content
        val before = assertNotNull(app.channelRepository.find(id))
        assertTrue(before.keys.single().autoSyncModels)
        assertTrue(before.models.isEmpty())
        val keyId = before.keys.single().id
        val refreshPath = "/admin/api/channels/$id/keys/$keyId/models/refresh"
        suspend fun refresh() = client.post(refreshPath) {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
        }

        assertEquals(HttpStatusCode.Forbidden, client.post(refreshPath) {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
        }.status)
        val inFlight = "channel-key:$keyId"
        app.upstreamModelSyncInFlight.add(inFlight)
        try {
            val duplicate = refresh()
            assertEquals(HttpStatusCode.Conflict, duplicate.status)
            assertTrue(duplicate.bodyAsText().contains("model_sync_in_progress"))
        } finally {
            app.upstreamModelSyncInFlight.remove(inFlight)
        }
        assertTrue(fake.modelRequests.isEmpty())

        fake.modelListBodies["catalog-toggle"] = """{"data":[{"id":"discovered"}]}"""
        val refreshed = refresh()
        assertEquals(HttpStatusCode.OK, refreshed.status, refreshed.bodyAsText())
        val synced = assertNotNull(app.channelRepository.find(id))
        val json = Json.parseToJsonElement(refreshed.bodyAsText()).jsonObject
        val savedKey = json.getValue("keys").jsonArray.single().jsonObject
        assertEquals(listOf("discovered"), savedKey.getValue("models").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(synced.keys.single().modelsSyncedAt.toString(), savedKey.getValue("modelsSyncedAt").jsonPrimitive.content)
        assertEquals(synced.modelMappingRevision.toString(), json.getValue("modelMappingRevision").jsonPrimitive.content)

        fake.modelListBodies["catalog-toggle"] = """{"data":[]}"""
        val invalid = refresh()
        assertEquals(HttpStatusCode.BadGateway, invalid.status, invalid.bodyAsText())
        assertEquals(synced, app.channelRepository.find(id))
        val toggled = client.put("/admin/api/channels/$id") {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"toggle","baseUrl":"$baseUrl","keys":[{"id":"$keyId","name":"follow","models":["discovered"],"autoSyncModels":false}],"expectedModelMappingRevision":${synced.modelMappingRevision}}""")
        }
        assertEquals(HttpStatusCode.OK, toggled.status, toggled.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, refresh().status)
        syncUpstreamModelsOnce(app)
        assertEquals(2, fake.modelRequests.size)
        val manual = assertNotNull(app.channelRepository.find(id)).keys.single()
        assertFalse(manual.autoSyncModels)
        assertEquals(listOf("discovered"), manual.models)
    }

    @Test
    fun refreshImmediatelyForAnOptedInSubscriptionPreservesExplicitAuthorization() = testApplication {
        application { app.install(this) }
        val provisioner = app.providerChannelProvisioner
        val account = app.oauthAccountRepository.create(NewOAuthAccount(
            name = "manual-subscription-sync", provider = OAuthProvider.CHATGPT,
            refreshToken = app.credentialCipher.encrypt("fake-refresh"),
            accessToken = app.credentialCipher.encrypt("test-access"),
            accessTokenExpiresAt = System.currentTimeMillis() + 3_600_000,
            models = listOf("pinned"),
        ))
        val attached = assertNotNull(provisioner.attachAccount(account.id))
        val channel = assertNotNull(app.channelRepository.find(attached.channelIds.single()))
        assertNotNull(app.channelRepository.update(
            channel.id, channel.name, "${fake.baseUrl}/oauth-model-sync/v1", authType = null, enabled = true,
        ))
        assertTrue(provisioner.syncModelCatalog(account.id, listOf(OAuthAccountModelCatalogEntry("pinned"))))
        assertNotNull(provisioner.updateSettings(account.id, autoSyncModels = true))
        fake.modelListBodies["oauth-model-sync"] = """{"data":[{"id":"new-upstream"}]}"""

        val session = app.sessions.create("admin")
        val response = client.post("/admin/api/oauth-accounts/${account.id}/models/refresh") {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val synced = assertNotNull(app.oauthAccountRepository.findDetailed(account.id))
        assertEquals(listOf("pinned"), synced.models)
        assertEquals(listOf("new-upstream"), synced.modelCatalog?.map { it.upstreamModel })
        assertFalse(synced.supports("new-upstream"))
        assertEquals(listOf("Bearer test-access"), fake.modelRequests.map { it.authorization })
    }

    @Test
    fun scheduledAccountSyncPreservesExplicitAuthorizationAndIgnoresStaleResults() = runBlocking {
        val account = app.oauthAccountRepository.create(NewOAuthAccount(
            name = "subscription", provider = OAuthProvider.CHATGPT,
            refreshToken = app.credentialCipher.encrypt("fake-refresh"), models = listOf("pinned"),
        ))
        val provisioner = app.providerChannelProvisioner
        assertFalse(account.autoSyncModels)
        assertNotNull(provisioner.attachAccount(account.id))
        assertTrue(provisioner.syncModelCatalog(account.id, listOf(OAuthAccountModelCatalogEntry("pinned"))))
        val source = assertNotNull(provisioner.updateSettings(account.id, autoSyncModels = true))
        val catalog = listOf(OAuthAccountModelCatalogEntry("new-upstream"))
        assertTrue(provisioner.syncModelCatalog(account.id, catalog, scheduledSource = source))
        val synced = assertNotNull(app.oauthAccountRepository.findDetailed(account.id))
        assertEquals(listOf("pinned"), synced.models)
        assertEquals(catalog, synced.modelCatalog)
        assertFalse(synced.supports("pinned"))
        assertFalse(synced.supports("new-upstream"))
        assertNotNull(provisioner.updateSettings(account.id, autoSyncModels = false))
        assertFalse(provisioner.syncModelCatalog(account.id, listOf(OAuthAccountModelCatalogEntry("pinned")), scheduledSource = synced))
        assertEquals(catalog, app.oauthAccountRepository.findDetailed(account.id)?.modelCatalog)
    }

    @Test
    fun existingKeyWithEmptyCatalogCanLeaveAutoSyncWhileNewManualKeyStillNeedsModels() = testApplication {
        application { app.install(this) }
        val session = app.sessions.create("admin")
        val baseUrl = "${fake.baseUrl}/catalog-empty/v1"
        val created = client.post("/admin/api/channels") {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
            contentType(ContentType.Application.Json)
            setBody(
                """{"name":"empty-catalog","baseUrl":"$baseUrl","keys":[{"name":"follow","credential":"sync-key","autoSyncModels":true}],"modelMappings":[]}""",
            )
        }
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val id = Json.parseToJsonElement(created.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content
        val channel = assertNotNull(app.channelRepository.find(id))
        val key = channel.keys.single()
        assertTrue(key.autoSyncModels)
        assertTrue(key.models.isEmpty())

        suspend fun update(body: String) = client.put("/admin/api/channels/$id") {
            header(HttpHeaders.Cookie, "gw_session=${session.token}")
            header("X-CSRF-Token", session.session.csrf)
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        // 上游一直失败、目录仍为空时，已有密钥仍可关闭定时同步。
        val toggled = update(
            """{"name":"empty-catalog","baseUrl":"$baseUrl","keys":[{"id":"${key.id}","name":"follow","models":[],"autoSyncModels":false}],"expectedModelMappingRevision":${channel.modelMappingRevision}}""",
        )
        assertEquals(HttpStatusCode.OK, toggled.status, toggled.bodyAsText())
        val saved = assertNotNull(app.channelRepository.find(id))
        assertFalse(saved.keys.single().autoSyncModels)
        assertTrue(saved.keys.single().models.isEmpty())

        // 新建的手动密钥仍必须授权至少一个模型。
        val rejected = update(
            """{"name":"empty-catalog","baseUrl":"$baseUrl","keys":[{"id":"${key.id}","name":"follow","models":[],"autoSyncModels":false},{"name":"manual","credential":"manual-key","models":[],"autoSyncModels":false}],"expectedModelMappingRevision":${saved.modelMappingRevision}}""",
        )
        assertEquals(HttpStatusCode.BadRequest, rejected.status, rejected.bodyAsText())
    }
}
