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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("shard-2")
@Tag("protocol")
class ToolSchemaNormalizationIntegrationTest : GatewayIntegrationTestBase() {
    @ParameterizedTest
    @EnumSource(GatewayProtocol::class)
    fun keepsOriginalBodyInLogsWhileNormalizingEveryUpstreamProtocol(protocol: GatewayProtocol) {
        assertOutboundAndOriginalLog(protocol, stream = false)
    }

    @ParameterizedTest
    @EnumSource(GatewayProtocol::class)
    fun keepsOriginalBodyInStreamingLogsWhileNormalizingEveryUpstreamProtocol(protocol: GatewayProtocol) {
        assertOutboundAndOriginalLog(protocol, stream = true)
    }

    private fun assertOutboundAndOriginalLog(protocol: GatewayProtocol, stream: Boolean) = runBlocking {
        val channel = createChannelWithProtocols("tool-schema", "ok", listOf(protocol))
        exposeAsModel("tool-schema-test", channel to "gpt-4o-mini")
        val key = createClientKey()
        app.updateLogCleanupEnabled(false, true, 128)
        val originalBody = " " + """
            {
                "model": "tool-schema-test",
                "stream": $stream,
                "messages": [{"role": "user", "content": "列出 MQTT 连接"}],
                "tools": [
                    {"type":"function","function":{"name":"list_connections","parameters":{"type":"object","properties":{},"additionalProperties":false}}},
                    {"type":"function","function":{"name":"list_topics","parameters":{"type":"object","properties":{},"required":null}}},
                    {"type":"function","function":{"name":"disconnect","parameters":{"type":"object","properties":{"connection_id":{"type":"string","minLength":1}},"required":["connection_id"]}}}
                ]
            }
        """.trimIndent() + " \n"

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(originalBody)
            }
            val responseBody = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, responseBody)
            val outbound = Json.parseToJsonElement(fake.requests.single().body).jsonObject
            val schemas = toolSchemas(outbound, protocol)

            assertEquals(3, schemas.size)
            assertEquals(JsonArray(emptyList()), schemas[0]["required"])
            assertEquals(JsonArray(emptyList()), schemas[1]["required"])
            assertEquals(Json.parseToJsonElement("""["connection_id"]"""), schemas[2]["required"])

            val log = awaitRequestLog()
            assertTrue(log.requestBodyCaptured)
            assertFalse(log.requestBodyTruncated)
            assertTrue(log.requestBodySizeExact)
            assertEquals(originalBody.toByteArray(Charsets.UTF_8).size.toLong(), log.requestBodySizeBytes)
            assertEquals(originalBody, app.requestLogRepository.findRequestBody(log.id!!))
            val originalTools = Json.parseToJsonElement(originalBody).jsonObject["tools"]!!.jsonArray
            assertFalse("required" in originalTools[0].jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject)
        }
    }

    private fun toolSchemas(body: JsonObject, protocol: GatewayProtocol): List<JsonObject> {
        val tools = body["tools"]!!.jsonArray
        return when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> tools.map { it.jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject }
            GatewayProtocol.RESPONSES -> tools.map { it.jsonObject["parameters"]!!.jsonObject }
            GatewayProtocol.MESSAGES -> tools.map { it.jsonObject["input_schema"]!!.jsonObject }
            GatewayProtocol.GEMINI -> tools.flatMap { tool ->
                tool.jsonObject["functionDeclarations"]!!.jsonArray.map { it.jsonObject["parameters"]!!.jsonObject }
            }
        }
    }
}
