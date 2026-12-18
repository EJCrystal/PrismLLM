package dev.soven.prismllm.domain

import dev.soven.prismllm.shared.domain.AUTH_TYPE_ANTHROPIC
import dev.soven.prismllm.shared.domain.AUTH_TYPE_BEARER
import dev.soven.prismllm.shared.domain.AUTH_TYPE_GOOGLE
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.effectiveAuthType

import dev.soven.prismllm.proxy.modelListProtocol
import dev.soven.prismllm.proxy.modelListProtocolCandidates
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("unit")
class ChannelAuthTest {
    @Test
    fun `protocol override wins and missing entries inherit legacy channel auth`() {
        val overrides = mapOf(
            GatewayProtocol.RESPONSES.value to AUTH_TYPE_ANTHROPIC,
            GatewayProtocol.MESSAGES.value to AUTH_TYPE_GOOGLE,
        )

        assertEquals(AUTH_TYPE_ANTHROPIC, effectiveAuthType(AUTH_TYPE_BEARER, overrides, GatewayProtocol.RESPONSES))
        assertEquals(AUTH_TYPE_GOOGLE, effectiveAuthType(AUTH_TYPE_BEARER, overrides, GatewayProtocol.MESSAGES))
        assertEquals(AUTH_TYPE_BEARER, effectiveAuthType(AUTH_TYPE_BEARER, overrides, GatewayProtocol.CHAT_COMPLETIONS))
        assertEquals(AUTH_TYPE_BEARER, effectiveAuthType(AUTH_TYPE_BEARER, overrides))
    }

    @Test
    fun `model discovery selects a native special protocol override before legacy auth fallback`() {
        val protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES, GatewayProtocol.MESSAGES)

        assertEquals(
            GatewayProtocol.MESSAGES,
            modelListProtocol(protocols, AUTH_TYPE_BEARER, mapOf(GatewayProtocol.MESSAGES.value to AUTH_TYPE_ANTHROPIC)),
        )
        assertEquals(
            GatewayProtocol.RESPONSES,
            modelListProtocol(protocols, AUTH_TYPE_BEARER, mapOf(GatewayProtocol.RESPONSES.value to AUTH_TYPE_GOOGLE)),
        )
        assertEquals(
            GatewayProtocol.MESSAGES,
            modelListProtocol(protocols, AUTH_TYPE_ANTHROPIC),
        )
        assertEquals(
            GatewayProtocol.GEMINI,
            modelListProtocol(listOf(GatewayProtocol.GEMINI), AUTH_TYPE_BEARER),
        )
    }

    @Test
    fun `ordinary protocol overrides do not replace legacy special model discovery`() {
        for ((authType, legacyProtocol) in listOf(
            AUTH_TYPE_GOOGLE to GatewayProtocol.GEMINI,
            AUTH_TYPE_ANTHROPIC to GatewayProtocol.MESSAGES,
        )) {
            for (ordinaryProtocol in listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES)) {
                assertEquals(
                    legacyProtocol,
                    modelListProtocol(
                        listOf(ordinaryProtocol, legacyProtocol), authType,
                        mapOf(ordinaryProtocol.value to AUTH_TYPE_BEARER),
                    ),
                )
            }
        }
    }

    @Test
    fun `explicit native protocol overrides still precede legacy special model discovery`() {
        val protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.MESSAGES, GatewayProtocol.GEMINI)
        assertEquals(
            GatewayProtocol.GEMINI,
            modelListProtocol(protocols, AUTH_TYPE_ANTHROPIC, mapOf(
                GatewayProtocol.GEMINI.value to AUTH_TYPE_BEARER,
                GatewayProtocol.MESSAGES.value to AUTH_TYPE_BEARER,
            )),
        )
        assertEquals(
            GatewayProtocol.MESSAGES,
            modelListProtocol(protocols, AUTH_TYPE_GOOGLE, mapOf(GatewayProtocol.MESSAGES.value to AUTH_TYPE_BEARER)),
        )
    }

    @Test
    fun `protocol base URL overrides choose a model discovery protocol after auth overrides`() {
        val protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES)

        assertEquals(
            GatewayProtocol.RESPONSES,
            modelListProtocol(
                protocols,
                AUTH_TYPE_BEARER,
                protocolBaseUrls = mapOf(GatewayProtocol.RESPONSES.value to "https://responses.example/v1"),
            ),
        )
        assertEquals(
            GatewayProtocol.CHAT_COMPLETIONS,
            modelListProtocol(
                protocols,
                AUTH_TYPE_BEARER,
                protocolBaseUrls = mapOf(
                    GatewayProtocol.CHAT_COMPLETIONS.value to "https://chat.example/v1",
                    GatewayProtocol.RESPONSES.value to "https://responses.example/v1",
                ),
            ),
        )
        assertEquals(
            GatewayProtocol.RESPONSES,
            modelListProtocol(
                protocols,
                AUTH_TYPE_BEARER,
                mapOf(GatewayProtocol.RESPONSES.value to AUTH_TYPE_ANTHROPIC),
                mapOf(GatewayProtocol.CHAT_COMPLETIONS.value to "https://chat.example/v1"),
            ),
            "explicit protocol auth still owns the model-list protocol and headers",
        )
        assertNull(modelListProtocol(protocols, AUTH_TYPE_BEARER), "legacy multi-protocol channels keep the channel base URL")
    }

    @Test
    fun `model list candidates prefer channel base URL protocols before an overridden protocol`() {
        val protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES, GatewayProtocol.GEMINI)
        val authTypes = mapOf(
            GatewayProtocol.CHAT_COMPLETIONS.value to AUTH_TYPE_BEARER,
            GatewayProtocol.RESPONSES.value to AUTH_TYPE_ANTHROPIC,
            GatewayProtocol.GEMINI.value to AUTH_TYPE_GOOGLE,
        )
        val baseUrls = mapOf(GatewayProtocol.GEMINI.value to "https://agentrouter.org/v1beta")

        assertEquals(
            listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES, GatewayProtocol.GEMINI),
            modelListProtocolCandidates(protocols, AUTH_TYPE_BEARER, authTypes, baseUrls),
        )
        assertEquals(
            listOf(GatewayProtocol.GEMINI),
            modelListProtocolCandidates(listOf(GatewayProtocol.GEMINI), AUTH_TYPE_BEARER, authTypes, baseUrls),
        )
        assertEquals(
            listOf(null, GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES, GatewayProtocol.GEMINI),
            modelListProtocolCandidates(protocols, AUTH_TYPE_BEARER),
        )
        assertEquals(
            listOf(GatewayProtocol.GEMINI, GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES),
            modelListProtocolCandidates(protocols, AUTH_TYPE_BEARER, authTypes),
            "an explicit protocol on the channel base URL keeps its priority",
        )
    }
}
