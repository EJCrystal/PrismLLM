package dev.soven.prismllm.proxy.routing

import com.google.common.base.Ticker
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.config.RoutingAffinityConfig
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamCredential
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CacheAffinityRouterTest {
    @Test
    fun `affinity key requires an explicit cache key or session`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())

        assertNull(router.affinityKey("client", "m", 1, promptCacheKey = null, sessionId = null))
        assertNotNull(router.affinityKey("client", "m", 1, promptCacheKey = "cache", sessionId = null))
        assertNotNull(router.affinityKey("client", "m", 1, promptCacheKey = null, sessionId = "session"))
    }

    @Test
    fun `affinity key changes with route revision and caller`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val original = router.affinityKey("client-a", "m", 1, "cache", null)

        assertEquals(original, router.affinityKey("client-a", "m", 1, "cache", null))
        assertNotEquals(original, router.affinityKey("client-a", "m", 2, "cache", null))
        assertNotEquals(original, router.affinityKey("client-b", "m", 1, "cache", null))
    }

    @Test
    fun `first key keeps saved order when loads tie`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(listOf(first, second), router.order(key, listOf(first, second)) { 0L })
    }

    @Test
    fun `existing home stays even when another candidate becomes less loaded`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(first, router.order(key, listOf(first, second)) { 0L }.first())
        assertEquals(first, router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }.first())
    }

    @Test
    fun `fallback success becomes sticky until ttl and then rebalances`() {
        val ticker = ManualTicker()
        val router = CacheAffinityRouter(RoutingAffinityConfig(ttlMs = 10_000), ticker)
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        val fallback = router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }.first()
        assertEquals(second, fallback)
        router.recordSuccess(key, fallback)

        assertEquals(second, router.order(key, listOf(first, second)) { c -> if (c === first) 0 else 10 }.first())

        ticker.advance(11, TimeUnit.SECONDS)
        assertEquals(first, router.order(key, listOf(first, second)) { c -> if (c === first) 0 else 10 }.first())
    }

    @Test
    fun `failure invalidates the current home`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(first, router.order(key, listOf(first, second)) { 0L }.first())
        router.recordFailure(key, first)
        assertEquals(second, router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }.first())
    }

    @Test
    fun `missing home is not silently replaced while ordering`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")
        val key = assertNotNull(router.affinityKey("client", "m", 1, "cache", null))

        assertEquals(first, router.order(key, listOf(first, second)) { 0L }.first())
        assertEquals(listOf(second), router.order(key, listOf(second)) { 10L })
        // 选路本身不会在 home 缺席时改选新 home；home 恢复后仍排在最前。
        assertEquals(first, router.order(key, listOf(first, second)) { c -> if (c === first) 10 else 0 }.first())
    }

    @Test
    fun `disabled affinity leaves candidates untouched`() {
        val router = CacheAffinityRouter(RoutingAffinityConfig(enabled = false), ManualTicker())
        val first = candidate("channel-a", "key-a")
        val second = candidate("channel-b", "key-b")

        assertNull(router.affinityKey("client", "m", 1, "cache", null))
        assertEquals(listOf(first, second), router.order("key", listOf(first, second)) { 0L })
    }

    private fun candidate(channelId: String, credentialId: String): RouteCandidate {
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
            override val models: List<String> = listOf("m")
            override val enabled: Boolean = true
            override val isOAuth: Boolean = false
            override fun supports(upstreamModel: String): Boolean = upstreamModel == "m"
            override fun isRoutable(now: Long): Boolean = true
        }
        return RouteCandidate(channel, credential, "m", 0)
    }

    private class ManualTicker : Ticker() {
        private var nanos: Long = 0
        override fun read(): Long = nanos

        fun advance(amount: Long, unit: TimeUnit) {
            nanos += unit.toNanos(amount)
        }
    }
}
