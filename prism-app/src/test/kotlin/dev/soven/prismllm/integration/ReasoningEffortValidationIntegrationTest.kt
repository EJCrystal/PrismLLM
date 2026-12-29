package dev.soven.prismllm.integration

import dev.soven.prismllm.admin.domain.WebSearchSettingsRecord
import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.shared.domain.GatewayProtocol
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

@Tag("shard-2")
@Tag("protocol")
class ReasoningEffortValidationIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun codexUltraIsSearchableAlongsideTheActualResponsesEffort() = runBlocking {
        createChannelWithProtocols("native", "ok", listOf(GatewayProtocol.RESPONSES))
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            suspend fun send(effort: String, turn: String?, headerTurn: String?, expected: String) {
                val metadata = if (turn == null) "" else
                    ""","client_metadata":{"x-codex-turn-metadata":"{\"reasoning_effort\":\"$turn\"}"}"""
                val body = """{"model":"m1","stream":true,"input":"hi","reasoning":{"effort":"$effort"}$metadata}"""
                val response = client.post("/v1/responses") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    if (headerTurn != null) header("X-Codex-Turn-Metadata", """{"reasoning_effort":"$headerTurn"}""")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val sent = fake.requests.last()
                assertEquals(Json.parseToJsonElement(body), Json.parseToJsonElement(sent.body))
                val log = awaitRequestLog()
                assertEquals(expected, log.reasoningMode)
                assertEquals(effort.takeUnless { it == "disabled" }, log.reasoningEffort)
            }
            send("max", "ultra", null, "ultra")
            send("xhigh", null, "ultra", "ultra")
            send("max", "max", "ultra", "standard")
            send("disabled", "ultra", "ultra", "persistent")

