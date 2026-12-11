package dev.soven.prismllm.proxy

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitDecision
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitLease
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimiter
import dev.soven.prismllm.resilience.CandidateCooldown
import dev.soven.prismllm.resilience.CooldownPolicy
import dev.soven.prismllm.resilience.FailureKind
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Tag("unit")
class CandidateAttemptResourcesTest {
    @Test
    fun `cancel during channel lease delivery registers then releases without entering attempt`() = runTest {
        var clock = 1L
        val cooldown = CandidateCooldown(CooldownPolicy(transientBaseMs = 1), nowMs = { clock })
        val seed = assertNotNull(cooldown.acquire("channel", "key", "model"))
        cooldown.recordFailure(seed, FailureKind.TRANSPORT)
        clock = 2
        val limiter = ChannelKeyRateLimiter()
        val key = channelKey()
        val acquired = CompletableDeferred<Unit>()
        val deliver = CompletableDeferred<Unit>()
        var enteredAttempt = false
        val job = launch {
            CandidateAttemptResources(
                releaseCooldown = cooldown::release,
                releaseRateLimit = limiter::release,
                releaseProbe = {},
                onReleaseFailure = { _, cause -> throw AssertionError("unexpected release failure", cause) },
            ).use { resources ->
                assertNotNull(resources.acquireCooldown { cooldown.acquire("channel", "key", "model") })
                resources.acquireRateLimit {
                    limiter.acquire(key).also {
                        acquired.complete(Unit)
                        deliver.await()
                    }
                }
                enteredAttempt = true
            }
        }
        acquired.await()
        job.cancel()
        deliver.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(false, enteredAttempt)
        val next = assertIs<ChannelKeyRateLimitDecision.Allowed>(limiter.acquire(key))
        limiter.release(next.lease)
        cooldown.release(assertNotNull(cooldown.acquire("channel", "key", "model")))
    }


    @Test
    fun `admission exception and failing diagnostics preserve cause and release all held resources once`() = runTest {
        val cause = IllegalStateException("upstream attempt failed")
        val releases = mutableListOf<String>()
        val cooldown = CandidateCooldown(CooldownPolicy())
        val resources = CandidateAttemptResources(
            releaseCooldown = { cooldown.release(it); releases += "cooldown" },
            releaseRateLimit = { releases += "channel"; error("release diagnostic failure") },
            releaseProbe = {},
            onReleaseFailure = { _, _ -> error("alarm failure") },
        )
        val observed = assertFailsWith<IllegalStateException> {
            resources.use {
                it.acquireCooldown { cooldown.acquire("channel", "key", "model") }
                it.acquireRateLimit {
                    ChannelKeyRateLimitDecision.Allowed(ChannelKeyRateLimitLease("channel", "key", true))
                }
                throw cause
            }
        }
        assertEquals(cause.message, observed.message)
        // Coroutine stacktrace recovery may copy the exception but retains its original cause.
        assertSame(cause, observed.cause ?: observed)
        assertEquals(listOf("channel", "cooldown"), releases)
    }

    @Test
    fun `upstream attempt remains cancellable and settled cooldown is not released twice`() = runTest {
        val cooldown = CandidateCooldown(CooldownPolicy())
        var cooldownReleases = 0
        var channelReleases = 0
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            CandidateAttemptResources(
                releaseCooldown = { cooldownReleases += 1 },
                releaseRateLimit = { channelReleases += 1 },
                releaseProbe = {},
                onReleaseFailure = { _, _ -> },
            ).use { resources ->
                resources.acquireCooldown { cooldown.acquire("channel", "key", "model") }
                resources.acquireRateLimit {
                    ChannelKeyRateLimitDecision.Allowed(ChannelKeyRateLimitLease("channel", "key", true))
                }
                assertTrue(currentCoroutineContext()[Job]?.isActive == true)
                resources.recordCooldown { cooldown.recordSuccess(it) }
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        job.cancel()
        job.join()
        assertEquals(0, cooldownReleases)
        assertEquals(1, channelReleases)
    }

    private fun channelKey() = ChannelKeyRecord(
        id = "key", channelId = "channel", name = "key",
        credentialCiphertext = "ciphertext", credentialNonce = "nonce", credentialKeyVersion = 1,
        state = ChannelKeyState.ACTIVE, priority = 0,
        rateLimit = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1),
        createdAt = 0, updatedAt = 0,
    )

}
