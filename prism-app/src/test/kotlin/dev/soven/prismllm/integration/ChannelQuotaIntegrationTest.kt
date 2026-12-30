package dev.soven.prismllm.integration

import dev.soven.prismllm.channel.domain.ChannelQuotaSettings
import dev.soven.prismllm.channel.domain.ChannelQuotaCredentialSource
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.channel.persistence.ChannelKeyUpdate
import dev.soven.prismllm.channel.persistence.ChannelKeyStateChangedException
import dev.soven.prismllm.shared.crypto.ClientKeyHasher
import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 数据面集成测试：真实 PostgreSQL、假上游、Ktor 测试宿主。
 *
 * @author 文杰
 * @since 2026-10-21
 */

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-1")
@Tag("channel")
class ChannelQuotaIntegrationTest : GatewayIntegrationTestBase() {

    @Test
    fun channelCreationPersistsIndependentKeyQuotaAndEncryptedCredentials() = runBlocking {
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val created = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{
                    "name":"key-quota-created","baseUrl":"https://upstream.example/v1","models":["m1"],
                    "keys":[
                        {"name":"account-a","credential":"model-a","models":["m1"],"quota":{"providerId":"new-api","credentialSource":"DEDICATED","config":{"authMode":"system","userId":"101"},"credential":"  query-a  "}},
                        {"name":"account-b","credential":"model-b","models":["m1"],"quota":{"providerId":"custom-provider","credentialSource":"DEDICATED","config":{"account":"202"},"credential":"query-b"}},
                        {"name":"token","credential":"model-token","models":["m1"],"quota":{"providerId":"new-api","config":{"authMode":"token"}}},
                        {"name":"unconfigured","credential":"model-unconfigured","models":["m1"],"quota":null}
                    ]
                }""")
            }
            val text = created.bodyAsText()
            assertEquals(HttpStatusCode.Created, created.status, text)
            for (secret in listOf("query-a", "query-b", "model-a", "model-b", "model-token", "model-unconfigured")) {
                assertFalse(text.contains(secret))
            }
            assertFalse(text.contains("ciphertext"))
            assertFalse(text.contains("nonce"))
            val response = Json.parseToJsonElement(text).jsonObject
            val stored = app.channelRepository.find(response["id"]!!.jsonPrimitive.content)!!
            val keys = stored.keys.associateBy { it.name }
            val accountA = keys.getValue("account-a")
            val accountB = keys.getValue("account-b")
            assertEquals("101", accountA.quota!!.config["userId"]!!.jsonPrimitive.content)
            assertEquals("custom-provider", accountB.quota!!.providerId)
            assertEquals("202", accountB.quota!!.config["account"]!!.jsonPrimitive.content)
            for ((name, secret) in mapOf("account-a" to "query-a", "account-b" to "query-b")) {
                val credential = assertNotNull(keys.getValue(name).quotaCredential)
                assertNotEquals(secret, credential.ciphertext)
                assertEquals(secret, app.credentialCipher.decrypt(credential.ciphertext, credential.nonce))
                val returnedKey = response["keys"]!!.jsonArray.single { it.jsonObject["name"]!!.jsonPrimitive.content == name }.jsonObject
                assertTrue(returnedKey["quota"]!!.jsonObject["credentialSet"]!!.jsonPrimitive.boolean)
            }
            assertEquals("model-a", app.credentialCipher.decrypt(accountA.credentialCiphertext, accountA.credentialNonce))
            assertEquals(ChannelQuotaCredentialSource.CHANNEL_KEY, keys.getValue("token").quota!!.credentialSource)
            assertEquals("token", keys.getValue("token").quota!!.config["authMode"]!!.jsonPrimitive.content)
            assertNull(keys.getValue("token").quotaCredential)
            assertNull(keys.getValue("unconfigured").quota)
            assertEquals("", stored.quota.providerId)
            assertNull(stored.quotaCredential)
            assertEquals(3, scalarInt("select count(*) from channel_key_quota_settings"))
        }
    }

    @Test
    fun channelUpdatesPreserveKeyQuotaAndApplyCredentialChangesWithoutCrossAccountFallback() = runBlocking {
        val settings = ChannelQuotaSettings("new-api", credentialSource = ChannelQuotaCredentialSource.DEDICATED)
        val queryA = app.credentialCipher.encrypt("query-a")
        val queryB = app.credentialCipher.encrypt("query-b")
        val channel = app.channelRepository.create(
            name = "key-quota-updated", baseUrl = fake.baseUrl + "/ok/v1", authType = "bearer", enabled = true,
            keys = listOf(
                NewChannelKey("account-a", app.credentialCipher.encrypt("model-a"), models = listOf("m1"), quota = settings, quotaCredential = queryA),
                NewChannelKey("account-b", app.credentialCipher.encrypt("model-b"), models = listOf("m1"), quota = settings, quotaCredential = queryB),
            ), modelMappings = mappingsOf("m1"), quota = settings, quotaCredential = app.credentialCipher.encrypt("legacy-query"),
        )
        val first = channel.keys.single { it.name == "account-a" }
        val second = channel.keys.single { it.name == "account-b" }
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val path = "/admin/api/channels/" + channel.id
            suspend fun update(quota: String? = null, extraKey: String = "") = client.put(path) {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                val quotaField = quota?.let { ""","quota":$it""" }.orEmpty()
                setBody("""{"name":"${channel.name}","baseUrl":"${channel.baseUrl}","keys":[{"id":"${first.id}","name":"account-a","models":["m1"]$quotaField},{"id":"${second.id}","name":"account-b","models":["m1"]}$extraKey]}""")
            }
            for (quota in listOf(
                null,
                "null",
                """{"providerId":"new-api","credentialSource":"DEDICATED"}""",
                """{"providerId":"new-api","credentialSource":"DEDICATED","credential":""}""",
                """{"providerId":"new-api","credentialSource":"DEDICATED","credential":"   "}""",
            )) {
                val response = update(quota)
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val saved = app.channelRepository.find(channel.id)!!
                assertEquals(settings, saved.keys.single { it.id == first.id }.quota)
                assertEquals(queryA, saved.keys.single { it.id == first.id }.quotaCredential)
                assertEquals(queryB, saved.keys.single { it.id == second.id }.quotaCredential)
            }
            val rotated = update("""{"providerId":"new-api","credentialSource":"DEDICATED","credential":"  rotated-query  "}""")
            assertEquals(HttpStatusCode.OK, rotated.status)
            assertFalse(rotated.bodyAsText().contains("rotated-query"))
            val credential = app.channelRepository.find(channel.id)!!.keys.single { it.id == first.id }.quotaCredential!!
            assertEquals("rotated-query", app.credentialCipher.decrypt(credential.ciphertext, credential.nonce))
            assertEquals(HttpStatusCode.OK, update("""{"providerId":"new-api","clearCredential":true}""").status)
            assertNull(app.channelRepository.find(channel.id)!!.keys.single { it.id == first.id }.quotaCredential)
            assertEquals(HttpStatusCode.OK, update("""{"providerId":"new-api","credentialSource":"DEDICATED","credential":"restored-query"}""").status)
            assertEquals(HttpStatusCode.OK, update("""{"providerId":"another-provider","credentialSource":"DEDICATED","credential":" "}""").status)
            assertNull(app.channelRepository.find(channel.id)!!.keys.single { it.id == first.id }.quotaCredential)
            assertEquals(HttpStatusCode.OK, update("""{"providerId":"third-provider","credentialSource":"DEDICATED","credential":"third-query"}""").status)
            val replacement = app.channelRepository.find(channel.id)!!.keys.single { it.id == first.id }.quotaCredential!!
            assertEquals("third-query", app.credentialCipher.decrypt(replacement.ciphertext, replacement.nonce))
            val independent = client.put("$path/keys/${first.id}/quota-settings") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"providerId":"fourth-provider","credentialSource":"DEDICATED"}""")
            }
            assertEquals(HttpStatusCode.OK, independent.status)
            assertNull(app.channelRepository.find(channel.id)!!.keys.single { it.id == first.id }.quotaCredential)
            assertEquals(HttpStatusCode.OK, update("""{"providerId":"fourth-provider","credentialSource":"DEDICATED","credential":"disabled-query"}""").status)
            val disabled = update(
                """{"providerId":""}""",
                """,{"name":"new-account","credential":"model-new","models":["m1"],"quota":{"providerId":"new-api","config":{"authMode":"token"}}}""",
            )
            assertEquals(HttpStatusCode.OK, disabled.status, disabled.bodyAsText())
            val saved = app.channelRepository.find(channel.id)!!
            assertEquals("", saved.keys.single { it.id == first.id }.quota!!.providerId)
            assertNull(saved.keys.single { it.id == first.id }.quotaCredential)
            assertEquals(settings, saved.keys.single { it.id == second.id }.quota)
            assertEquals(queryB, saved.keys.single { it.id == second.id }.quotaCredential)
            assertEquals("new-api", saved.keys.single { it.name == "new-account" }.quota!!.providerId)
            assertEquals(channel.quota, saved.quota)
            assertEquals(channel.quotaCredential, saved.quotaCredential)
            val queried = client.post("$path/keys/${first.id}/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
            }
            assertEquals("DISABLED", Json.parseToJsonElement(queried.bodyAsText()).jsonObject["status"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun channelCreateAndUpdateValidateEveryKeyQuotaBeforeChangingStoredAccounts() = runBlocking {
        val channel = app.channelRepository.create(
            name = "key-quota-validation", baseUrl = fake.baseUrl + "/ok/v1", authType = "bearer", enabled = true,
            keys = listOf(
                NewChannelKey("account-a", app.credentialCipher.encrypt("model-a"), models = listOf("m1")),
                NewChannelKey("account-b", app.credentialCipher.encrypt("model-b"), models = listOf("m1")),
            ), modelMappings = mappingsOf("m1"),
        )
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val invalidSettings = listOf(
                """{"providerId":"INVALID ID"}""",
                """{"providerId":"test","config":[]}""",
                """{"providerId":"test","credential":"secret","clearCredential":true}""",
                """{"providerId":"test","credential":"bad\r\nheader"}""",
                """{"providerId":"test","credential":"${"x".repeat(4097)}"}""",
                """{"providerId":"test","config":{"large":"${"x".repeat(8193)}"}}""",
            )
            for (quota in invalidSettings) {
                val created = client.post("/admin/api/channels") {
                    header(HttpHeaders.Cookie, "gw_session=" + session.token)
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"invalid-new","baseUrl":"${channel.baseUrl}","models":["m1"],"keys":[{"name":"valid","credential":"model-valid","models":["m1"],"quota":{"providerId":"test"}},{"name":"invalid","credential":"model-invalid","models":["m1"],"quota":$quota}]}""")
                }
                assertEquals(HttpStatusCode.BadRequest, created.status, created.bodyAsText())
                assertNull(app.channelRepository.findByName("invalid-new"))
                val updated = client.put("/admin/api/channels/${channel.id}") {
                    header(HttpHeaders.Cookie, "gw_session=" + session.token)
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"changed","baseUrl":"${channel.baseUrl}","keys":[{"id":"${channel.keys.first().id}","name":"account-a","models":["m1"],"quota":{"providerId":"test"}},{"id":"${channel.keys.last().id}","name":"account-b","models":["m1"],"quota":$quota}]}""")
                }
                assertEquals(HttpStatusCode.BadRequest, updated.status, updated.bodyAsText())
                assertEquals(channel, app.channelRepository.find(channel.id))
                assertEquals(0, scalarInt("select count(*) from channel_key_quota_settings"))
            }
        }
    }

    @Test
    fun channelKeyQuotaWritesRollbackWithTheEntireCreateOrUpdateTransaction() = runBlocking {
        val settings = ChannelQuotaSettings("new-api", credentialSource = ChannelQuotaCredentialSource.DEDICATED)
        val first = NewChannelKey(
            "account-a", app.credentialCipher.encrypt("model-a"), models = listOf("m1"),
            quota = settings, quotaCredential = app.credentialCipher.encrypt("query-a"),
        )
        val second = NewChannelKey(
            "account-b", app.credentialCipher.encrypt("model-b"), models = listOf("m1"),
            quota = settings, quotaCredential = app.credentialCipher.encrypt("query-b"), clearQuotaCredential = true,
        )
        assertFailsWith<IllegalArgumentException> {
            app.channelRepository.create(
                name = "rolled-back", baseUrl = fake.baseUrl + "/ok/v1", authType = "bearer", enabled = true,
                keys = listOf(first, second), modelMappings = mappingsOf("m1"),
            )
        }
        assertEquals(0, scalarInt("select count(*) from channels"))
        assertEquals(0, scalarInt("select count(*) from channel_keys"))
        assertEquals(0, scalarInt("select count(*) from channel_models"))
        assertEquals(0, scalarInt("select count(*) from channel_key_quota_settings"))

        val channel = app.channelRepository.create(
            name = "preserved", baseUrl = fake.baseUrl + "/ok/v1", authType = "bearer", enabled = true,
            keys = listOf(first, second.copy(clearQuotaCredential = false)), modelMappings = mappingsOf("m1"),
        )
        assertFailsWith<ChannelKeyStateChangedException> {
            app.channelRepository.update(
                id = channel.id, name = "must-not-persist", baseUrl = channel.baseUrl, authType = null, enabled = false,
                keys = channel.keys.mapIndexed { index, key ->
                    ChannelKeyUpdate(
                        id = key.id, name = key.name, models = key.models,
                        stateVersion = key.stateVersion + index,
                        quota = settings.copy(providerId = "another-provider"),
                        quotaCredential = app.credentialCipher.encrypt("must-not-persist"),
                    )
                },
            )
        }
        assertEquals(channel, app.channelRepository.find(channel.id))
        assertEquals(2, scalarInt("select count(*) from channel_key_quota_settings"))
    }

    @Test
    fun channelKeyQuotaAccountsAreIndependentEncryptedAndPreservedByKeyEdits() = runBlocking {
        val channel = app.channelRepository.create(
            name = "multi-account-quota", baseUrl = fake.baseUrl + "/ok/v1", authType = "bearer", enabled = true,
            keys = listOf(
                NewChannelKey("账户 A", app.credentialCipher.encrypt("model-a"), models = listOf("m1")),
                NewChannelKey("账户 B", app.credentialCipher.encrypt("model-b"), models = listOf("m1")),
            ), modelMappings = mappingsOf("m1"),
            quota = ChannelQuotaSettings("new-api", credentialSource = ChannelQuotaCredentialSource.DEDICATED),
            quotaCredential = app.credentialCipher.encrypt("legacy-system"),
        )
        val first = channel.keys.first()
        val second = channel.keys.last()
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val path = "/admin/api/channels/" + channel.id
            suspend fun save(keyId: String, userId: String, extra: String = "") = client.put("$path/keys/$keyId/quota-settings") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"providerId":"new-api","credentialSource":"DEDICATED","config":{"authMode":"system","userId":"$userId"}$extra}""")
            }
            val aResponse = save(first.id, "101", ""","credential":"account-a-system"""")
            assertEquals(HttpStatusCode.OK, aResponse.status)
            val responseText = aResponse.bodyAsText()
            assertFalse(responseText.contains("account-a-system"))
            assertFalse(responseText.contains("ciphertext"))
            assertEquals(HttpStatusCode.OK, save(second.id, "202", ""","credential":"account-b-system"""").status)
            val stored = app.channelRepository.find(channel.id)!!
            val aCredential = assertNotNull(stored.keys.first().quotaCredential)
            val bCredential = assertNotNull(stored.keys.last().quotaCredential)
            assertNotEquals("account-a-system", aCredential.ciphertext)
            assertEquals("account-a-system", app.credentialCipher.decrypt(aCredential.ciphertext, aCredential.nonce))
            assertEquals("account-b-system", app.credentialCipher.decrypt(bCredential.ciphertext, bCredential.nonce))
            assertEquals("101", stored.keys.first().quota!!.config["userId"]!!.jsonPrimitive.content)
            assertEquals("202", stored.keys.last().quota!!.config["userId"]!!.jsonPrimitive.content)
            assertEquals(channel.quotaCredential, stored.quotaCredential)
            assertEquals(channel.keys.map { it.credentialCiphertext }, stored.keys.map { it.credentialCiphertext })
            assertEquals(HttpStatusCode.OK, save(first.id, "101").status)
            assertEquals(aCredential, app.channelRepository.find(channel.id)!!.keys.first().quotaCredential)
            val update = client.put(path) {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"multi-account-quota","baseUrl":"${channel.baseUrl}","keys":[{"id":"${first.id}","name":"账户 A","models":["m1"]},{"id":"${second.id}","name":"账户 B","models":["m1"]}]}""")
            }
            assertEquals(HttpStatusCode.OK, update.status)
            assertEquals(stored.keys.map { it.quota }, app.channelRepository.find(channel.id)!!.keys.map { it.quota })
            assertEquals(aCredential, app.channelRepository.find(channel.id)!!.keys.first().quotaCredential)
            val query = client.post("$path/keys/${first.id}/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
            }
            assertEquals(HttpStatusCode.OK, query.status)
            assertEquals("no-store", query.headers["Cache-Control"])
            val snapshot = Json.parseToJsonElement(query.bodyAsText()).jsonObject
            assertEquals("KEY", snapshot["scope"]!!.jsonPrimitive.content)
            assertEquals(first.id, snapshot["targetKeyId"]!!.jsonPrimitive.content)
            assertEquals("UNSUPPORTED", snapshot["status"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.OK, save(first.id, "101", ""","credential":"account-a-rotated"""").status)
            val rotated = app.channelRepository.find(channel.id)!!.keys.first().quotaCredential!!
            assertEquals("account-a-rotated", app.credentialCipher.decrypt(rotated.ciphertext, rotated.nonce))
            assertEquals(HttpStatusCode.OK, save(first.id, "101", ""","clearCredential":true""").status)
            val cleared = app.channelRepository.find(channel.id)!!
            assertNull(cleared.keys.first().quotaCredential)
            assertEquals(bCredential, cleared.keys.last().quotaCredential)
            assertEquals(channel.quotaCredential, cleared.quotaCredential)
            val listing = client.get("/admin/api/channels") { header(HttpHeaders.Cookie, "gw_session=" + session.token) }
            assertFalse(listing.bodyAsText().contains("account-b-system"))
            app.channelRepository.update(channel.id, channel.name, channel.baseUrl, keys = listOf(
                ChannelKeyUpdate(id = second.id, name = second.name, models = listOf("m1")),
            ), authType = null, enabled = true)
            assertEquals(1, scalarInt("select count(*) from channel_key_quota_settings"))
            assertEquals(second.id, app.channelRepository.find(channel.id)!!.keys.single().id)
        }
    }

    @Test
    fun channelKeyQuotaUpdatesReturnFreshSettingsAndPreserveOrClearCredentials() = runBlocking {
        val channel = createChannelWithBaseUrl("quota-readback", fake.baseUrl + "/ok/v1")
        val keyId = channel.keys.single().id
        val settings = ChannelQuotaSettings("new-api")
        val initial = assertNotNull(app.channelRepository.updateKeyQuota(channel.id, keyId, settings))
        assertEquals(channel.modelMappingRevision + 1, initial.modelMappingRevision)
        val unchanged = assertNotNull(app.channelRepository.updateKeyQuota(channel.id, keyId, settings))
        assertEquals(initial.modelMappingRevision, unchanged.modelMappingRevision)
        assertEquals(settings, initial.keys.single().quota)
        assertNull(initial.keys.single().quotaCredential)
        assertEquals(unchanged, app.channelRepository.find(channel.id))

        val credential = app.credentialCipher.encrypt("readback-system-secret")
        val dedicated = settings.copy(
            credentialSource = ChannelQuotaCredentialSource.DEDICATED,
            config = Json.parseToJsonElement("""{"authMode":"system","userId":"101"}""").jsonObject,
        )
        val saved = assertNotNull(app.channelRepository.updateKeyQuota(channel.id, keyId, dedicated, credential))
        assertEquals(dedicated, saved.keys.single().quota)
        assertEquals(credential, saved.keys.single().quotaCredential)
        assertEquals(saved, app.channelRepository.find(channel.id))

        val changed = dedicated.copy(config = Json.parseToJsonElement("""{"authMode":"system","userId":"202"}""").jsonObject)
        val preserved = assertNotNull(app.channelRepository.updateKeyQuota(channel.id, keyId, changed))
        assertEquals(changed, preserved.keys.single().quota)
        assertEquals(credential, preserved.keys.single().quotaCredential)
        assertEquals(preserved, app.channelRepository.find(channel.id))

        val cleared = assertNotNull(app.channelRepository.updateKeyQuota(channel.id, keyId, changed, clearCredential = true))
        assertEquals(preserved.modelMappingRevision + 1, cleared.modelMappingRevision)
        assertEquals(changed, cleared.keys.single().quota)
        assertNull(cleared.keys.single().quotaCredential)
        assertEquals(cleared, app.channelRepository.find(channel.id))
        val configured = assertNotNull(app.channelRepository.updateQuota(channel.id, settings))
        assertEquals(cleared.modelMappingRevision + 1, configured.modelMappingRevision)
        assertEquals(configured, app.channelRepository.find(channel.id))
        assertEquals(configured.modelMappingRevision, app.channelRepository.updateQuota(channel.id, settings)?.modelMappingRevision)
    }

    @Test
    fun channelKeyQuotaEndpointsValidateSessionCsrfSettingsAndKeyOwnership() = runBlocking {
        val channel = createChannel("key-quota-validation", "ok")
        val other = createChannel("other-key-quota-validation", "ok")
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val path = "/admin/api/channels/${channel.id}/keys/${channel.keys.single().id}"
            assertEquals(HttpStatusCode.Unauthorized, client.post("$path/quota").status)
            assertEquals(HttpStatusCode.Forbidden, client.post("$path/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
            }.status)
            assertEquals(HttpStatusCode.Forbidden, client.put("$path/quota-settings") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status)
            for (body in listOf(
                """{"providerId":"INVALID ID"}""",
                """{"providerId":"test","config":[]}""",
                """{"providerId":"test","credential":"secret","clearCredential":true}""",
                """{"providerId":"test","credential":"bad\r\nheader"}""",
            )) {
                assertEquals(HttpStatusCode.BadRequest, client.put("$path/quota-settings") {
                    header(HttpHeaders.Cookie, "gw_session=" + session.token)
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }.status)
            }
            val wrongPath = "/admin/api/channels/${channel.id}/keys/${other.keys.single().id}"
            assertEquals(HttpStatusCode.NotFound, client.put("$wrongPath/quota-settings") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"providerId":"new-api"}""")
            }.status)
            assertEquals(HttpStatusCode.NotFound, client.post("$wrongPath/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
            }.status)
            val disabled = client.post("$path/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
            }
            assertEquals("DISABLED", Json.parseToJsonElement(disabled.bodyAsText()).jsonObject["status"]!!.jsonPrimitive.content)
            assertNull(app.channelRepository.find(channel.id)!!.keys.single().quota)
            assertNull(app.channelRepository.find(other.id)!!.keys.single().quota)
        }
    }

    @Test
    fun channelQuotaSettingsAreOptionalPersistentAndPreservedByLegacyUpdates() = runBlocking {
        val channel = createChannel("quota", "ok")
        val session = app.sessions.create("admin")
        val baseUrl = channel.baseUrl
        testApplication {
            application { app.install(this) }
            val path = "/admin/api/channels/" + channel.id
            val providers = client.get("/admin/api/quota-providers") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
            }
            assertEquals(HttpStatusCode.OK, providers.status)
            assertTrue(Json.parseToJsonElement(providers.bodyAsText()).jsonArray.isEmpty())
            val disabled = client.post(path + "/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
            }
            assertEquals(HttpStatusCode.OK, disabled.status)
            assertEquals("no-store", disabled.headers[HttpHeaders.CacheControl])
            val disabledBody = Json.parseToJsonElement(disabled.bodyAsText()).jsonObject
            assertEquals("DISABLED", disabledBody["status"]!!.jsonPrimitive.content)
            assertEquals("CHANNEL", disabledBody["scope"]!!.jsonPrimitive.content)
            val save = client.put(path + "/quota-settings") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"providerId":"custom-provider","config":{"baseUrl":"https://upstream.example/site"}}""")
            }
            assertEquals(HttpStatusCode.OK, save.status)
            val stored = app.channelRepository.find(channel.id)!!.quota
            assertEquals("custom-provider", stored.providerId)
            assertEquals("https://upstream.example/site", stored.config["baseUrl"]!!.jsonPrimitive.content)
            val update = client.put(path) {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"renamed","baseUrl":"$baseUrl"}""")
            }
            assertEquals(HttpStatusCode.OK, update.status)
            assertEquals(stored, app.channelRepository.find(channel.id)!!.quota)
            val missingPlugin = client.post(path + "/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
            }
            assertEquals(HttpStatusCode.OK, missingPlugin.status)
            val text = missingPlugin.bodyAsText()
            assertEquals("UNSUPPORTED", Json.parseToJsonElement(text).jsonObject["status"]!!.jsonPrimitive.content)
            assertFalse(text.contains("upstream-secret"))
            assertEquals(channel.keys.map { it.state }, app.channelRepository.find(channel.id)!!.keys.map { it.state })
        }
    }

    @Test
    fun channelQuotaEndpointsRequireAdminCsrfAndValidConfiguration() = runBlocking {
        val channel = createChannel("quota-validation", "ok")
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val path = "/admin/api/channels/" + channel.id
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/quota-providers").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post(path + "/quota").status)
            assertEquals(HttpStatusCode.Forbidden, client.post(path + "/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
            }.status)
            assertEquals(HttpStatusCode.Forbidden, client.put(path + "/quota-settings") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status)
            val bodies = listOf("""{"providerId":"INVALID ID"}""",
                """{"providerId":"test","config":[]}""",
                """{"providerId":"test","credentialSource":"UNKNOWN"}""",
                """{"providerId":"test","credential":"secret","clearCredential":true}""",
                """{"providerId":"test","credential":"bad\r\nheader"}""",
                "{\"providerId\":\"test\",\"credential\":\"" + "s".repeat(4097) + "\"}",
                "{\"providerId\":\"test\",\"config\":{\"large\":\"" + "界".repeat(3000) + "\"}}")
            for (body in bodies) {
                val invalid = client.put(path + "/quota-settings") {
                    header(HttpHeaders.Cookie, "gw_session=" + session.token)
                    header("X-CSRF-Token", session.session.csrf)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.BadRequest, invalid.status)
            }
            assertEquals("", app.channelRepository.find(channel.id)!!.quota.providerId)
            assertEquals(HttpStatusCode.NotFound, client.post("/admin/api/channels/missing/quota") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
            }.status)
        }
    }

    @Test
    fun channelQuotaDedicatedCredentialsAreEncryptedWriteOnlyAndExplicitlyCleared() = runBlocking {
        val channel = createChannel("quota-system", "ok")
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val path = "/admin/api/channels/" + channel.id
            suspend fun save(extra: String) = client.put(path + "/quota-settings") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"providerId":"new-api","credentialSource":"DEDICATED","config":{"authMode":"system","userId":"123"}$extra}""")
            }
            val response = save(""","credential":"system-one-secret"""")
            assertEquals(HttpStatusCode.OK, response.status)
            val text = response.bodyAsText()
            assertFalse(text.contains("system-one-secret"))
            assertFalse(text.contains("ciphertext"))
            val returned = Json.parseToJsonElement(text).jsonObject["quota"]!!.jsonObject
            assertTrue(returned["credentialSet"]!!.jsonPrimitive.boolean)
            assertEquals("DEDICATED", returned["credentialSource"]!!.jsonPrimitive.content)
            val first = app.channelRepository.find(channel.id)!!
            val encrypted = assertNotNull(first.quotaCredential)
            assertNotEquals("system-one-secret", encrypted.ciphertext)
            assertEquals("system-one-secret", app.credentialCipher.decrypt(encrypted.ciphertext, encrypted.nonce))
            assertFalse(first.quota.toString().contains("system-one-secret"))
            assertEquals(channel.keys, first.keys)
            assertEquals(HttpStatusCode.OK, save(""","credential":""""").status)
            assertEquals(encrypted, app.channelRepository.find(channel.id)!!.quotaCredential)
            val legacyUpdate = client.put(path) {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"quota-system-renamed","baseUrl":"${channel.baseUrl}"}""")
            }
            assertEquals(HttpStatusCode.OK, legacyUpdate.status)
            assertEquals(encrypted, app.channelRepository.find(channel.id)!!.quotaCredential)
            val listing = client.get("/admin/api/channels") { header(HttpHeaders.Cookie, "gw_session=" + session.token) }
            assertFalse(listing.bodyAsText().contains("system-one-secret"))
            assertEquals(HttpStatusCode.OK, save(""","credential":"system-two-secret"""").status)
            val replaced = assertNotNull(app.channelRepository.find(channel.id)!!.quotaCredential)
            assertNotEquals(encrypted, replaced)
            assertEquals("system-two-secret", app.credentialCipher.decrypt(replaced.ciphertext, replaced.nonce))
            val cleared = save(""","clearCredential":true""")
            assertEquals(HttpStatusCode.OK, cleared.status)
            assertNull(app.channelRepository.find(channel.id)!!.quotaCredential)
            assertFalse(Json.parseToJsonElement(cleared.bodyAsText()).jsonObject["quota"]!!.jsonObject["credentialSet"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun channelQuotaDedicatedCredentialsCanBeSetDuringChannelCreationAndUpdate() = runBlocking {
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val created = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"quota-created","baseUrl":"https://upstream.example/v1","credential":"model-secret","quota":{"providerId":"new-api","credentialSource":"DEDICATED","config":{"authMode":"system","userId":123},"credential":"system-secret"}}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val body = created.bodyAsText()
            assertFalse(body.contains("system-secret"))
            assertFalse(body.contains("model-secret"))
            val id = Json.parseToJsonElement(body).jsonObject["id"]!!.jsonPrimitive.content
            val record = app.channelRepository.find(id)!!
            val system = assertNotNull(record.quotaCredential)
            assertEquals("system-secret", app.credentialCipher.decrypt(system.ciphertext, system.nonce))
            val key = record.keys.single()
            assertEquals("model-secret", app.credentialCipher.decrypt(key.credentialCiphertext, key.credentialNonce))
            val updated = client.put("/admin/api/channels/$id") {
                header(HttpHeaders.Cookie, "gw_session=" + session.token)
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"quota-created","baseUrl":"https://upstream.example/v1","quota":{"providerId":"new-api","credentialSource":"DEDICATED","config":{"authMode":"system","userId":123},"credential":"updated-system-secret"}}""")
            }
            assertEquals(HttpStatusCode.OK, updated.status)
            val after = app.channelRepository.find(id)!!
            assertEquals(record.keys, after.keys)
            val replaced = assertNotNull(after.quotaCredential)
            assertEquals("updated-system-secret", app.credentialCipher.decrypt(replaced.ciphertext, replaced.nonce))
            assertFalse(updated.bodyAsText().contains("updated-system-secret"))
        }
    }

    @Test
    fun `persists quota limits through client key repository`() = runBlocking {
        val generated = ClientKeyHasher.generate()
        val created = app.clientKeyRepository.create(
            name = "bounded",
            keyHash = generated.hash,
            keyPrefix = generated.prefix,
            enabled = true,
            expiresAt = null,
            quotas = ClientKeyQuotaLimits(
                dailyTokens = 1000,
                dailyUsdLimit = BigDecimal("5.50"),
                maxConcurrentRequests = 4,
                requestsPerMinute = 120,
                dailyRequestLimit = 500,
                resetSchedule = parseDailyResetSchedule("Asia/Shanghai", "08:30"),
            ),
        )

        val loaded = app.clientKeyRepository.find(created.id)!!
        assertEquals(1000, loaded.quotas.dailyTokens)
        assertEquals(0, loaded.quotas.dailyUsdLimit?.compareTo(BigDecimal("5.50")))
        assertEquals(4, loaded.quotas.maxConcurrentRequests)
        assertEquals(120, loaded.quotas.requestsPerMinute)
        assertEquals(500, loaded.quotas.dailyRequestLimit)
        assertEquals("Asia/Shanghai", loaded.quotas.resetSchedule.timezoneId)
        assertEquals("08:30", loaded.quotas.resetSchedule.timeText)
    }

    @Test
    fun `admin client key API validates and returns quota settings`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (sessionCookie, csrf) = client.loginAdmin()

            suspend fun create(body: String) = client.post("/admin/api/client-keys") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(body)
            }

            val created = create(
                """{"name":"bounded","dailyTokenLimit":100,"dailyUsdLimit":"1.50","dailyRequestLimit":50,"dailyResetTimezone":"Asia/Shanghai","dailyResetTime":"08:30","dailyCnyLimit":"10","maxConcurrentRequests":2,"requestsPerMinute":60}""",
            )
            assertEquals(HttpStatusCode.Created, created.status)
            val createdJson = Json.parseToJsonElement(created.bodyAsText()).jsonObject
            assertEquals("100", createdJson["dailyTokenLimit"]!!.jsonPrimitive.content)
            assertEquals("1.5", createdJson["dailyUsdLimit"]!!.jsonPrimitive.content)
            assertEquals("50", createdJson["dailyRequestLimit"]!!.jsonPrimitive.content)
            assertEquals("Asia/Shanghai", createdJson["dailyResetTimezone"]!!.jsonPrimitive.content)
            assertEquals("08:30", createdJson["dailyResetTime"]!!.jsonPrimitive.content)
            assertEquals("2", createdJson["maxConcurrentRequests"]!!.jsonPrimitive.content)
            assertEquals("60", createdJson["requestsPerMinute"]!!.jsonPrimitive.content)
            assertNull(createdJson["dailyEurLimit"])

            assertEquals(HttpStatusCode.Created, create("""{"name":"utc","dailyRequestLimit":10}""").status)
            val listed = client.get("/admin/api/client-keys") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            val snapshots = Json.parseToJsonElement(listed.bodyAsText()).jsonArray.associate {
                it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject.getValue("quotaUsage").jsonObject
            }
            val usage = snapshots.getValue("bounded")
            val sampledAt = usage.getValue("sampledAt").jsonPrimitive.content.toLong()
            assertEquals(sampledAt, snapshots.getValue("utc").getValue("sampledAt").jsonPrimitive.content.toLong())
            for (snapshot in snapshots.values) {
                assertTrue(snapshot.getValue("periodStart").jsonPrimitive.content.toLong() <= sampledAt)
                assertTrue(snapshot.getValue("nextResetAt").jsonPrimitive.content.toLong() > sampledAt)
            }
            assertEquals("0", usage["dailyTokens"]!!.jsonPrimitive.content)
            assertEquals("0", usage["dailyRequests"]!!.jsonPrimitive.content)
            assertEquals("0", usage["concurrentRequests"]!!.jsonPrimitive.content)
            assertEquals("0", usage["currentMinuteRequests"]!!.jsonPrimitive.content)

            val defaulted = create("""{"name":"defaulted"}""")
            assertEquals(HttpStatusCode.Created, defaulted.status)
            val defaultedJson = Json.parseToJsonElement(defaulted.bodyAsText()).jsonObject
            assertNull(defaultedJson["dailyRequestLimit"])
            assertEquals("UTC", defaultedJson["dailyResetTimezone"]!!.jsonPrimitive.content)
            assertEquals("00:00", defaultedJson["dailyResetTime"]!!.jsonPrimitive.content)

            assertEquals(
                HttpStatusCode.BadRequest,
                create("""{"name":"negative","dailyTokenLimit":-1}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                create("""{"name":"bad-cost","dailyUsdLimit":"-0.01"}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                create("""{"name":"bad-concurrency","maxConcurrentRequests":0}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                create("""{"name":"bad-rate","requestsPerMinute":-1}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                create("""{"name":"bad-daily-requests","dailyRequestLimit":-1}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                create("""{"name":"bad-timezone","dailyResetTimezone":"Mars/Olympus"}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                create("""{"name":"bad-reset-time","dailyResetTime":"24:00"}""").status,
            )
        }
    }

    @Test
    fun `client key legacy toggles preserve daily rules and stale config version is rejected`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (sessionCookie, csrf) = client.loginAdmin()
            val created = client.post("/admin/api/client-keys") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"daily-client","dailyTokenLimit":100,"dailyRequestLimit":20,"dailyResetTimezone":"Asia/Shanghai","dailyResetTime":"08:30","requestsPerMinute":30}""",
                )
            }
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val createdJson = Json.parseToJsonElement(created.bodyAsText()).jsonObject
            val id = createdJson["id"]!!.jsonPrimitive.content
            assertEquals("0", createdJson["configVersion"]!!.jsonPrimitive.content)

            // 旧版管理台启停请求不携带新字段和 configVersion。
            val legacyToggle = client.put("/admin/api/client-keys/$id") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"daily-client","enabled":false}""")
            }
            assertEquals(HttpStatusCode.OK, legacyToggle.status, legacyToggle.bodyAsText())
            val afterToggle = assertNotNull(app.clientKeyRepository.find(id))
            assertEquals(false, afterToggle.enabled)
            assertEquals(100L, afterToggle.quotas.dailyTokens)
            assertEquals(20L, afterToggle.quotas.dailyRequestLimit)
            assertEquals("Asia/Shanghai", afterToggle.quotas.resetSchedule.timezoneId)
            assertEquals("08:30", afterToggle.quotas.resetSchedule.timeText)
            assertEquals(30, afterToggle.quotas.requestsPerMinute)
            assertEquals(1L, afterToggle.configVersion)

            // 基于旧 configVersion 的编辑必须被拒绝，不能覆盖新规则。
            val stale = client.put("/admin/api/client-keys/$id") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"daily-client","enabled":true,"configVersion":0,"dailyTokenLimit":50,"requestsPerMinute":60}""",
                )
            }
            assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
            assertTrue(stale.bodyAsText().contains("client_key_update_conflict"), stale.bodyAsText())
            assertEquals(100L, app.clientKeyRepository.find(id)!!.quotas.dailyTokens)

            // 新版显式提交 configVersion 与空值字段时仍可正常清除每日规则。
            val cleared = client.put("/admin/api/client-keys/$id") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"daily-client","enabled":true,"configVersion":1,"dailyTokenLimit":null,"dailyRequestLimit":null,"dailyResetTimezone":"UTC","dailyResetTime":"00:00","requestsPerMinute":30}""",
                )
            }
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            val afterClear = assertNotNull(app.clientKeyRepository.find(id))
            assertEquals(null, afterClear.quotas.dailyTokens)
            assertEquals(null, afterClear.quotas.dailyRequestLimit)
            assertEquals("UTC", afterClear.quotas.resetSchedule.timezoneId)
            assertEquals("00:00", afterClear.quotas.resetSchedule.timeText)
        }
    }

    @Test
    fun `client key explicit nulls clear limits and partial reset updates preserve sibling fields`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (sessionCookie, csrf) = client.loginAdmin()
            suspend fun create(name: String) = client.post("/admin/api/client-keys") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"$name","dailyTokenLimit":100,"dailyRequestLimit":20,"dailyResetTimezone":"Asia/Shanghai","dailyResetTime":"08:30","requestsPerMinute":30}""",
                )
            }

            val partial = create("partial-reset")
            assertEquals(HttpStatusCode.Created, partial.status, partial.bodyAsText())
            val partialId = Json.parseToJsonElement(partial.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val partialUpdate = client.put("/admin/api/client-keys/$partialId") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"partial-reset","enabled":true,"configVersion":0,"dailyResetTime":"09:00"}""")
            }
            assertEquals(HttpStatusCode.OK, partialUpdate.status, partialUpdate.bodyAsText())
            val partialQuotas = assertNotNull(app.clientKeyRepository.find(partialId)).quotas
            assertEquals("Asia/Shanghai", partialQuotas.resetSchedule.timezoneId)
            assertEquals("09:00", partialQuotas.resetSchedule.timeText)
            assertEquals(20L, partialQuotas.dailyRequestLimit)
            assertEquals(30, partialQuotas.requestsPerMinute)

            val cleared = create("clear-all")
            assertEquals(HttpStatusCode.Created, cleared.status, cleared.bodyAsText())
            val clearedId = Json.parseToJsonElement(cleared.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val clearUpdate = client.put("/admin/api/client-keys/$clearedId") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"clear-all","enabled":true,"configVersion":0,"dailyTokenLimit":null,"dailyUsdLimit":null,"dailyRequestLimit":null,"dailyResetTimezone":null,"dailyResetTime":null,"maxConcurrentRequests":null,"requestsPerMinute":null}""",
                )
            }
            assertEquals(HttpStatusCode.OK, clearUpdate.status, clearUpdate.bodyAsText())
            val clearedQuotas = assertNotNull(app.clientKeyRepository.find(clearedId)).quotas
            assertNull(clearedQuotas.dailyTokens)
            assertNull(clearedQuotas.dailyRequestLimit)
            assertNull(clearedQuotas.requestsPerMinute)
            assertEquals("UTC", clearedQuotas.resetSchedule.timezoneId)
            assertEquals("00:00", clearedQuotas.resetSchedule.timeText)
        }
    }

    @Test
    fun `client key toggle preserves omitted expiresAt and explicit null clears it`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (sessionCookie, csrf) = client.loginAdmin()
            val future = System.currentTimeMillis() + 86_400_000
            val created = client.post("/admin/api/client-keys") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"expiring","enabled":true,"expiresAt":$future}""")
            }
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val id = Json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

            val toggle = client.put("/admin/api/client-keys/$id") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"expiring","enabled":false,"configVersion":0}""")
            }
            assertEquals(HttpStatusCode.OK, toggle.status, toggle.bodyAsText())
            val afterToggle = assertNotNull(app.clientKeyRepository.find(id))
            assertEquals(future, afterToggle.expiresAt)
            assertEquals(false, afterToggle.enabled)

            val legacyToggle = client.put("/admin/api/client-keys/$id") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"expiring","enabled":true}""")
            }
            assertEquals(HttpStatusCode.OK, legacyToggle.status, legacyToggle.bodyAsText())
            val afterLegacyToggle = assertNotNull(app.clientKeyRepository.find(id))
            assertEquals(future, afterLegacyToggle.expiresAt)
            assertEquals(true, afterLegacyToggle.enabled)

            val clearExpiry = client.put("/admin/api/client-keys/$id") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"expiring","enabled":true,"configVersion":${afterLegacyToggle.configVersion},"expiresAt":null}""",
                )
            }
            assertEquals(HttpStatusCode.OK, clearExpiry.status, clearExpiry.bodyAsText())
            assertNull(assertNotNull(app.clientKeyRepository.find(id)).expiresAt)
        }
    }
}
