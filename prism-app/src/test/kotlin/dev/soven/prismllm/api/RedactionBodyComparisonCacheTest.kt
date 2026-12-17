package dev.soven.prismllm.api

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class RedactionBodyComparisonCacheTest {
    @Test
    fun attachesComparisonsToLogIdsAndRemovesThemAtExpiry() {
        var now = 1_000L
        val cache = RedactionBodyComparisonCache(ttlMs = 1_000, nowMs = { now })
        val key = cache.put("before", "after")

        assertFalse(cache.contains(42))
        cache.attach(key, 42)
        assertTrue(cache.contains(42))
        assertEquals(RedactionBodyComparison("before", "after", 2_000), cache.get(42))

        now = 2_000
        assertNull(cache.get(42))
        assertEquals(0, cache.removeExpired())
        assertFalse(cache.contains(42))
    }

    @Test
    fun evictsOldestEntriesAndSkipsBodiesOverConfiguredLimits() {
        var now = 1_000L
        val cache = RedactionBodyComparisonCache(
            maxEntries = 1,
            maxRetainedBytes = 1_024,
            maxEntryBytes = 1_024,
            nowMs = { now },
        )
        val oldest = cache.put("first", "masked-first")
        cache.attach(oldest, 1)
        now++
        val newest = cache.put("second", "masked-second")
        cache.attach(newest, 2)

        assertFalse(cache.contains(1))
        assertEquals("second", cache.get(2)?.before)
        assertNull(cache.put("x".repeat(600), "y"))
    }

    @Test
    fun attachesComparisonsToRedactionRecordIdsIndependentlyOfLogIds() {
        var now = 1_000L
        val cache = RedactionBodyComparisonCache(ttlMs = 1_000, nowMs = { now })
        val key = cache.put("before", "after")

        assertFalse(cache.containsRedaction(7))
        cache.attachRedaction(key, 7)
        cache.attach(key, 42)
        assertTrue(cache.containsRedaction(7))
        assertTrue(cache.contains(42))
        assertEquals(RedactionBodyComparison("before", "after", 2_000), cache.getRedaction(7))

        now = 2_000
        assertNull(cache.getRedaction(7))
        assertFalse(cache.containsRedaction(7))
        assertFalse(cache.contains(42))
    }
}
