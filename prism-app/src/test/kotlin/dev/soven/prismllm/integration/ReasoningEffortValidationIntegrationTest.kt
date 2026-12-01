package dev.soven.prismllm.integration

import dev.soven.prismllm.shared.domain.GatewayProtocol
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
