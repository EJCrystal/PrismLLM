package dev.soven.prismllm.security

import dev.soven.prismllm.admin.domain.AdminSessionRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap

@Tag("unit")
class AdminSessionsTest {
    private class ControllableSessionStore : AdminSessionStore {
        val records = ConcurrentHashMap<String, AdminSessionRecord>()
        var findStarted: CompletableDeferred<Unit>? = null
        var releaseFind: CompletableDeferred<Unit>? = null
        var deleteStarted: CompletableDeferred<Unit>? = null
        var releaseDelete: CompletableDeferred<Unit>? = null

        override suspend fun save(record: AdminSessionRecord) {
            records[record.tokenHash] = record
        }

        override suspend fun findValid(tokenHash: String, nowMs: Long): AdminSessionRecord? {
            findStarted?.complete(Unit)
            releaseFind?.await()
            return records[tokenHash]?.takeIf { it.expiresAt > nowMs }
        }

        override suspend fun delete(tokenHash: String) {
            records.remove(tokenHash)
            deleteStarted?.complete(Unit)
            releaseDelete?.await()
        }

        override suspend fun deleteByUsername(username: String) {
            records.entries.removeIf { it.value.username == username }
            deleteStarted?.complete(Unit)
            releaseDelete?.await()
        }
    }

    @Test
    fun `username lock serializes password changes and session issuance`() = runBlocking {
        val sessions = AdminSessions()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()

        val first = launch {
            sessions.withUsernameLock("admin") {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val second = launch {
            sessions.withUsernameLock("admin") { secondEntered.complete(Unit) }
        }

        yield()
        assertFalse(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        first.join()
        second.join()
        assertTrue(secondEntered.isCompleted)
    }

    @Test
    fun `hashes session tokens and expires cached sessions`() = runBlocking {
        var now = 1_000L
        val sessions = AdminSessions(ttlMillis = 500L, nowMs = { now })
        val issued = sessions.create("admin")
        assertNotEquals(issued.token, AdminSessions.tokenHash(issued.token))
        assertEquals(64, AdminSessions.tokenHash(issued.token).length)
        assertNotNull(sessions.get(issued.token))

        now = 1_500L
        assertNull(sessions.get(issued.token))
    }

    @Test
    fun `concurrent cold-miss restore cannot resurrect a session revoked by remove`() = runBlocking {
        val store = ControllableSessionStore()
        val sessions = AdminSessions(ttlMillis = 60_000L, store = store, nowMs = { 1_000L })
        val issued = sessions.create("admin")
        sessions.evictMemoryCache()

        // 场景 A：get() 在查库恢复期间挂起，并发 remove() 必须等待并彻底清理缓存和存储
        val findStarted = CompletableDeferred<Unit>()
        val releaseFind = CompletableDeferred<Unit>()
        store.findStarted = findStarted
        store.releaseFind = releaseFind

        val pendingRestore = async { sessions.get(issued.token) }
        findStarted.await()

        val revocationFinished = CompletableDeferred<Unit>()
        val pendingRemove = launch {
            sessions.remove(issued.token)
            revocationFinished.complete(Unit)
        }
        yield()
        assertFalse(revocationFinished.isCompleted)

        releaseFind.complete(Unit)
        assertNotNull(pendingRestore.await())
        pendingRemove.join()
        assertTrue(revocationFinished.isCompleted)
        assertNull(sessions.get(issued.token))
        assertTrue(store.records.isEmpty())
    }

    @Test
    fun `concurrent cold-miss get waits for username revocation and never repopulates cache`() = runBlocking {
        val store = ControllableSessionStore()
        val sessions = AdminSessions(ttlMillis = 60_000L, store = store, nowMs = { 1_000L })
        val issued = sessions.create("admin")
        sessions.evictMemoryCache()

        // 场景 B：removeAllForUsername() 正在清理数据库期间，并发 get() 必须等待且不得回填旧会话
        val deleteStarted = CompletableDeferred<Unit>()
        val releaseDelete = CompletableDeferred<Unit>()
        store.deleteStarted = deleteStarted
        store.releaseDelete = releaseDelete

        val pendingRevoke = launch { sessions.removeAllForUsername("admin") }
        deleteStarted.await()

        val pendingGet = async { sessions.get(issued.token) }
        yield()
        assertFalse(pendingGet.isCompleted)

        releaseDelete.complete(Unit)
        pendingRevoke.join()
        assertNull(pendingGet.await())
        assertNull(sessions.get(issued.token))
    }
}
