package dev.soven.prismllm.proxy

import dev.soven.prismllm.protocol.ReasoningMode
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("unit")
class CodexTurnMetadataTest {
    private val responses = GatewayProtocol.RESPONSES
    private val ultra = """{"thread_id":"header-thread","reasoning_effort":"ultra"}"""

    private fun metadata(value: String, header: String? = null): CodexTurnMetadata {
        val json = Json.parseToJsonElement("""{"client_metadata":{"x-codex-turn-metadata":$value}}""").jsonObject
        return CodexTurnMetadata({ header }, json)
    }

    @Test
    fun bodyWinsForEffortButThreadIdentityStillPrefersHeaders() {
        val body = """{"thread_id":"body-thread","reasoning_effort":"max"}"""
        for (value in listOf(body, JsonPrimitive(body).toString())) {
            val turn = metadata(value, ultra)
            assertEquals(ReasoningMode.STANDARD, turn.logMode(responses, ReasoningMode.STANDARD, allowHeader = true))
            assertEquals("header-thread", turn.threadId)
        }
        val turn = metadata(ultra, body)
        assertEquals(ReasoningMode.ULTRA, turn.logMode(responses, ReasoningMode.STANDARD, allowHeader = true))
    }

    @Test
    fun toolInventoryMayExceedTheHeaderLimitWithoutChangingThreadIdentity() {
        val body = """{"thread_id":"large","tool_namespaces_info":{"sample":"${"x".repeat(8192)}"},"reasoning_effort":"ultra"}"""
        val turn = metadata(JsonPrimitive(body).toString())
        assertEquals(ReasoningMode.ULTRA, turn.logMode(responses, ReasoningMode.STANDARD, allowHeader = false))
        assertNull(turn.threadId)
        val headerOnly = metadata("null", body)
        assertEquals(ReasoningMode.STANDARD, headerOnly.logMode(responses, ReasoningMode.STANDARD, allowHeader = true))
    }

    @Test
    fun ignoresMalformedOversizedAndUnrelatedMetadata() {
        for (raw in listOf(
            "{", "[]", "null", " ".repeat(256 * 1024) + ultra,
            """{"reasoning_effort":["ultra"]}""", """{"reasoning_effort":"ultra "}""",
            """{"model":"ultra","extra":{"reasoning_effort":"ultra"}}""",
        )) {
            val turn = metadata(JsonPrimitive(raw).toString(), raw)
            assertEquals(ReasoningMode.STANDARD, turn.logMode(responses, ReasoningMode.STANDARD, allowHeader = true))
        }
    }

    @Test
    fun neverOverridesAnotherProtocolOrAnExplicitMode() {
        val turn = metadata(JsonPrimitive(ultra).toString())
        for (protocol in GatewayProtocol.entries - responses) {
            assertEquals(ReasoningMode.STANDARD, turn.logMode(protocol, ReasoningMode.STANDARD, allowHeader = true))
        }
        assertEquals(ReasoningMode.PERSISTENT, turn.logMode(responses, ReasoningMode.PERSISTENT, allowHeader = true))
    }
}
