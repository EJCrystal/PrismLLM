package dev.soven.prismllm.channel.domain.key

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelKeyRateLimiterTest {
    @Test
    fun `unconfigured and disabled policies do not limit requests`() = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val unlimited = key("unlimited")
        val disabled = key(
            "disabled",
            ChannelKeyRateLimitPolicy(enabled = false, requestsPerMinute = 1, maxConcurrentRequests = 1),
        )

        repeat(5) {
            val decision = limiter.acquire(unlimited)
            assertIs<ChannelKeyRateLimitDecision.Allowed>(decision)
            assertNull(decision.lease)
        }
        repeat(5) {
            val decision = limiter.acquire(disabled)
            assertIs<ChannelKeyRateLimitDecision.Allowed>(decision)
            assertNull(decision.lease)
        }
    }

    @Test
    fun `RPM budget is shared across all models on one channel key`(): Unit = runBlocking {
        var now = 0L
        val limiter = ChannelKeyRateLimiter(nowNanos = { now })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 2)
        val firstModel = key("shared", policy, models = listOf("m1"))
        val secondModel = key("shared", policy, models = listOf("m2"))

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(firstModel))
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(secondModel))
        val denied = assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(firstModel))
        assertEquals(ChannelKeyRateLimitReason.REQUESTS_PER_MINUTE, denied.reason)
        assertTrue(denied.retryAfterMs > 0)

        now = 30_000_000_000L
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(secondModel))
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(firstModel))
    }

    @Test
    fun `RPM counters are independent by channel and key id`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1)
        val first = key("key-a", policy, channelId = "channel-a")
        val sameKeyOtherChannel = key("key-a", policy, channelId = "channel-b")
        val otherKeySameChannel = key("key-b", policy, channelId = "channel-a")

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(first))
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(first))
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(sameKeyOtherChannel))
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(otherKeySameChannel))
    }

    @Test
    fun `state keys cannot collide when ids contain delimiters`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1)
        val first = key("c", policy, channelId = "a:b")
        val second = key("b:c", policy, channelId = "a")

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(first))
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(second))
    }

    @Test
    fun `concurrency lease blocks then releases capacity`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val limited = key(
            "concurrent",
            ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1),
        )

        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease
        assertTrue(lease?.holdsConcurrency == true)
        val denied = assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))
        assertEquals(ChannelKeyRateLimitReason.CONCURRENCY, denied.reason)

        limiter.release(lease)
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))
    }

    @Test
    fun `release frees concurrency after coroutine cancellation`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val limited = key(
            "cancelled",
            ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1),
        )
        val started = CompletableDeferred<Unit>()
        val job = launch {
            val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                limiter.release(lease)
            }
        }

        started.await()
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))
        job.cancelAndJoin()
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))
    }

    @Test
    fun `policy update resets RPM while preserving active concurrency`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val original = key(
            "updated",
            ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1, maxConcurrentRequests = 2),
        )
        val originalLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(original)).lease
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(original))

        val updatedPolicy = ChannelKeyRateLimitPolicy(
            enabled = true,
            requestsPerMinute = 2,
            maxConcurrentRequests = 1,
        )
        limiter.updatePolicy(original.channelId, original.id, updatedPolicy)

        val updated = original.copy(rateLimit = updatedPolicy)
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(updated))
        limiter.release(originalLease)
        val updatedLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(updated)).lease
        limiter.release(updatedLease)
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(updated))
    }

    @Test
    fun `stale request snapshots cannot overwrite the authoritative policy`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val original = key(
            "stale-policy",
            ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1),
        )
        val updatedPolicy = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 2)

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(original))
        limiter.updatePolicy(original.channelId, original.id, updatedPolicy)

        // 在途请求仍携带旧快照，但已应用的新规则不能被它回滚。
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(original))
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(original.copy(rateLimit = updatedPolicy)))
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(original))
    }

    @Test
    fun `stale request snapshot cannot re-enable a disabled policy`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val original = key(
            "disabled-stale-policy",
            ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1),
        )

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(original))
        limiter.updatePolicy(original.channelId, original.id, original.rateLimit.copy(enabled = false))

        // 旧请求仍携带启用状态的快照，不能覆盖管理端刚保存的禁用策略。
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(original))
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(original))
    }

    @Test
    fun `reapplying the same policy does not refill RPM tokens`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1)
        val limited = key("idempotent-update", policy)

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))

        limiter.updatePolicy(limited.channelId, limited.id, policy)
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))
    }

    @Test
    fun `disabling and re-enabling a policy preserves an in-flight concurrency lease`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1)
        val limited = key("disable-with-active-lease", policy)
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease

        limiter.updatePolicy(limited.channelId, limited.id, policy.copy(enabled = false))
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))

        limiter.updatePolicy(limited.channelId, limited.id, policy)
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))

        limiter.release(lease)
        val reacquired = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease
        limiter.release(reacquired)
    }

    @Test
    fun `re-enabling an RPM policy starts with a fresh token bucket`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1)
        val limited = key("rpm-disable-reenable", policy)

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))
        limiter.updatePolicy(limited.channelId, limited.id, policy.copy(enabled = false))
        limiter.updatePolicy(limited.channelId, limited.id, policy)

        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))
    }

    @Test
    fun `waiting queues hold at most twenty requests independently by channel and key`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter()
        val policy = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 3)
        val keys = listOf(
            key("first", policy),
            key("second", policy),
            key("first", policy, channelId = "other-channel"),
        )

        keys.forEach { limited ->
            repeat(20) { assertNotNull(limiter.enqueue(limited)) }
            assertNull(limiter.enqueue(limited))
        }
        assertEquals(3, limiter.queueSnapshot().size)
        assertTrue(limiter.queueSnapshot().all { it.waitingRequests == 20 })
        assertNull(limiter.enqueue(key("unlimited")))
        assertNull(limiter.enqueue(key("rpm-only", ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1))))
        assertEquals(20, ChannelKeyRateLimiter.MAX_WAITING_REQUESTS)
        assertEquals(60_000L, ChannelKeyRateLimiter.MAX_QUEUE_WAIT_MS)
    }

    @Test
    fun `queued requests are admitted FIFO without new requests stealing released capacity`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter()
        val limited = key("fifo", ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 3))
        val leases = List(3) { assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease }
        val first = assertNotNull(limiter.enqueue(limited))
        val second = assertNotNull(limiter.enqueue(limited))

        limiter.release(leases.first())
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited, second))
        val firstLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited, first)).lease
        assertEquals(1, limiter.queueSnapshot().single().waitingRequests)
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited, second))
        limiter.release(firstLease)
        val secondLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited, second)).lease
        assertTrue(limiter.queueSnapshot().isEmpty())
        limiter.release(secondLease)
        leases.drop(1).forEach { limiter.release(it) }
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))
    }

    @Test
    fun `a queued request wakes when another eligible key frees capacity without being counted twice`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter()
        val policy = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1)
        val primary = key("primary", policy)
        val backup = key("backup", policy, channelId = "backup-channel")
        val primaryLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(primary)).lease
        val backupLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(backup)).lease
        val ticket = assertNotNull(limiter.enqueue(primary))
        val revision = ticket.revision

        limiter.release(backupLease)
        assertTrue(ticket.awaitChange(revision, 1_000))
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(backup, ticket)).lease
        assertEquals(backup.id, lease?.keyId)
        assertTrue(limiter.queueSnapshot().isEmpty())
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(primary))
        limiter.release(lease)
        limiter.release(primaryLease)
    }

    @Test
    fun `timeout and cancellation remove waiting requests without consuming capacity`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter()
        val limited = key("cancel-wait", ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1))
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease
        val timedOut = assertNotNull(limiter.enqueue(limited))
        try {
            assertFalse(timedOut.awaitChange(timedOut.revision, 20))
        } finally {
            limiter.removeFromQueue(timedOut)
        }
        assertTrue(limiter.queueSnapshot().isEmpty())

        val enqueued = CompletableDeferred<Unit>()
        val waiting = launch {
            val ticket = assertNotNull(limiter.enqueue(limited))
            try {
                enqueued.complete(Unit)
                ticket.awaitChange(ticket.revision, ChannelKeyRateLimiter.MAX_QUEUE_WAIT_MS)
            } finally {
                limiter.removeFromQueue(ticket)
            }
        }
        enqueued.await()
        waiting.cancelAndJoin()
        assertTrue(limiter.queueSnapshot().isEmpty())
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))
        limiter.release(lease)
        assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited))
    }

    @Test
    fun `waiting requests observe policy updates and deleted keys without bypassing limits`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1)
        val limited = key("policy-wait", policy)
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease
        val ticket = assertNotNull(limiter.enqueue(limited))
        val revision = ticket.revision
        limiter.updatePolicy(limited.channelId, limited.id, policy.copy(maxConcurrentRequests = 2))
        assertTrue(ticket.awaitChange(revision, 1_000))
        val queuedLease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited, ticket)).lease
        assertTrue(limiter.queueSnapshot().isEmpty())
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))

        val deleted = assertNotNull(limiter.enqueue(limited))
        val deleteRevision = deleted.revision
        limiter.clearKey(limited.channelId, limited.id)
        assertTrue(deleted.awaitChange(deleteRevision, 1_000))
        assertFalse(limiter.isQueued(deleted))
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited, deleted))
        assertNull(limiter.enqueue(limited))
        limiter.removeFromQueue(deleted)
        limiter.release(lease)
        limiter.release(queuedLease)
        assertTrue(limiter.queueSnapshot().isEmpty())
    }

    @Test
    fun `a queued request still checks RPM and a disabled policy drains the queue`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1, maxConcurrentRequests = 1)
        val limited = key("rpm-wait", policy)
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease
        val ticket = assertNotNull(limiter.enqueue(limited))
        limiter.release(lease)
        val denied = assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited, ticket))
        assertEquals(ChannelKeyRateLimitReason.REQUESTS_PER_MINUTE, denied.reason)
        limiter.updatePolicy(limited.channelId, limited.id, policy.copy(enabled = false))
        assertNull(assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited, ticket)).lease)
        assertTrue(limiter.queueSnapshot().isEmpty())
    }

    @Test
    fun `clear key preserves active concurrency leases until they are released`(): Unit = runBlocking {
        val limiter = ChannelKeyRateLimiter(nowNanos = { 0L })
        val policy = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1)
        val limited = key("deleted-with-active-lease", policy)
        val lease = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease

        limiter.clearKey(limited.channelId, limited.id)
        limiter.updatePolicy(limited.channelId, limited.id, policy)
        assertIs<ChannelKeyRateLimitDecision.Denied>(limiter.acquire(limited))

        limiter.release(lease)
        val reacquired = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(limited)).lease
        limiter.release(reacquired)
    }
}

private fun key(
    id: String,
    rateLimit: ChannelKeyRateLimitPolicy = ChannelKeyRateLimitPolicy(),
    channelId: String = "channel-a",
    models: List<String> = listOf("m1"),
) = ChannelKeyRecord(
    id = id,
    channelId = channelId,
    name = id,
    credentialCiphertext = "ciphertext",
    credentialNonce = "nonce",
    credentialKeyVersion = 1,
    state = ChannelKeyState.ACTIVE,
    priority = 1,
    models = models,
    rateLimit = rateLimit,
    createdAt = 0,
    updatedAt = 0,
)
