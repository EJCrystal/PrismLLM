package dev.soven.prismllm.proxy.routing

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.Usage
import org.junit.jupiter.api.Tag
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class RoutingLiveTraceStoreTest {
    @Test
    fun startedSequenceIsStableWhenOlderStreamsProgressAfterNewerRequests() {
        val store = RoutingLiveTraceStore(clock = { 1_000L })
        val earlier = store.start("earlier", "caller", "Caller", "model", "chat_completions", true)
        val later = store.start("later", "caller", "Caller", "model", "responses", false)
        val initial = store.snapshot().traces.associateBy { it.requestId }
        later.finish(200, null, null, 10, null, false)
        earlier.streamProgress(512)
        val updated = store.snapshot().traces.associateBy { it.requestId }
        val earlierTrace = updated.getValue("earlier")
        val laterTrace = updated.getValue("later")
        assertEquals(earlierTrace.startedAt, laterTrace.startedAt)
        assertTrue(earlierTrace.seq > laterTrace.seq)
        assertTrue(earlierTrace.startedSeq < laterTrace.startedSeq)
        assertEquals(initial.getValue("earlier").startedSeq, earlierTrace.startedSeq)
        assertEquals(initial.getValue("later").startedSeq, laterTrace.startedSeq)
    }

    @Test
    fun `captures routing order attempts failover usage and completion`() {
        var now = 1_000L
        var changes = 0
        val store = RoutingLiveTraceStore(maxCompleted = 2, onChange = { changes += 1 }, clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val backup = candidate("channel-b", "渠道 B", "key-b", "备用密钥", "upstream-b", 1)

        val handle = store.start("req-1", "caller-a", "Cindy", "live-model", "chat_completions", true)
        handle.route("manual", 7L)
        handle.configureCandidates("adaptive", "hard", true, listOf(primary, backup))
        handle.attemptStarted(primary, "chat_completions", Usage(10, 0, null, null, null, 0))
        handle.firstToken(150)
        handle.streamProgress(1024)
        handle.streamProgress(2048)
        handle.updateUsage(Usage(10, 20, null, null, null, 30))
        now += 700
        handle.attemptFinished(
            attemptRecord(
                index = 1,
                candidate = primary,
                statusCode = 429,
                errorCode = "upstream_error",
                elapsedMs = 700,
                firstTokenMs = 150,
            ),
            Usage(10, 20, null, null, null, 30),
        )

        handle.attemptStarted(backup, "chat_completions", Usage(10, 20, null, null, null, 30))
        now += 400
        handle.attemptFinished(
            attemptRecord(
                index = 2,
                candidate = backup,
                statusCode = 200,
                errorCode = null,
                elapsedMs = 350,
                firstTokenMs = null,
                failoverFromIndex = 1,
                failoverReason = "rate_limit_error",
            ),
            Usage(10, 40, null, null, null, 50),
        )
        handle.finish(
            statusCode = 200,
            errorCode = null,
            failureStage = null,
            totalMs = 1_100,
            usage = Usage(10, 40, null, null, null, 50),
            stream = true,
        )

        val snapshot = store.snapshot()
        val trace = snapshot.traces.single()
        assertEquals("succeeded", trace.state)
        assertEquals("live-model", trace.modelId)
        assertEquals("Cindy", trace.clientKeyName)
        assertEquals(2, trace.attempts.size)
        assertEquals(1, trace.attempts[1].failoverFromIndex)
        assertEquals("rate_limit_error", trace.attempts[1].failoverReason)
        assertEquals(20L, trace.attempts[0].outputTokens)
        assertEquals(20L, trace.attempts[1].outputTokens)
        assertEquals(3072L, trace.bytesOut)
        assertEquals(50L, trace.totalTokens)
        assertTrue((trace.tokensPerSecond ?: 0.0) > 0.0)
        assertTrue(changes > 0)

        val route = snapshot.routes.single()
        assertEquals("manual", route.mode)
        assertEquals("adaptive", route.strategy)
        assertEquals(0, route.activeRequests)
        assertEquals(listOf("failed", "success"), route.candidates.map { it.state })
        assertEquals("渠道 A", route.candidates[0].channelName)
        assertEquals("upstream-b", route.candidates[1].upstreamModel)
    }

    @Test
    fun `attempted candidates retain decision order independently of configured positions`() {
        val store = RoutingLiveTraceStore(clock = { 1_000L })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 1)
        val backup = candidate("channel-b", "渠道 B", "key-b", "备用密钥", "upstream-b", 0)
        val unused = candidate("channel-c", "渠道 C", "key-c", "未用密钥", "upstream-c", 2)
        val handle = store.start("decision-order", null, null, "ordered-model", "chat_completions", false)
        handle.configureCandidates("adaptive", "soft", true, listOf(primary, backup, unused))
        handle.attemptStarted(primary, "chat_completions", null)
        handle.attemptFinished(attemptRecord(1, primary, 500, "upstream_error", 10, null), null)
        handle.attemptStarted(backup, "chat_completions", null)

        val snapshot = store.snapshot()
        val candidates = snapshot.routes.single().candidates.sortedBy { it.order }
        assertEquals(listOf("upstream-a", "upstream-b"), candidates.map { it.upstreamModel })
        assertEquals(listOf(0, 1), candidates.map { it.order })
        assertEquals(listOf(1, 0), candidates.map { it.position })
        assertEquals(snapshot.traces.single().candidates.take(2).map { it.order }, candidates.map { it.order })
    }

    @Test
    fun `skip-only request updates visible candidates without extending their activity window`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val unused = candidate("channel-b", "渠道 B", "key-b", "未用密钥", "upstream-b", 1)
        val attempted = store.start("attempted", null, null, "skip-model", "chat_completions", false)
        attempted.configureCandidates("ordered", "hard", false, listOf(primary, unused))
        attempted.attemptStarted(primary, "chat_completions", null)
        now = 2_000L
        attempted.finish(200, null, null, 1_000, null, false)

        now = 3_000L
        val skipped = store.start("skip-only", null, null, "skip-model", "chat_completions", false)
        skipped.configureCandidates("ordered", "hard", false, listOf(primary, unused))
        skipped.skip(primary, "key_rate_limit_rpm")
        skipped.skip(unused, "key_rate_limit_rpm")
        skipped.finish(429, "rate_limited", "admission", 0, null, false)

        val route = store.snapshot().routes.single()
        val candidate = route.candidates.single()
        assertEquals("upstream-a", candidate.upstreamModel)
        assertEquals("skipped", candidate.state)
        assertEquals("key_rate_limit_rpm", candidate.skipReason)
        assertEquals(1, candidate.attempts)
        assertEquals(2_000L, candidate.lastUsedAt)
        assertEquals(2_000L, route.lastUsedAt)
        assertEquals(0, route.activeRequests)

        now = 2_000L + ROUTING_LIVE_ACTIVITY_WINDOW_MS + 1
        assertTrue(store.snapshot().routes.isEmpty())
        assertEquals(2, store.snapshot().traces.size)
    }

    @Test
    fun `same millisecond skip-only events update state without overriding later attempts`() {
        val store = RoutingLiveTraceStore(clock = { 2_000L })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val initialSkip = store.start("initial-skip", null, null, "same-ms-model", "chat_completions", false)
        initialSkip.skip(primary, "key_rate_limit_rpm")
        initialSkip.finish(429, "rate_limited", "admission", 0, null, false)
        val attempted = store.start("attempted", null, null, "same-ms-model", "chat_completions", false)
        attempted.configureCandidates("ordered", "hard", false, listOf(primary))
        attempted.attemptStarted(primary, "chat_completions", null)
        attempted.attemptFinished(attemptRecord(1, primary, 200, null, 0, null), null)
        attempted.finish(200, null, null, 0, null, false)
        assertEquals("success", store.snapshot().routes.single().candidates.single().state)

        val laterSkip = store.start("later-skip", null, null, "same-ms-model", "chat_completions", false)
        laterSkip.skip(primary, "key_rate_limit_concurrency")
        assertEquals("skipped", store.snapshot().routes.single().candidates.single().state)

        val retried = store.start("retried", null, null, "same-ms-model", "chat_completions", false)
        retried.configureCandidates("ordered", "hard", false, listOf(primary))
        retried.attemptStarted(primary, "chat_completions", null)
        assertEquals("active", store.snapshot().routes.single().candidates.single().state)
        retried.attemptFinished(attemptRecord(1, primary, 200, null, 0, null), null)
        retried.finish(200, null, null, 0, null, false)
        val candidate = store.snapshot().routes.single().candidates.single()
        assertEquals("success", candidate.state)
        assertNull(candidate.skipReason)
    }

    @Test
    fun `records skipped candidate without turning it into an attempt`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val backup = candidate("channel-b", "渠道 B", "key-b", "备用密钥", "upstream-b", 1)

        val handle = store.start("req-skip", null, null, "skip-model", "chat_completions", false)
        handle.route("manual", 2L)
        handle.configureCandidates("ordered", "hard", false, listOf(primary, backup))
        handle.skip(primary, "cooldown")
        handle.attemptStarted(backup, "chat_completions", null)
        now += 200
        handle.attemptFinished(
            attemptRecord(1, backup, statusCode = 200, errorCode = null, elapsedMs = 120, firstTokenMs = null),
            Usage(5, 5, null, null, null, 10),
        )
        handle.finish(200, null, null, 220, Usage(5, 5, null, null, null, 10), false)

        val snapshot = store.snapshot()
        val trace = snapshot.traces.single()
        assertEquals(1, trace.attempts.size)
        assertEquals("req-skip", trace.requestId)
        assertEquals(1, trace.skipped.size)
        assertEquals("cooldown", trace.skipped.single().reason)
        val route = snapshot.routes.single()
        assertEquals(listOf("success"), route.candidates.map { it.state })
        assertEquals(listOf("upstream-b"), route.candidates.map { it.upstreamModel })
        assertEquals(1, route.candidates.single().attempts)
    }

    @Test
    fun `routes only attempted candidates and expires completed activity after the window`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        val used = candidate("channel-used", "已调用渠道", "key-used", "已调用密钥", "upstream-used", 0)
        val unused = candidate("channel-unused", "未调用渠道", "key-unused", "未调用密钥", "upstream-unused", 1)
        val handle = store.start("recent-route", null, null, "recent-model", "chat_completions", false)
        handle.configureCandidates("ordered", "hard", false, listOf(used, unused))
        handle.attemptStarted(used, "chat_completions", null)
        now += 50
        handle.attemptFinished(
            attemptRecord(1, used, statusCode = 200, errorCode = null, elapsedMs = 50, firstTokenMs = null),
            Usage(0, 1, null, null, null, 1),
        )
        handle.finish(200, null, null, 50, Usage(0, 1, null, null, null, 1), false)

        val recentRoute = store.snapshot().routes.single()
        assertEquals("recent-model", recentRoute.modelId)
        assertEquals(listOf("upstream-used"), recentRoute.candidates.map { it.upstreamModel })

        now += ROUTING_LIVE_ACTIVITY_WINDOW_MS
        assertEquals(1, store.snapshot().routes.single().candidates.single().attempts)
        now += 1
        assertTrue(store.snapshot().routes.isEmpty())
        assertEquals(1, store.snapshot().traces.single().attempts.size)
    }

    @Test
    fun `keeps an in-flight upstream attempt visible beyond the activity window`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val handle = store.start("long-active", null, null, "active-model", "chat_completions", false)
        handle.configureCandidates("ordered", "hard", false, listOf(primary))
        handle.attemptStarted(primary, "chat_completions", null)

        now += ROUTING_LIVE_ACTIVITY_WINDOW_MS + 1
        val route = store.snapshot().routes.single()
        assertEquals(1, route.activeRequests)
        assertEquals("active", route.candidates.single().state)
        assertEquals(1, route.candidates.single().activeRequests)
    }

    @Test
    fun `keeps active traces while trimming completed history`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(maxCompleted = 2, clock = { now })
        val active = store.start("active", "caller", "Cindy", "active-model", "responses", true)
        active.route("manual", 1L)
        repeat(4) { index ->
            now += 100
            val handle = store.start("done-$index", "caller", "Cindy", "done-model", "responses", false)
            now += 10
            handle.finish(200, null, null, 10, null, false)
        }

        val snapshot = store.snapshot()
        assertEquals(3, snapshot.traces.size)
        assertNotNull(snapshot.traces.firstOrNull { it.requestId == "active" && it.state == "routing" })
        assertEquals(setOf("done-2", "done-3"), snapshot.traces.filter { it.requestId != "active" }.map { it.requestId }.toSet())
    }

    @Test
    fun `evicts the oldest completed trace so a long request survives history trimming`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(maxCompleted = 2, clock = { now })
        val long = store.start("long", "caller", "Cindy", "model", "chat_completions", true)
        now = 1_100L
        val shortOne = store.start("short-1", "caller", "Cindy", "model", "chat_completions", false)
        now = 1_200L
        val shortTwo = store.start("short-2", "caller", "Cindy", "model", "chat_completions", false)

        now = 2_000L
        shortOne.finish(200, null, null, 100, null, false)
        now = 2_100L
        shortTwo.finish(200, null, null, 100, null, false)
        now = 3_000L
        long.finish(200, null, null, 2_000, null, true)

        val ids = store.snapshot().traces.map { it.requestId }.toSet()
        assertEquals(setOf("long", "short-2"), ids)
    }

    @Test
    fun `concurrent trace updates and snapshots stay consistent`() {
        val store = RoutingLiveTraceStore(maxCompleted = 600)
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val backup = candidate("channel-b", "渠道 B", "key-b", "备用密钥", "upstream-b", 1)
        val handle = store.start("race", "caller", "Cindy", "race-model", "chat_completions", true)
        handle.route("manual", 1L)
        handle.configureCandidates("adaptive", "hard", true, listOf(primary, backup))

        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val start = CountDownLatch(1)
        val writer = Thread {
            try {
                start.await()
                repeat(300) { index ->
                    val selected = if (index % 2 == 0) primary else backup
                    handle.attemptStarted(selected, "chat_completions", null)
                    handle.skip(primary, "cooldown")
                    handle.attemptFinished(
                        attemptRecord(index + 1, selected, statusCode = 200, errorCode = null, elapsedMs = 1, firstTokenMs = null),
                        null,
                    )
                }
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        val reader = Thread {
            try {
                start.await()
                repeat(1_500) {
                    val snapshot = store.snapshot()
                    snapshot.traces.forEach { trace ->
                        check(trace.attempts.all { attempt -> attempt.index > 0 && attempt.state in setOf("active", "success", "failed") })
                    }
                    snapshot.routes.forEach { route ->
                        check(route.candidates.all { candidate -> candidate.order >= 0 })
                    }
                }
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        writer.start()
        reader.start()
        start.countDown()
        writer.join()
        reader.join()
        handle.finish(200, null, null, 10, null, true)

        assertTrue(failures.isEmpty(), failures.joinToString("\n") { it.stackTraceToString() })
    }

    @Test
    fun `duplicate external request ids keep independent traces`() {
        val store = RoutingLiveTraceStore(maxCompleted = 10)
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val backup = candidate("channel-b", "渠道 B", "key-b", "备用密钥", "upstream-b", 1)
        val first = store.start("same-request-id", "caller", "Cindy", "model-a", "chat_completions", true)
        first.route("manual", 1L)
        first.configureCandidates("ordered", "hard", false, listOf(primary))
        val second = store.start("same-request-id", "caller", "Cindy", "model-b", "chat_completions", true)
        second.route("manual", 1L)
        second.configureCandidates("ordered", "hard", false, listOf(backup))

        first.attemptStarted(primary, "chat_completions", null)
        second.attemptStarted(backup, "chat_completions", null)
        val active = store.snapshot()
        assertEquals(2, active.traces.size)
        assertEquals(2, active.traces.map { it.traceKey }.distinct().size)
        assertEquals(setOf("same-request-id"), active.traces.map { it.requestId }.toSet())

        first.finish(200, null, null, 10, null, true)
        val afterFirst = store.snapshot()
        val firstTrace = afterFirst.traces.single { it.modelId == "model-a" }
        val secondTrace = afterFirst.traces.single { it.modelId == "model-b" }
        assertEquals("succeeded", firstTrace.state)
        assertEquals("attempting", secondTrace.state)
        assertEquals(1, secondTrace.attempts.count { it.state == "active" })

        second.finish(200, null, null, 10, null, true)
        val completed = store.snapshot()
        assertEquals(2, completed.traces.count { it.state == "succeeded" })
        assertEquals(2, completed.traces.map { it.traceKey }.distinct().size)
    }

    @Test
    fun `candidate speed follows the latest completed attempt`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)

        val older = store.start("rate-older", "caller", "Cindy", "rate-model", "chat_completions", false)
        older.route("manual", 1L)
        older.configureCandidates("ordered", "hard", false, listOf(primary))
        older.attemptStarted(primary, "chat_completions", null)

        now = 1_500L
        val newer = store.start("rate-newer", "caller", "Cindy", "rate-model", "chat_completions", false)
        newer.route("manual", 1L)
        newer.configureCandidates("ordered", "hard", false, listOf(primary))
        newer.attemptStarted(primary, "chat_completions", null)

        now = 2_000L
        older.attemptFinished(
            attemptRecord(1, primary, statusCode = 200, errorCode = null, elapsedMs = 1_000, firstTokenMs = null),
            Usage(0, 10, null, null, null, 10),
        )
        older.finish(200, null, null, 1_000, Usage(0, 10, null, null, null, 10), false)

        now = 3_000L
        newer.attemptFinished(
            attemptRecord(1, primary, statusCode = 200, errorCode = null, elapsedMs = 1_500, firstTokenMs = null),
            Usage(0, 150, null, null, null, 150),
        )
        newer.finish(200, null, null, 1_500, Usage(0, 150, null, null, null, 150), false)

        val routeCandidate = store.snapshot().routes.single().candidates.single()
        assertEquals("success", routeCandidate.state)
        assertEquals(1_500L, routeCandidate.lastElapsedMs)
        assertEquals(100.0, routeCandidate.tokensPerSecond ?: 0.0, 0.001)
    }

    @Test
    fun `derived total tokens recalculates when usage lacks total`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val handle = store.start("usage-total", "caller", "Cindy", "usage-model", "chat_completions", true)
        handle.route("manual", 1L)
        handle.configureCandidates("ordered", "hard", false, listOf(primary))
        handle.attemptStarted(primary, "chat_completions", null)

        handle.updateUsage(Usage(10, 1, null, null, null, null))
        assertEquals(11L, store.snapshot().traces.single().totalTokens)
        now = 1_500L
        handle.updateUsage(Usage(10, 20, null, null, null, null))
        assertEquals(30L, store.snapshot().traces.single().totalTokens)

        handle.finish(200, null, null, 500, Usage(10, 20, null, null, null, null), true)
        assertEquals(30L, store.snapshot().traces.single().totalTokens)
    }

    @Test
    fun `candidate live speed uses the active attempt when a newer request already completed`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)

        val longRunning = store.start("speed-long", "caller", "Cindy", "speed-model", "chat_completions", true)
        longRunning.route("manual", 1L)
        longRunning.configureCandidates("ordered", "hard", false, listOf(primary))
        longRunning.attemptStarted(primary, "chat_completions", null)
        longRunning.updateUsage(Usage(0, 100, null, null, null, 100))

        now = 2_000L
        val short = store.start("speed-short", "caller", "Cindy", "speed-model", "chat_completions", false)
        short.route("manual", 1L)
        short.configureCandidates("ordered", "hard", false, listOf(primary))
        short.attemptStarted(primary, "chat_completions", null)
        now = 3_000L
        short.attemptFinished(
            attemptRecord(1, primary, statusCode = 200, errorCode = null, elapsedMs = 1_000, firstTokenMs = null),
            Usage(0, 50, null, null, null, 50),
        )
        short.finish(200, null, null, 1_000, Usage(0, 50, null, null, null, 50), false)

        now = 4_000L
        val candidate = store.snapshot().routes.single().candidates.single()
        assertEquals("active", candidate.state)
        assertEquals(1, candidate.activeRequests)
        assertEquals(100.0 * 1_000.0 / 3_000.0, candidate.tokensPerSecond ?: 0.0, 0.001)
    }

    @Test
    fun `bounds retained model id length`() {
        val store = RoutingLiveTraceStore()
        store.start("long-alias", null, null, "m".repeat(10_000), "chat_completions", false)

        val trace = store.snapshot().traces.single()
        assertEquals(512, trace.modelId.length)
    }

    @Test
    fun `keeps route metadata when a request fails before candidate selection`() {
        val store = RoutingLiveTraceStore()
        val handle = store.start("no-candidate", null, null, "missing-model", "chat_completions", false)
        handle.route("manual", 7L)
        handle.finish(403, "model_access_denied", null, 10, null, false)

        val snapshot = store.snapshot()
        assertTrue(snapshot.routes.isEmpty())
        assertEquals("manual", snapshot.traces.single().routeMode)
        assertEquals(7L, snapshot.traces.single().routeFingerprint)
    }

    @Test
    fun `uses routing metadata from the most recently started request`() {
        val store = RoutingLiveTraceStore()
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val older = store.start("older-route", null, null, "shared-model", "chat_completions", false)
        older.route("manual", 7L)
        older.configureCandidates("ordered", "hard", false, listOf(primary))
        older.attemptStarted(primary, "chat_completions", null)
        val newer = store.start("newer-route", null, null, "shared-model", "chat_completions", false)
        newer.route("auto", 9L)
        newer.configureCandidates("ordered", "hard", false, listOf(primary))
        newer.attemptStarted(primary, "chat_completions", null)
        newer.finish(200, null, null, 10, null, false)

        val route = store.snapshot().routes.single()
        assertEquals("auto", route.mode)
        assertEquals(9L, route.routeFingerprint)
    }

    @Test
    fun `ignores routing metadata from a newer request without an upstream attempt`() {
        val store = RoutingLiveTraceStore()
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val older = store.start("older-route", null, null, "shared-model", "chat_completions", false)
        older.route("manual", 7L)
        older.configureCandidates("ordered", "hard", false, listOf(primary))
        older.attemptStarted(primary, "chat_completions", null)
        val newer = store.start("newer-no-route", null, null, "shared-model", "chat_completions", false)
        newer.route(null, null)
        newer.finish(403, "model_access_denied", null, 10, null, false)

        val snapshot = store.snapshot()
        val route = snapshot.routes.single()
        assertEquals("manual", route.mode)
        assertEquals(7L, route.routeFingerprint)
        val deniedTrace = snapshot.traces.single { it.requestId == "newer-no-route" }
        assertNull(deniedTrace.routeMode)
        assertNull(deniedTrace.routeFingerprint)
    }

    @Test
    fun `snapshot aggregates many models independently`() {
        val store = RoutingLiveTraceStore()
        repeat(40) { index ->
            val handle = store.start("multi-$index", null, null, "multi-model-$index", "chat_completions", true)
            handle.route("manual", index.toLong())
            val candidate = candidate("channel-$index", "渠道 $index", "key-$index", "密钥 $index", "upstream-$index", 0)
            handle.configureCandidates("ordered", "hard", false, listOf(candidate))
            handle.attemptStarted(candidate, "chat_completions", null)
        }

        val snapshot = store.snapshot()
        assertEquals(40, snapshot.traces.size)
        assertEquals(40, snapshot.routes.size)
        assertEquals((0 until 40).map { "multi-model-$it" }.toSet(), snapshot.routes.map { it.modelId }.toSet())
    }

    @Test
    fun ordersRoutesLexicographicallyByModelIdRegardlessOfActivity() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(clock = { now })
        fun start(modelId: String, active: Boolean) {
            val handle = store.start("req-$modelId", null, null, modelId, "chat_completions", false)
            val candidate = candidate("channel-$modelId", "渠道 $modelId", "key-$modelId", "密钥 $modelId", "upstream-$modelId", 0)
            handle.configureCandidates("ordered", "hard", false, listOf(candidate))
            handle.attemptStarted(candidate, "chat_completions", null)
            if (!active) handle.finish(200, null, null, 10, null, false)
        }

        start("zeta-model", true)
        now += 10
        start("beta-model", false)
        now += 10
        start("alpha-model", false)

        assertEquals(
            listOf("alpha-model", "beta-model", "zeta-model"),
            store.snapshot().routes.map { it.modelId },
        )
    }

    @Test
    fun `same millisecond completion keeps the later request result`() {
        val store = RoutingLiveTraceStore(clock = { 2_000L })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val older = store.start("older-result", null, null, "same-ms-model", "chat_completions", false)
        val newer = store.start("newer-result", null, null, "same-ms-model", "chat_completions", false)
        older.configureCandidates("ordered", "hard", false, listOf(primary))
        newer.configureCandidates("ordered", "hard", false, listOf(primary))
        older.attemptStarted(primary, "chat_completions", null)
        newer.attemptStarted(primary, "chat_completions", null)

        older.attemptFinished(
            attemptRecord(1, primary, statusCode = 500, errorCode = "upstream_error", elapsedMs = 100, firstTokenMs = null),
            null,
        )
        older.finish(500, "upstream_error", null, 100, null, false)
        newer.attemptFinished(
            attemptRecord(1, primary, statusCode = 200, errorCode = null, elapsedMs = 100, firstTokenMs = null),
            Usage(0, 1, null, null, null, 1),
        )
        newer.finish(200, null, null, 100, Usage(0, 1, null, null, null, 1), false)

        val routeCandidate = store.snapshot().routes.single().candidates.single()
        assertEquals("success", routeCandidate.state)
        assertEquals(200, routeCandidate.lastStatusCode)
    }

    @Test
    fun `same millisecond eviction keeps the later completion`() {
        var now = 1_000L
        val store = RoutingLiveTraceStore(maxCompleted = 1, clock = { now })
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val first = store.start("evict-first", null, null, "evict-model", "chat_completions", false)
        val second = store.start("evict-second", null, null, "evict-model", "chat_completions", false)
        first.configureCandidates("ordered", "hard", false, listOf(primary))
        second.configureCandidates("ordered", "hard", false, listOf(primary))
        first.attemptStarted(primary, "chat_completions", null)
        second.attemptStarted(primary, "chat_completions", null)

        now = 2_000L
        second.attemptFinished(
            attemptRecord(1, primary, statusCode = 200, errorCode = null, elapsedMs = 100, firstTokenMs = null),
            Usage(0, 1, null, null, null, 1),
        )
        second.finish(200, null, null, 100, Usage(0, 1, null, null, null, 1), false)
        first.attemptFinished(
            attemptRecord(1, primary, statusCode = 200, errorCode = null, elapsedMs = 100, firstTokenMs = null),
            Usage(0, 1, null, null, null, 1),
        )
        first.finish(200, null, null, 100, Usage(0, 1, null, null, null, 1), false)

        assertEquals(listOf("evict-first"), store.snapshot().traces.map { it.requestId })
    }

    @Test
    fun `stream progress can record bytes without marking a search response as streaming`() {
        val store = RoutingLiveTraceStore()
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0)
        val handle = store.start("search-progress", null, null, "search-model", "responses", true)
        handle.configureCandidates("ordered", "hard", false, listOf(primary))
        handle.attemptStarted(primary, "chat_completions", null)

        handle.streamProgress(128, markStreaming = false)
        assertEquals("attempting", store.snapshot().traces.single().state)
        assertEquals(128L, store.snapshot().traces.single().bytesOut)

        Thread.sleep(550)
        handle.streamProgress(64)
        assertEquals("streaming", store.snapshot().traces.single().state)
        assertEquals(192L, store.snapshot().traces.single().bytesOut)
    }

    @Test
    fun `snapshot preserves configured candidate protocols during aggregation`() {
        val store = RoutingLiveTraceStore()
        val protocols = listOf(GatewayProtocol.RESPONSES, GatewayProtocol.CHAT_COMPLETIONS)
        val primary = candidate("channel-a", "渠道 A", "key-a", "主密钥", "upstream-a", 0, protocols)
        val handle = store.start("protocols", "caller", "Cindy", "protocol-model", "responses", false)
        handle.configureCandidates("ordered", "hard", false, listOf(primary))
        handle.attemptStarted(primary, GatewayProtocol.RESPONSES.value, null)

        val active = store.snapshot()
        assertEquals(protocols.map { it.value }, active.routes.single().candidates.single().protocols)
        handle.finish(200, null, null, 100, null, false)
        val completed = store.snapshot()
        assertEquals(protocols.map { it.value }, completed.routes.single().candidates.single().protocols)
    }

    private fun candidate(
        channelId: String,
        channelName: String,
        keyId: String,
        keyName: String,
        upstreamModel: String,
        position: Int,
        protocols: List<GatewayProtocol> = listOf(GatewayProtocol.CHAT_COMPLETIONS),
    ): RouteCandidate {
        val key = ChannelKeyRecord(
            id = keyId,
            channelId = channelId,
            name = keyName,
            credentialCiphertext = "cipher",
            credentialNonce = "nonce",
            credentialKeyVersion = 1,
            state = ChannelKeyState.ACTIVE,
            priority = 0,
            models = listOf(upstreamModel),
            createdAt = 0,
            updatedAt = 0,
        )
        val channel = ChannelRecord(
            id = channelId,
            name = channelName,
            baseUrl = "http://127.0.0.1:1",
            authType = "bearer",
            protocols = protocols,
            enabled = true,
            createdAt = 0,
            updatedAt = 0,
            modelMappings = listOf(ChannelModelRecord(upstreamModel = upstreamModel)),
            keys = listOf(key),
        )
        return RouteCandidate(channel, key, upstreamModel, position)
    }

    private fun attemptRecord(
        index: Int,
        candidate: RouteCandidate,
        statusCode: Int?,
        errorCode: String?,
        elapsedMs: Long,
        firstTokenMs: Long?,
        failoverFromIndex: Int? = null,
        failoverReason: String? = null,
    ) = UpstreamAttemptRecord(
        index = index,
        channelId = candidate.channel.id,
        channelName = candidate.channel.name,
        channelKeyId = candidate.credential.id,
        channelKeyName = candidate.credential.name,
        upstreamModel = candidate.upstreamModel,
        upstreamProtocol = GatewayProtocol.CHAT_COMPLETIONS,
        statusCode = statusCode,
        errorCode = errorCode,
        elapsedMs = elapsedMs,
        firstTokenMs = firstTokenMs,
        committed = statusCode in 200..299,
        retryable = errorCode != null,
        failoverFromIndex = failoverFromIndex,
        failoverReason = failoverReason,
    )
}
