package dev.soven.prismllm.admin.persistence

import dev.soven.prismllm.admin.domain.UpstreamModelSyncSettingsRecord
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import java.util.concurrent.atomic.AtomicLong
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

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("component")
class UpstreamModelSyncSettingsRepositoryTest {
    private lateinit var factory: TestDatabase
    private lateinit var repository: UpstreamModelSyncSettingsRepository
    private val clock = AtomicLong(BASE_TIME)

    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        factory = TestDatabase(SharedPostgres.newDatabase(), postgres.username, postgres.password)
        repository = UpstreamModelSyncSettingsRepository(factory.database, clock::get)
    }

    @BeforeEach
    fun reset() {
        runBlocking {
            clock.set(BASE_TIME)
            suspendTransaction(factory.database) {
                UpstreamModelSyncSettingsTable.deleteAll()
            }
        }
    }

    @AfterAll
    fun stop() {
        if (::factory.isInitialized) factory.close()
    }

    @Test
    fun `defaults to every five minutes and persists the cron expression`() = runBlocking {
        assertEquals(
            UpstreamModelSyncSettingsRecord(UpstreamModelSyncSettingsRepository.DEFAULT_CRON_EXPRESSION, 0),
            repository.load(),
        )

        val saved = repository.save("0 3 * * *")
        assertEquals(UpstreamModelSyncSettingsRecord("0 3 * * *", BASE_TIME), saved)
        assertEquals(saved, repository.load())

        val reopened = UpstreamModelSyncSettingsRepository(factory.database, clock::get)
        assertEquals(saved, reopened.load())
    }

    private companion object {
        const val BASE_TIME = 1_800_000_000_000L
    }
}
