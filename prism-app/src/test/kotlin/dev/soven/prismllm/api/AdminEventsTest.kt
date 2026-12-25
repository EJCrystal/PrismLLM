package dev.soven.prismllm.api

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

@Tag("unit")
class AdminEventsTest {
    @Test
    fun providerVersionsIdentifyTheInstanceAndCapturedRevision() {
        val events = AdminEvents()
        val baseline = events.providers
        val initial = events.providerVersion()
        assertNotEquals(initial, AdminEvents().providerVersion())
        events.providersChanged()
        assertNotEquals(initial, events.providerVersion())
        assertEquals(initial, events.providerVersion(baseline))
    }

    @Test
    fun revisionsAreIndependentAndUpdatesDoNotWaitForSubscribers() {
        val events = AdminEvents()
        repeat(10_000) { events.requestLogWritten() }
        assertEquals(10_000L, events.requestLogs)
        assertEquals(0L, events.providers)
        events.providersChanged()
        assertEquals(1L, events.providers)
        assertEquals(10_000L, events.requestLogs)
    }

    @Test
    fun concurrentUpdatesAreNotLost() {
        val events = AdminEvents()
        val executor = Executors.newFixedThreadPool(4)
        try {
            repeat(4) {
                executor.submit { repeat(1_000) { events.requestLogWritten() } }
            }
        } finally {
            executor.shutdown()
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(4_000L, events.requestLogs)
    }

    @Test
    fun connectionsAreBoundedAndCanBeReclaimed() {
        val events = AdminEvents(2)
        assertTrue(events.tryConnect())
        assertTrue(events.tryConnect())
        assertFalse(events.tryConnect())
        events.disconnect()
        assertTrue(events.tryConnect())
        assertFalse(events.tryConnect())
    }
}
