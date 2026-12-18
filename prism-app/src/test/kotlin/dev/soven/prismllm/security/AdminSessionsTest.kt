package dev.soven.prismllm.security

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@Tag("unit")
class AdminSessionsTest {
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
}
