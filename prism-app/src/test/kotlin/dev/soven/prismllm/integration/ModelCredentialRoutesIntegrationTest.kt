package dev.soven.prismllm.integration

import dev.soven.prismllm.api.ModelCredentialRouteIdentityDto
import dev.soven.prismllm.api.SaveModelCredentialRouteRequest
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamCredential
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-4")
@Tag("channel")
class ModelCredentialRoutesIntegrationTest : GatewayIntegrationTestBase() {

    @Test
    fun `auto route resolves a new model without a saved route`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val model = "auto/new-model"
            val channel = routeChannel("auto-route", model)
            app.modelRoutingSettingsRepository.save(ModelRoutingSettings(autoRouteEnabled = true))

            val candidates = app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES)
            assertEquals(listOf(channel.keys.single().id), candidates.map { it.credential.id })
            val detail = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals("auto", detail["mode"]!!.jsonPrimitive.content)
            assertEquals(1, detail["entries"]!!.jsonArray.size)
            assertEquals(0L, detail["revision"]!!.jsonPrimitive.long)
            val decision = detail["decision"]!!.jsonObject
            assertEquals("auto", decision["mode"]!!.jsonPrimitive.content)
            assertEquals("global_auto", decision["modeSource"]!!.jsonPrimitive.content)
            assertTrue(decision["autoApplied"]!!.jsonPrimitive.boolean)
            assertFalse(decision["explicitMode"]!!.jsonPrimitive.boolean)
            assertEquals(1, decision["finalEntryCount"]!!.jsonPrimitive.int)

            app.modelRoutingSettingsRepository.save(ModelRoutingSettings(autoRouteEnabled = false))
            assertTrue(app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).isEmpty())
        }
    }

    @Test
    fun `route rules and profiles resolve a model in rules mode`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "rules/model"
            val channel = routeChannel("rules-route", model)
            val profile = client.post("/admin/api/model-route-profiles") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"primary","selectors":[{"type":"channel","channelId":"${channel.id}"}]}""")
            }.payload()
            val profileId = profile["id"]!!.jsonPrimitive.content
            val rule = client.post("/admin/api/model-route-rules") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"exact","matchType":"exact","modelPattern":"$model","profileId":"$profileId"}""")
            }.payload()
            assertEquals("exact", rule["name"]!!.jsonPrimitive.content)

            val saved = client.saveRoute(model, 0, emptyList(), cookie, csrf, mode = "rules")
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            val detail = saved.payload()
            assertEquals("rules", detail["mode"]!!.jsonPrimitive.content)
            assertEquals(listOf(channel.keys.single().id), detail.entryIds())
            assertEquals(1, detail["matchingRules"]!!.jsonArray.size)

            val preview = client.post("/admin/api/model-route-rules/preview") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"modelId":"$model"}""")
            }.payload()
            assertEquals(1, preview["entries"]!!.jsonArray.size)
        }
    }

    @Test
    fun `route decision records provenance and excludes secrets`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "decision/provenance"
            val firstSecret = UUID.randomUUID().toString()
            val secondSecret = UUID.randomUUID().toString()
            val first = routeChannel("decision-first", model, credential = firstSecret)
            val second = routeChannel("decision-second", model, credential = secondSecret)
            val profile = client.post("/admin/api/model-route-profiles") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"decision-profile","selectors":[{"type":"channel","channelId":"${first.id}"},{"type":"channel_key","channelId":"${second.id}","keyId":"${second.keys.single().id}"}]}""",
                )
            }.payload()
            val profileId = profile["id"]!!.jsonPrimitive.content
            val rule = client.post("/admin/api/model-route-rules") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"decision-rule","matchType":"exact","modelPattern":"$model","profileId":"$profileId","stop":true}""",
                )
            }.payload()
            val ruleId = rule["id"]!!.jsonPrimitive.content
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 0, emptyList(), cookie, csrf, mode = "rules").status)

            val detailResponse = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }
            assertEquals(HttpStatusCode.OK, detailResponse.status, detailResponse.bodyAsText())
            assertEquals("no-store", detailResponse.headers[HttpHeaders.CacheControl])
            val detail = detailResponse.payload()
            val decision = detail["decision"]!!.jsonObject
            assertEquals("rules", decision["mode"]!!.jsonPrimitive.content)
            assertEquals("rule", decision["source"]!!.jsonPrimitive.content)
            assertEquals("explicit", decision["modeSource"]!!.jsonPrimitive.content)
            assertTrue(decision["explicitMode"]!!.jsonPrimitive.boolean)
            assertTrue(decision["rulesApplied"]!!.jsonPrimitive.boolean)
            assertFalse(decision["manualApplied"]!!.jsonPrimitive.boolean)
            assertFalse(decision["autoApplied"]!!.jsonPrimitive.boolean)
            assertEquals(1L, decision["routeRevision"]!!.jsonPrimitive.long)
            assertEquals(2, decision["ruleEntryCount"]!!.jsonPrimitive.int)
            assertEquals(2, decision["finalEntryCount"]!!.jsonPrimitive.int)
            assertEquals(0, decision["deduplicatedCount"]!!.jsonPrimitive.int)

            val matchedRule = decision["matchedRules"]!!.jsonArray.single().jsonObject
            assertEquals(ruleId, matchedRule["id"]!!.jsonPrimitive.content)
            assertEquals("decision-rule", matchedRule["name"]!!.jsonPrimitive.content)
            assertEquals(true, matchedRule["stopped"]!!.jsonPrimitive.boolean)
            assertEquals(profileId, matchedRule["profileId"]!!.jsonPrimitive.content)
            assertEquals("decision-profile", matchedRule["profileName"]!!.jsonPrimitive.content)
            assertEquals(2, matchedRule["expandedEntries"]!!.jsonPrimitive.int)
            val selectors = matchedRule["selectors"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("channel", "channel_key"), selectors.map { it["type"]!!.jsonPrimitive.content })
            assertEquals(listOf(first.id, second.id), selectors.map { it["channelId"]!!.jsonPrimitive.content })
            assertEquals(second.keys.single().id, selectors[1]["keyId"]!!.jsonPrimitive.content)
            assertEquals(listOf(1, 1), selectors.map { it["expandedEntries"]!!.jsonPrimitive.int })

            val decisionEntries = decision["entries"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf(first.keys.single().id, second.keys.single().id), decisionEntries.map { it["credentialId"]!!.jsonPrimitive.content })
            assertEquals(listOf("rule", "rule"), decisionEntries.map { it["origin"]!!.jsonPrimitive.content })
            assertEquals(listOf(ruleId, ruleId), decisionEntries.map { it["ruleId"]!!.jsonPrimitive.content })
            assertEquals(listOf("decision-profile", "decision-profile"), decisionEntries.map { it["profileName"]!!.jsonPrimitive.content })
            assertEquals(listOf("channel", "channel_key"), decisionEntries.map { it["selectorType"]!!.jsonPrimitive.content })

            val simulationResponse = client.post("/admin/api/model-routes/simulate") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"modelId":"$model"}""")
            }
            assertEquals(HttpStatusCode.OK, simulationResponse.status, simulationResponse.bodyAsText())
            val simulation = simulationResponse.payload()
            assertEquals(true, simulation["schedulerEnabled"]!!.jsonPrimitive.boolean)
            assertEquals(true, simulation["respectPriority"]!!.jsonPrimitive.boolean)
            assertEquals(2, simulation["entries"]!!.jsonArray.size)
            assertEquals(ruleId, simulation["decision"]!!.jsonObject["matchedRules"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)

            val forbidden = listOf(
                firstSecret, secondSecret,
                first.keys.single().credentialCiphertext, first.keys.single().credentialNonce,
                "decision-prompt", "prompt_cache_key", "x-session-id", "Authorization",
            )
            listOf(detailResponse.bodyAsText(), simulationResponse.bodyAsText()).forEach { body ->
                forbidden.forEach { value -> assertFalse(body.contains(value), "route decision leaked sensitive value: $value") }
            }
            assertTrue(decision.keys.all { it in setOf(
                "modelId", "mode", "source", "configured", "explicitMode", "modeSource", "routeRevision",
                "effectiveRevision", "autoRouteEnabled", "manualApplied", "rulesApplied", "autoApplied",
                "manualEntryCount", "ruleEntryCount", "autoEntryCount", "finalEntryCount", "deduplicatedCount",
                "matchedRules", "entries",
            ) })
            assertTrue(decisionEntries.all { entry ->
                entry.keys.all { it in setOf(
                    "channelId", "credentialType", "credentialId", "origin", "ruleId", "ruleName",
                    "profileId", "profileName", "selectorType", "selectorChannelId", "selectorKeyId", "selectorTag",
                ) }
            })
            assertTrue(matchedRule.keys.all { it in setOf(
                "id", "name", "priority", "matchType", "modelPattern", "stop", "stopped",
                "profileId", "profileName", "selectors", "expandedEntries",
            ) })
        }
    }

    @Test
    fun `removed models are excluded from list while saved routes remain stored`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val disabled = routeChannel("retained-disabled", "retained/disabled")
            val emptyAuto = routeChannel("retained-auto", "retained/auto")
            val deleted = routeChannel("retained-deleted", "retained/deleted")
            routeChannel("retained-active", "retained/active")
            client.saveRoute("retained/disabled", 0, emptyList(), cookie, csrf, mode = "disabled")
            client.saveRoute("retained/auto", 0, emptyList(), cookie, csrf, mode = "auto")
            client.saveRoute("retained/deleted", 0, listOf(ModelCredentialRouteIdentityDto(deleted.id, "static", deleted.keys.single().id)), cookie, csrf)
            execute("update channel_models set catalog_active = false where channel_id = ?", disabled.id)
            execute("update channel_models set catalog_active = false where channel_id = ?", emptyAuto.id)
            app.channelRepository.delete(deleted.id)
            val listed = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", "retained/")
            }.payload()
            assertEquals(1, listed["total"]!!.jsonPrimitive.int)
            assertEquals(
                listOf("retained/active"),
                listed["items"]!!.jsonArray.map { it.jsonObject["modelId"]!!.jsonPrimitive.content },
            )
            val removedFilter = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", "retained/")
                parameter("status", "model_removed")
            }
            assertEquals(HttpStatusCode.BadRequest, removedFilter.status)
            assertNotNull(app.modelCredentialRouteRepository.find("retained/disabled"))
            assertNotNull(app.modelCredentialRouteRepository.find("retained/auto"))
            assertNotNull(app.modelCredentialRouteRepository.find("retained/deleted"))
            val retained = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", "retained/deleted")
            }
            assertEquals(HttpStatusCode.OK, retained.status, retained.bodyAsText())
        }
    }

    @Test
    fun `model still in catalog remains listed when saved route references deleted channel`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "retained/partial-deleted"
            val deleted = routeChannel("partial-deleted", model)
            val active = routeChannel("partial-active", model)
            val deletedId = ModelCredentialRouteIdentityDto(deleted.id, "static", deleted.keys.single().id)
            val activeId = ModelCredentialRouteIdentityDto(active.id, "static", active.keys.single().id)
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 0, listOf(deletedId, activeId), cookie, csrf).status)
            app.channelRepository.delete(deleted.id)

            val listed = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", model)
            }.payload()
            assertEquals(1, listed["total"]!!.jsonPrimitive.int)
            val item = listed["items"]!!.jsonArray.single().jsonObject
            assertEquals(model, item["modelId"]!!.jsonPrimitive.content)
            assertEquals("active", item["status"]!!.jsonPrimitive.content)

            val detail = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }.payload()
            assertEquals(listOf(deleted.keys.single().id, active.keys.single().id), detail.entryIds())
            assertEquals("channel_missing", detail["entries"]!!.jsonArray.first().jsonObject["reason"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun settingsAndSimulationRejectUnsupportedPolicyCombinations() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val settings = client.put("/admin/api/model-routing-settings") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"defaultStrategy":"round_robin","defaultPriorityMode":"soft"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, settings.status, settings.bodyAsText())
            for (payload in listOf(
                """{"modelId":"model","topK":-1}""",
                """{"modelId":"model","topK":101}""",
                """{"modelId":"model","strategy":"least_busy","priorityMode":"soft"}""",
            )) {
                val response = client.post("/admin/api/model-routes/simulate") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            }
        }
    }

    @Test
    fun rulePreviewExcludesAutoFallbackAndSimulationReportsEffectiveStrategy() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "preview/no-match"
            routeChannel("preview-auto", model)
            app.modelRoutingSettingsRepository.save(ModelRoutingSettings(autoRouteEnabled = true, schedulerEnabled = false))
            val preview = client.post("/admin/api/model-route-rules/preview") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"modelId":"$model"}""")
            }.payload()
            assertTrue(preview["entries"]!!.jsonArray.isEmpty())
            val simulation = client.post("/admin/api/model-routes/simulate") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"modelId":"$model","strategy":"round_robin"}""")
            }.payload()
            assertEquals("ordered", simulation["strategy"]!!.jsonPrimitive.content)
            assertEquals(false, simulation["schedulerEnabled"]!!.jsonPrimitive.boolean)
            assertEquals(true, simulation["respectPriority"]!!.jsonPrimitive.boolean)
            val decision = simulation["decision"]!!.jsonObject
            assertEquals("auto", decision["mode"]!!.jsonPrimitive.content)
            assertEquals("global_auto", decision["modeSource"]!!.jsonPrimitive.content)
            assertTrue(decision["autoApplied"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun manualPriorityAndSimulationDoNotMutateLiveRoundRobinState() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "policy/manual-priority"
            val first = routeChannel("policy-first", model)
            val second = routeChannel("policy-second", model)
            execute("update channels set priority = 20 where id = ?", first.id)
            execute("update channels set priority = 1 where id = ?", second.id)
            val identities = listOf(first, second).map { ModelCredentialRouteIdentityDto(it.id, "static", it.keys.single().id) }
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 0, identities, cookie, csrf).status)
            val key = createClientKey()
            val firstRequest = client.requestModel(model, GatewayProtocol.RESPONSES, false, key)
            assertEquals(HttpStatusCode.OK, firstRequest.status, firstRequest.bodyAsText())
            assertEquals(first.id, awaitRequestLog().channelId)
            val policy = client.put("/admin/api/model-routing-policies/" + java.net.URLEncoder.encode(model, Charsets.UTF_8)) {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"strategy":"round_robin","priorityMode":"hard","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.OK, policy.status, policy.bodyAsText())
            repeat(1) {
                val simulation = client.post("/admin/api/model-routes/simulate") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"modelId":"$model"}""")
                }
                assertEquals(HttpStatusCode.OK, simulation.status, simulation.bodyAsText())
            }
            val response = client.requestModel(model, GatewayProtocol.RESPONSES, false, key, sessionId = "rr-first")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(first.id, awaitRequestLog().channelId)
            val next = client.requestModel(model, GatewayProtocol.RESPONSES, false, key, sessionId = "rr-second")
            assertEquals(HttpStatusCode.OK, next.status, next.bodyAsText())
            assertEquals(second.id, awaitRequestLog().channelId)
        }
    }

    @Test
    fun matchingEmptyRuleBlocksAutomaticFallbackToUnselectedChannels() = runBlocking {
        testApplication {
            application { app.install(this) }
            val model = "rules/empty-profile"
            val selected = routeChannel("rules-selected", model)
            routeChannel("rules-unselected", model)
            val profile = app.modelRouteRuleRepository.saveProfile(
                null, "empty-profile", listOf(dev.soven.prismllm.routing.readmodel.ModelRouteSelector.Channel(selected.id)), 0,
            )
            app.modelRouteRuleRepository.saveRule(
                null, "empty-rule", true, 0, dev.soven.prismllm.routing.readmodel.ModelRouteMatchType.EXACT,
                model, profile.id, true, 0,
            )
            app.modelRoutingSettingsRepository.save(ModelRoutingSettings(autoRouteEnabled = true))
            app.channelRepository.delete(selected.id)
            val key = createClientKey()
            val response = client.requestModel(model, GatewayProtocol.RESPONSES, false, key)
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
            assertEquals("model_credentials_unavailable", awaitRequestLog().errorCode)
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun subscriptionEndpointsAreNotRegistered() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            for (path in listOf(
                "/admin/api/oauth-providers", "/admin/api/oauth-accounts", "/admin/api/oauth-login",
                "/admin/api/antigravity/agy/status", "/admin/api/antigravity-agy-settings",
            )) {
                assertEquals(HttpStatusCode.NotFound, client.get(path) { header(HttpHeaders.Cookie, cookie) }.status, path)
            }
            for (path in listOf("/admin/api/oauth-login/start", "/admin/api/antigravity/agy/logins", "/antigravity/v1/chat/completions")) {
                val response = client.post(path) {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
                assertEquals(HttpStatusCode.NotFound, response.status, path)
            }
        }
    }

    @Test
    fun legacyProviderChannelsAreExcludedFromEveryDirectory() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val channel = routeChannel("legacy-subscription", "legacy/model")
            configureModelRoute("legacy/model", channel to channel.keys.single())
            execute("update channels set kind = 'provider', provider = 'chatgpt' where id = ?", channel.id)

            assertNull(app.channelRepository.find(channel.id))
            assertTrue(app.channelRepository.listHealthChannels().isEmpty())
            assertTrue(dev.soven.prismllm.repo.ChannelHealthDirectoryRepository(app.databaseFactory.database).overviews(System.currentTimeMillis()).isEmpty())
            assertTrue(app.modelCatalog.listEnabledModels().isEmpty())
            assertTrue(app.modelCatalog.findCandidates("legacy/model", null).isEmpty())
            val listed = client.get("/admin/api/model-routes") { header(HttpHeaders.Cookie, cookie) }.payload()
            assertEquals(0, listed["total"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun legacySubscriptionRoutesAreIgnoredWithoutRestoringAnEmptyRoute() = runBlocking {
        val model = "legacy/routes"
        val channel = routeChannel("ordinary-api", model)
        val key = channel.keys.single()
        configureModelRoute(model, channel to key)
        execute("insert into model_credential_route_entries (model_id, position, channel_id, credential_type, credential_id) select model_id, 1, channel_id, 'oauth', 'legacy-account' from model_credential_route_entries where model_id = ?", model)
        assertEquals(listOf(key.id), app.modelCredentialRouteRepository.find(model)!!.entries.map { it.credentialId })
        execute("update model_credential_route_entries set credential_type = 'oauth' where model_id = ?", model)
        val route = assertNotNull(app.modelCredentialRouteRepository.find(model))
        assertTrue(route.configured)
        assertTrue(route.entries.isEmpty())
        assertTrue(app.modelCatalog.findCandidates(model, null).isEmpty())
    }

    @Test
    fun emptyLegacyCredentialAllowlistRemainsDenyAll() = runBlocking {
        testApplication {
            application { app.install(this) }
            val model = "legacy/allowlist"
            val channel = routeChannel("ordinary-api", model)
            configureModelRoute(model, channel to channel.keys.single())
            val key = createClientKey()
            val caller = app.clientKeyRepository.list().single()
            execute("update client_keys set access_channel_keys_restricted = true where id = ?", caller.id)
            val policy = app.clientKeyRepository.find(caller.id)!!.accessPolicy
            assertEquals(emptySet(), policy.allowedChannelKeys)
            assertFalse(policy.isUnrestricted)
            val response = client.requestModel(model, GatewayProtocol.RESPONSES, false, key)
            assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `model list excludes unauthorized models before search and pagination`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            routeChannel("authorized-static", "vendor/static", aliases = listOf("alias-a", "alias-b"), keyModels = listOf("alias-b"))
            routeChannel("unauthorized-static", "vendor/a-unauthorized", keyModels = emptyList())
            routeChannel("no-credentials", "vendor/b-no-credentials", withKey = false)
            routeChannel("disabled-credential", "vendor/z-disabled", state = ChannelKeyState.MANUAL_DISABLED)
            routeChannel("disabled-channel", "vendor/c-disabled-channel", enabled = false)
            val listed = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
            }.payload()
            assertEquals(2, listed["total"]!!.jsonPrimitive.int)
            assertEquals(listOf("vendor/static", "vendor/z-disabled"), listed["items"]!!.jsonArray.map {
                it.jsonObject["modelId"]!!.jsonPrimitive.content
            })
            assertEquals(0, listed["items"]!!.jsonArray.last().jsonObject["availableCount"]!!.jsonPrimitive.int)
            val page = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", "VENDOR/")
                parameter("offset", 1)
                parameter("limit", 1)
            }.payload()
            assertEquals(2, page["total"]!!.jsonPrimitive.int)
            assertEquals("vendor/z-disabled", page["items"]!!.jsonArray.single().jsonObject["modelId"]!!.jsonPrimitive.content)
            val unauthorized = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", "unauthorized")
            }.payload()
            assertEquals(0, unauthorized["total"]!!.jsonPrimitive.int)
            assertTrue(unauthorized["items"]!!.jsonArray.isEmpty())
        }
    }

    @Test
    fun `saved routes do not restore unauthorized models to the list`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "retained/unauthorized"
            val channel = routeChannel("revoked-authorization", model)
            val keyId = channel.keys.single().id
            val identity = ModelCredentialRouteIdentityDto(channel.id, "static", keyId)
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 0, listOf(identity), cookie, csrf).status)
            execute("delete from channel_key_models where key_id = ?", keyId)

            val listed = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
            }.payload()
            assertEquals(0, listed["total"]!!.jsonPrimitive.int)
            assertTrue(listed["items"]!!.jsonArray.isEmpty())
            val options = client.get("/admin/api/model-routes/options") {
                header(HttpHeaders.Cookie, cookie)
            }.payload()
            assertTrue(options["models"]!!.jsonArray.isEmpty())
            val retained = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }
            assertEquals(HttpStatusCode.OK, retained.status, retained.bodyAsText())
            assertEquals(listOf(keyId), retained.payload().entryIds())
            assertEquals("model_unsupported", retained.payload()["entries"]!!.jsonArray.single().jsonObject["reason"]!!.jsonPrimitive.content)
            assertNotNull(app.modelCredentialRouteRepository.find(model))
        }
    }

    @Test
    fun `admin route API is authenticated ordered revision guarded and secret free`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val staticSecret = UUID.randomUUID().toString()
            val secondSecret = UUID.randomUUID().toString()
            val model = "vendor/family"
            val channel = routeChannel("static", model, credential = staticSecret, aliases = listOf("alias-b", "alias-a"))
            routeChannel("other", "vendor/other")
            val static = ModelCredentialRouteIdentityDto(channel.id, "static", channel.keys.single().id)
            val secondChannel = routeChannel("second", model, credential = secondSecret)
            val second = ModelCredentialRouteIdentityDto(secondChannel.id, "static", secondChannel.keys.single().id)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/model-routes").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/model-routes/options").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/model-routes/detail") { parameter("modelId", model) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.saveRoute(model, 0, listOf(static), null, csrf).status)
            assertEquals(HttpStatusCode.Forbidden, client.saveRoute(model, 0, listOf(static), cookie, null).status)
            assertNull(app.modelCredentialRouteRepository.find(model))
            assertTrue(app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).isEmpty())

            val initial = client.get("/admin/api/model-routes/detail") {
                header(HttpHeaders.Cookie, cookie)
                parameter("modelId", model)
            }
            assertEquals(HttpStatusCode.OK, initial.status, initial.bodyAsText())
            assertEquals("no-store", initial.headers[HttpHeaders.CacheControl])
            val detail = initial.payload()
            assertFalse(detail["configured"]!!.jsonPrimitive.boolean)
            assertEquals(0L, detail["revision"]!!.jsonPrimitive.long)
            assertTrue(detail["entries"]!!.jsonArray.isEmpty())
            assertEquals(2, detail["availableCredentials"]!!.jsonArray.size)
            val staticMetadata = detail["availableCredentials"]!!.jsonArray.single {
                it.jsonObject["credentialId"]!!.jsonPrimitive.content == static.credentialId
            }.jsonObject
            assertEquals(listOf("alias-a", "alias-b"), staticMetadata["upstreamModels"]!!.jsonArray.map { it.jsonPrimitive.content })

            val listed = client.get("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                parameter("q", "VENDOR/")
                parameter("offset", 1)
                parameter("limit", 1)
            }.payload()
            assertEquals(2, listed["total"]!!.jsonPrimitive.int)
            assertEquals(1, listed["offset"]!!.jsonPrimitive.int)
            assertEquals(1, listed["limit"]!!.jsonPrimitive.int)
            assertEquals("vendor/other", listed["items"]!!.jsonArray.single().jsonObject["modelId"]!!.jsonPrimitive.content)
            assertNull(app.modelCredentialRouteRepository.find(model), "reads must not initialize future routes")

            val saved = client.saveRoute(model, 0, listOf(second, static), cookie, csrf)
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            assertEquals("no-store", saved.headers[HttpHeaders.CacheControl])
            assertEquals(listOf(second.credentialId, static.credentialId), saved.payload().entryIds())
            assertEquals(1L, saved.payload()["revision"]!!.jsonPrimitive.long)
            assertTrue(saved.payload()["configured"]!!.jsonPrimitive.boolean)
            listOf(staticSecret, secondSecret, channel.keys.single().credentialCiphertext).forEach { secret ->
                assertFalse(saved.bodyAsText().contains(secret))
            }
            val metadataKeys = saved.payload()["entries"]!!.jsonArray.first().jsonObject.keys
            assertTrue(metadataKeys.all { it in setOf("channelId", "credentialType", "credentialId", "channelName", "credentialName", "upstreamModels", "protocols", "selectable", "reason", "origin") })

            val options = client.get("/admin/api/model-routes/options") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, options.status, options.bodyAsText())
            assertEquals("no-store", options.headers[HttpHeaders.CacheControl])
            val option = options.payload()["models"]!!.jsonArray.single { it.jsonObject["modelId"]!!.jsonPrimitive.content == model }.jsonObject
            assertEquals(listOf(second.credentialId, static.credentialId), option["entries"]!!.jsonArray.map { it.jsonObject["credentialId"]!!.jsonPrimitive.content })
            val optionKeys = option["entries"]!!.jsonArray.first().jsonObject.keys
            assertTrue(optionKeys.containsAll(setOf("channelId", "credentialType", "credentialId", "selectable")))
            assertTrue(optionKeys.all { it in setOf("channelId", "credentialType", "credentialId", "selectable", "reason") })
            listOf(staticSecret, secondSecret, channel.keys.single().credentialCiphertext).forEach { secret ->
                assertFalse(options.bodyAsText().contains(secret))
            }

            val reordered = client.saveRoute(model, 1, listOf(static, second), cookie, csrf)
            assertEquals(HttpStatusCode.OK, reordered.status, reordered.bodyAsText())
            assertEquals(listOf(static.credentialId, second.credentialId), reordered.payload().entryIds())
            val conflict = client.saveRoute(model, 1, emptyList(), cookie, csrf)
            assertEquals(HttpStatusCode.Conflict, conflict.status, conflict.bodyAsText())
            assertTrue(conflict.bodyAsText().contains("model_route_revision_changed"))
            assertEquals(2L, app.modelCredentialRouteRepository.find(model)!!.revision)
            val cleared = client.saveRoute(model, 2, emptyList(), cookie, csrf)
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            assertTrue(cleared.payload()["configured"]!!.jsonPrimitive.boolean)
            assertTrue(cleared.payload()["entries"]!!.jsonArray.isEmpty())
            assertTrue(app.modelCatalog.findCandidates(model, GatewayProtocol.RESPONSES).isEmpty())
            assertTrue(app.modelCredentialRouteRepository.find(model)!!.entries.isEmpty())

            val audit = app.adminAuditRepository.list(100).first { it.action == "model_route.update" && it.statusCode == 200 }
            assertEquals(setOf("modelId", "revision", "mode", "entryCount"), assertNotNull(audit.details).keys)
            assertEquals(model, audit.details!!["modelId"]!!.jsonPrimitive.content)
            assertEquals(3L, audit.details!!["revision"]!!.jsonPrimitive.long)
            assertEquals(0, audit.details!!["entryCount"]!!.jsonPrimitive.int)
            listOf(staticSecret, secondSecret).forEach { assertFalse(audit.details.toString().contains(it)) }
        }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `previously selected disabled and deleted identities remain but cannot be newly selected`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "retained/model"
            val channel = routeChannel("retained", model)
            val keyId = channel.keys.single().id
            val static = ModelCredentialRouteIdentityDto(channel.id, "static", keyId)
            val secondChannel = routeChannel("retained-second", model)
            val second = ModelCredentialRouteIdentityDto(secondChannel.id, "static", secondChannel.keys.single().id)
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 0, listOf(static, second), cookie, csrf).status)
            execute("update channel_keys set state = 'MANUAL_DISABLED' where id = ?", keyId)
            execute("update channel_keys set state = 'MANUAL_DISABLED' where id = ?", second.credentialId)
            val retained = client.saveRoute(model, 1, listOf(second, static), cookie, csrf)
            assertEquals(HttpStatusCode.OK, retained.status, retained.bodyAsText())
            assertTrue(retained.payload()["entries"]!!.jsonArray.all { !it.jsonObject["selectable"]!!.jsonPrimitive.boolean })
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 2, listOf(static), cookie, csrf).status)
            val disabledAddition = client.saveRoute(model, 3, listOf(static, second), cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, disabledAddition.status, disabledAddition.bodyAsText())
            assertEquals(3L, app.modelCredentialRouteRepository.find(model)!!.revision)

            app.channelRepository.delete(channel.id)
            val missing = client.saveRoute(model, 3, listOf(static), cookie, csrf)
            assertEquals(HttpStatusCode.OK, missing.status, missing.bodyAsText())
            val metadata = missing.payload()["entries"]!!.jsonArray.single().jsonObject
            assertEquals(channel.id, metadata["channelName"]!!.jsonPrimitive.content)
            assertEquals(keyId, metadata["credentialName"]!!.jsonPrimitive.content)
            assertEquals("channel_missing", metadata["reason"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 4, emptyList(), cookie, csrf).status)
            val missingAddition = client.saveRoute(model, 5, listOf(static), cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, missingAddition.status, missingAddition.bodyAsText())
            assertEquals(5L, app.modelCredentialRouteRepository.find(model)!!.revision)
        }
    }

    @Test
    fun `new identities require active matching channel model and protocol and failures roll back`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "validation/model"
            val channel = routeChannel("valid", model)
            val disabled = routeChannel("disabled", model, state = ChannelKeyState.MANUAL_DISABLED)
            val temporary = routeChannel("temporary", model, state = ChannelKeyState.AUTO_TEMPORARY)
            val otherModel = routeChannel("other-model", "other/model")
            val disabledChannel = routeChannel("disabled-channel", model, enabled = false)
            val noProtocol = routeChannel("no-protocol", model)
            execute("update channels set protocols = 'unknown' where id = ?", noProtocol.id)
            val noModels = routeChannel("no-models", model, aliases = listOf("upstream"), keyModels = emptyList())
            fun static(target: ChannelRecord) = ModelCredentialRouteIdentityDto(target.id, "static", target.keys.single().id)
            val valid = static(channel)
            val invalid = listOf(
                valid.copy(channelId = otherModel.id),
                valid.copy(credentialId = UUID.randomUUID().toString()),
                static(disabled), static(temporary), static(otherModel), static(disabledChannel), static(noProtocol), static(noModels),
            )
            invalid.forEach { identity ->
                val response = client.saveRoute(model, 0, listOf(identity), cookie, csrf)
                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                assertTrue(response.bodyAsText().contains("invalid_model_route_credential"))
                assertNull(app.modelCredentialRouteRepository.find(model))
            }
            val duplicate = client.saveRoute(model, 0, listOf(valid, valid), cookie, csrf)
            assertEquals(HttpStatusCode.BadRequest, duplicate.status)
            assertTrue(duplicate.bodyAsText().contains("invalid_model_route"))
            val missingRevision = client.put("/admin/api/model-routes") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"modelId":"$model","entries":[]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, missingRevision.status)
            assertEquals(HttpStatusCode.NotFound, client.saveRoute("unknown/model", 0, emptyList(), cookie, csrf).status)
            assertNull(app.modelCredentialRouteRepository.find("unknown/model"))
            assertNull(app.modelCredentialRouteRepository.find(model))
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 0, listOf(valid), cookie, csrf).status)
        }
    }

    @Test
    fun unauthorizedCredentialsCannotBypassRouteValidationOrDirectRequests() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val model = "authorization-guard"
            val channel = routeChannel("authorization-guard", model, protocols = GatewayProtocol.entries)
            val static = channel.keys.single()
            val key = createClientKey()
            val identity = ModelCredentialRouteIdentityDto(channel.id, "static", static.id)
            assertEquals(HttpStatusCode.OK, client.saveRoute(model, 0, listOf(identity), cookie, csrf).status)
            val permitted = client.requestModel(model, GatewayProtocol.CHAT_COMPLETIONS, false, key)
            assertEquals(HttpStatusCode.OK, permitted.status, permitted.bodyAsText())
            assertEquals(1, fake.requests.size)
            assertEquals(1, awaitRequestLog().upstreamAttempts)
            fake.requests.clear()
            execute("delete from channel_key_models where key_id = ?", static.id)

            for (credential in listOf<UpstreamCredential>(static)) {
                val revision = assertNotNull(app.modelCredentialRouteRepository.find(model)).revision
                val cleared = client.saveRoute(model, revision, emptyList(), cookie, csrf)
                assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
                val invalid = ModelCredentialRouteIdentityDto(channel.id, "static", credential.id)
                val rejected = client.saveRoute(model, revision + 1, listOf(invalid), cookie, csrf)
                assertEquals(HttpStatusCode.BadRequest, rejected.status, rejected.bodyAsText())
                assertTrue(rejected.bodyAsText().contains("invalid_model_route_credential"))
                assertTrue(rejected.bodyAsText().contains("model_unsupported"))
                assertTrue(app.modelCredentialRouteRepository.find(model)!!.entries.isEmpty())

                configureModelRoute(model, channel to credential)
                assertTrue(app.modelCatalog.findCandidates(model, null).isEmpty(), credential.name)
                val listed = client.get("/v1/models") { header(HttpHeaders.Authorization, "Bearer $key") }
                assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
                assertTrue(listed.payload()["data"]!!.jsonArray.isEmpty())
                val geminiListed = client.get("/v1beta/models") { header(HttpHeaders.Authorization, "Bearer $key") }
                assertEquals(HttpStatusCode.OK, geminiListed.status, geminiListed.bodyAsText())
                assertTrue(geminiListed.payload()["models"]!!.jsonArray.isEmpty())

                for (protocol in GatewayProtocol.entries) {
                    for (stream in listOf(false, true)) {
                        val denied = client.requestModel(model, protocol, stream, key)
                        assertEquals(HttpStatusCode.ServiceUnavailable, denied.status, denied.bodyAsText())
                        val log = awaitRequestLog()
                        assertEquals("model_credentials_unavailable", log.errorCode)
                        assertEquals(0, log.upstreamAttempts)
                        assertNull(log.channelId)
                    }
                }
            }
            for (protocol in GatewayProtocol.entries) {
                val upstreamAlias = client.requestModel("upstream", protocol, false, key)
                assertEquals(HttpStatusCode.NotFound, upstreamAlias.status, upstreamAlias.bodyAsText())
                val log = awaitRequestLog()
                assertEquals("model_not_found", log.errorCode)
                assertEquals(0, log.upstreamAttempts)
            }
            assertTrue(fake.requests.isEmpty())
            assertTrue(fake.modelRequests.isEmpty())
        }
    }

    private suspend fun HttpClient.requestModel(model: String, protocol: GatewayProtocol, stream: Boolean, key: String, sessionId: String? = null): HttpResponse {
        val path = if (protocol == GatewayProtocol.GEMINI) {
            "/v1beta/models/$model:" + if (stream) "streamGenerateContent?alt=sse" else "generateContent"
        } else "/v1" + protocol.endpointPath
        val input = when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> """"messages":[{"role":"user","content":"hi"}]"""
            GatewayProtocol.RESPONSES -> """"input":"hi""""
            GatewayProtocol.MESSAGES -> """"max_tokens":8,"messages":[{"role":"user","content":"hi"}]"""
            GatewayProtocol.GEMINI -> """"contents":[{"role":"user","parts":[{"text":"hi"}]}]"""
        }
        return post(path) {
            header(HttpHeaders.Authorization, "Bearer $key")
            sessionId?.let { header("X-Session-Id", it) }
            contentType(ContentType.Application.Json)
            setBody("""{"model":"$model","stream":$stream,$input}""")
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
        withKey: Boolean = true,
        protocols: List<GatewayProtocol> = listOf(GatewayProtocol.RESPONSES),
    ): ChannelRecord = app.channelRepository.create(
        name = name, baseUrl = "${fake.baseUrl}/ok/v1", authType = "bearer", enabled = enabled,
        protocols = protocols,
        keys = if (withKey) listOf(NewChannelKey(name, app.credentialCipher.encrypt(credential), state = state, models = keyModels)) else emptyList(),
        modelMappings = aliases.map { ChannelModelRecord(it, model) },
    )

    private suspend fun HttpClient.saveRoute(
        model: String,
        revision: Long,
        entries: List<ModelCredentialRouteIdentityDto>,
        cookie: String?,
        csrf: String?,
        mode: String = "manual",
    ) = put("/admin/api/model-routes") {
        cookie?.let { header(HttpHeaders.Cookie, it) }
        csrf?.let { header("X-CSRF-Token", it) }
        contentType(ContentType.Application.Json)
        setBody(Json.encodeToString(SaveModelCredentialRouteRequest(model, revision, entries, mode)))
    }

    private suspend fun HttpResponse.payload(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun JsonObject.entryIds(): List<String> = getValue("entries").jsonArray.map {
        it.jsonObject["credentialId"]!!.jsonPrimitive.content
    }

    private fun execute(sql: String, id: String) {
        DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, id)
                statement.executeUpdate()
            }
        }
    }
}
