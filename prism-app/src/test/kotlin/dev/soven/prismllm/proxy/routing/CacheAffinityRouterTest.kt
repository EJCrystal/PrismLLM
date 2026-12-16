package dev.soven.prismllm.proxy.routing

import com.google.common.base.Ticker
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.config.RoutingAffinityConfig
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamCredential
import org.junit.jupiter.api.Tag
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("unit")
class CacheAffinityRouterTest {
    @Test
    fun `affinity key requires an explicit cache key or session`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())

        assertNull(router.affinityKey("client", "m", 1, promptCacheKey = null, sessionId = null))
        assertNotNull(router.affinityKey("client", "m", 1, promptCacheKey = "cache", sessionId = null))
        assertNotNull(router.affinityKey("client", "m", 1, promptCacheKey = null, sessionId = "session"))
    }

    @Test
    fun `affinity key changes with route fingerprint and caller`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val original = router.affinityKey("client-a", "m", 1, "cache", null)

        assertEquals(original, router.affinityKey("client-a", "m", 1, "cache", null))
        assertNotEquals(original, router.affinityKey("client-a", "m", 2, "cache", null))
        assertNotEquals(original, router.affinityKey("client-a", "m", 1, "cache", null, policyRevision = 1))
        assertNotEquals(original, router.affinityKey("client-b", "m", 1, "cache", null))
    }

    @Test
    fun schedulerChoosesFirstCandidateAndObservedSuccessKeepsAffinity() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))
        val initial = router.order(key, listOf(second, first), chooseHome = false) { error("unexpected load selection") }
        assertEquals(listOf(second, first), initial.candidates)
        router.recordSuccess(key, initial.version, second)
        val next = router.order(key, listOf(first, second), chooseHome = false) { error("unexpected load selection") }
        assertEquals(listOf(second, first), next.candidates)
        router.recordFailure(key, second)
        assertEquals(listOf(first, second), router.order(key, listOf(first, second), chooseHome = false) { 0L }.candidates)
    }

    @Test
    fun `first key keeps saved order when loads tie`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(listOf(first, second), router.order(key, listOf(first, second)) { 0L }.candidates)
    }

    @Test
    fun `existing home stays even when another candidate becomes less loaded`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(first, router.order(key, listOf(first, second)) { 0L }.candidates.first())
        assertEquals(first, router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }.candidates.first())
    }

    @Test
    fun `fallback success becomes sticky until ttl and then rebalances`() {
        val ticker = ManualTicker()
        val router = CacheAffinityRouter(RoutingAffinityConfig(ttlMs = 10_000), ticker)
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val initial = router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }
        val fallback = initial.candidates.first()
        assertEquals(second, fallback)
        router.recordSuccess(key, initial.version, fallback)

        assertEquals(second, router.order(key, listOf(first, second)) { c -> if (c === first) 0 else 10 }.candidates.first())

        ticker.advance(11, TimeUnit.SECONDS)
        assertEquals(first, router.order(key, listOf(first, second)) { c -> if (c === first) 0 else 10 }.candidates.first())
    }

    @Test
    fun `failure invalidates the current home`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(first, router.order(key, listOf(first, second)) { 0L }.candidates.first())
        router.recordFailure(key, first)
        assertEquals(second, router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }.candidates.first())
    }

    @Test
    fun `missing home is not silently replaced while ordering`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(first, router.order(key, listOf(first, second)) { 0L }.candidates.first())
        assertEquals(listOf(second), router.order(key, listOf(second)) { 10L }.candidates)
        // 选路本身不会在 home 缺席时改选新 home；home 恢复后仍排在最前。
        assertEquals(first, router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }.candidates.first())
    }

    @Test
    fun `new affinity home promotes all aliases of the chosen credential`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val backup = candidate("channel-b", "key-b", "m1")
        val primaryA = candidate("channel-a", "key-a", "m1")
        val primaryB = candidate("channel-a", "key-a", "m2")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val routed = router.order(key, listOf(backup, primaryA, primaryB)) { c -> if (c.credential.id == "key-a") 0 else 10 }
        assertEquals(listOf(primaryA, primaryB, backup), routed.candidates)
    }

    @Test
    fun `home aliases are promoted together and stay adjacent`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val backup = candidate("channel-b", "key-b", "m1")
        val primaryA = candidate("channel-a", "key-a", "m1")
        val primaryB = candidate("channel-a", "key-a", "m2")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val initial = router.order(key, listOf(backup, primaryA, primaryB)) { 0L }
        assertEquals(backup, initial.candidates.first())
        router.recordSuccess(key, initial.version, primaryA)

        assertEquals(
            listOf(primaryA, primaryB, backup),
            router.order(key, listOf(backup, primaryA, primaryB)) { 0L }.candidates,
        )
    }

    @Test
    fun `late success of the old home does not replace the fallback home`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val initial = router.order(key, listOf(first, second)) { 0L }
        assertEquals(first, initial.candidates.first())
        router.recordFailure(key, first)
        router.recordSuccess(key, initial.version, second)
        // 旧请求较晚在 first 上成功，此时 home 已是 second，不能回切到刚失败的凭据。
        router.recordSuccess(key, initial.version, first)

        assertEquals(second, router.order(key, listOf(first, second)) { 0L }.candidates.first())
    }

    @Test
    fun `stale failure does not delete a newer home`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val initial = router.order(key, listOf(first, second)) { 0L }
        router.recordFailure(key, first)
        router.recordSuccess(key, initial.version, second)
        // 另一个请求迟到的 first 失败记录不得删除并发写入的 second home。
        router.recordFailure(key, first)

        assertEquals(second, router.order(key, listOf(first, second)) { 0L }.candidates.first())
    }

    @Test
    fun `single candidate fallback can replace an unavailable home`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        router.recordSuccess(key, null, first)
        // 原 home 本地不可用、只剩 second：排序仍要带上观察到的 home 版本，成功后才能接管。
        val single = router.order(key, listOf(second)) { 0L }
        assertNotNull(single.version)
        router.recordSuccess(key, single.version, second)

        assertEquals(second, router.order(key, listOf(first, second)) { 0L }.candidates.first())
    }

    @Test
    fun `versionless success cannot overwrite a home written concurrently`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        // 排序时没有 home（单候选），不产生可校验版本；期间另一个请求已把 second 立为 home。
        val single = router.order(key, listOf(first)) { 0L }
        assertNull(single.version)
        router.recordSuccess(key, null, second)
        router.recordSuccess(key, single.version, first)

        assertEquals(second, router.order(key, listOf(first, second)) { 0L }.candidates.first())
    }

    @Test
    fun `disabled affinity leaves candidates untouched`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(enabled = false), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")

        assertNull(router.affinityKey("client", "m", 1, "cache", null))
        assertEquals(listOf(first, second), router.order("key", listOf(first, second)) { 0L }.candidates)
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
        )
        val credential = object : UpstreamCredential {
            override val id: String = credentialId
            override val name: String = credentialId
            override val priority: Int = 1
            override val models: List<String> = listOf(model)
            override val enabled: Boolean = true
            override fun supports(upstreamModel: String): Boolean = upstreamModel == model
            override fun isRoutable(now: Long): Boolean = true
        }
        return RouteCandidate(channel, credential, model, 0)
    }

    private class ManualTicker : Ticker() {
        private var nanos: Long = 0
        override fun read(): Long = nanos

        fun advance(amount: Long, unit: TimeUnit) {
            nanos += unit.toNanos(amount)
        }
    }
}
