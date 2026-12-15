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
