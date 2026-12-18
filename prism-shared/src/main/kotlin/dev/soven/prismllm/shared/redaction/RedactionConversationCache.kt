package dev.soven.prismllm.shared.redaction

/**
 * 同会话跨轮次的短 TTL 内存脱敏映射兜底。
 *
 * 严格按 `(clientKeyId, sessionId)` 隔离，仅保存在单实例进程内存中（不落盘、不入库），
 * 用于兼容客户端上下文压缩后只传回 `{{KIND_xxxxxxxx}}` 占位符而未重发原文的多轮场景。
 */
class RedactionConversationCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxSessions: Int = DEFAULT_MAX_SESSIONS,
    private val maxMappingsPerSession: Int = DEFAULT_MAX_MAPPINGS_PER_SESSION,
    private val maxRetainedBytes: Long = DEFAULT_MAX_RETAINED_BYTES,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class ScopeKey(val clientKeyId: String, val sessionId: String)

    private class SessionEntry(
        val mappings: LinkedHashMap<String, String> = LinkedHashMap(16, 0.75f, true),
        var bytes: Long = 0L,
        var expiresAt: Long = 0L,
    )

    private val sessions = LinkedHashMap<ScopeKey, SessionEntry>(16, 0.75f, true)
    private var retainedBytes = 0L

    init {
        require(ttlMs > 0)
        require(maxSessions > 0)
        require(maxMappingsPerSession > 0)
        require(maxRetainedBytes > 0)
    }

    @Synchronized
    fun get(clientKeyId: String, sessionId: String): Map<String, String> {
        if (clientKeyId.isBlank() || sessionId.isBlank()) return emptyMap()
        val now = nowMs()
        purgeExpired(now)
        val key = ScopeKey(clientKeyId, sessionId)
        val entry = sessions[key] ?: return emptyMap()
        if (entry.expiresAt <= now) {
            removeSession(key)
            return emptyMap()
        }
        entry.expiresAt = now + ttlMs
        return LinkedHashMap(entry.mappings)
    }

    @Synchronized
    fun put(clientKeyId: String, sessionId: String, mappings: Map<String, String>) {
        if (clientKeyId.isBlank() || sessionId.isBlank() || mappings.isEmpty()) return
        val now = nowMs()
        purgeExpired(now)
        val key = ScopeKey(clientKeyId, sessionId)
        val entry = sessions.getOrPut(key) { SessionEntry(expiresAt = now + ttlMs) }
        for ((placeholder, value) in mappings) {
            if (placeholder.length !in 1..MAX_PLACEHOLDER_CHARS || value.length > MAX_VALUE_CHARS) continue
            val entryBytes = estimateBytes(placeholder, value)
            if (entryBytes > maxRetainedBytes) continue
            val existing = entry.mappings.remove(placeholder)
            if (existing != null) {
                val delta = estimateBytes(placeholder, existing)
                entry.bytes -= delta
                retainedBytes -= delta
            }
            while (entry.mappings.size >= maxMappingsPerSession && entry.mappings.isNotEmpty()) {
                evictOldestMapping(entry)
            }
            entry.mappings[placeholder] = value
            entry.bytes += entryBytes
            retainedBytes += entryBytes
        }
        entry.expiresAt = now + ttlMs
        if (entry.mappings.isEmpty()) {
            removeSession(key)
            return
        }
        while (sessions.size > maxSessions || (retainedBytes > maxRetainedBytes && sessions.isNotEmpty())) {
            val oldestKey = sessions.entries.first().key
            if (oldestKey == key && sessions.size == 1) {
                while (retainedBytes > maxRetainedBytes && entry.mappings.isNotEmpty()) {
                    evictOldestMapping(entry)
                }
                if (entry.mappings.isEmpty()) removeSession(key)
                break
            }
            removeSession(oldestKey)
        }
    }

    @Synchronized
    fun clear() {
        sessions.clear()
        retainedBytes = 0L
    }

    @Synchronized
    fun sessionCount(): Int {
        purgeExpired(nowMs())
        return sessions.size
    }

    private fun purgeExpired(now: Long) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val (_, entry) = iterator.next()
            if (entry.expiresAt > now) continue
            retainedBytes -= entry.bytes
            iterator.remove()
        }
    }

    private fun removeSession(key: ScopeKey) {
        val removed = sessions.remove(key) ?: return
        retainedBytes -= removed.bytes
    }

    private fun evictOldestMapping(entry: SessionEntry) {
        val first = entry.mappings.entries.firstOrNull() ?: return
        val bytes = estimateBytes(first.key, first.value)
        entry.mappings.remove(first.key)
        entry.bytes -= bytes
        retainedBytes -= bytes
    }

    private fun estimateBytes(placeholder: String, value: String): Long =
        (placeholder.length.toLong() + value.length.toLong()) * BYTES_PER_CHAR + ENTRY_OVERHEAD_BYTES

    companion object {
        const val DEFAULT_TTL_MS = 30 * 60 * 1000L
        const val DEFAULT_MAX_SESSIONS = 1024
        const val DEFAULT_MAX_MAPPINGS_PER_SESSION = 256
        const val DEFAULT_MAX_RETAINED_BYTES = 8L * 1024 * 1024
        private const val MAX_PLACEHOLDER_CHARS = 128
        private const val MAX_VALUE_CHARS = 65_536
        private const val BYTES_PER_CHAR = 2L
        private const val ENTRY_OVERHEAD_BYTES = 128L
    }
}
