package dev.soven.prismllm.proxy.routing

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.requestlog.persistence.RequestAttempts
import dev.soven.prismllm.requestlog.persistence.RequestLogs
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("component")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RouteCandidateStatsCacheTest {
    private lateinit var database: TestDatabase
    private val now = 1_797_170_000_000L

    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        database = TestDatabase(SharedPostgres.newDatabase(), postgres.username, postgres.password)
    }

    @BeforeEach
    fun clear() = runBlocking<Unit> {
        suspendTransaction(database.database) {
            RequestAttempts.deleteAll()
            RequestLogs.deleteAll()
        }
    }

    @AfterAll
    fun stop() {
        if (::database.isInitialized) database.close()
    }

    @Test
    fun historicalMetricsKeepThe24HourWindowAndSeparateLatencyKinds() = runBlocking {
        val cache = RouteCandidateStatsCache(database.database) { now }
        val candidate = candidate()
        suspendTransaction(database.database) {
            val logId = RequestLogs.insert {
                it[requestId] = UUID.randomUUID().toString()
                it[alias] = "model"
                it[protocol] = GatewayProtocol.RESPONSES.value
                it[statusCode] = 200
                it[totalMs] = 100
                it[usageKnown] = false
                it[attemptsJson] = "[]"
                it[createdAt] = now
            }[RequestLogs.id]
            fun attempt(index: Int, stream: Boolean, outcome: String, elapsed: Long, firstToken: Long?, at: Long, model: String = "upstream") {
                RequestAttempts.insert {
                    it[RequestAttempts.logId] = logId
                    it[attemptIndex] = index
                    it[channelId] = candidate.channel.id
                    it[channelKeyId] = candidate.credential.id
                    it[upstreamModel] = model
                    it[RequestAttempts.stream] = stream
                    it[RequestAttempts.outcome] = outcome
                    it[elapsedMs] = elapsed
                    it[firstTokenMs] = firstToken
                    it[createdAt] = at
                }
            }
            repeat(20) { index -> attempt(index, false, "SUCCESS", 200, null, now) }
            attempt(20, true, "SUCCESS", 90_000, 150, now)
            attempt(21, false, "FAILURE", 5_000, null, now)
            attempt(22, false, "EXCLUDED", 1, null, now)
            attempt(23, false, "FAILURE", 1, null, now - 86_400_001)
            attempt(24, false, "FAILURE", 1, null, now, "other-model")
        }
        cache.refresh()
        val stats = cache.stats(candidate)
        assertEquals(22L, stats.samples)
        assertEquals(21.0 / 22, stats.successRate)
        assertEquals(150.0, stats.p95FirstTokenMs)
        assertEquals(200.0, stats.totalP95Ms)
        assertEquals(0L, cache.stats(candidate.copy(upstreamModel = "unknown")).samples)
    }

    @Test
    fun liveMetricsKeepStreamingDurationOutOfNonstreamLatency() {
        val cache = RouteCandidateStatsCache(database.database) { now }
        val candidate = candidate()
        fun attempt(elapsed: Long, firstToken: Long? = null) = UpstreamAttemptRecord(
            index = 1,
            channelId = candidate.channel.id,
            channelKeyId = candidate.credential.id,
            upstreamModel = candidate.upstreamModel,
            statusCode = 200,
            elapsedMs = elapsed,
            firstTokenMs = firstToken,
        )
        repeat(5) { cache.record(attempt(200)) }
        repeat(5) { cache.record(attempt(90_000, 150), stream = true) }
        val stats = cache.stats(candidate)
        assertEquals(10L, stats.liveSamples)
        assertEquals(200.0, stats.liveTotalMs)
        assertEquals(150.0, stats.liveFirstTokenMs)
        assertNull(cache.stats(candidate.copy(upstreamModel = "unknown")).liveTotalMs)
    }

    @Test
    fun liveMetricsIgnoreSkippedAndClientErrors() {
        val cache = RouteCandidateStatsCache(database.database) { now }
        val candidate = candidate()
        val base = candidate.attempt()
        cache.record(base.copy(skipped = true))
        cache.record(base.copy(errorCode = "client_cancelled"))
        cache.record(base.copy(statusCode = 400, retryable = false))
        assertEquals(0L, cache.stats(candidate).liveSamples)
        cache.record(base.copy(statusCode = 503))
        assertEquals(1L, cache.stats(candidate).liveSamples)
        assertNull(cache.stats(candidate).liveTotalMs)
    }

    @Test
    fun liveMetricsExpireWithTheClockAndTheFirstNewSampleStartsFresh() {
        var current = now
        val cache = RouteCandidateStatsCache(database.database) { current }
        val candidate = candidate()
        val attempt = candidate.attempt()
        cache.record(attempt.copy(firstTokenMs = 20), stream = true)
        repeat(4) { cache.record(attempt) }
        current += 86_400_000
        assertEquals(5L, cache.stats(candidate).liveSamples)
        cache.record(attempt.copy(skipped = true))
        current++
        assertEquals(0L, cache.stats(candidate).liveSamples)
        assertNull(cache.stats(candidate).liveSuccessRate)
        cache.record(attempt.copy(elapsedMs = 300))
        val fresh = cache.stats(candidate)
        assertEquals(1L, fresh.liveSamples)
        assertEquals(0.6, fresh.liveSuccessRate!!, 1e-12)
        assertNull(fresh.liveFirstTokenMs)
        assertEquals(300.0, fresh.liveTotalMs)
    }

    @Test
    fun staleExactStatsYieldToFreshAggregateAndConcurrentRecordsSurviveRefresh() = runBlocking {
        var current = now
        val cache = RouteCandidateStatsCache(database.database) { current }
        val candidate = candidate()
        val attempt = candidate.attempt()
        repeat(5) { cache.record(attempt) }
        current += 86_400_001
        cache.record(attempt.copy(upstreamModel = null, elapsedMs = 250))
        assertEquals(250.0, cache.stats(candidate).liveTotalMs)

        val refresh = launch(Dispatchers.IO) { cache.refresh() }
        val updates = List(8) {
            launch(Dispatchers.Default) { repeat(25) { cache.record(attempt.copy(elapsedMs = 350)) } }
        }
        refresh.join()
        updates.forEach { it.join() }
        assertEquals(200L, cache.stats(candidate).liveSamples)
        assertEquals(350.0, cache.stats(candidate).liveTotalMs)
        assertEquals(250.0, cache.stats(candidate.copy(upstreamModel = "other")).liveTotalMs)
    }

    private fun RouteCandidate.attempt() = UpstreamAttemptRecord(
        index = 1,
        channelId = channel.id,
        channelKeyId = credential.id,
        upstreamModel = upstreamModel,
        statusCode = 200,
        elapsedMs = 100,
    )

    private fun candidate(): RouteCandidate {
        val key = ChannelKeyRecord(
            id = "stats-key", channelId = "stats-channel", name = "stats-key",
            credentialCiphertext = "cipher", credentialNonce = "nonce", credentialKeyVersion = 1,
            state = ChannelKeyState.ACTIVE, models = listOf("upstream"), createdAt = 0, updatedAt = 0,
        )
        val channel = ChannelRecord(
            id = key.channelId, name = "stats", baseUrl = "https://example.invalid", authType = "bearer",
            protocols = listOf(GatewayProtocol.RESPONSES), enabled = true, createdAt = 0, updatedAt = 0,
        )
        return RouteCandidate(channel, key, "upstream", 0)
    }
}
