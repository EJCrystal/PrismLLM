package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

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
        )) {
            assertFailsWith<GatewayError> { decodeModelRoutePinRequest(Json.parseToJsonElement(body).jsonObject) }
        }
    }
}
