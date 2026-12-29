package dev.soven.prismllm.protocol

import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReasoningModeTest {
    private val responses = GatewayProtocol.RESPONSES
    private val chat = GatewayProtocol.CHAT_COMPLETIONS
    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject

    @Test
    fun modeAliasesAreNativeOnlyAndDoNotBecomeOrdinaryEffort() {
        for ((alias, mode) in mapOf("ultra" to ReasoningMode.ULTRA, "Persistent" to ReasoningMode.PERSISTENT,
            "persistence" to ReasoningMode.PERSISTENT, "disabled" to ReasoningMode.PERSISTENT)) {
            val requests = mapOf(
                responses to json("""{"reasoning":{"effort":"$alias"}}"""),
                chat to json("""{"reasoning_effort":"$alias"}"""),
                GatewayProtocol.MESSAGES to json("""{"output_config":{"effort":"$alias"}}"""),
                GatewayProtocol.GEMINI to json("""{"generationConfig":{"thinkingConfig":{"thinkingLevel":"$alias"}}}"""),
            )
            for ((protocol, request) in requests) {
                if (protocol != responses && (protocol != chat || alias == "disabled")) {
                    assertFalse(ReasoningEffort.hasKnownRequestEffort(request, protocol))
                    continue
                }
                assertTrue(ReasoningEffort.hasKnownRequestEffort(request, protocol))
                assertEquals(mode, ReasoningMode.fromRequest(request, protocol))
                assertNull(ReasoningEffort.fromRequest(request, protocol))
                val native = ProtocolConversion.convertRequest(protocol, protocol, request, "upstream")
                assertEquals(request, native.filterKeys { it != "model" })
                GatewayProtocol.entries.filter { it != protocol }.forEach { target ->
                    val error = assertFailsWith<ProtocolConversionException> {
                        ProtocolConversion.convertRequest(protocol, target, request, "upstream")
                    }
                    assertEquals("reasoning", error.field)
                }
            }
        }
    }

    @Test
    fun explicitModesAreIndependentOfEffort() {
        val ultra = json("""{"reasoning":{"effort":"high"},"multi_agent":{"enabled":true}}""")
        assertEquals(ReasoningMode.ULTRA, ReasoningMode.fromRequest(ultra, responses))
        assertEquals("high", ReasoningEffort.fromRequest(ultra, responses))
        val persistent = json("""{"reasoning":{"effort":null,"experimental":{"persistent":{"deadline":"24h"}}}}""")
        assertEquals(ReasoningMode.PERSISTENT, ReasoningMode.fromRequest(persistent, responses))
        assertNull(ReasoningEffort.fromRequest(persistent, responses))
        for (request in listOf(ultra, persistent, json("""{"reasoning":{"mode":"ultra","effort":"max"}}"""))) {
            assertFailsWith<ProtocolConversionException> {
                ProtocolConversion.convertRequest(responses, chat, request, "m")
            }
            assertEquals(ReasoningMode.STANDARD, ReasoningMode.fromRequest(request, chat))
        }
    }

    @Test
    fun responsesUseTheLatestExplicitConfigurationUpdateWithoutScanningMessageText() {
        val active = json("""{
            "reasoning":{"effort":"high"},
            "input":[
                {"type":"configuration_update","reasoning":{"effort":"max"}},
                {"type":"configuration_update","reasoning":{"effort":"disabled"}},
                {"type":"message","role":"user","content":"ultra","reasoning":{"effort":"low"}}
            ]
        }""")
        assertEquals(ReasoningMode.PERSISTENT, ReasoningMode.fromRequest(active, responses))
        assertNull(ReasoningEffort.fromRequest(active, responses))
        val reset = json("""{"reasoning":{"effort":"disabled"},"input":[{"type":"configuration_update","reasoning":{"effort":"low"}}]}""")
        assertEquals(ReasoningMode.STANDARD, ReasoningMode.fromRequest(reset, responses))
        assertEquals("low", ReasoningEffort.fromRequest(reset, responses))
        val malformed = json("""{"input":[{"type":"configuration_update","reasoning":{"effort":"bad"}}]}""")
        assertFalse(ReasoningEffort.hasKnownRequestEffort(malformed, responses))
    }

    @Test
    fun noInferenceFromOrdinaryEffortTextOrDisabledFlags() {
        for (body in listOf(
            """{"reasoning":{"effort":"max"},"input":"ultra","tools":[{"type":"clock"}]}""",
            """{"multi_agent":{"enabled":false}}""",
            """{"multi_agent":{"enabled":"true"}}""",
            """{"reasoning":{"experimental":{"persistent":null}}}""",
            """{"reasoning":{"experimental":{"persistent":{"deadline":false}}}}""",
            """{"reasoning":{"mode":"pro","effort":"xhigh"}}""",
        )) assertEquals(ReasoningMode.STANDARD, ReasoningMode.fromRequest(json(body), responses))
        for (alias in listOf("ultra ", " disabled", "persistent ")) {
            assertFalse(ReasoningEffort.hasKnownRequestEffort(json("""{"reasoning":{"effort":"$alias"}}"""), responses))
        }
    }
}
