package dev.soven.prismllm.api

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("unit")
class ModelCredentialRouteDtosTest {
    @Test
    fun pinRequestDefaultsToUnpinnedAndHasUpdateAuditAction() {
        val request = SaveModelRoutePinRequest(modelId = "vendor/family", expectedRevision = 0)
        assertNull(request.pinnedChannelId)
        assertEquals("vendor/family", request.modelId)
        assertEquals(0L, request.expectedRevision)
        assertEquals("model_route.pin.update", auditAction("PUT", "/admin/api/model-routes"))
    }
}
