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
    private val emptyStats = RouteCandidateStatsProvider { RouteCandidateStats() }

    @Test
    fun displayedHardScoresAreTheExactSchedulingContributions() {
        val first = candidate("a", "a", 0, weight = 2)
        val second = candidate("b", "b", 1)
        var reads = 0
        val stats = RouteCandidateStatsProvider {
            reads++
            RouteCandidateStats(samples = 20, successRate = 0.8, p95FirstTokenMs = 6_000.0)
        }
        val result = scheduler.schedule("model", listOf(first, second), policy(RoutingStrategy.ADAPTIVE), stats,
            mapOf(CandidateLoadKey("b", "b") to 2), true, seed = 1)
        val score = result.scores.getValue(first)
        assertEquals(2, reads)
        assertEquals(0.32, score.success, 0.000001)
        assertEquals(0.24, score.latency, 0.000001)
        assertEquals(0.20, score.load, 0.000001)
        assertEquals(0.10, score.weight, 0.000001)
        assertEquals(0.86, score.total, 0.000001)
        assertEquals(null, score.priority)
        assertEquals("historical", score.successSource)
        assertTrue(score.applied)
        assertEquals(0.61, result.scores.getValue(second).total, 0.000001)
    }

    @Test
    fun softScoresAverageAliasesAndUseTheStreamLatencyContext() {
        val first = candidate("a", "a", 0, weight = 2)
        val alias = first.copy(upstreamModel = "other")
        val second = candidate("b", "b", 1, channelPriority = 3)
        val stats = RouteCandidateStatsProvider {
            RouteCandidateStats(samples = 100, successRate = 1.0, liveSamples = 5,
                liveSuccessRate = if (it.upstreamModel == "other") 0.0 else 1.0,
                liveFirstTokenMs = 15_000.0, liveTotalMs = 6_000.0)
        }
        val policy = policy(RoutingStrategy.ADAPTIVE, RoutingPriorityMode.SOFT)
        val scores = scheduler.scores(listOf(first, alias, second), policy, stats, emptyMap(), true)
        val score = scores.getValue(first)
        assertEquals(score, scores.getValue(alias))
        assertEquals(2, score.groupSize)
        assertEquals(0.15, score.success, 0.000001)
        assertEquals(0.10, score.latency, 0.000001)
        assertEquals(0.25, score.priority!!, 0.000001)
        assertEquals("live", score.successSource)
        assertEquals("live", score.latencySource)
        val nonStream = scheduler.scores(listOf(first, second), policy, stats, emptyMap(), false).getValue(first)
        assertEquals(0.18, nonStream.latency, 0.000001)
        val manual = scheduler.scores(listOf(first, second), policy, stats, emptyMap(), true, respectPriority = false)
        assertEquals(null, manual.getValue(first).priority)
        assertEquals(0.4, manual.getValue(first).success, 0.000001)
    }

    @Test
    fun referenceScoresMarkColdStartAndNeverAdvanceSchedulerState() {
        val candidates = listOf(candidate("a", "a", 0), candidate("b", "b", 1))
        val scores = scheduler.scores(candidates, policy(RoutingStrategy.ADAPTIVE), emptyStats, emptyMap(), true)
        assertTrue(scores.values.all { !it.applied && it.reason == "cold_start" && it.successSource == "neutral" })
        assertEquals("single_candidate", scheduler.scores(candidates.take(1), policy(RoutingStrategy.ADAPTIVE),
            emptyStats, emptyMap(), true).values.single().reason)
        for (strategy in listOf(RoutingStrategy.ROUND_ROBIN, RoutingStrategy.WEIGHTED)) {
            val control = CandidateScheduler()
            val routingPolicy = policy(strategy)
            repeat(6) {
                repeat(3) { assertTrue(scheduler.scores(candidates, routingPolicy, emptyStats, emptyMap(), true).isEmpty()) }
                assertEquals(control.order("model", candidates, routingPolicy, emptyStats, emptyMap(), true),
                    scheduler.order("model", candidates, routingPolicy, emptyStats, emptyMap(), true))
            }
        }
    }

    @Test
    fun hardScoreNormalizationStaysInsidePriorityBuckets() {
        val first = candidate("a", "a", 0)
        val second = candidate("b", "b", 1, channelPriority = 2, weight = 100)
        val stats = RouteCandidateStatsProvider { RouteCandidateStats(samples = 20, successRate = 1.0) }
        val scores = scheduler.scores(listOf(first, second), policy(RoutingStrategy.ADAPTIVE), stats, emptyMap(), true)
        assertEquals(0.1, scores.getValue(first).weight, 0.000001)
        assertEquals(0.1, scores.getValue(second).weight, 0.000001)
    }

    @Test
    fun scoresOnlyParticipateWithinCompetingCredentialGroups() {
        val first = candidate("a", "a", 2)
        val alias = first.copy(upstreamModel = "alias", position = 3)
        val second = candidate("b", "b", 1, channelPriority = 2)
        val third = candidate("c", "c", 0, channelPriority = 2)
        val candidates = listOf(third, alias, second, first)
        val stats = RouteCandidateStatsProvider {
            RouteCandidateStats(samples = 20, successRate = if (it == second) 1.0 else 0.0)
        }
        val result = scheduler.schedule("model", candidates, policy(RoutingStrategy.ADAPTIVE, topK = 1),
            stats, emptyMap(), true)
        assertEquals(listOf(first, alias, second, third), result.candidates)
        assertTrue(result.scores.getValue(first).total < result.scores.getValue(second).total)
        for (candidate in listOf(first, alias)) {
            val score = result.scores.getValue(candidate)
            assertEquals(false, score.applied)
            assertEquals("single_group", score.reason)
            assertEquals(2, score.groupSize)
        }
        assertTrue(listOf(second, third).all { result.scores.getValue(it).applied })
        for (respectPriority in listOf(false, true)) {
            val scores = scheduler.scores(candidates, policy(RoutingStrategy.ADAPTIVE, RoutingPriorityMode.SOFT),
                stats, emptyMap(), true, respectPriority = respectPriority)
            assertTrue(scores.values.all { it.applied && it.reason == null })
        }
        val cold = scheduler.schedule("model", candidates, policy(RoutingStrategy.ADAPTIVE), emptyStats, emptyMap(), true)
        assertEquals(candidates.sortedBy { it.position }, cold.candidates)
        assertTrue(cold.scores.values.all { !it.applied && it.reason == "cold_start" })
    }

    @Test
    fun aliasesAloneDoNotMakeACompetingScoringPool() {
        val first = candidate("a", "a", 0)
        val alias = first.copy(upstreamModel = "alias", position = 1)
        val stats = RouteCandidateStatsProvider { RouteCandidateStats(liveSamples = 5, liveSuccessRate = 1.0) }
        for (strategy in listOf(RoutingStrategy.ADAPTIVE, RoutingStrategy.WEIGHTED)) {
            for (priorityMode in RoutingPriorityMode.entries) {
                for (respectPriority in listOf(false, true)) {
                    val result = scheduler.schedule("model", listOf(alias, first), policy(strategy, priorityMode),
                        stats, emptyMap(), true, respectPriority = respectPriority)
                    assertEquals(listOf(first, alias), result.candidates)
                    assertTrue(result.scores.values.all { !it.applied && it.reason == "single_group" })
                }
            }
        }
    }

    @Test
    fun displayedGroupScoresSelectTheActualTopCandidateAcrossMetricModes() {
        val first = candidate("a", "a", 0)
        val alias = first.copy(upstreamModel = "alias", position = 1)
        val second = candidate("b", "b", 2)
        val candidates = listOf(first, alias, second)
        for (stream in listOf(false, true)) {
            for (priorityMode in RoutingPriorityMode.entries) {
                for (liveSamples in listOf(4L, 5L)) {
                    var reads = 0
                    val stats = RouteCandidateStatsProvider {
                        reads++
                        RouteCandidateStats(
                            samples = 20, successRate = if (it == second) 1.0 else 0.0,
                            liveSamples = liveSamples, liveSuccessRate = if (it == second) 0.0 else 1.0,
                            p95FirstTokenMs = 6_000.0, totalP95Ms = 12_000.0,
                            liveFirstTokenMs = 3_000.0, liveTotalMs = 6_000.0,
                        )
                    }
                    val result = scheduler.schedule("model", candidates,
                        policy(RoutingStrategy.ADAPTIVE, priorityMode, topK = 1), stats, emptyMap(), stream)
                    assertEquals(candidates.size, reads)
                    val expected = if (liveSamples == 5L) first else second
                    assertEquals(expected, result.candidates.first())
                    assertEquals(expected, result.scores.maxBy { it.value.total }.key)
                    assertEquals(result.scores.getValue(first), result.scores.getValue(alias))
                    assertEquals(if (liveSamples == 5L) "live" else "historical", result.scores.getValue(expected).latencySource)
                }
            }
        }
    }

    private fun candidate(
        channelId: String,
        keyId: String,
        position: Int,
        channelPriority: Int = 1,
        keyPriority: Int = 1,
        weight: Int = 1,
        upstreamModel: String = "upstream",
    ): RouteCandidate {
        val key = ChannelKeyRecord(
            id = keyId,
            channelId = channelId,
            name = keyId,
            credentialCiphertext = "cipher",
            credentialNonce = "nonce",
            credentialKeyVersion = 1,
            state = ChannelKeyState.ACTIVE,
            priority = keyPriority,
            weight = weight,
            models = listOf("upstream"),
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
            modelMappings = listOf(ChannelModelRecord("upstream", "model")),
            priority = channelPriority,
            keys = listOf(key),
        )
        return RouteCandidate(channel, key, upstreamModel, position)
    }

    private fun policy(strategy: RoutingStrategy, priorityMode: RoutingPriorityMode = RoutingPriorityMode.HARD, topK: Int = 0) =
        ModelRoutingPolicy("model", strategy, priorityMode, topK, 1)

    @Test
    fun `ordered keeps route position`() {
        val first = candidate("a", "a-key", 0)
        val second = candidate("b", "b-key", 1)
        assertEquals(listOf(first, second), scheduler.order("model", listOf(second, first), policy(RoutingStrategy.ORDERED), emptyStats, emptyMap(), false))
    }

    @Test
    fun `round robin rotates within a priority bucket`() {
        val first = candidate("a", "a-key", 0)
        val second = candidate("b", "b-key", 1)
        val p = policy(RoutingStrategy.ROUND_ROBIN)
        val firstPick = scheduler.order("model", listOf(first, second), p, emptyStats, emptyMap(), false).first()
        val secondPick = scheduler.order("model", listOf(first, second), p, emptyStats, emptyMap(), false).first()
        assertEquals(first, firstPick)
        assertEquals(second, secondPick)
    }

    @Test
    fun `round robin rotates credential groups without splitting aliases`() {
        val firstAlias = candidate("a", "a-key", 0, upstreamModel = "alias-1")
        val secondAlias = candidate("a", "a-key", 1, upstreamModel = "alias-2")
        val otherCredential = candidate("b", "b-key", 2, upstreamModel = "alias-3")
        val p = policy(RoutingStrategy.ROUND_ROBIN)
        val candidates = listOf(firstAlias, secondAlias, otherCredential)
        assertEquals(
            listOf(firstAlias, secondAlias, otherCredential),
            scheduler.order("alias-round-robin", candidates, p, emptyStats, emptyMap(), false),
        )
        assertEquals(
            listOf(otherCredential, firstAlias, secondAlias),
            scheduler.order("alias-round-robin", candidates, p, emptyStats, emptyMap(), false),
        )
    }

    @Test
    fun `weighted counts credential weight once across multiple aliases`() {
        val firstAlias = candidate("a", "a-key", 0, upstreamModel = "alias-1")
        val secondAlias = candidate("a", "a-key", 1, upstreamModel = "alias-2")
        val otherCredential = candidate("b", "b-key", 2, upstreamModel = "alias-3")
        val p = policy(RoutingStrategy.WEIGHTED)
        val candidates = listOf(firstAlias, secondAlias, otherCredential)
        val picks = (0 until 4).map {
            scheduler.order("alias-weighted", candidates, p, emptyStats, emptyMap(), false).first()
        }
        assertEquals(2, picks.count { it.channel.id == "a" })
        assertEquals(2, picks.count { it.channel.id == "b" })
        val ordered = scheduler.order("alias-weighted", candidates, p, emptyStats, emptyMap(), false)
        val aliasPositions = ordered.withIndex().filter { it.value.channel.id == "a" }.map { it.index }
        assertEquals(1, aliasPositions[1] - aliasPositions[0], "同一凭据的别名必须保持相邻")
    }

    @Test
    fun `soft weighted counts credential once across multiple aliases`() {
        val firstAlias = candidate("a", "a-key", 0, upstreamModel = "alias-1")
        val secondAlias = candidate("a", "a-key", 1, upstreamModel = "alias-2")
        val otherCredential = candidate("b", "b-key", 2, upstreamModel = "alias-3")
        val candidates = listOf(firstAlias, secondAlias, otherCredential)
        val pickedChannels = (0 until 1_000).map { seed ->
            val ordered = scheduler.order(
                "soft-alias-weighted-$seed",
                candidates,
                policy(RoutingStrategy.WEIGHTED, RoutingPriorityMode.SOFT, topK = 1),
                emptyStats,
                emptyMap(),
                false,
                seed = kotlin.random.Random(seed.toLong()).nextLong(),
            )
            val aliasPositions = ordered.withIndex().filter { it.value.channel.id == "a" }.map { it.index }
            assertEquals(1, aliasPositions[1] - aliasPositions[0], "同一凭据的别名必须保持相邻")
            ordered.first().channel.id
        }

        val firstCredentialPicks = pickedChannels.count { it == "a" }
        assertTrue(firstCredentialPicks in 450..550, "equal-weight credentials should be selected evenly, got $firstCredentialPicks/1000")
    }

    @Test
    fun `weighted smooths a heavier key to the front`() {
        val light = candidate("a", "a-key", 0, weight = 1)
        val heavy = candidate("b", "b-key", 1, weight = 3)
        val p = policy(RoutingStrategy.WEIGHTED)
        val picks = (0 until 4).map {
            scheduler.order("weighted", listOf(light, heavy), p, emptyStats, emptyMap(), false).first()
        }
        assertEquals(3, picks.count { it === heavy })
        assertEquals(1, picks.count { it === light })
    }

    @Test
    fun `least busy puts the idle candidate first`() {
        val busy = candidate("a", "a-key", 0)
        val idle = candidate("b", "b-key", 1)
        val occupancy = mapOf(CandidateLoadKey("a", "a-key") to 4)
        assertEquals(
            idle,
            scheduler.order("model", listOf(busy, idle), policy(RoutingStrategy.LEAST_BUSY), emptyStats, occupancy, false).first(),
        )
    }

    @Test
    fun `adaptive gives each credential one draw even when it has multiple aliases`() {
        val first = candidate("shared", "key-a", 0, upstreamModel = "alias-1")
        val other = candidate("shared", "key-b", 1)
        val alias = candidate("shared", "key-a", 2, upstreamModel = "alias-2")
        val stats = RouteCandidateStatsProvider { RouteCandidateStats(samples = 100, successRate = 1.0) }

        for (mode in listOf(RoutingPriorityMode.HARD, RoutingPriorityMode.SOFT)) {
            for (topK in listOf(0, 2)) {
                val routing = policy(RoutingStrategy.ADAPTIVE, mode, topK)
                repeat(100) { index ->
                    val seed = kotlin.random.Random(index).nextLong()
                    fun order(routes: List<RouteCandidate>) = scheduler.order(
                        "model", routes, routing, stats, emptyMap(), false, seed,
                    )
                    val expected = order(listOf(first, other)).flatMap { if (it == first) listOf(first, alias) else listOf(it) }
                    assertEquals(expected, order(listOf(alias, other, first)), "mode=$mode topK=$topK seed=$seed")
                }
            }
        }
    }

    @Test
    fun `adaptive prefers the healthier candidate`() {
        val unhealthy = candidate("a", "a-key", 0)
        val healthy = candidate("b", "b-key", 1)
        val stats = RouteCandidateStatsProvider { candidate ->
            if (candidate === healthy) RouteCandidateStats(samples = 100, successRate = 1.0, p95FirstTokenMs = 100.0)
            else RouteCandidateStats(samples = 100, successRate = 0.0, p95FirstTokenMs = 10_000.0)
        }
        assertEquals(
            healthy,
            scheduler.order("model", listOf(unhealthy, healthy), policy(RoutingStrategy.ADAPTIVE, topK = 1), stats, emptyMap(), false).first(),
        )
    }

    @Test
    fun `soft priority can outrank a worse priority bucket`() {
        val lowPriority = candidate("a", "a-key", 0, channelPriority = 10, keyPriority = 10)
        val highPriority = candidate("b", "b-key", 1, channelPriority = 1, keyPriority = 1)
        val stats = RouteCandidateStatsProvider { candidate ->
            if (candidate === lowPriority) RouteCandidateStats(samples = 100, successRate = 1.0, p95FirstTokenMs = 100.0)
            else RouteCandidateStats(samples = 100, successRate = 0.0, p95FirstTokenMs = 10_000.0)
        }
        val p = policy(RoutingStrategy.ADAPTIVE, RoutingPriorityMode.SOFT, topK = 1)
        val order = scheduler.order("model", listOf(highPriority, lowPriority), p, stats, emptyMap(), false)
        assertEquals(listOf(lowPriority, highPriority), order)
    }

    @Test
    fun `manual strategy retains saved order when priority is ignored`() {
        val savedFirst = candidate("saved", "saved-key", 0, channelPriority = 10, keyPriority = 10)
        val priorityFirst = candidate("priority", "priority-key", 1, channelPriority = 1, keyPriority = 1)
        val stats = RouteCandidateStatsProvider {
            RouteCandidateStats(samples = 100, successRate = 0.5, totalP95Ms = 30_000.0)
        }

        for (priorityMode in listOf(RoutingPriorityMode.HARD, RoutingPriorityMode.SOFT)) {
            assertEquals(
                listOf(savedFirst, priorityFirst),
                scheduler.order(
                    "model", listOf(savedFirst, priorityFirst),
                    policy(RoutingStrategy.ADAPTIVE, priorityMode, topK = 1), stats, emptyMap(), false,
                    respectPriority = false,
                ),
            )
        }
    }

    @Test
    fun `adaptive cold start preserves route order despite different weights`() {
        val first = candidate("a", "a-key", 0, weight = 1)
        val second = candidate("b", "b-key", 1, weight = 10)
        val stats = RouteCandidateStatsProvider {
            RouteCandidateStats(samples = 19, successRate = 0.0, totalP95Ms = 60_000.0, liveSamples = 4, liveSuccessRate = 0.0)
        }

        assertEquals(
            listOf(first, second),
            scheduler.order("model", listOf(second, first), policy(RoutingStrategy.ADAPTIVE), stats, emptyMap(), false),
        )
    }

    @Test
    fun `adaptive topK zero and all-candidate topK randomize the full scored set`() {
        val best = candidate("best", "best-key", 0)
        val middle = candidate("middle", "middle-key", 1)
        val worst = candidate("worst", "worst-key", 2)
        val stats = RouteCandidateStatsProvider { candidate ->
            when (candidate) {
                best -> RouteCandidateStats(samples = 100, successRate = 1.0, totalP95Ms = 0.0)
                middle -> RouteCandidateStats(samples = 100, successRate = 0.5, totalP95Ms = 30_000.0)
                else -> RouteCandidateStats(samples = 100, successRate = 0.0, totalP95Ms = 60_000.0)
            }
        }

        for (topK in listOf(0, 3, 100)) {
            assertEquals(
                middle,
                scheduler.order(
                    "model", listOf(best, middle, worst), policy(RoutingStrategy.ADAPTIVE, topK = topK),
                    stats, emptyMap(), false, seed = 0L,
                ).first(),
                "topK=$topK must randomize the full scored set",
            )
        }
    }

    @Test
    fun `partial weighted order keeps the remaining scored order`() {
        val light = candidate("light", "light-key", 0, weight = 1)
        val medium = candidate("medium", "medium-key", 1, weight = 2)
        val heavy = candidate("heavy", "heavy-key", 2, weight = 3)

        assertEquals(
            listOf(heavy, medium, light),
            scheduler.order(
                "model", listOf(light, medium, heavy),
                policy(RoutingStrategy.WEIGHTED, RoutingPriorityMode.SOFT, topK = 1), emptyStats, emptyMap(), false,
                seed = 4096L,
            ),
        )
    }

    @Test
    fun `soft priority scoring does not overflow integer priorities`() {
        val numericallyHigher = candidate("high", "high-key", 0, Int.MAX_VALUE, Int.MAX_VALUE)
        val numericallyLower = candidate("low", "low-key", 1, Int.MIN_VALUE, Int.MIN_VALUE)
        val stats = RouteCandidateStatsProvider {
            RouteCandidateStats(samples = 100, successRate = 0.5, totalP95Ms = 30_000.0)
        }

        assertEquals(
            numericallyLower,
            scheduler.order(
                "model", listOf(numericallyHigher, numericallyLower),
                policy(RoutingStrategy.ADAPTIVE, RoutingPriorityMode.SOFT, topK = 1), stats, emptyMap(), false,
            ).first(),
        )
    }

    @Test
    fun `weighted still schedules by weight when priority is ignored`() {
        val light = candidate("light", "light-key", 0, channelPriority = 1, weight = 1)
        val heavy = candidate("heavy", "heavy-key", 1, channelPriority = 10, weight = 3)
        for (priorityMode in listOf(RoutingPriorityMode.HARD, RoutingPriorityMode.SOFT)) {
            val picks = (0 until 4).map {
                scheduler.order(
                    "model", listOf(light, heavy), policy(RoutingStrategy.WEIGHTED, priorityMode),
                    emptyStats, emptyMap(), false, respectPriority = false,
                ).first()
            }
            assertEquals(3, picks.count { it === heavy })
            assertEquals(1, picks.count { it === light })
        }
    }

    @Test
    fun `round robin still rotates when priority is ignored`() {
        val first = candidate("first", "first-key", 0, channelPriority = 1)
        val second = candidate("second", "second-key", 1, channelPriority = 10)
        val picks = (0 until 2).map {
            scheduler.order(
                "model", listOf(first, second), policy(RoutingStrategy.ROUND_ROBIN),
                emptyStats, emptyMap(), false, respectPriority = false,
            ).first()
        }
        assertEquals(listOf(first, second), picks)
    }

    @Test
    fun `least busy still uses load when priority is ignored`() {
        val busy = candidate("busy", "busy-key", 0, channelPriority = 1)
        val idle = candidate("idle", "idle-key", 1, channelPriority = 10)
        val occupancy = mapOf(CandidateLoadKey("busy", "busy-key") to 4)
        assertEquals(
            listOf(idle, busy),
            scheduler.order(
                "model", listOf(busy, idle), policy(RoutingStrategy.LEAST_BUSY),
                emptyStats, occupancy, false, respectPriority = false,
            ),
        )
    }

    @Test
    fun `adaptive still scores at historical and live thresholds when priority is ignored`() {
        val unhealthy = candidate("unhealthy", "unhealthy-key", 0, channelPriority = 1)
        val healthy = candidate("healthy", "healthy-key", 1, channelPriority = 10)
        for (useLive in listOf(false, true)) {
            val stats = RouteCandidateStatsProvider { candidate ->
                val success = if (candidate === healthy) 1.0 else 0.0
                if (useLive) {
                    RouteCandidateStats(liveSamples = 5, liveSuccessRate = success, liveTotalMs = 30_000.0)
                } else {
                    RouteCandidateStats(samples = 20, successRate = success, totalP95Ms = 30_000.0)
                }
            }
            assertEquals(
                listOf(healthy, unhealthy),
                scheduler.order(
                    "model", listOf(unhealthy, healthy), policy(RoutingStrategy.ADAPTIVE, topK = 1),
                    stats, emptyMap(), false, respectPriority = false,
                ),
            )
        }
    }

    @Test
    fun adaptiveUsesMatchingHistoricalLatencyWhenLiveRequestsUseTheOtherMode() {
        val slow = candidate("slow", "slow-key", 0)
        val fast = candidate("fast", "fast-key", 1)
        for (stream in listOf(false, true)) {
            val stats = RouteCandidateStatsProvider { candidate ->
                val latency = if (candidate === slow) 29_000.0 else 100.0
                RouteCandidateStats(
                    samples = 20, p95FirstTokenMs = latency, totalP95Ms = latency, liveSamples = 5,
                    liveFirstTokenMs = if (stream) null else 500.0, liveTotalMs = if (stream) 500.0 else null,
                )
            }
            val ordered = scheduler.order(
                "model", listOf(slow, fast), policy(RoutingStrategy.ADAPTIVE, topK = 1), stats, emptyMap(), stream,
            )
            assertEquals(fast, ordered.first())
        }
    }

    @Test
    fun `hard priority buckets remain enabled by default`() {
        val priorityFirst = candidate("priority", "priority-key", 1, channelPriority = 1, keyPriority = 1)
        val savedFirst = candidate("saved", "saved-key", 0, channelPriority = 10, keyPriority = 1)
        val stats = RouteCandidateStatsProvider {
            RouteCandidateStats(samples = 100, successRate = 0.5, totalP95Ms = 30_000.0)
        }
        for (strategy in listOf(RoutingStrategy.WEIGHTED, RoutingStrategy.ADAPTIVE, RoutingStrategy.ROUND_ROBIN, RoutingStrategy.LEAST_BUSY)) {
            assertEquals(
                listOf(priorityFirst, savedFirst),
                scheduler.order("model", listOf(savedFirst, priorityFirst), policy(strategy, topK = 1), stats, emptyMap(), false),
            )
        }
    }

    @Test
    fun `adaptive cold start preserves route position across priority modes`() {
        val first = candidate("first", "first-key", 0, channelPriority = 10, weight = 1)
        val second = candidate("second", "second-key", 1, channelPriority = 1, weight = 10)
        for (priorityMode in listOf(RoutingPriorityMode.HARD, RoutingPriorityMode.SOFT)) {
            assertEquals(
                listOf(first, second),
                scheduler.order(
                    "model", listOf(second, first), policy(RoutingStrategy.ADAPTIVE, priorityMode, topK = 1),
                    emptyStats, emptyMap(), false,
                ),
            )
        }
    }

    @Test
    fun `adaptive cold candidates still respond to in-flight load`() {
        val busy = candidate("busy", "busy-key", 0)
        val idle = candidate("idle", "idle-key", 1)
        val occupancy = mapOf(CandidateLoadKey("busy", "busy-key") to 1)
        assertEquals(
            listOf(idle, busy),
            scheduler.order(
                "model", listOf(busy, idle), policy(RoutingStrategy.ADAPTIVE, topK = 1), emptyStats, occupancy, false,
            ),
        )
    }

    @Test
    fun `adaptive randomizes only the top K and keeps score-ordered fallback`() {
        val worst = candidate("worst", "worst-key", 0)
        val third = candidate("third", "third-key", 1)
        val second = candidate("second", "second-key", 2)
        val best = candidate("best", "best-key", 3)
        val stats = RouteCandidateStatsProvider { candidate ->
            val success = when (candidate) {
                best -> 1.0
                second -> 0.6
                third -> 0.3
                else -> 0.0
            }
            RouteCandidateStats(samples = 100, successRate = success, totalP95Ms = 1_000.0)
        }
        assertEquals(
            listOf(second, best, third, worst),
            scheduler.order(
                "model", listOf(worst, third, second, best), policy(RoutingStrategy.ADAPTIVE, topK = 2),
                stats, emptyMap(), false, seed = 0L,
            ),
        )
    }
}
