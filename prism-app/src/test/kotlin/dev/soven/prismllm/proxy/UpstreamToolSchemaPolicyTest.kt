package dev.soven.prismllm.proxy

import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamProtocolOverrides
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

@Tag("unit")
class UpstreamToolSchemaPolicyTest {
    @Test
    fun `normalizes tools after overrides even without global inheritance`() {
        val original = json("""{"model":"public","messages":[],"tools":[{"type":"function","function":{"name":"original","parameters":{"type":"object"}}}]}""")
        val patchedTools = json("""{"tools":[{"type":"function","function":{"name":"patched","parameters":{"type":"object","required":null,"additionalProperties":false}}}]}""")
        val policy = UpstreamRequestPolicy(
            UpstreamRequestOverrides(body = patchedTools),
            UpstreamRequestOverrides(
                inheritGlobal = false,
                protocols = mapOf("chat_completions" to UpstreamProtocolOverrides(body = patchedTools)),
            ),
            GatewayProtocol.CHAT_COMPLETIONS,
            "bearer",
        )

        val normalized = policy.body(original, "deepseek-v4.1-flash")
        val function = normalized["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject
        val expected = patchedTools["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject
        val expectedParameters = JsonObject(expected["parameters"]!!.jsonObject + ("required" to JsonArray(emptyList())))

        assertEquals(JsonObject(expected + ("parameters" to expectedParameters)), function)
        assertFalse("required" in original["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject)
        assertEquals(JsonNull, expected["parameters"]!!.jsonObject["required"])
    }

    @Test
    fun `normalizes tools supplied by global body settings`() {
        val policy = UpstreamRequestPolicy(
            UpstreamRequestOverrides(body = json("""{"tools":[{"type":"function","name":"run","parameters":{"type":"object"}}]}""")),
            UpstreamRequestOverrides(), GatewayProtocol.RESPONSES, "bearer",
        )

        val normalized = policy.body(json("""{"input":"hello"}"""), "upstream")

        assertEquals(JsonArray(emptyList()), normalized["tools"]!!.jsonArray[0].jsonObject["parameters"]!!.jsonObject["required"])
    }

    @Test
    fun `preserves reserved collaboration namespace while normalizing top-level tools`() {
        val original = json(
            """
            {"tools":[
                {"type":"function","name":"list_agent_models","parameters":{"type":"object","properties":{}}},
                {"type":"namespace","name":"collaboration","tools":[
                    {"type":"function","name":"list_agents","parameters":{"type":"object","properties":{"path_prefix":{"type":"string"}}}}
                ]}
            ]}
            """.trimIndent(),
        )
        val policy = UpstreamRequestPolicy(
            UpstreamRequestOverrides(), UpstreamRequestOverrides(), GatewayProtocol.RESPONSES, "bearer",
        )

        val normalized = policy.body(original, "gpt-6.3-astra")
        val tools = normalized["tools"]!!.jsonArray

        assertEquals(JsonArray(emptyList()), tools[0].jsonObject["parameters"]!!.jsonObject["required"])
        assertSame(original["tools"]!!.jsonArray[1], tools[1])
    }

    @Test
    fun `checks final request byte limit after schema normalization`() {
        val original = json("""{"model":"upstream","tools":[{"type":"function","function":{"name":"工具","parameters":{"type":"object"}}}]}""")
        val originalBytes = original.toString().toByteArray(Charsets.UTF_8).size.toLong()
        val policy = UpstreamRequestPolicy(
            UpstreamRequestOverrides(), UpstreamRequestOverrides(), GatewayProtocol.CHAT_COMPLETIONS, "bearer",
        )
        val normalizedBytes = policy.body(original, "upstream").toString().toByteArray(Charsets.UTF_8).size.toLong()

        val error = assertFailsWith<GatewayError> { policy.body(original, "upstream", limitBytes = originalBytes) }

        assertEquals(HttpStatusCode.PayloadTooLarge, error.status)
        assertEquals(normalizedBytes, policy.body(original, "upstream", limitBytes = normalizedBytes).toString().toByteArray(Charsets.UTF_8).size.toLong())
    }

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject
}
