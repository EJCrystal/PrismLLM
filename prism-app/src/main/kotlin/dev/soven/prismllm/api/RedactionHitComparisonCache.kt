package dev.soven.prismllm.api

import dev.soven.prismllm.shared.redaction.RedactionHitComparison
import dev.soven.prismllm.shared.redaction.RedactionHitComparisonValue
import java.util.UUID

internal data class CachedRedactionHitComparison(
    val placeholder: String,
    val kind: String,
    val values: List<RedactionHitComparisonValue>,
    val expiresAt: Long,
)

/**
 * 脱敏命中值（原值 ↔ 占位符）的轻量内存对比缓存。
 *
 * 与全正文比对缓存分离，不保存完整请求上下文，避免大请求体（超过 512 KiB）或高频流量挤掉命中对比；
 * 同样仅在请求正文记录开启时写入，严格不落盘、不入库、最长保留 30 分钟。
 */
internal class RedactionHitComparisonCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxRetainedBytes: Long = DEFAULT_MAX_RETAINED_BYTES,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(
        val hitsByPlaceholder: Map<String, RedactionHitComparison>,
        val expiresAt: Long,
        val retainedBytes: Long,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val redactionIdsByKey = HashMap<String, Long>()
    private val keysByRedactionId = HashMap<Long, String>()
    private var retainedBytes = 0L

    init {
        require(ttlMs > 0)
        require(maxEntries > 0)
        require(maxRetainedBytes > 0)
    }

    @Synchronized
    fun put(hits: List<RedactionHitComparison>): String? {
        if (hits.isEmpty()) return null
        val map = LinkedHashMap<String, RedactionHitComparison>(hits.size)
        for (hit in hits) {
            if (hit.values.isNotEmpty()) map[hit.placeholder] = hit
        }
        if (map.isEmpty()) return null
        val entryBytes = estimatedBytes(map)
        if (entryBytes > maxRetainedBytes) return null
        val now = nowMs()
        purgeExpired(now)
        while (entries.isNotEmpty() && (entries.size >= maxEntries || retainedBytes > maxRetainedBytes - entryBytes)) {
            removeEntry(entries.entries.first().key)
        }
        val key = UUID.randomUUID().toString()
        entries[key] = Entry(map, now + ttlMs, entryBytes)
        retainedBytes += entryBytes
        return key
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
    fun availablePlaceholders(redactionId: Long): Set<String> {
        purgeExpired(nowMs())
        val entry = entries[keysByRedactionId[redactionId]] ?: return emptySet()
        return entry.hitsByPlaceholder.keys.toSet()
    }

    @Synchronized
    fun get(redactionId: Long, placeholder: String): CachedRedactionHitComparison? {
        purgeExpired(nowMs())
        val entry = entries[keysByRedactionId[redactionId]] ?: return null
        val hit = entry.hitsByPlaceholder[placeholder] ?: return null
        return CachedRedactionHitComparison(
            placeholder = hit.placeholder,
            kind = hit.kind,
            values = hit.values,
            expiresAt = entry.expiresAt,
        )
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
            redactionIdsByKey.remove(key)?.let { keysByRedactionId.remove(it, key) }
            removed++
        }
        return removed
    }

    private fun removeEntry(key: String) {
        val entry = entries.remove(key) ?: return
        retainedBytes -= entry.retainedBytes
        redactionIdsByKey.remove(key)?.let { keysByRedactionId.remove(it, key) }
    }

    private fun estimatedBytes(hits: Map<String, RedactionHitComparison>): Long {
        var chars = 0L
        var items = 0L
        for (hit in hits.values) {
            chars += hit.placeholder.length + hit.kind.length
            items += 1
            for (value in hit.values) {
                chars += value.before.length
                items += 1
            }
        }
        return chars * BYTES_PER_CHAR + items * ITEM_OVERHEAD_BYTES + ENTRY_OVERHEAD_BYTES
    }

    companion object {
        const val DEFAULT_TTL_MS = 30 * 60 * 1000L
        const val DEFAULT_MAX_ENTRIES = 512
        const val DEFAULT_MAX_RETAINED_BYTES = 8L * 1024 * 1024
        private const val BYTES_PER_CHAR = 2L
        private const val ITEM_OVERHEAD_BYTES = 64L
        private const val ENTRY_OVERHEAD_BYTES = 256L
    }
}
