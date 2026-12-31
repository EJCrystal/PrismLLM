package dev.soven.prismllm.integration

import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.persistence.ChannelKeys
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.api.ModelRouteTargetDto
import dev.soven.prismllm.api.SaveModelRoutePinRequest
import dev.soven.prismllm.shared.domain.GatewayProtocol
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-4")
@Tag("channel")
class ModelCredentialRoutesIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun singleModelSnapshotPreservesRouteAndDiagnosticsWithoutUnrelatedChannels() = runBlocking {
        val model = "m1"
        val direct = createChannel("direct", "ok")
        val alias = routeChannel("alias", model, aliases = listOf("a", "b"), keyModels = listOf("b"))
        val disabled = routeChannel("disabled", model, enabled = false)
        val preferred = routeChannel("preferred", "other")
        routeChannel("renamed", "different", aliases = listOf(model))
        pinModelChannels(model, preferred, alias)
        val all = app.routingConfiguration.read(null)
        val scoped = app.routingConfiguration.read(model)
        assertEquals(setOf(direct.id, alias.id, disabled.id, preferred.id), scoped.channels.map { it.id }.toSet())
        assertEquals(all.routes.filter { it.modelId == model }, scoped.routes)
        assertTrue(app.routingConfiguration.read("unknown").channels.isEmpty())
        val exclusions = mutableListOf<String>()
        val resolved = app.modelCatalog.resolve(model, GatewayProtocol.RESPONSES) { _, _, _, reason -> exclusions += reason }
        assertEquals(listOf("b", "m1"), resolved.candidates.map { it.upstreamModel })
        assertEquals(listOf("渠道停用"), exclusions)
    }

    @Test
    fun modelPoolUsesActiveMappingsAndKeyGrants() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val model = "pool/automatic"
            val first = routeChannel("pool-first", model, "pool-first-test-secret",
                aliases = listOf("upstream-a", "upstream-b"), keyModels = listOf("upstream-a"))
            val second = routeChannel("pool-second", model, "pool-second-test-secret", aliases = listOf("upstream-c"))
            val disabled = routeChannel("pool-disabled", model, "pool-disabled-test-secret", enabled = false)

            val response = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val detail = response.payload()
            val entries = detail["availableCredentials"]!!.jsonArray.map { it.jsonObject }
            assertEquals(setOf(first.keys.single().id, second.keys.single().id, disabled.keys.single().id),
                entries.map { it["credentialId"]!!.jsonPrimitive.content }.toSet())
            assertTrue(entries.filter { it["channelId"]!!.jsonPrimitive.content != disabled.id }
                .all { it["selectable"]!!.jsonPrimitive.boolean })
            assertFalse(entries.single { it["channelId"]!!.jsonPrimitive.content == disabled.id }["selectable"]!!.jsonPrimitive.boolean)
            val body = response.bodyAsText()
            for ((channel, credential) in listOf(first to "pool-first-test-secret", second to "pool-second-test-secret",
                disabled to "pool-disabled-test-secret")) {
                assertFalse(body.contains(credential))
                assertFalse(body.contains(channel.keys.single().credentialCiphertext))
                assertFalse(body.contains(channel.keys.single().credentialNonce))
            }
            assertEquals(setOf(first.keys.single().id, second.keys.single().id), app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).map { it.credential.id }.toSet())
        }
    }

    @Test
    fun pinPrefersEligibleChannelAndRejectsStaleOrUnavailableChoices() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "pool/pin"
            val first = routeChannel("pin-first", model)
            val second = routeChannel("pin-second", model)
            val before = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            val fingerprint = before["effectiveRevision"]!!.jsonPrimitive.content

            val pinned = client.savePin(model, second.id, 0, cookie, csrf)
            assertEquals(HttpStatusCode.OK, pinned.status, pinned.bodyAsText())
            val detail = pinned.payload()
            assertEquals(second.id, detail["pinnedChannelId"]!!.jsonPrimitive.content)
            assertEquals("1", detail["revision"]!!.jsonPrimitive.content)
            assertNotEquals(fingerprint, detail["effectiveRevision"]!!.jsonPrimitive.content)
            assertEquals(second.id, app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).first().channel.id)

            val legacySave = client.put("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"modelId":"$model","expectedRevision":1,"mode":"manual","entries":[]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, legacySave.status, legacySave.bodyAsText())
            val stillPinned = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals("1", stillPinned["revision"]!!.jsonPrimitive.content)
            assertEquals(second.id, stillPinned["pinnedChannelId"]!!.jsonPrimitive.content)

            val stale = client.savePin(model, first.id, 0, cookie, csrf)
            assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
            val unavailable = client.savePin(model, "missing-channel", 1, cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, unavailable.status, unavailable.bodyAsText())

            val unpinned = client.savePin(model, null, 1, cookie, csrf)
            assertEquals(HttpStatusCode.OK, unpinned.status, unpinned.bodyAsText())
            assertTrue(unpinned.payload()["pinnedChannelId"].let { it == null || it is kotlinx.serialization.json.JsonNull })
            assertEquals(fingerprint, unpinned.payload()["effectiveRevision"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun concurrentPinsWithTheSameRevisionKeepOnlyTheWinningPreference() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "pool/concurrent-pin"
            val first = routeChannel("concurrent-first", model)
            val second = routeChannel("concurrent-second", model)
            val saves = coroutineScope {
                listOf(first, second).map { channel ->
                    async { channel.id to client.savePin(model, channel.id, 0, cookie, csrf) }
                }.awaitAll()
            }
            assertEquals(setOf(HttpStatusCode.OK, HttpStatusCode.Conflict), saves.map { it.second.status }.toSet())
            val (winningId, winningResponse) = saves.single { it.second.status == HttpStatusCode.OK }
            val conflict = saves.single { it.second.status == HttpStatusCode.Conflict }.second
            assertTrue(conflict.bodyAsText().contains("model_route_pin_revision_changed"))
            val saved = winningResponse.payload()
            assertEquals(winningId, saved["pinnedChannelId"]!!.jsonPrimitive.content)
            assertEquals("1", saved["revision"]!!.jsonPrimitive.content)

            val detail = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals(saved, detail)
            assertEquals(setOf(first.id, second.id), detail["availableCredentials"]!!.jsonArray
                .map { it.jsonObject["channelId"]!!.jsonPrimitive.content }.toSet())
            assertEquals(winningId, app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).first().channel.id)
        }
    }

    @Test
    fun deletingPinnedChannelClearsPinAndKeepsTheRemainingPool() = runBlocking {
        val model = "pool/deleted-pin"
        val preferred = routeChannel("deleted-pin", model)
        val remaining = routeChannel("remaining", model)
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val pinned = client.savePin(model, preferred.id, 0, cookie, csrf)
            assertEquals(HttpStatusCode.OK, pinned.status, pinned.bodyAsText())

            assertTrue(app.channelRepository.delete(preferred.id))

            val response = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val detail = response.payload()
            assertTrue(detail["pinnedChannelId"].let { it == null || it == JsonNull })
            assertEquals("2", detail["revision"]!!.jsonPrimitive.content)
            assertEquals(listOf(remaining.id), detail["availableCredentials"]!!.jsonArray.map {
                it.jsonObject["channelId"]!!.jsonPrimitive.content
            })
            assertEquals(remaining.id, app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).single().channel.id)
            val stale = client.savePin(model, remaining.id, 1, cookie, csrf)
            assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
            val fresh = client.savePin(model, remaining.id, 2, cookie, csrf)
            assertEquals(HttpStatusCode.OK, fresh.status, fresh.bodyAsText())
            assertEquals("3", fresh.payload()["revision"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun offlineModelPinCanBeClearedAfterItsLastMappingIsRemoved() = runBlocking {
        val model = "pool/offline"
        val channel = routeChannel("offline-pin", model)
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val pinned = client.savePin(model, channel.id, 0, cookie, csrf)
            assertEquals(HttpStatusCode.OK, pinned.status, pinned.bodyAsText())
            app.channelRepository.update(
                id = channel.id, name = channel.name, baseUrl = channel.baseUrl, authType = channel.authType, enabled = false,
            )

            suspend fun routes() = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", model)
            }.payload()["items"]!!.jsonArray
            suspend fun detail() = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }

            assertEquals("0", routes().single().jsonObject["availableCount"]!!.jsonPrimitive.content)
            val disabledPool = detail().payload()
            assertEquals(channel.id, disabledPool["pinnedChannelId"]!!.jsonPrimitive.content)
            val disabledChannel = disabledPool["preferredChannels"]!!.jsonArray.single().jsonObject
            assertFalse(disabledChannel["enabled"]!!.jsonPrimitive.boolean)
            assertEquals("channel_disabled", disabledChannel["reason"]!!.jsonPrimitive.content)
            assertEquals("channel_disabled", disabledPool["availableCredentials"]!!.jsonArray.single().jsonObject["reason"]!!.jsonPrimitive.content)
            assertTrue(app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).isEmpty())
            assertEquals(HttpStatusCode.BadRequest, client.savePin(model, channel.id, 1, cookie, csrf).status)

            app.channelRepository.replaceModels(channel.id, emptyList())
            assertEquals(channel.id, routes().single().jsonObject["pinnedChannelId"]!!.jsonPrimitive.content)
            val missingMapping = detail()
            assertEquals(HttpStatusCode.OK, missingMapping.status, missingMapping.bodyAsText())
            assertTrue(missingMapping.payload()["availableCredentials"]!!.jsonArray.isEmpty())

            val cleared = client.savePin(model, null, 1, cookie, csrf)
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            val saved = cleared.payload()
            assertEquals("2", saved["revision"]!!.jsonPrimitive.content)
            assertTrue(saved["pinnedChannelId"].let { it == null || it == JsonNull })
            assertTrue(saved["preferredChannels"]!!.jsonArray.isEmpty())
            assertTrue(routes().isEmpty())
            assertEquals(HttpStatusCode.NotFound, detail().status)
        }
    }

    @Test
    fun preferredChannelsExplainMissingCandidatesWithoutAddingKeysToThePool() = runBlocking {
        val model = "pool/missing-candidates"
        val unmapped = routeChannel("unmapped", "pool/other")
        val noKeys = app.channelRepository.create(
            name = "no-keys", baseUrl = fake.baseUrl, authType = "bearer", enabled = true,
            keys = emptyList(), modelMappings = mappingsOf(model),
        )
        val noGrant = routeChannel("no-grant", model, keyModels = emptyList())
        val fallback = routeChannel("fallback", model)
        pinModelChannels(model, unmapped, noKeys, noGrant)
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val detail = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            val preferred = detail["preferredChannels"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf(unmapped.name, noKeys.name, noGrant.name), preferred.map { it["channelName"]!!.jsonPrimitive.content })
            assertTrue(preferred.all { it["enabled"]!!.jsonPrimitive.boolean })
            assertEquals(listOf(1, 0, 1), preferred.map { it["totalKeys"]!!.jsonPrimitive.content.toInt() })
            assertEquals(
                listOf("model_unmapped", "credential_missing", "model_unsupported"),
                preferred.map { it["reason"]!!.jsonPrimitive.content },
            )
            assertEquals(fallback.id, detail["availableCredentials"]!!.jsonArray.single().jsonObject["channelId"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun modelPoolAvailabilityMatchesRuntimeAutoDisableEligibilityAndPinnedRouting() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "pool/auto-disable"
            val now = System.currentTimeMillis()
            val active = routeChannel("auto-disable-active", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val expired = routeChannel("auto-disable-expired", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val expiredProbe = routeChannel("auto-disable-expired-probe", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val activeProbe = routeChannel("auto-disable-active-probe", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val future = routeChannel("auto-disable-future", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val missingExpiry = routeChannel("auto-disable-missing-expiry", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val manuallyDisabled = routeChannel("auto-disable-manual", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val permanentlyDisabled = routeChannel("auto-disable-permanent", model,
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS))
            val deadlines = mapOf(
                expired to (now - 2_000L to null),
                expiredProbe to (now - 2_000L to now - 1_000L),
                activeProbe to (now - 2_000L to Long.MAX_VALUE),
                future to (Long.MAX_VALUE to null),
                missingExpiry to (null to null),
            )
            deadlines.forEach { (channel, times) ->
                updateAutoDisableTimes(channel, times.first, times.second)
            }
            updateKeyState(manuallyDisabled, ChannelKeyState.MANUAL_DISABLED)
            updateKeyState(permanentlyDisabled, ChannelKeyState.AUTO_PERMANENT)

            val detailResponse = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }
            assertEquals(HttpStatusCode.OK, detailResponse.status, detailResponse.bodyAsText())
            val detail = detailResponse.payload()
            val entries = detail["availableCredentials"]!!.jsonArray.map { it.jsonObject }
                .associateBy { it["channelId"]!!.jsonPrimitive.content }
            val states = entries.mapValues { it.value["credentialState"]!!.jsonPrimitive.content }
            assertEquals("ACTIVE", states[active.id])
            assertEquals("MANUAL_DISABLED", states[manuallyDisabled.id])
            assertEquals("AUTO_PERMANENT", states[permanentlyDisabled.id])
            for (channel in deadlines.keys) assertEquals("AUTO_TEMPORARY", states[channel.id])
            val selectableByChannel = entries.mapValues { it.value["selectable"]!!.jsonPrimitive.boolean }
            val expectedRoutableChannels = setOf(active.id, expired.id, expiredProbe.id)
            assertEquals(8, selectableByChannel.size)
            assertEquals(expectedRoutableChannels, selectableByChannel.filterValues { it }.keys)

            val catalogCandidates = app.modelCatalog.findCandidates(model, GatewayProtocol.CHAT_COMPLETIONS)
            assertEquals(expectedRoutableChannels, catalogCandidates.map { it.channel.id }.toSet())
            val sendTimeCandidates = app.channelRepository.list().filter { channel ->
                app.keyAutoDisableRepository.isAvailable(channel.keys.single(), now)
            }
            assertEquals(expectedRoutableChannels, sendTimeCandidates.map { it.id }.toSet())

            val list = client.get("/admin/api/model-routes") { header(HttpHeaders.Cookie, cookie) }.payload()
            val modelSummary = list["items"]!!.jsonArray.map { it.jsonObject }
                .single { it["modelId"]!!.jsonPrimitive.content == model }
            assertEquals(expectedRoutableChannels.size, modelSummary["availableCount"]!!.jsonPrimitive.content.toInt())
            assertEquals(8, modelSummary["totalCount"]!!.jsonPrimitive.content.toInt())

            val options = client.get("/admin/api/model-routes/options") { header(HttpHeaders.Cookie, cookie) }.payload()
            val modelOptions = options["models"]!!.jsonArray.map { it.jsonObject }
                .single { it["modelId"]!!.jsonPrimitive.content == model }
            val selectableOptions = modelOptions["entries"]!!.jsonArray.map { it.jsonObject }
                .filter { it["selectable"]!!.jsonPrimitive.boolean }
                .map { it["channelId"]!!.jsonPrimitive.content }.toSet()
            assertEquals(expectedRoutableChannels, selectableOptions)

            val rejected = client.savePin(model, activeProbe.id, 0, cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, rejected.status, rejected.bodyAsText())
            val savedPin = client.savePin(model, expired.id, 0, cookie, csrf)
            assertEquals(HttpStatusCode.OK, savedPin.status, savedPin.bodyAsText())
            assertEquals("1", savedPin.payload()["revision"]!!.jsonPrimitive.content)

            val clientKey = createClientKey()
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"$model","messages":[]}""")
            }
            val pinnedResult = send()
            assertEquals(HttpStatusCode.OK, pinnedResult.status, pinnedResult.bodyAsText())
            assertEquals(expired.id, awaitRequestLog().channelId)

            val clearedPin = client.savePin(model, null, 1, cookie, csrf)
            assertEquals(HttpStatusCode.OK, clearedPin.status, clearedPin.bodyAsText())
            val scoredResult = send()
            assertEquals(HttpStatusCode.OK, scoredResult.status, scoredResult.bodyAsText())
            assertEquals(active.id, awaitRequestLog().channelId)
        }
    }

    @Test
    fun keyPreferencesKeepTheirIdentityAcrossReadsPoliciesAndLegacyWrites() = runBlocking {
        val model = "pool/ordered-keys"
        val channel = app.channelRepository.create(
            name = "multi-key",
            baseUrl = "${fake.baseUrl}/ok/v1",
            authType = "bearer",
            enabled = true,
            protocols = listOf(GatewayProtocol.RESPONSES),
            keys = listOf("paid", "gift").map { name ->
                NewChannelKey(name, app.credentialCipher.encrypt("secret-$name"), models = listOf("upstream"))
            },
            modelMappings = listOf(ChannelModelRecord("upstream", model)),
        )
        val other = routeChannel("other", model)
        val gift = ModelRouteTargetDto(channel.id, channel.keys.single { it.name == "gift" }.id)
        val paid = ModelRouteTargetDto(channel.id, channel.keys.single { it.name == "paid" }.id)
        val group = ModelRouteTargetDto(channel.id)
        val backup = ModelRouteTargetDto(other.id)
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            suspend fun write(revision: Long, vararg targets: ModelRouteTargetDto) = client.put("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(SaveModelRoutePinRequest(
                    modelId = model, expectedRevision = revision, preferredTargets = targets.toList(),
                )))
            }
            for (targets in listOf(
                listOf(gift, gift), listOf(group, gift), listOf(gift, paid, group, backup),
                listOf(gift.copy(channelId = other.id)), listOf(gift.copy(credentialId = " ")),
            )) {
                val invalid = write(0, *targets.toTypedArray())
                assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.bodyAsText())
            }
            val saved = write(0, gift, paid, backup).payload()
            val expected = Json.parseToJsonElement(Json.encodeToString(listOf(gift, paid, backup)))
            assertEquals(expected, saved["preferredTargets"])
            assertEquals(listOf(channel.id, other.id), saved["preferredChannelIds"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertFalse(saved.toString().contains("secret-"))
            val item = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", model)
            }.payload()["items"]!!.jsonArray.single().jsonObject
            assertEquals(expected, item["preferredTargets"])
            assertEquals(HttpStatusCode.Conflict, client.savePin(model, channel.id, 1, cookie, csrf).status)
            assertEquals(HttpStatusCode.Conflict, write(0, paid).status)
            val policy = client.saveCredentialPolicy(model, other, 25, false, 1, cookie, csrf).payload()
            assertEquals(expected, policy["preferredTargets"])
            suspendTransaction(app.databaseFactory.database) {
                ChannelKeys.update({ ChannelKeys.id eq requireNotNull(gift.credentialId) }) {
                    it[state] = ChannelKeyState.MANUAL_DISABLED.value
                }
            }
            val detail = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals(expected, detail["preferredTargets"])
            assertEquals(HttpStatusCode.BadRequest, write(2, gift).status)
            val auto = write(2, paid, group).payload()
            assertEquals(2, auto["preferredTargets"]!!.jsonArray.size)
            assertTrue(write(3).payload()["preferredTargets"]!!.jsonArray.isEmpty())
        }
    }

    @Test
    fun orderedPreferredChannelsSaveUpToThreeAndRouteInThatOrder() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "pool/preferred-three"
            val first = routeChannel("pref-first", model)
            val second = routeChannel("pref-second", model)
            val third = routeChannel("pref-third", model)
            val fourth = routeChannel("pref-fourth", model)
            val before = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            val fingerprint = before["effectiveRevision"]!!.jsonPrimitive.content

            val tooMany = client.savePreferred(model, listOf(fourth.id, third.id, second.id, first.id), 0, cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, tooMany.status, tooMany.bodyAsText())
            val duplicate = client.savePreferred(model, listOf(first.id, first.id), 0, cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, duplicate.status, duplicate.bodyAsText())

            val saved = client.savePreferred(model, listOf(third.id, first.id, second.id), 0, cookie, csrf)
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            val detail = saved.payload()
            assertEquals(
                listOf(third.id, first.id, second.id),
                detail["preferredChannelIds"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            val preferred = detail["preferredChannels"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf(third.id, first.id, second.id), preferred.map { it["channelId"]!!.jsonPrimitive.content })
            assertTrue(preferred.all { it["reason"] == null || it["reason"] == JsonNull })
            assertEquals(third.id, detail["pinnedChannelId"]!!.jsonPrimitive.content)
            assertEquals("1", detail["revision"]!!.jsonPrimitive.content)
            assertNotEquals(fingerprint, detail["effectiveRevision"]!!.jsonPrimitive.content)
            assertEquals(
                listOf(third.id, first.id, second.id, fourth.id),
                app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).map { it.channel.id },
            )

            val item = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", model)
            }.payload()["items"]!!.jsonArray.single().jsonObject
            assertEquals(
                listOf(third.id, first.id, second.id),
                item["preferredChannelIds"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(third.id, item["pinnedChannelId"]!!.jsonPrimitive.content)

            updateKeyState(third, ChannelKeyState.MANUAL_DISABLED)
            val unavailable = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals(detail["preferredChannels"], unavailable["preferredChannels"])
            val disabledKey = unavailable["availableCredentials"]!!.jsonArray.map { it.jsonObject }
                .single { it["channelId"]!!.jsonPrimitive.content == third.id }
            assertEquals("credential_disabled", disabledKey["reason"]!!.jsonPrimitive.content)
            assertEquals("MANUAL_DISABLED", disabledKey["credentialState"]!!.jsonPrimitive.content)

            val legacy = client.savePin(model, first.id, 1, cookie, csrf)
            assertEquals(HttpStatusCode.OK, legacy.status, legacy.bodyAsText())
            assertEquals(
                listOf(first.id),
                legacy.payload()["preferredChannelIds"]!!.jsonArray.map { it.jsonPrimitive.content },
            )

            val cleared = client.savePreferred(model, emptyList(), 2, cookie, csrf)
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            assertTrue(cleared.payload()["preferredChannelIds"]!!.jsonArray.isEmpty())
            assertTrue(cleared.payload()["pinnedChannelId"].let { it == null || it is JsonNull })
        }
    }

    @Test
    fun deletingFirstPreferredChannelPromotesTheNextOne() = runBlocking {
        val model = "pool/preferred-delete"
        val first = routeChannel("pref-delete-first", model)
        val second = routeChannel("pref-delete-second", model)
        val third = routeChannel("pref-delete-third", model)
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val saved = client.savePreferred(model, listOf(first.id, second.id, third.id), 0, cookie, csrf)
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())

            assertTrue(app.channelRepository.delete(first.id))

            val detail = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals(
                listOf(second.id, third.id),
                detail["preferredChannelIds"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(second.id, detail["pinnedChannelId"]!!.jsonPrimitive.content)
            assertEquals("2", detail["revision"]!!.jsonPrimitive.content)
            assertEquals(second.id, app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).first().channel.id)

            assertTrue(app.channelRepository.delete(second.id))
            val afterSecondDelete = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals(
                listOf(third.id),
                afterSecondDelete["preferredChannelIds"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(third.id, afterSecondDelete["pinnedChannelId"]!!.jsonPrimitive.content)
            assertEquals("3", afterSecondDelete["revision"]!!.jsonPrimitive.content)
            assertEquals(third.id, app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).first().channel.id)
        }
    }

    @Test
    fun credentialPolicyOnlyAffectsTheSelectedModelAndCanBeRestored() = runBlocking {
        val modelA = "pool/policy-a"
        val modelB = "pool/policy-b"
        val shared = app.channelRepository.create(
            name = "policy-shared",
            baseUrl = "${fake.baseUrl}/ok/v1",
            authType = "bearer",
            enabled = true,
            protocols = listOf(GatewayProtocol.RESPONSES),
            keys = listOf(NewChannelKey(
                "policy-shared",
                app.credentialCipher.encrypt("policy-shared-secret"),
                state = ChannelKeyState.ACTIVE,
                models = listOf("upstream-a", "upstream-b"),
            )),
            modelMappings = listOf(
                ChannelModelRecord("upstream-a", modelA),
                ChannelModelRecord("upstream-b", modelB),
            ),
        )
        val fallbackA = routeChannel("policy-fallback-a", modelA)
        val fallbackB = routeChannel("policy-fallback-b", modelB)
        val foreign = routeChannel("policy-foreign", "pool/policy-foreign")

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()

            val disabled = client.saveCredentialPolicy(modelA, shared, weight = 20, disabled = true, 0, cookie, csrf)
            assertEquals(HttpStatusCode.OK, disabled.status, disabled.bodyAsText())
            val detailA = disabled.payload()
            assertEquals("1", detailA["revision"]!!.jsonPrimitive.content)
            val sharedA = detailA["availableCredentials"]!!.jsonArray.map { it.jsonObject }
                .single { it["channelId"]!!.jsonPrimitive.content == shared.id }
            assertFalse(sharedA["selectable"]!!.jsonPrimitive.boolean)
            assertTrue(sharedA["routeDisabled"]!!.jsonPrimitive.boolean)
            assertEquals("20", sharedA["routeWeight"]!!.jsonPrimitive.content)
            assertEquals("route_disabled", sharedA["reason"]!!.jsonPrimitive.content)
            assertEquals(
                setOf(fallbackA.id),
                app.modelCatalog.findCandidates(modelA, GatewayProtocol.RESPONSES).map { it.channel.id }.toSet(),
            )

            val detailB = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", modelB)
            }.payload()
            val sharedB = detailB["availableCredentials"]!!.jsonArray.map { it.jsonObject }
                .single { it["channelId"]!!.jsonPrimitive.content == shared.id }
            assertTrue(sharedB["selectable"]!!.jsonPrimitive.boolean)
            assertFalse(sharedB["routeDisabled"]!!.jsonPrimitive.boolean)
            assertEquals("100", sharedB["routeWeight"]!!.jsonPrimitive.content)
            assertEquals(
                setOf(shared.id, fallbackB.id),
                app.modelCatalog.findCandidates(modelB, GatewayProtocol.RESPONSES).map { it.channel.id }.toSet(),
            )

            val itemA = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", modelA)
            }.payload()["items"]!!.jsonArray.single().jsonObject
            assertEquals("1", itemA["availableCount"]!!.jsonPrimitive.content)
            assertEquals("2", itemA["totalCount"]!!.jsonPrimitive.content)

            val stale = client.saveCredentialPolicy(modelA, shared, weight = 100, disabled = false, 0, cookie, csrf)
            assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
            val invalidWeight = client.saveCredentialPolicy(modelA, shared, weight = 0, disabled = false, 1, cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, invalidWeight.status, invalidWeight.bodyAsText())
            val notInPool = client.saveCredentialPolicy(modelA, foreign, weight = 50, disabled = false, 1, cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, notInPool.status, notInPool.bodyAsText())

            val restored = client.saveCredentialPolicy(modelA, shared, weight = 100, disabled = false, 1, cookie, csrf)
            assertEquals(HttpStatusCode.OK, restored.status, restored.bodyAsText())
            val restoredShared = restored.payload()["availableCredentials"]!!.jsonArray.map { it.jsonObject }
                .single { it["channelId"]!!.jsonPrimitive.content == shared.id }
            assertTrue(restoredShared["selectable"]!!.jsonPrimitive.boolean)
            assertFalse(restoredShared["routeDisabled"]!!.jsonPrimitive.boolean)
            assertEquals(
                setOf(shared.id, fallbackA.id),
                app.modelCatalog.findCandidates(modelA, GatewayProtocol.RESPONSES).map { it.channel.id }.toSet(),
            )
        }
    }

    private suspend fun routeChannel(
        name: String,
        model: String,
        credential: String = UUID.randomUUID().toString(),
        aliases: List<String> = listOf("upstream"),
        keyModels: List<String> = aliases,
        state: ChannelKeyState = ChannelKeyState.ACTIVE,
        enabled: Boolean = true,
        protocols: List<GatewayProtocol> = listOf(GatewayProtocol.RESPONSES),
    ): ChannelRecord = app.channelRepository.create(
        name = name,
        baseUrl = "${fake.baseUrl}/ok/v1",
        authType = "bearer",
        enabled = enabled,
        protocols = protocols,
        keys = listOf(NewChannelKey(name, app.credentialCipher.encrypt(credential), state = state, models = keyModels)),
        modelMappings = aliases.map { ChannelModelRecord(it, model) },
    )

    private suspend fun HttpClient.savePin(model: String, channelId: String?, revision: Long, cookie: String, csrf: String) =
        put("/admin/api/model-routes") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("modelId", model)
                put("pinnedChannelId", channelId?.let(::JsonPrimitive) ?: JsonNull)
                put("expectedRevision", revision)
            }.toString())
        }

    private suspend fun HttpClient.savePreferred(
        model: String,
        channelIds: List<String>,
        revision: Long,
        cookie: String,
        csrf: String,
    ) = put("/admin/api/model-routes") {
        header(HttpHeaders.Cookie, cookie)
        header("X-CSRF-Token", csrf)
        contentType(ContentType.Application.Json)
        setBody(Json.encodeToString(SaveModelRoutePinRequest(
            modelId = model,
            pinnedChannelId = channelIds.firstOrNull(),
            expectedRevision = revision,
            preferredChannelIds = channelIds,
        )))
    }

    private suspend fun HttpClient.saveCredentialPolicy(
        model: String,
        channel: ChannelRecord,
        weight: Int,
        disabled: Boolean,
        revision: Long,
        cookie: String,
        csrf: String,
    ) = put("/admin/api/model-routes/credential-policy") {
        header(HttpHeaders.Cookie, cookie)
        header("X-CSRF-Token", csrf)
        contentType(ContentType.Application.Json)
        setBody(Json.encodeToString(dev.soven.prismllm.api.ModelRouteCredentialPolicyRequest(
            modelId = model,
            channelId = channel.id,
            credentialType = "static",
            credentialId = channel.keys.single().id,
            weight = weight,
            disabled = disabled,
            expectedRevision = revision,
        )))
    }

    private suspend fun updateAutoDisableTimes(channel: ChannelRecord, autoDisableUntil: Long?, probeUntil: Long?) {
        suspendTransaction(app.databaseFactory.database) {
            ChannelKeys.update({ ChannelKeys.id eq channel.keys.single().id }) {
                it[ChannelKeys.state] = ChannelKeyState.AUTO_TEMPORARY.value
                it[ChannelKeys.autoDisableUntil] = autoDisableUntil
                it[ChannelKeys.probeUntil] = probeUntil
            }
        }
    }

    private suspend fun updateKeyState(channel: ChannelRecord, state: ChannelKeyState) {
        suspendTransaction(app.databaseFactory.database) {
            ChannelKeys.update({ ChannelKeys.id eq channel.keys.single().id }) {
                it[ChannelKeys.state] = state.value
            }
        }
    }

    private suspend fun io.ktor.client.statement.HttpResponse.payload(): JsonObject =
        Json.parseToJsonElement(bodyAsText()).jsonObject
}
