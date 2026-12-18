package dev.soven.prismllm.routing.domain.scheduling

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CandidateSchedulerTest {
    private val scheduler = CandidateScheduler()

    @Test
    fun ranksCredentialsByScoreAndKeepsAliasesTogether() {
        val preferred = candidate("a", "a-key", 0, weight = 2)
        val preferredAlias = preferred.copy(upstreamModel = "upstream-alias", position = 1)
        val fallback = candidate("b", "b-key", 2, weight = 1)
        val stats = RouteCandidateStatsProvider {
            if (it.channel.id == "a") {
                RouteCandidateStats(samples = 20, successRate = 1.0, totalP95Ms = 5_000.0)
            } else {
                RouteCandidateStats(samples = 20, successRate = 0.5, totalP95Ms = 45_000.0)
            }
        }

        val result = scheduler.schedule(listOf(fallback, preferredAlias, preferred), null, stats, emptyMap(), false)

        assertEquals(listOf(preferred, preferredAlias, fallback), result.candidates)
        assertEquals(result.scores.getValue(preferred.key), result.scores.getValue(preferredAlias.key))
        assertEquals(2, result.scores.getValue(preferred.key).groupSize)
        assertTrue(result.scores.getValue(preferred.key).total > result.scores.getValue(fallback.key).total)
    }

    @Test
    fun pinnedChannelAlwaysLeadsRegardlessOfScore() {
        val first = candidate("a", "a-key", 0, weight = 100)
        val pinnedLowScore = candidate("b", "b-low-score", 1)
        val pinnedHighScore = candidate("b", "b-high-score", 2)
        val stats = RouteCandidateStatsProvider { candidate ->
            when (candidate.credential.id) {
                "a-key" -> RouteCandidateStats(samples = 100, successRate = 1.0, totalP95Ms = 1.0)
                "b-low-score" -> RouteCandidateStats(samples = 100, successRate = 0.0, totalP95Ms = 60_000.0)
                else -> RouteCandidateStats(samples = 100, successRate = 0.5, totalP95Ms = 30_000.0)
            }
        }

        val result = scheduler.schedule(listOf(first, pinnedLowScore, pinnedHighScore), "b", stats, emptyMap(), false)

        assertTrue(result.scores.getValue(first.key).total > result.scores.getValue(pinnedHighScore.key).total)
        assertEquals(listOf(pinnedHighScore, pinnedLowScore, first), result.candidates)
        val unpinned = scheduler.schedule(listOf(first, pinnedLowScore, pinnedHighScore), null, stats, emptyMap(), false)
        assertEquals(listOf(first, pinnedHighScore, pinnedLowScore), unpinned.candidates)
    }

    @Test
    fun equalScoresUseStablePositionAndWeightIsPartOfTheScore() {
        val heavier = candidate("a", "heavy", 1, weight = 2)
        val lighter = candidate("b", "light", 0, weight = 1)
        val stats = RouteCandidateStatsProvider { RouteCandidateStats() }

        val result = scheduler.schedule(listOf(lighter, heavier), null, stats, emptyMap(), false)

        assertTrue(result.scores.getValue(heavier.key).total > result.scores.getValue(lighter.key).total)
        assertEquals(listOf(heavier, lighter), result.candidates)
        val equalWeight = candidate("a", "heavy", 1, weight = 1)
        val tied = scheduler.schedule(listOf(equalWeight, lighter), null, stats, emptyMap(), false)
        assertEquals(listOf(lighter, equalWeight), tied.candidates)
        assertEquals(tied.scores.getValue(equalWeight.key).total, tied.scores.getValue(lighter.key).total)
    }

    @Test
    fun scoreTiesPreserveDeterministicPoolOrderAndMissingPinIsIgnored() {
        val first = candidate("a", "a-key", 0)
        val second = candidate("b", "b-key", 1)
        val stats = RouteCandidateStatsProvider { RouteCandidateStats() }

        val result = scheduler.schedule(listOf(second, first), "missing", stats, emptyMap(), true)

        assertEquals(listOf(first, second), result.candidates)
        assertTrue(result.scores.values.all { it.reason == "cold_start" })
    }

    @Test
    fun scoringUsesHistoricalAndLiveMetricsAtTheirSampleBoundaries() {
        val candidates = listOf(
            candidate("a", "below-history", 0),
            candidate("b", "history", 1),
            candidate("c", "below-live", 2),
            candidate("d", "live", 3),
            candidate("e", "live-missing", 4),
            candidate("f", "success-low", 5),
            candidate("g", "success-high", 6),
        )
        val stats = RouteCandidateStatsProvider { candidate ->
            when (candidate.credential.id) {
                "below-history" -> RouteCandidateStats(samples = 19, successRate = 1.0)
                "history" -> RouteCandidateStats(samples = 20, successRate = 0.25)
                "below-live" -> RouteCandidateStats(samples = 100, successRate = 0.25, liveSamples = 4, liveSuccessRate = 1.0)
                "live" -> RouteCandidateStats(samples = 100, successRate = 0.0, liveSamples = 5, liveSuccessRate = 0.75)
                "live-missing" -> RouteCandidateStats(samples = 20, successRate = 1.0, liveSamples = 5)
                "success-low" -> RouteCandidateStats(samples = 20, successRate = -1.0)
                else -> RouteCandidateStats(samples = 20, successRate = 2.0)
            }
        }

        val scores = scheduler.scores(candidates, stats, emptyMap(), stream = false)

        assertScore(0.2, scores.getValue(candidates[0].key).success)
        assertEquals("neutral", scores.getValue(candidates[0].key).successSource)
        assertScore(0.1, scores.getValue(candidates[1].key).success)
        assertEquals("historical", scores.getValue(candidates[1].key).successSource)
        assertScore(0.1, scores.getValue(candidates[2].key).success)
        assertEquals("historical", scores.getValue(candidates[2].key).successSource)
        assertScore(0.3, scores.getValue(candidates[3].key).success)
        assertEquals("live", scores.getValue(candidates[3].key).successSource)
        assertScore(0.2, scores.getValue(candidates[4].key).success)
        assertEquals("neutral", scores.getValue(candidates[4].key).successSource)
        assertScore(0.0, scores.getValue(candidates[5].key).success)
        assertScore(0.4, scores.getValue(candidates[6].key).success)
    }

    @Test
    fun scoringUsesProtocolSpecificLatencyWithNeutralFallbackAndClamps() {
        val streaming = listOf(
            candidate("a", "stream-live", 0),
            candidate("b", "stream-history", 1),
            candidate("c", "stream-history-fallback", 2),
            candidate("d", "stream-neutral", 3),
            candidate("e", "stream-clamped", 4),
            candidate("f", "stream-nonpositive", 5),
        )
        val streamingStats = RouteCandidateStatsProvider { candidate ->
            when (candidate.credential.id) {
                "stream-live" -> RouteCandidateStats(samples = 20, liveSamples = 5, liveFirstTokenMs = 15_000.0)
                "stream-history" -> RouteCandidateStats(samples = 20, p95FirstTokenMs = 30_000.0)
                "stream-history-fallback" -> RouteCandidateStats(samples = 20, liveSamples = 5, liveFirstTokenMs = 0.0, p95FirstTokenMs = 10_000.0)
                "stream-neutral" -> RouteCandidateStats(samples = 19, p95FirstTokenMs = 1.0, liveSamples = 4, liveFirstTokenMs = 1.0)
                "stream-clamped" -> RouteCandidateStats(samples = 20, p95FirstTokenMs = 45_000.0)
                else -> RouteCandidateStats(samples = 20, p95FirstTokenMs = -1.0)
            }
        }

        val streamScores = scheduler.scores(streaming, streamingStats, emptyMap(), stream = true)

        assertScore(0.15, streamScores.getValue(streaming[0].key).latency)
        assertEquals("live", streamScores.getValue(streaming[0].key).latencySource)
        assertScore(0.0, streamScores.getValue(streaming[1].key).latency)
        assertEquals("historical", streamScores.getValue(streaming[1].key).latencySource)
        assertScore(0.2, streamScores.getValue(streaming[2].key).latency)
        assertEquals("historical", streamScores.getValue(streaming[2].key).latencySource)
        assertScore(0.15, streamScores.getValue(streaming[3].key).latency)
        assertEquals("neutral", streamScores.getValue(streaming[3].key).latencySource)
        assertScore(0.0, streamScores.getValue(streaming[4].key).latency)
        assertScore(0.15, streamScores.getValue(streaming[5].key).latency)

        val nonStreaming = listOf(
            candidate("g", "nonstream-history", 6),
            candidate("h", "nonstream-live", 7),
            candidate("i", "nonstream-history-fallback", 8),
        )
        val nonStreamingStats = RouteCandidateStatsProvider { candidate ->
            when (candidate.credential.id) {
                "nonstream-history" -> RouteCandidateStats(samples = 20, p95FirstTokenMs = 1.0, totalP95Ms = 30_000.0)
                "nonstream-live" -> RouteCandidateStats(samples = 20, liveSamples = 5, liveFirstTokenMs = 1.0, liveTotalMs = 60_000.0)
                else -> RouteCandidateStats(samples = 20, liveSamples = 5, liveTotalMs = 0.0, totalP95Ms = 15_000.0)
            }
        }

        val nonStreamScores = scheduler.scores(nonStreaming, nonStreamingStats, emptyMap(), stream = false)
        assertScore(0.15, nonStreamScores.getValue(nonStreaming[0].key).latency)
        assertEquals("historical", nonStreamScores.getValue(nonStreaming[0].key).latencySource)
        assertScore(0.0, nonStreamScores.getValue(nonStreaming[1].key).latency)
        assertEquals("live", nonStreamScores.getValue(nonStreaming[1].key).latencySource)
        assertScore(0.225, nonStreamScores.getValue(nonStreaming[2].key).latency)
        assertEquals("historical", nonStreamScores.getValue(nonStreaming[2].key).latencySource)
    }

    @Test
    fun scoringNormalizesWeightsAndLoadsIncludingEmptyPools() {
        val light = candidate("a", "light", 0, weight = 0)
        val heavy = candidate("b", "heavy", 1, weight = 3)
        val stats = RouteCandidateStatsProvider { RouteCandidateStats() }
        val occupiedScores = scheduler.scores(
            listOf(light, heavy), stats,
            mapOf(CandidateLoadKey("a", "light") to 0, CandidateLoadKey("b", "heavy") to 3),
            stream = false,
        )

        assertScore(0.2, occupiedScores.getValue(light.key).load)
        assertScore(0.0, occupiedScores.getValue(heavy.key).load)
        assertScore(0.1 / 3, occupiedScores.getValue(light.key).weight)
        assertScore(0.1, occupiedScores.getValue(heavy.key).weight)
        assertScore(0.2 + 0.15 + 0.2 + 0.1 / 3, occupiedScores.getValue(light.key).total)
        assertScore(0.2 + 0.15 + 0.1, occupiedScores.getValue(heavy.key).total)

        val idleScores = scheduler.scores(listOf(light, heavy), stats, emptyMap(), stream = false)
        assertTrue(idleScores.values.all { it.load == 0.2 })
        assertTrue(scheduler.scores(emptyList(), stats, emptyMap(), stream = false).isEmpty())
    }

    @Test
    fun credentialAliasesShareAveragedScoresAndMixedSources() {
        val first = candidate("a", "shared-key", 0)
        val alias = first.copy(upstreamModel = "upstream-alias", position = 1)
        val stats = RouteCandidateStatsProvider { candidate ->
            if (candidate.upstreamModel == "upstream") {
                RouteCandidateStats(samples = 20, successRate = 0.0, totalP95Ms = 60_000.0)
            } else {
                RouteCandidateStats(samples = 30, successRate = 0.0, totalP95Ms = 60_000.0,
                    liveSamples = 5, liveSuccessRate = 1.0, liveTotalMs = 30_000.0)
            }
        }

        val scores = scheduler.scores(listOf(first, alias), stats, emptyMap(), stream = false)
        val sharedScore = scores.getValue(first.key)

        assertEquals(sharedScore, scores.getValue(alias.key))
        assertScore(0.2, sharedScore.success)
        assertScore(0.075, sharedScore.latency)
        assertScore(0.2, sharedScore.load)
        assertScore(0.1, sharedScore.weight)
        assertScore(0.575, sharedScore.total)
        assertEquals(20, sharedScore.samples)
        assertEquals(0, sharedScore.liveSamples)
        assertEquals("mixed", sharedScore.successSource)
        assertEquals("mixed", sharedScore.latencySource)
        assertEquals(2, sharedScore.groupSize)
        assertTrue(!sharedScore.applied)
    }

    private fun assertScore(expected: Double, actual: Double) {
        assertTrue(kotlin.math.abs(expected - actual) < 1e-9, "Expected $expected but got $actual")
    }

    private fun candidate(channelId: String, keyId: String, position: Int, weight: Int = 1): RouteCandidate {
        val key = ChannelKeyRecord(
            id = keyId,
            channelId = channelId,
            name = keyId,
            credentialCiphertext = "cipher",
            credentialNonce = "nonce",
            credentialKeyVersion = 1,
            state = ChannelKeyState.ACTIVE,
            priority = 1,
            weight = weight,
            models = listOf("upstream", "upstream-alias"),
            createdAt = 0,
            updatedAt = 0,
        )
        val channel = ChannelRecord(
            id = channelId,
            name = channelId,
            baseUrl = "https://example.invalid",
            authType = "bearer",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            enabled = true,
            createdAt = 0,
            updatedAt = 0,
            modelMappings = listOf(ChannelModelRecord("upstream", "model"), ChannelModelRecord("upstream-alias", "model")),
            keys = listOf(key),
        )
        return RouteCandidate(channel, key, "upstream", position)
    }
}
