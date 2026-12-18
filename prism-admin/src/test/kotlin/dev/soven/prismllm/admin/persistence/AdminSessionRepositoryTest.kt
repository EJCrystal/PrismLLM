package dev.soven.prismllm.admin.persistence

import dev.soven.prismllm.admin.domain.AdminSessionRecord
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("component")
class AdminSessionRepositoryTest {
    private lateinit var factory: TestDatabase
    private lateinit var repository: AdminSessionRepository

    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        val databaseUrl = SharedPostgres.newDatabase()
        factory = TestDatabase(databaseUrl, postgres.username, postgres.password)
        repository = AdminSessionRepository(factory.database)
    }

    @BeforeEach
    fun reset() {
        runBlocking {
            suspendTransaction(factory.database) { AdminSessionsTable.deleteAll() }
        }
    }

    @AfterAll
    fun stop() {
        if (::factory.isInitialized) factory.close()
    }

    @Test
    fun `saves loads respects expiry and removes sessions`() = runBlocking {
        val active = AdminSessionRecord("hash-active", "admin", "csrf-1", expiresAt = 2_000, createdAt = 1_000)
        val expiring = AdminSessionRecord("hash-old", "admin", "csrf-2", expiresAt = 1_200, createdAt = 900)
        repository.save(expiring)
        repository.save(active)

        assertNotNull(repository.findValid("hash-active", nowMs = 1_500))
        assertNull(repository.findValid("hash-old", nowMs = 1_200))
        assertEquals(1, repository.deleteExpired(nowMs = 1_500))
        assertNull(repository.findValid("hash-old", nowMs = 1_000))

        repository.save(AdminSessionRecord("hash-other", "alice", "csrf-3", expiresAt = 3_000, createdAt = 1_500))
        repository.deleteByUsername("admin")
        assertNull(repository.findValid("hash-active", nowMs = 1_500))
        assertNotNull(repository.findValid("hash-other", nowMs = 1_500))

        repository.delete("hash-other")
        assertNull(repository.findValid("hash-other", nowMs = 1_500))
    }
}
