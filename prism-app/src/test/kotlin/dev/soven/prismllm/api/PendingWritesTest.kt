package dev.soven.prismllm.api

import kotlinx.coroutines.async
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 无需文件系统或数据库即可验证补偿索引、回放顺序与去重。 */
@Tag("unit")
class PendingWritesTest {
    @Test
    fun lateFailureWakesPendingSuccessWaiters() = kotlinx.coroutines.runBlocking {
        val pending = PendingWrites()
        pending.add("a", DurableWritePayload(kind = "outcome", keyId = "k", signalType = "success"))
        val waiting = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { pending.awaitSuccess("k", 300) }
        pending.add("b", DurableWritePayload(kind = "outcome", keyId = "k", signalType = "failure"))
        val result = waiting.await()
        assertEquals(OutcomeWait.FAILURE_PENDING, result)
    }

    @Test
    fun quotaWindowsAreIsolatedAndRemovedAfterAcknowledgement() {
        val pending = PendingWrites()
        val charge = DurableChannelQuotaCharge("provider", "key", 42, 3, "receipt", 1, "0")
        val event = DurableWritePayload(kind = "request", clientKeyId = "key", period = 42, quotaRevision = 3,
            tokens = 1, channelQuotaCharges = listOf(charge, charge, charge.copy(channelKeyId = "free", tokens = 0)))
        pending.add("01", event)
        val legacy = event.copy(channelQuotaCharges = emptyList(), channelQuotaKeyId = "legacy", channelQuotaPeriod = 9)
        pending.add("02", legacy)
        assertEquals(listOf(event, legacy), pending.quota("key", 3, 42, false))
        assertEquals(listOf(event), pending.quota("key", 3, 42, true))
        assertEquals(listOf(legacy), pending.quota("legacy", 0, 9, true))
        assertTrue(pending.quota("free", 3, 42, true).isEmpty())
        assertTrue(pending.quota("key", 2, 42, true).isEmpty())
        pending.remove("01")
        assertTrue(pending.quota("key", 3, 42, true).isEmpty())
        assertTrue(pending.pending(legacy.id))
        pending.remove("02")
        assertEquals(0, pending.count())
    }

    /** 同一批事件分别执行原有线性查询和窗口索引查询。只核对结果，耗时用于本地对比。 */
    @Test
    fun comparePendingLookups() {
        val pending = PendingWrites()
        val rows = java.util.concurrent.ConcurrentSkipListMap<String, DurableWritePayload>()
        repeat(10_000) { index ->
            val file = index.toString().padStart(5, '0')
            val row = DurableWritePayload(kind = "request", clientKeyId = "client-$index", period = 7, tokens = 3)
            pending.add(file, row)
            rows[file] = row
        }
        val keys = List(500) { "client-" + (it * 173 % rows.size) }
        fun baseline(key: String) = rows.values.filter { it.clientKeyId == key && it.quotaRevision == 0L && it.period == 7L && it.tokens > 0 }
        fun indexed(key: String) = pending.quota(key, 0, 7, false)
        keys.take(50).forEach { assertEquals(baseline(it), indexed(it)) }
        val start = System.nanoTime()
        val expected = keys.map(::baseline)
        val middle = System.nanoTime()
        val actual = keys.map(::indexed)
        val end = System.nanoTime()
        assertEquals(expected, actual)
        println("PendingWrites: 10000 events, 500 lookups, scanUs=" + (middle - start) / 1000 + ", indexUs=" + (end - middle) / 1000)
    }

    @Test
    fun boundedReplayHonorsKeyOrderAndSnapshotEnd() {
        val pending = PendingWrites()
        val first = DurableWritePayload(kind = "outcome", keyId = "key", createdAt = 500)
        val second = DurableWritePayload(kind = "outcome", keyId = "key")
        val other = DurableWritePayload(kind = "outcome", keyId = "other")
        pending.add("a", first)
        pending.add("b", other)
        pending.add("c", second)
        val end = requireNotNull(pending.lastFile())
        pending.add("d", DurableWritePayload(kind = "audit"))
        assertEquals(200L, pending.oldestMillis(700))
        assertEquals(listOf("a", "b"), pending.batch(null, end, 2))
        assertEquals(listOf("c"), pending.batch("b", end, 2))
        assertEquals(listOf("a", "c"), pending.immediate(second, 10))
        assertEquals(listOf("b"), pending.immediate(other, 10))
        assertNull(pending.ready("c"))
        assertEquals(other, pending.ready("b"))
        pending.remove("a")
        assertEquals(second, pending.ready("c"))
        pending.remove("c")
        assertTrue(pending.immediate(second, 10).isEmpty())
    }
}
