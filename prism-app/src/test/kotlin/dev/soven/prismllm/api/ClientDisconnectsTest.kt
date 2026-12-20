package dev.soven.prismllm.api

import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.ClosedWriteChannelException
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("unit")
class ClientDisconnectsTest {
    @Test
    fun `recognizes ktor closed channel failures directly and through wrappers`() {
        assertTrue(ClosedByteChannelException().isClientDisconnect())
        assertTrue(ClosedWriteChannelException().isClientDisconnect())
        assertTrue(ChannelWriteException("closed", ClosedByteChannelException()).isClientDisconnect())
        assertTrue(IllegalStateException("outer", ClosedWriteChannelException()).isClientDisconnect())
    }

    @Test
    fun `does not classify unrelated failures or cause cycles as disconnects`() {
        assertFalse(IllegalStateException("boom").isClientDisconnect())
        val first = IllegalStateException("first")
        val second = IllegalStateException("second", first)
        first.initCause(second)
        assertFalse(first.isClientDisconnect())
    }
}
