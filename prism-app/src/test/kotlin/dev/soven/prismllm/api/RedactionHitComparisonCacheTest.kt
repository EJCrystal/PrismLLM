package dev.soven.prismllm.api

import dev.soven.prismllm.shared.redaction.RedactionHitComparison
import dev.soven.prismllm.shared.redaction.RedactionHitComparisonValue
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class RedactionHitComparisonCacheTest {
    @Test
    fun attachesAndReturnsPerPlaceholderComparisonUntilExpiry() {
        var now = 1_000L
        val cache = RedactionHitComparisonCache(ttlMs = 5_000L, nowMs = { now })
        val key = cache.put(
            listOf(
                RedactionHitComparison(
                    placeholder = "{{EMAIL_abcd2345}}",
                    kind = "EMAIL",
                    values = listOf(RedactionHitComparisonValue("alice@acme-corp.cn", truncated = false)),
                ),
            ),
        )
        cache.attachRedaction(key, 99)

        assertEquals(setOf("{{EMAIL_abcd2345}}"), cache.availablePlaceholders(99))
        val entry = cache.get(99, "{{EMAIL_abcd2345}}")
        assertEquals("alice@acme-corp.cn", entry?.values?.single()?.before)
        assertEquals(6_000L, entry?.expiresAt)
        assertNull(cache.get(99, "{{IP_missing1}}"))

        now = 6_000L
        assertNull(cache.get(99, "{{EMAIL_abcd2345}}"))
        assertTrue(cache.availablePlaceholders(99).isEmpty())
    }

    @Test
    fun evictsOldestRequestsWhenEntryLimitReached() {
        var now = 1_000L
        val cache = RedactionHitComparisonCache(maxEntries = 1, maxRetainedBytes = 4_096, nowMs = { now })
        val first = cache.put(
            listOf(
                RedactionHitComparison(
                    "{{EMAIL_aaaa2345}}",
                    "EMAIL",
                    listOf(RedactionHitComparisonValue("first@acme-corp.cn")),
                ),
            ),
        )
        cache.attachRedaction(first, 1)
        now++
        val second = cache.put(
            listOf(
                RedactionHitComparison(
                    "{{EMAIL_bbbb2345}}",
                    "EMAIL",
                    listOf(RedactionHitComparisonValue("second@acme-corp.cn")),
                ),
            ),
        )
        cache.attachRedaction(second, 2)

        assertTrue(cache.availablePlaceholders(1).isEmpty())
        assertEquals("second@acme-corp.cn", cache.get(2, "{{EMAIL_bbbb2345}}")?.values?.single()?.before)
    }
}
