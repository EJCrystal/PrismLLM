package dev.soven.prismllm.db

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("unit")
class DatabaseReadinessProbeTest {
    @Test
    fun `successful database is ready`() = runBlocking {
        DatabaseReadinessProbe { true }.use { assertTrue(it.ping()) }
    }

    @Test
    fun `failed database is not ready`() = runBlocking {
        DatabaseReadinessProbe { false }.use { assertFalse(it.ping()) }
    }

    @Test
    fun `database exception is not ready`() = runBlocking {
        DatabaseReadinessProbe { error("database unavailable") }.use { assertFalse(it.ping()) }
    }

    @Test
    fun `timeout returns without waiting for blocking JDBC and shares one pending check`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val probe = DatabaseReadinessProbe(timeoutMs = 100) {
            calls.incrementAndGet()
            started.countDown()
            release.await()
            true
        }
        try {
            val began = System.nanoTime()
            val requests = List(20) { async(start = CoroutineStart.UNDISPATCHED) { probe.ping() } }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertTrue(requests.awaitAll().none { it })
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 1_000)
            assertEquals(1L, release.count)
            assertFalse(probe.ping())
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            probe.close()
        }
    }

    @Test
    fun `cancelled request does not cancel shared check`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val probe = DatabaseReadinessProbe {
            calls.incrementAndGet()
            started.countDown()
            release.await()
            true
        }
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { probe.ping() }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            first.cancelAndJoin()
            val second = async(start = CoroutineStart.UNDISPATCHED) { probe.ping() }
            release.countDown()
            assertTrue(withTimeout(1_000) { second.await() })
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            probe.close()
        }
    }

    @Test
    fun `completed timeout check is retried instead of caching stale success`() = runBlocking {
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val probe = DatabaseReadinessProbe(timeoutMs = 50) {
            if (calls.incrementAndGet() == 1) {
                release.await()
                true
            } else {
                false
            }
        }
        try {
            assertFalse(probe.ping())
            release.countDown()
            withTimeout(1_000) {
                while (calls.get() < 2) {
                    probe.ping()
                    delay(1)
                }
            }
            assertFalse(probe.ping())
        } finally {
            release.countDown()
            probe.close()
        }
    }

    @Test
    fun `closed probe fails without starting database check`() = runBlocking {
        val calls = AtomicInteger()
        val probe = DatabaseReadinessProbe { calls.incrementAndGet(); true }
        probe.close()
        assertFalse(probe.ping())
        assertEquals(0, calls.get())
    }
}
