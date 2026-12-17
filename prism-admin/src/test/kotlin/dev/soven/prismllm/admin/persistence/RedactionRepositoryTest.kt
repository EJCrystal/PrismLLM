package dev.soven.prismllm.admin.persistence

import dev.soven.prismllm.shared.redaction.RedactionHitSummary
import dev.soven.prismllm.shared.redaction.RedactionRule
import dev.soven.prismllm.shared.redaction.RedactionSessionSummary
import dev.soven.prismllm.shared.redaction.RedactionSettings
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("component")
class RedactionRepositoryTest {
    private lateinit var factory: TestDatabase
    private var now = 1_800_000_000_000L

    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        factory = TestDatabase(SharedPostgres.newDatabase(), postgres.username, postgres.password)
    }

    @BeforeEach
    fun reset() = runBlocking<Unit> {
        suspendTransaction(factory.database) {
            RedactionSettingsTable.deleteAll()
            RedactionHitsTable.deleteAll()
            RedactionRequestLogsTable.deleteAll()
        }
        now = 1_800_000_000_000L
    }

    @AfterAll
    fun stop() {
        if (::factory.isInitialized) factory.close()
    }

    @Test
    fun requestsPaginateByCreationTimeAndIdWithFiltersAndConcurrentInserts() = runBlocking<Unit> {
        val repository = RedactionRepository(factory.database, nowMs = { now })
        val summary = RedactionSessionSummary(
            hitCount = 1,
            maskedCount = 1,
            warnedCount = 0,
            blocked = false,
            restoredCount = 0,
            unrecoveredCount = 0,
            kinds = mapOf("API_KEY" to 1),
            hits = listOf(RedactionHitSummary("{{API_KEY_x2k3m4n5}}", "API_KEY", "mask", 1, 0)),
        )
        suspend fun record(requestId: String, createdAt: Long, model: String = "model", clientKeyId: String = "key") {
            repository.record(requestId, createdAt, clientKeyId, "测试密钥", model, "chat_completions", summary)
        }

        record("req-oldest", now - 2_000)
        record("req-tied-first", now)
        record("req-tied-second", now)
        record("req-middle", now - 1_000)
        record("req-other-model", now + 1_000, model = "other")
        record("req-other-key", now + 1_000, clientKeyId = "other")
        record("unmatched", now + 1_000)
        record("req-expired", now - 8 * 86_400_000L)

        val first = repository.listRequests(7, 2, model = "model", clientKeyId = "key", query = "req-")
        assertEquals(listOf("req-tied-second", "req-tied-first"), first.map { it.requestId })

        record("req-live", now + 2_000)
        record("req-delayed", now - 500)
        val second = repository.listRequests(
            7, 2, model = "model", clientKeyId = "key", query = "req-", beforeId = first.last().id,
        )
        assertEquals(listOf("req-delayed", "req-middle"), second.map { it.requestId })
        val third = repository.listRequests(
            7, 2, model = "model", clientKeyId = "key", query = "req-", beforeId = second.last().id,
        )
        assertEquals(listOf("req-oldest"), third.map { it.requestId })
        assertEquals(5, (first + second + third).map { it.id }.toSet().size)
        assertTrue((first + second + third).all { it.hits.size == 1 })
        assertTrue(repository.listRequests(7, 2, beforeId = third.last().id).isEmpty())
        assertTrue(repository.listRequests(7, 2, beforeId = Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun `settings persist and invalid rules are rejected`() = runBlocking<Unit> {
        val repository = RedactionRepository(factory.database, nowMs = { now })
        assertEquals(RedactionSettings(), repository.load())
        val saved = repository.save(
            RedactionSettings(
                enabled = true,
                personalEnabled = true,
                customWords = listOf(" Project Nightjar ", "project nightjar"),
                rules = listOf(RedactionRule(kind = "acme", prefix = " acme- ")),
            ),
        )
        assertEquals(now, saved.updatedAt)
        assertEquals(listOf("Project Nightjar"), saved.customWords)
        assertEquals("ACME", saved.rules.single().kind)
        assertEquals(saved, RedactionRepository(factory.database).load())
        assertFailsWith<IllegalArgumentException> {
            repository.save(RedactionSettings(rules = listOf(RedactionRule(kind = "X", prefix = "ab"))))
        }
    }

    @Test
    fun `records only metadata and aggregates requests and values`() = runBlocking<Unit> {
        val repository = RedactionRepository(factory.database, nowMs = { now })
        val first = RedactionSessionSummary(
            hitCount = 2,
            maskedCount = 2,
            warnedCount = 0,
            blocked = false,
            restoredCount = 1,
            unrecoveredCount = 1,
            kinds = mapOf("API_KEY" to 1, "EMAIL" to 1),
            hits = listOf(
                RedactionHitSummary("{{API_KEY_x2k3m4n5}}", "API_KEY", "mask", 1, 1),
                RedactionHitSummary("{{EMAIL_a2b3c4d5}}", "EMAIL", "mask", 1, 0),
            ),
        )
        repository.record("req-1", now, "key-1", "测试密钥", "gpt-test", "chat_completions", first)
        repository.record(
            "req-2",
            now - 1_000,
            "key-2",
            "另一密钥",
            "other-model",
            "responses",
            first.copy(
                hitCount = 1,
                maskedCount = 1,
                restoredCount = 0,
                unrecoveredCount = 0,
                kinds = mapOf("API_KEY" to 1),
                hits = listOf(RedactionHitSummary("{{API_KEY_x2k3m4n5}}", "API_KEY", "mask", 1, 0)),
            ),
        )

        val stats = repository.stats(7, 480)
        assertEquals(2, stats.requests)
        assertEquals(3, stats.maskedCount)
        assertEquals(2, stats.distinctValues)
        assertEquals(1, stats.restoredCount)
        assertEquals(1, stats.unrecoveredCount)
        assertTrue(stats.byKind.any { it.kind == "API_KEY" && it.count == 2L })
        assertEquals(2, stats.topValues.first().count)

        val requests = repository.listRequests(7, 10)
        assertEquals(listOf("req-1", "req-2"), requests.map { it.requestId })
        assertEquals(2, requests.first().hits.size)
        assertEquals(mapOf("API_KEY" to 1, "EMAIL" to 1), requests.first().kinds)
        assertEquals(1, repository.listRequests(7, 10, query = "EMAIL").size)

        val values = repository.listValues(7, 10)
        assertEquals(2, values.size)
        assertEquals(2L, values.first().count)
        assertEquals(1, repository.listValues(7, 10, kind = "EMAIL").size)
        assertEquals(1, repository.listValues(7, 10, query = "API_KEY").size)

        assertTrue(repository.deleteOlderThan(now + 1) >= 2)
        assertEquals(0, repository.listRequests(7, 10).size)
        assertEquals(0, repository.listValues(7, 10).size)
    }

    @Test
    fun `unlinked client key stats and filter use sentinel`() = runBlocking<Unit> {
        val repository = RedactionRepository(factory.database, nowMs = { now })
        val summary = RedactionSessionSummary(
            hitCount = 1,
            maskedCount = 1,
            warnedCount = 0,
            blocked = false,
            restoredCount = 0,
            unrecoveredCount = 0,
            kinds = mapOf("API_KEY" to 1),
            hits = listOf(RedactionHitSummary("{{API_KEY_x2k3m4n5}}", "API_KEY", "mask", 1, 0)),
        )
        repository.record("linked", now, "key-1", "测试密钥", "model", "chat_completions", summary)
        repository.record("unlinked", now, null, null, "model", "chat_completions", summary)

        val stats = repository.stats(7, 0)
        assertTrue(stats.byClientKey.any { it.id == "__unassigned_key__" })
        assertEquals(
            listOf("unlinked"),
            repository.listRequests(7, 10, clientKeyId = "__unassigned_key__").map { it.requestId },
        )
        assertEquals(
            listOf("linked"),
            repository.listRequests(7, 10, clientKeyId = "key-1").map { it.requestId },
        )
    }

    @Test
    fun `concurrent saves keep cache consistent with database`() = runBlocking<Unit> {
        val repository = RedactionRepository(factory.database, nowMs = { now })
        val results = (1..20).map { index ->
            async(Dispatchers.IO) {
                repository.save(RedactionSettings(enabled = true, customWords = listOf("project-$index")))
            }
        }.awaitAll()
        val cached = repository.load()
        val persisted = RedactionRepository(factory.database).load()
        assertEquals(persisted, cached)
        assertTrue(results.any { it.customWords == cached.customWords })
    }

    @Test
    fun `daily stats follow timezone calendar across DST`() = runBlocking<Unit> {
        val zone = ZoneId.of("America/New_York")
        val nov1 = ZonedDateTime.of(2026, 11, 1, 23, 0, 0, 0, zone).toInstant().toEpochMilli()
        val oct31 = ZonedDateTime.of(2026, 10, 31, 23, 0, 0, 0, zone).toInstant().toEpochMilli()
        val repository = RedactionRepository(
            factory.database,
            nowMs = { ZonedDateTime.of(2026, 11, 1, 23, 30, 0, 0, zone).toInstant().toEpochMilli() },
        )
        val summary = RedactionSessionSummary(
            hitCount = 1,
            maskedCount = 1,
            warnedCount = 0,
            blocked = false,
            restoredCount = 0,
            unrecoveredCount = 0,
            kinds = mapOf("API_KEY" to 1),
            hits = listOf(RedactionHitSummary("{{API_KEY_x2k3m4n5}}", "API_KEY", "mask", 1, 0)),
        )
        repository.record("dst-1", nov1, "key", "key", "model", "chat_completions", summary)
        repository.record("dst-2", oct31, "key", "key", "model", "chat_completions", summary)
        val daily = repository.stats(3, 0, "America/New_York").daily
        val expectedNov1 = LocalDate.of(2026, 11, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val expectedOct31 = LocalDate.of(2026, 10, 31).atStartOfDay(zone).toInstant().toEpochMilli()
        assertTrue(daily.any { it.bucketStart == expectedNov1 && it.maskedCount == 1L })
        assertTrue(daily.any { it.bucketStart == expectedOct31 && it.maskedCount == 1L })
    }

}