            val (cookie, _) = client.loginAdmin()
            val logs = client.get("/admin/api/request-logs?q=ultra") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, logs.status)
            val results = Json.parseToJsonElement(logs.bodyAsText()).jsonArray.map { it.jsonObject }
            assertEquals(listOf("max", "xhigh"), results.map { it.getValue("reasoningEffort").jsonPrimitive.content }.sorted())
            assertTrue(results.all { it.getValue("reasoningMode").jsonPrimitive.content == "ultra" })
        }
    }

    @Test
    fun codexUltraMetadataDoesNotRequireANativeMultiAgentUpstream() = runBlocking {
        createChannelWithProtocols("chat-only", "ok", listOf(GatewayProtocol.CHAT_COMPLETIONS))
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Codex-Turn-Metadata", """{"reasoning_effort":"ultra"}""")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","input":"hi","reasoning":{"effort":"max"}}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val sent = fake.requests.single()
            assertEquals("/ok/v1/chat/completions", sent.uri)
            assertEquals("max", Json.parseToJsonElement(sent.body).jsonObject.getValue("reasoning_effort").jsonPrimitive.content)
            assertEquals("ultra", awaitRequestLog().reasoningMode)
        }
    }

    @Test
    fun nativeResponsesKeepModeOptionsAndLogEffortSeparately() = runBlocking {
        createChannelWithProtocols("native", "ok", listOf(GatewayProtocol.RESPONSES))
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            suspend fun send(options: String, mode: String, effort: String? = null) {
                val body = """{"model":"m1","input":"hi",$options}"""
                val response = client.post("/v1/responses") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    if (mode == "ultra") header("OpenAI-Beta", "other=1, responses_multi_agent=v1")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val sent = fake.requests.last()
                val forwarded = Json.parseToJsonElement(sent.body).jsonObject
                Json.parseToJsonElement(body).jsonObject.forEach { (name, value) ->
                    assertEquals(value, forwarded[name], name)
                }
                if (mode == "ultra") assertEquals(listOf("responses_multi_agent=v1"), sent.requestHeaders["openai-beta"])
                val log = awaitRequestLog()
                assertEquals(mode, log.reasoningMode)
                assertEquals(effort, log.reasoningEffort)
            }
            send(""""reasoning":{"effort":"disabled"}""", "persistent")
            send(""""reasoning":{"experimental":{"persistent":{"deadline":"24h"}}},"tools":[{"type":"clock"}]""", "persistent")
            send(""""reasoning":{"effort":"high"},"multi_agent":{"enabled":true,"max_concurrent_subagents":3}""", "ultra", "high")
            send(""""reasoning":{"effort":"max"}""", "standard", "max")

            val (cookie, _) = client.loginAdmin()
            val logs = client.get("/admin/api/request-logs?q=ULTRA") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, logs.status)
            val result = Json.parseToJsonElement(logs.bodyAsText()).jsonArray.single().jsonObject
            assertEquals("ultra", result.getValue("reasoningMode").jsonPrimitive.content)
            assertEquals("high", result.getValue("reasoningEffort").jsonPrimitive.content)
        }
    }

    @Test
    fun multiAgentStreamingUsesNativeResponsesEvenWhenChatSearchIsEnabled() = runBlocking {
        createChannelWithProtocols("dual", "ok", listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES))
        app.webSearchSettingsRepository.save(WebSearchSettingsRecord(
            enabled = true, provider = "tavily", apiKey = "test", baseUrl = fake.baseUrl,
            maxResults = 3, timeoutMs = 1_000, maxRounds = 2, maxPageChars = 2_000, updatedAt = 0,
        ))
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("OpenAI-Beta", "responses_multi_agent=v1")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","stream":true,"input":"hi","multi_agent":{"enabled":true},"tools":[{"type":"web_search"}]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains("response.completed"))
            assertEquals("/ok/v1/responses", fake.requests.single().uri)
            val log = awaitRequestLog()
            assertEquals("ultra", log.reasoningMode)
            assertEquals(GatewayProtocol.RESPONSES, log.upstreamProtocol)
            assertEquals(13L, log.totalTokens)
        }
    }

    @Test
    fun onlyPersistentUsesTheConfiguredTotalTimeout() = runBlocking {
        app.close()
        app = GatewayApplication(config(totalTimeoutMs = 0).copy(persistentTotalTimeoutMs = 5_000))
        createChannelWithProtocols("native", "ok", listOf(GatewayProtocol.RESPONSES))
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            suspend fun send(effort: String) = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","input":"hi","reasoning":{"effort":"$effort"}}""")
            }.status
            assertEquals(HttpStatusCode.GatewayTimeout, send("max"))
            assertEquals(HttpStatusCode.GatewayTimeout, send("ultra"))
            assertEquals(HttpStatusCode.OK, send("disabled"))
            assertEquals(1, fake.requests.size)
        }
    }

    @Test
    fun chatModeAliasesPassThroughWithoutRewritingTheRequest() = runBlocking {
        createChannelWithBaseUrl("native", fake.baseUrl + "/ok/v1", listOf(GatewayProtocol.CHAT_COMPLETIONS),
            mappingsOf("m1"), requestPassthrough = true)
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            for ((alias, mode) in listOf("Ultra" to "ultra", "persistence" to "persistent")) {
                val body = """  { "model":"m1", "messages":[{"role":"user","content":"hi"}], "reasoning_effort":"$alias" }"""
                val response = client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertEquals(body, fake.requests.last().body)
                assertEquals(mode, awaitRequestLog().reasoningMode)
            }
        }
    }

    @Test
    fun incompatibleModesFailBeforeCallingAConversionOnlyChannel() = runBlocking {
        createChannelWithProtocols("chat-only", "ok", listOf(GatewayProtocol.CHAT_COMPLETIONS))
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            for (effort in listOf("ultra", "persistent", "disabled")) {
                val response = client.post("/v1/responses") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"m1","input":"hi","reasoning":{"effort":"$effort"}}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
                assertEquals("protocol_conversion_unsupported", error.getValue("code").jsonPrimitive.content)
            }
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun unknownReasoningEffortReturnsBadRequestWithoutReachingUpstream() = runBlocking {
        testApplication {
            application { app.install(this) }
            val channel = createChannel("effort-channel", "ok")
            exposeAsModel("effort-test", channel to "gpt-4o-mini")
            val key = createClientKey()

            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"effort-test","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"bogus-level"}""")
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject
            assertEquals("invalid_reasoning_effort", error["code"]!!.jsonPrimitive.content)
            assertEquals("invalid_request_error", error["type"]!!.jsonPrimitive.content)
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun responsesRejectsInvalidEffortBeforeStreamingOrForwardingAndValidEffortStillPasses() = runBlocking {
        val channel = createChannelWithProtocols("effort-responses", "ok", listOf(GatewayProtocol.RESPONSES))
        exposeAsModel("effort-test", channel to "gpt-4o-mini")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"effort-test","stream":true,"input":"hi","reasoning":{"effort":"bogus-level"}}""")
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().startsWith("application/json"))
            val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject
            assertEquals("invalid_reasoning_effort", error["code"]!!.jsonPrimitive.content)
            assertEquals("invalid_request_error", error["type"]!!.jsonPrimitive.content)
            assertTrue(fake.requests.isEmpty())
            val log = awaitRequestLog()
            assertEquals("effort-test", log.alias)
            assertEquals("bogus-level", log.reasoningEffort)
            assertEquals("invalid_reasoning_effort", log.errorCode)

            val valid = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"effort-test","input":"hi","reasoning":{"effort":"xhigh"}}""")
            }

            assertEquals(HttpStatusCode.OK, valid.status, valid.bodyAsText())
            val forwarded = Json.parseToJsonElement(fake.requests.single().body).jsonObject
            assertEquals("xhigh", forwarded["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun messagesAndNativeGeminiRejectUnknownEffortWithoutReachingUpstream() = runBlocking {
        val channel = createChannelWithProtocols("effort-native", "ok", GatewayProtocol.entries)
        exposeAsModel("effort-test", channel to "gpt-4o-mini")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val requests = listOf(
                "/v1/messages" to """{"model":"effort-test","max_tokens":128,"messages":[{"role":"user","content":"hi"}],"output_config":{"effort":"bogus-level"}}""",
                "/v1/messages" to """{"model":"effort-test","max_tokens":128,"messages":[{"role":"user","content":"hi"}],"thinking":{"type":"enabled","effort":"bogus-level"}}""",
                "/v1beta/models/effort-test:generateContent" to """{"contents":[{"role":"user","parts":[{"text":"hi"}]}],"generationConfig":{"thinkingConfig":{"thinkingLevel":"bogus-level"}}}""",
            )
            requests.forEach { (path, body) ->
                val response = client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }

                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject
                if (path == "/v1/messages") {
                    assertEquals("invalid_request_error", error["type"]!!.jsonPrimitive.content)
                } else {
                    assertEquals("INVALID_ARGUMENT", error["status"]!!.jsonPrimitive.content)
                }
                assertTrue(fake.requests.isEmpty())
            }
        }
    }
}
