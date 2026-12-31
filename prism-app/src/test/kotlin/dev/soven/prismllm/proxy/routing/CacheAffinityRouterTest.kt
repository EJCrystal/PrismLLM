package dev.soven.prismllm.proxy.routing

import com.google.common.base.Ticker
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.config.RoutingAffinityConfig
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.scheduling.CandidateScore
import dev.soven.prismllm.shared.domain.GatewayProtocol
import org.junit.jupiter.api.Tag
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("unit")
class CacheAffinityRouterTest {
    @Test
    fun affinityRequiresExplicitStableKeyAndChangesWithModelRouteOrCaller() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        assertNull(router.affinityKey("client", "m", 1, null, null))
        val original = assertNotNull(router.affinityKey("client-a", "m", 1, "cache", null))
        assertNotEquals(original, router.affinityKey("client-a", "m", 2, "cache", null))
        assertNotEquals(original, router.affinityKey("client-a", "other", 1, "cache", null))
        assertNotEquals(original, router.affinityKey("client-b", "m", 1, "cache", null))
    }

    @Test
    fun scoredWinnerBecomesStickyUntilFailureAndThenUsesNextScoredCandidate() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val best = candidate("channel-a", "key-a")
        val next = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val initial = router.order(key, listOf(best, next))
        assertEquals(best, initial.candidates.first())
        router.recordSuccess(key, initial.version, best)
        router.recordFailure(key, best)
        assertEquals(next, router.order(key, listOf(next, best)).candidates.first())
    }

    @Test
    fun cachedAffinityCannotPromoteACandidateBelowTheCurrentScoreWinner() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val previousWinner = candidate("channel-a", "key-a")
        val currentWinner = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))
        fun score(total: Double) = CandidateScore(
            total = total, success = 0.0, latency = 0.0, load = 0.0,
            samples = 0, liveSamples = 0, successSource = "neutral", latencySource = "neutral",
            groupSize = 1, applied = true, reason = null,
        )
        val initialScores = mapOf(previousWinner.key to score(0.9), currentWinner.key to score(0.8))
        val initial = router.order(key, listOf(previousWinner, currentWinner), scores = initialScores)
        router.recordSuccess(key, initial.version, previousWinner)

        val updatedScores = mapOf(previousWinner.key to score(0.7), currentWinner.key to score(1.0))
        assertEquals(
            listOf(currentWinner, previousWinner),
            router.order(key, listOf(currentWinner, previousWinner), scores = updatedScores).candidates,
        )
    }

    @Test
    fun cachedAffinityCannotPromoteACandidateBelowAnEquallyScoredIdleCredential() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val home = candidate("channel-a", "key-a")
        val idle = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))
        fun score(load: Double) = CandidateScore(
            total = 0.5, success = 0.25, latency = 0.25, load = load,
            samples = 0, liveSamples = 0, successSource = "neutral", latencySource = "neutral",
            groupSize = 1, applied = true, reason = null,
        )
        val scores = mapOf(home.key to score(0.0), idle.key to score(1.0))

        val initial = router.order(key, listOf(idle, home), scores = scores)
        router.recordSuccess(key, initial.version, home)

        assertEquals(
            listOf(idle, home),
            router.order(key, listOf(idle, home), scores = scores).candidates,
        )
    }

    @Test
    fun pinnedChannelAlwaysPrecedesCachedAffinityHome() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val pinned = candidate("channel-pinned", "key-pinned")
        val best = candidate("channel-best", "key-best")
        val backup = candidate("channel-backup", "key-backup")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))
        val initial = router.order(key, listOf(pinned, best, backup), pinnedChannelId = pinned.channel.id)
        assertEquals(pinned, initial.candidates.first())
        router.recordSuccess(key, initial.version, best)

        assertEquals(
            listOf(pinned, best, backup),
            router.order(key, listOf(best, backup, pinned), pinnedChannelId = pinned.channel.id).candidates,
        )
    }

    @Test
    fun restoredSpecificKeyAndItsAliasesPrecedeAHigherScoredCachedSibling() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val gift = candidate("a", "gift").copy(preferredRank = 1)
        val giftAlias = gift.copy(upstreamModel = "alias")
        val paid = candidate("a", "paid").copy(preferredRank = 2)
        val sibling = candidate("a", "other").copy(preferredRank = 2)
        val automatic = candidate("b", "fallback")
        val initial = router.order("session", listOf(paid, sibling, automatic))
        router.recordSuccess("session", initial.version, sibling)
        val regular = listOf(gift, giftAlias, paid, sibling, automatic)
        val scores = regular.associate { candidate ->
            candidate.key to CandidateScore(
                total = if (candidate.preferredRank == 1) 0.1 else 0.9, success = 0.0, latency = 0.0, load = 1.0,
                samples = 0, liveSamples = 0, successSource = "neutral", latencySource = "neutral",
                groupSize = 1, applied = true, reason = null,
            )
        }
        assertEquals(regular, router.order("session", regular, scores = scores).candidates)
        assertEquals(
            listOf(sibling, paid, automatic),
            router.order("session", listOf(paid, sibling, automatic), scores = scores).candidates,
        )
    }

    @Test
    fun multiplePreferredChannelsStayAheadOfCachedAffinityHome() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-first", "key-first")
        val second = candidate("channel-second", "key-second")
        val backup = candidate("channel-backup", "key-backup")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))
        val preferredChannelIds = listOf(first.channel.id, second.channel.id)

        val initial = router.order(key, listOf(backup, second, first), preferredChannelIds = preferredChannelIds)
        assertEquals(listOf(first, second, backup), initial.candidates)
        router.recordSuccess(key, initial.version, backup)

        assertEquals(
            listOf(first, second, backup),
            router.order(key, listOf(backup, second, first), preferredChannelIds = preferredChannelIds).candidates,
        )
    }

    @Test
    fun preferredChannelOrderingPreservesScoreOrderInsteadOfPoolPosition() {
        fun score(total: Double, load: Double) = CandidateScore(
            total = total, success = 0.0, latency = 0.0, load = load,
            samples = 0, liveSamples = 0, successSource = "neutral", latencySource = "neutral",
            groupSize = 1, applied = true, reason = null,
        )
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val firstPreferred = candidate("channel-preferred", "key-preferred").copy(position = 2)
        val best = candidate("channel-best", "key-best").copy(position = 0)
        val next = candidate("channel-next", "key-next").copy(position = 1)
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))
        val scores = mapOf(
            firstPreferred.key to score(0.4, 0.5),
            best.key to score(0.9, 0.2),
            next.key to score(0.8, 0.2),
        )

        val initial = router.order(
            key,
            listOf(firstPreferred, best, next),
            preferredChannelIds = listOf(firstPreferred.channel.id),
            scores = scores,
        )
        assertEquals(listOf(firstPreferred, best, next), initial.candidates)
        router.recordSuccess(key, initial.version, best)

        assertEquals(
            listOf(firstPreferred, best, next),
            router.order(
                key,
                listOf(firstPreferred, best, next),
                preferredChannelIds = listOf(firstPreferred.channel.id),
                scores = scores,
            ).candidates,
        )
    }

    @Test
    fun preferredGroupDoesNotLetCachedAffinityOverrideHigherQuality() {
        fun score(total: Double, load: Double) = CandidateScore(
            total = total, success = 0.0, latency = 0.0, load = load,
            samples = 0, liveSamples = 0, successSource = "neutral", latencySource = "neutral",
            groupSize = 1, applied = true, reason = null,
        )
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val high = candidate("channel-preferred", "key-high").copy(position = 2)
        val low = candidate("channel-preferred", "key-low").copy(position = 0)
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))
        val scores = mapOf(high.key to score(0.8, 0.2), low.key to score(0.5, 1.0))

        val initial = router.order(
            key,
            listOf(high, low),
            preferredChannelIds = listOf(high.channel.id),
            scores = scores,
        )
        assertEquals(listOf(high, low), initial.candidates)
        router.recordSuccess(key, initial.version, low)

        assertEquals(
            listOf(high, low),
            router.order(
                key,
                listOf(high, low),
                preferredChannelIds = listOf(high.channel.id),
                scores = scores,
            ).candidates,
        )
    }

    @Test
    fun affinityPromotesEveryAliasOfTheSelectedCredentialAsOneGroup() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val backup = candidate("channel-b", "key-b", "m1")
        val primaryA = candidate("channel-a", "key-a", "m1")
        val primaryB = candidate("channel-a", "key-a", "m2")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val initial = router.order(key, listOf(primaryA, primaryB, backup))
        router.recordSuccess(key, initial.version, primaryA)
        assertEquals(
            listOf(primaryA, primaryB, backup),
            router.order(key, listOf(backup, primaryA, primaryB)).candidates,
        )
    }

    @Test
    fun concurrentFirstOrdersUseTheSameHomeAndVersion() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val bothChoosing = CountDownLatch(2)
        fun synchronizedFirstRead(candidates: List<RouteCandidate>) = object : List<RouteCandidate> by candidates {
            override fun get(index: Int): RouteCandidate {
                if (index == 0) {
                    bothChoosing.countDown()
                    check(bothChoosing.await(5, SECONDS))
                }
                return candidates[index]
            }
        }

        Executors.newFixedThreadPool(2).use { workers ->
            val left = workers.submit<CacheAffinityRouter.Order> {
                router.order("key", synchronizedFirstRead(listOf(first, second)))
            }
            val right = workers.submit<CacheAffinityRouter.Order> {
                router.order("key", synchronizedFirstRead(listOf(second, first)))
            }
            val winningOrder = left.get(10, SECONDS)
            assertNotNull(winningOrder.version)
            assertEquals(winningOrder, right.get(10, SECONDS))
            assertEquals(winningOrder, router.order("key", listOf(first, second)))
        }
    }

    @Test
    fun emptyAndSingleCandidateOrdersObserveButDoNotCreateHome() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        assertNull(router.order("key", listOf(first)).version)
        assertNull(router.order("key", emptyList()).version)

        val ordered = router.order("key", listOf(second, first))
        assertEquals(second, ordered.candidates.first())
        val version = assertNotNull(ordered.version)
        assertEquals(CacheAffinityRouter.Order(emptyList(), version), router.order("key", emptyList()))
        assertEquals(CacheAffinityRouter.Order(listOf(first), version), router.order("key", listOf(first)))
        assertEquals(ordered, router.order("key", listOf(first, second)))
    }

    @Test
    fun disabledAffinityLeavesScoredOrderUntouched() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(enabled = false), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")

        assertNull(router.affinityKey("client", "m", 1, "cache", null))
        assertEquals(listOf(first, second), router.order("key", listOf(first, second)).candidates)
    }

    private fun candidate(channelId: String, credentialId: String, model: String = "m"): RouteCandidate {
        val channel = ChannelRecord(
            id = channelId,
            name = channelId,
            baseUrl = "http://upstream",
            authType = "bearer",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            enabled = true,
            createdAt = 0,
            updatedAt = 0,
            modelMappings = listOf(ChannelModelRecord(model)),
            keys = listOf(
                ChannelKeyRecord(
                    id = credentialId,
                    channelId = channelId,
                    name = credentialId,
                    credentialCiphertext = "ciphertext",
                    credentialNonce = "nonce",
                    credentialKeyVersion = 1,
                    state = ChannelKeyState.ACTIVE,
                    models = listOf(model),
                    createdAt = 0,
                    updatedAt = 0,
                ),
            ),
        )
        return RouteCandidate(channel, channel.keys.single(), model, 0)
    }

    private class ManualTicker : Ticker() {
        private var nanos = 0L
        override fun read(): Long = nanos
    }
}
