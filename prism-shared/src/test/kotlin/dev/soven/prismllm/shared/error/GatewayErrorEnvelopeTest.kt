package dev.soven.prismllm.shared.error

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 兼容错误信封的 message 保留上游错误码，避免中转网关流式改写时丢失错误原因。
 *
 * @author 文杰
 * @since 2026-11-27
 */
class GatewayErrorEnvelopeTest {
    @Test
    fun `anthropic envelope appends upstream code to message`() {
        val error = GatewayError(
            status = HttpStatusCode.BadRequest,
            code = "upstream_error",
            message = "上游返回错误 400",
            upstreamCode = "session_turn_limit_exceeded",
        )

        val envelope = error.toAnthropicEnvelope()

        assertEquals("invalid_request_error", envelope.error.type)
        assertTrue(envelope.error.message.contains("session_turn_limit_exceeded"))
        assertFalse(envelope.error.message == error.message)
    }

    @Test
    fun `anthropic envelope leaves message unchanged without upstream code`() {
        val error = GatewayError(
            status = HttpStatusCode.BadRequest,
            code = "upstream_error",
            message = "上游返回错误 400",
        )

        assertEquals("上游返回错误 400", error.toAnthropicEnvelope().error.message)
    }

    @Test
    fun `anthropic envelope does not duplicate an upstream code already in message`() {
        val message = "上游返回错误 400 (upstream_code: session_turn_limit_exceeded)"
        val error = GatewayError(
            status = HttpStatusCode.BadRequest,
            code = "upstream_error",
            message = message,
            upstreamCode = "session_turn_limit_exceeded",
        )

        assertEquals(message, error.toAnthropicEnvelope().error.message)
    }

    @Test
    fun `openai envelope appends upstream code while preserving structured fields`() {
        val error = GatewayError(
            status = HttpStatusCode.BadRequest,
            code = "upstream_error",
            message = "上游返回错误 400",
            upstreamCode = "session_turn_limit_exceeded",
        )

        val body = error.toEnvelope().error

        assertEquals("session_turn_limit_exceeded", body.upstream_code)
        assertEquals("upstream_error", body.code)
        assertEquals("api_error", body.type)
        assertEquals("上游返回错误 400 (upstream_code: session_turn_limit_exceeded)", body.message)
    }

    @Test
    fun `openai envelope leaves message unchanged without actionable upstream code`() {
        for (upstreamCode in listOf(null, "", "   ", "400")) {
            val error = GatewayError(
                status = HttpStatusCode.BadRequest,
                code = "upstream_error",
                message = "上游返回错误 400",
                upstreamCode = upstreamCode,
            )

            val body = error.toEnvelope().error

            assertEquals(error.message, body.message)
            assertEquals(upstreamCode, body.upstream_code)
        }
    }

    @Test
    fun `openai envelope does not duplicate an upstream code already in message`() {
        val message = "上游返回错误 400 (upstream_code: session_turn_limit_exceeded)"
        val error = GatewayError(
            status = HttpStatusCode.BadRequest,
            code = "upstream_error",
            message = message,
            upstreamCode = "session_turn_limit_exceeded",
        )

        assertEquals(message, error.toEnvelope().error.message)
    }

    @Test
    fun `openai envelope trims upstream code in message without changing structured value`() {
        val upstreamCode = "  session_turn_limit_exceeded  "
        val error = GatewayError(
            status = HttpStatusCode.BadRequest,
            code = "upstream_error",
            message = "上游返回错误 400",
            upstreamCode = upstreamCode,
        )

        val body = error.toEnvelope().error

        assertEquals("上游返回错误 400 (upstream_code: session_turn_limit_exceeded)", body.message)
        assertEquals(upstreamCode, body.upstream_code)
    }

    @Test
    fun `serialized openai envelope carries original code in message and upstream field`() {
        val error = GatewayError(
            status = HttpStatusCode.BadRequest,
            code = "upstream_error",
            message = "上游返回错误 400",
            upstreamCode = "session_turn_limit_exceeded",
        )

        val encoded = Json.encodeToString(ErrorEnvelope.serializer(), error.toEnvelope())
        val body = Json.parseToJsonElement(encoded).jsonObject.getValue("error").jsonObject

        assertEquals("upstream_error", body.getValue("code").jsonPrimitive.content)
        assertEquals("session_turn_limit_exceeded", body.getValue("upstream_code").jsonPrimitive.content)
        assertEquals(
            "上游返回错误 400 (upstream_code: session_turn_limit_exceeded)",
            body.getValue("message").jsonPrimitive.content,
        )
    }
}
