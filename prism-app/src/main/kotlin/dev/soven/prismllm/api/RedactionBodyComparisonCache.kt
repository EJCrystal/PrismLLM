package dev.soven.prismllm.api

import java.util.UUID

internal data class RedactionBodyComparison(
    val before: String,
    val after: String,
    val expiresAt: Long,
)

internal class RedactionBodyComparisonCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxRetainedBytes: Long = DEFAULT_MAX_RETAINED_BYTES,
    private val maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(
        val before: String,
        val after: String,
        val expiresAt: Long,
        val retainedBytes: Long,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val logIdsByKey = HashMap<String, Long>()
    private val keysByLogId = HashMap<Long, String>()
    private val redactionIdsByKey = HashMap<String, Long>()
    private val keysByRedactionId = HashMap<Long, String>()
    private var retainedBytes = 0L

    init {
        require(ttlMs > 0)
        require(maxEntries > 0)
        require(maxRetainedBytes > 0)
        require(maxEntryBytes > 0)
    }

    @Synchronized
    fun put(before: String, after: String): String? {
        val entryBytes = estimatedBytes(before, after)
        if (entryBytes > maxEntryBytes || entryBytes > maxRetainedBytes) return null
        val now = nowMs()
        purgeExpired(now)
        while (entries.isNotEmpty() && (entries.size >= maxEntries || retainedBytes > maxRetainedBytes - entryBytes)) {
            removeEntry(entries.entries.first().key)
        }
        val key = UUID.randomUUID().toString()
        entries[key] = Entry(before, after, now + ttlMs, entryBytes)
        retainedBytes += entryBytes
        return key
    }

    @Synchronized
    fun attach(key: String?, logId: Long) {
        if (key == null) return
        purgeExpired(nowMs())
        if (key !in entries) return
        val previousLogId = logIdsByKey.put(key, logId)
        if (previousLogId != null) keysByLogId.remove(previousLogId, key)
        val displacedKey = keysByLogId.put(logId, key)
        if (displacedKey != null && displacedKey != key) {
            logIdsByKey.remove(displacedKey)
            removeEntry(displacedKey)
        }
    }

    @Synchronized
    fun attachRedaction(key: String?, redactionId: Long) {
        if (key == null) return
        purgeExpired(nowMs())
        if (key !in entries) return
        val previousId = redactionIdsByKey.put(key, redactionId)
        if (previousId != null) keysByRedactionId.remove(previousId, key)
        val displacedKey = keysByRedactionId.put(redactionId, key)
        if (displacedKey != null && displacedKey != key) {
            redactionIdsByKey.remove(displacedKey)
            removeEntry(displacedKey)
        }
    }

    @Synchronized
    fun contains(logId: Long): Boolean {
        purgeExpired(nowMs())
        val key = keysByLogId[logId] ?: return false
        return key in entries
    }

    @Synchronized
    fun get(logId: Long): RedactionBodyComparison? {
        purgeExpired(nowMs())
        val entry = entries[keysByLogId[logId]] ?: return null
        return RedactionBodyComparison(entry.before, entry.after, entry.expiresAt)
    }

    @Synchronized
    fun containsRedaction(redactionId: Long): Boolean {
        purgeExpired(nowMs())
        val key = keysByRedactionId[redactionId] ?: return false
        return key in entries
    }

    @Synchronized
    fun getRedaction(redactionId: Long): RedactionBodyComparison? {
        purgeExpired(nowMs())
        val entry = entries[keysByRedactionId[redactionId]] ?: return null
        return RedactionBodyComparison(entry.before, entry.after, entry.expiresAt)
    }

    @Synchronized
    fun removeExpired(): Int = purgeExpired(nowMs())

    private fun purgeExpired(now: Long): Int {
        var removed = 0
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            if (entry.expiresAt > now) continue
            iterator.remove()
            retainedBytes -= entry.retainedBytes
            logIdsByKey.remove(key)?.let { keysByLogId.remove(it, key) }
            redactionIdsByKey.remove(key)?.let { keysByRedactionId.remove(it, key) }
            removed++
        }
        return removed
    }

    private fun removeEntry(key: String) {
        val entry = entries.remove(key) ?: return
        retainedBytes -= entry.retainedBytes
        logIdsByKey.remove(key)?.let { keysByLogId.remove(it, key) }
        redactionIdsByKey.remove(key)?.let { keysByRedactionId.remove(it, key) }
    }

    private fun estimatedBytes(before: String, after: String): Long =
        (before.length.toLong() + after.length.toLong()) * BYTES_PER_CHAR + ENTRY_OVERHEAD_BYTES

    companion object {
        const val DEFAULT_TTL_MS = 30 * 60 * 1000L
        const val DEFAULT_MAX_ENTRIES = 32
        const val DEFAULT_MAX_RETAINED_BYTES = 32L * 1024 * 1024
        const val DEFAULT_MAX_ENTRY_BYTES = 2L * 1024 * 1024
        private const val BYTES_PER_CHAR = 2L
        private const val ENTRY_OVERHEAD_BYTES = 512L
    }
}
