package dev.soven.prismllm.requestlog.infra

import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpstreamAttemptCodecTest {
    @Test
    fun `round trips upstream reported model`() {
        val attempt = UpstreamAttemptRecord(
            index = 1,
            channelId = "channel",
            upstreamModel = "requested-model",
            upstreamReportedModel = "reported-model",
            elapsedMs = 12,
        )

        assertEquals(listOf(attempt), UpstreamAttemptCodec.decode(UpstreamAttemptCodec.encode(listOf(attempt))))
    }

    @Test
    fun `round trips skipped candidate`() {
        val attempt = UpstreamAttemptRecord(
            index = 0,
            channelId = "channel",
            upstreamModel = "requested-model",
            elapsedMs = 0,
            skipped = true,
            skipReason = "cooldown",
        )

        assertEquals(listOf(attempt), UpstreamAttemptCodec.decode(UpstreamAttemptCodec.encode(listOf(attempt))))
    }

    @Test
    fun `decodes historical attempts without reported model`() {
        val attempts = UpstreamAttemptCodec.decode("[{\"index\":1,\"upstreamModel\":\"requested-model\",\"elapsedMs\":12}]")

        assertEquals(1, attempts.size)
        assertEquals("requested-model", attempts.single().upstreamModel)
        assertNull(attempts.single().upstreamReportedModel)
        assertEquals(false, attempts.single().skipped)
        assertNull(attempts.single().skipReason)
        assertNull(attempts.single().failoverFromIndex)
        assertNull(attempts.single().failoverReason)
    }

    @Test
    fun `round trips runtime skip reasons and failover link`() {
        val skipped = UpstreamAttemptRecord(
            index = 0,
            channelId = "limited-channel",
            elapsedMs = 0,
            skipped = true,
            skipReason = "key_rate_limit_concurrency",
        )
        val switched = UpstreamAttemptRecord(
            index = 2,
            channelId = "backup-channel",
            elapsedMs = 25,
            committed = true,
            failoverFromIndex = 1,
            failoverReason = "upstream_error",
        )

        val attempts = UpstreamAttemptCodec.decode(UpstreamAttemptCodec.encode(listOf(skipped, switched)))

        assertEquals(listOf(skipped, switched), attempts)
    }
}
