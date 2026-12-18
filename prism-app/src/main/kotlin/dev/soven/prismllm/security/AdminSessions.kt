package dev.soven.prismllm.security

import dev.soven.prismllm.admin.domain.AdminSessionRecord
import dev.soven.prismllm.admin.persistence.AdminSessionRepository
import kotlinx.coroutines.sync.Mutex
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * 单实例管理面会话：进程内缓存配合可选 PostgreSQL 持久化（存令牌 SHA-256 哈希），
 * 避免 SSE 高频校验查库，同时在容器重启后保持管理员登录态。
 *
 * @author 文杰
 * @since 2026-10-21
 */
class AdminSessions(
    private val ttlMillis: Long = 12 * 60 * 60 * 1000L,
    private val repository: AdminSessionRepository? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val sessions = ConcurrentHashMap<String, Session>()
    private val random = SecureRandom()
    private val usernameLocks = Array(64) { Mutex() }

    suspend fun <T> withUsernameLock(username: String, block: suspend () -> T): T {
        val lock = usernameLocks[(username.hashCode() and Int.MAX_VALUE) % usernameLocks.size]
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    suspend fun create(username: String): IssuedSession {
        val token = randomToken()
        val now = nowMs()
        val session = Session(username, randomToken(), now + ttlMillis)
        val hash = tokenHash(token)
        repository?.save(
            AdminSessionRecord(
                tokenHash = hash,
                username = username,
                csrf = session.csrf,
                expiresAt = session.expiresAt,
                createdAt = now,
            ),
        )
        sessions[hash] = session
        cleanupExpired(now)
        return IssuedSession(token, session)
    }

    suspend fun get(token: String?): Session? {
        if (token.isNullOrEmpty()) return null
        val hash = tokenHash(token)
        val now = nowMs()
        val cached = sessions[hash]
        if (cached != null) {
            if (cached.expiresAt <= now) {
                sessions.remove(hash, cached)
                repository?.delete(hash)
                return null
            }
            return cached
        }
        val persisted = repository?.findValid(hash, now) ?: return null
        val loaded = Session(persisted.username, persisted.csrf, persisted.expiresAt)
        sessions.putIfAbsent(hash, loaded)
        return loaded
    }

    suspend fun remove(token: String?) {
        if (token.isNullOrEmpty()) return
        val hash = tokenHash(token)
        sessions.remove(hash)
        repository?.delete(hash)
    }

    suspend fun removeAllForUsername(username: String) {
        sessions.entries.removeIf { it.value.username == username }
        repository?.deleteByUsername(username)
    }

    internal fun evictMemoryCache() {
        sessions.clear()
    }

    private fun cleanupExpired(now: Long) {
        sessions.entries.removeIf { it.value.expiresAt <= now }
    }

    private fun randomToken(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    internal companion object {
        fun tokenHash(token: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
            return HexFormat.of().formatHex(digest)
        }
    }

    /**
     * 管理面会话。
     *
     * @author 文杰
     * @since 2026-10-21
     */
    data class Session(
        val username: String,
        val csrf: String,
        val expiresAt: Long,
    )

    /**
     * 新签发的会话及其 Cookie 值。
     *
     * @author 文杰
     * @since 2026-10-21
     */
    data class IssuedSession(
        val token: String,
        val session: Session,
    )
}
