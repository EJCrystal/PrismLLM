package dev.soven.prismllm.security

import dev.soven.prismllm.admin.domain.AdminSessionRecord
import dev.soven.prismllm.admin.persistence.AdminSessionRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

internal interface AdminSessionStore {
    suspend fun save(record: AdminSessionRecord)
    suspend fun findValid(tokenHash: String, nowMs: Long): AdminSessionRecord?
    suspend fun delete(tokenHash: String)
    suspend fun deleteByUsername(username: String)
}

private class RepositoryAdminSessionStore(
    private val repository: AdminSessionRepository,
) : AdminSessionStore {
    override suspend fun save(record: AdminSessionRecord) = repository.save(record)
    override suspend fun findValid(tokenHash: String, nowMs: Long): AdminSessionRecord? =
        repository.findValid(tokenHash, nowMs)
    override suspend fun delete(tokenHash: String) = repository.delete(tokenHash)
    override suspend fun deleteByUsername(username: String) = repository.deleteByUsername(username)
}

/**
 * 单实例管理面会话：进程内缓存配合可选 PostgreSQL 持久化（存令牌 SHA-256 哈希），
 * 避免 SSE 高频校验查库，同时在容器重启后保持管理员登录态。
 *
 * 缓存未命中回查数据库与会话吊销共享 `lifecycleMutex` 串行化，防止并发 `get` 将已登出/改密吊销的旧会话回填到内存缓存。
 *
 * @author 文杰
 * @since 2026-10-21
 */
class AdminSessions internal constructor(
    private val ttlMillis: Long = 12 * 60 * 60 * 1000L,
    private val store: AdminSessionStore?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        ttlMillis: Long = 12 * 60 * 60 * 1000L,
        repository: AdminSessionRepository? = null,
        nowMs: () -> Long = System::currentTimeMillis,
    ) : this(ttlMillis, repository?.let(::RepositoryAdminSessionStore), nowMs)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val random = SecureRandom()
    private val usernameLocks = Array(64) { Mutex() }
    private val lifecycleMutex = Mutex()

    suspend fun <T> withUsernameLock(username: String, block: suspend () -> T): T {
        val lock = usernameLocks[(username.hashCode() and Int.MAX_VALUE) % usernameLocks.size]
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    suspend fun create(username: String): IssuedSession = lifecycleMutex.withLock {
        val token = randomToken()
        val now = nowMs()
        val session = Session(username, randomToken(), now + ttlMillis)
        val hash = tokenHash(token)
        withContext(NonCancellable) {
            store?.save(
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
        }
        IssuedSession(token, session)
    }

    suspend fun get(token: String?): Session? {
        if (token.isNullOrEmpty()) return null
        val hash = tokenHash(token)
        val now = nowMs()
        val cached = sessions[hash]
        if (cached != null && cached.expiresAt > now) {
            return cached
        }
        return lifecycleMutex.withLock {
            val currentTime = nowMs()
            val currentCached = sessions[hash]
            if (currentCached != null) {
                if (currentCached.expiresAt <= currentTime) {
                    sessions.remove(hash, currentCached)
                    withContext(NonCancellable) { store?.delete(hash) }
                    return@withLock null
                }
                return@withLock currentCached
            }
            val persisted = store?.findValid(hash, currentTime) ?: return@withLock null
            if (persisted.expiresAt <= currentTime) return@withLock null
            val loaded = Session(persisted.username, persisted.csrf, persisted.expiresAt)
            sessions[hash] = loaded
            loaded
        }
    }

    suspend fun remove(token: String?) {
        if (token.isNullOrEmpty()) return
        val hash = tokenHash(token)
        lifecycleMutex.withLock {
            withContext(NonCancellable) {
                sessions.remove(hash)
                store?.delete(hash)
            }
        }
    }

    suspend fun removeAllForUsername(username: String) {
        lifecycleMutex.withLock {
            withContext(NonCancellable) {
                sessions.entries.removeIf { it.value.username == username }
                store?.deleteByUsername(username)
            }
        }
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
