package dev.soven.prismllm.api

import okio.Buffer
import okio.buffer
import org.junit.jupiter.api.Tag
import java.io.EOFException
import java.net.ProtocolException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Tag("unit")
class UpstreamFrameSourceTest {
    @Test
    fun rejectsDeclaredLengthsBeforeReadingAnyBody() {
        for (header in listOf(
            Buffer().writeByte(0x81).writeByte(6),
            Buffer().writeByte(0x81).writeByte(126).writeShort(256),
            Buffer().writeByte(0x81).writeByte(127).writeLong(Long.MAX_VALUE),
            Buffer().writeByte(0x81).writeByte(127).writeLong(Long.MIN_VALUE),
        )) {
            val source = UpstreamFrameSource(header, 5)
            val sink = Buffer()
            assertFailsWith<UpstreamEventTooLarge> { source.read(sink, 1) }
            assertEquals(0, sink.size)
        }
    }

    @Test
    fun interleavedControlFramesDoNotResetOrConsumeTheMessageBudget() {
        val frames = Buffer().writeByte(0x01).writeByte(3).writeUtf8("abc")
            .writeByte(0x89).writeByte(2).writeUtf8("ok")
            .writeByte(0x00).writeByte(1).writeUtf8("d")
            .writeByte(0x8a).writeByte(0)
        val overflow = frames.clone().writeByte(0x80).writeByte(2)
        val source = UpstreamFrameSource(overflow, 5).buffer()
        assertEquals(frames.clone().readByteString(), source.readByteString(frames.size))
        assertFailsWith<UpstreamEventTooLarge> { source.readByte() }

        frames.writeByte(0x80).writeByte(1).writeUtf8("e")
            .writeByte(0x81).writeByte(5).writeUtf8("12345")
        val exact = UpstreamFrameSource(frames.clone(), 5)
        val sink = Buffer()
        while (exact.read(sink, 1) != -1L) Unit
        assertEquals(frames, sink)
    }

    @Test
    fun extendedLengthsAreForwardedWithoutReencoding() {
        val frames = Buffer().writeByte(0x81).writeByte(126).writeShort(255).write(ByteArray(255))
            .writeByte(0x81).writeByte(127).writeLong(65536).write(ByteArray(65536))
        val source = UpstreamFrameSource(frames.clone(), 65536).buffer()
        assertEquals(frames.readByteString(), source.readByteString())
    }

    @Test
    fun rejectsBinaryCompressedMaskedAndInvalidFramesWithoutPayload() {
        for ((first, size) in listOf(0x82 to 127, 0xc1 to 1, 0x81 to 128, 0x80 to 0, 0x09 to 1, 0x89 to 126)) {
            val source = UpstreamFrameSource(Buffer().writeByte(first).writeByte(size), 16)
            assertFailsWith<ProtocolException> { source.read(Buffer(), 16) }
        }
        val truncated = UpstreamFrameSource(Buffer().writeByte(0x81).writeByte(127), 16)
        assertFailsWith<EOFException> { truncated.read(Buffer(), 16) }
    }
}
