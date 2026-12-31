package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class ModelCredentialRouteDtosTest {
    @Test
    fun explicitNullClearsPinAndHasUpdateAuditAction() {
        val request = decodeModelRoutePinRequest(
            Json.parseToJsonElement("""{"modelId":"vendor/family","pinnedChannelId":null,"expectedRevision":0}""").jsonObject,
        )
        assertNull(request.pinnedChannelId)
        assertEquals("vendor/family", request.modelId)
        assertEquals(0L, request.expectedRevision)
        assertEquals("model_route.pin.update", auditAction("PUT", "/admin/api/model-routes"))
    }

    @Test
    fun missingPinAndLegacyRouteWritesAreRejected() {
        for (body in listOf(
            """{"modelId":"vendor/family","expectedRevision":1}""",
            """{"modelId":"vendor/family","mode":"MANUAL","entries":[],"expectedRevision":1}""",
            """{"modelId":"vendor/family","pinnedChannelId":null,"entries":[],"expectedRevision":1}""",
            """{"modelId":"vendor/family","preferredTargets":null,"expectedRevision":1}""",
            """{"modelId":"vendor/family","preferredTargets":[],"preferredChannelIds":[],"expectedRevision":1}""",
            """{"modelId":"vendor/family","preferredTargets":[{"credentialId":"gift"}],"expectedRevision":1}""",
        )) {
            assertFailsWith<GatewayError> { decodeModelRoutePinRequest(Json.parseToJsonElement(body).jsonObject) }
        }
    }

    @Test
    fun preferredChannelsAndCredentialPolicyDecodeWithAuditActions() {
        val route = decodeModelRoutePinRequest(
            Json.parseToJsonElement(
                """{"modelId":"vendor/family","preferredChannelIds":["channel-a","channel-b","channel-c"],"expectedRevision":2}""",
            ).jsonObject,
        )
        assertEquals(listOf("channel-a", "channel-b", "channel-c"), route.preferredChannelIds)
        assertNull(route.pinnedChannelId)
        assertEquals(2L, route.expectedRevision)

        val policy = decodeModelRouteCredentialPolicyRequest(
            Json.parseToJsonElement(
                """{"modelId":"vendor/family","channelId":"channel-a","credentialId":"key-a","weight":25,"disabled":true,"expectedRevision":3}""",
            ).jsonObject,
        )
        assertEquals("static", policy.credentialType)
        assertEquals(25, policy.weight)
        assertTrue(policy.disabled)
        assertEquals(3L, policy.expectedRevision)
        assertEquals(
            "model_route.credential_policy.update",
            auditAction("PUT", "/admin/api/model-routes/credential-policy"),
        )
    }
}
