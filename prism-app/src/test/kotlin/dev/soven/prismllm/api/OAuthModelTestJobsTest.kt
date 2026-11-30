package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
@OptIn(ExperimentalCoroutinesApi::class)
class OAuthModelTestJobsTest {
    private val request = ChannelModelTestRequest("model", "gemini", prompt = "hello")
    private fun result() = ChannelModelTestResponse(true, "model", "gemini", latencyMs = 50, prompt = "hello", responseText = "OK")

    @Test
    fun returnsBeforeCompletionAndReplaysWithoutAnotherExecution() = runTest {
        val jobs = OAuthModelTestJobs(backgroundScope)
        val release = CompletableDeferred<Unit>()
        var executions = 0
        val execute: suspend () -> ChannelModelTestResponse = { executions++; release.await(); result() }
        val accepted = jobs.start("owner", "account", "job", request, execute)
        assertEquals("running", accepted.status)
        runCurrent()
        assertEquals("running", jobs.start("owner", "account", "job", request, execute).status)
        assertEquals(1, executions)
        release.complete(Unit)
        runCurrent()
        val completed = jobs.find("owner", "account", "job")!!
        assertEquals("completed", completed.status)
        assertEquals("OK", completed.result?.responseText)
        assertEquals(completed, jobs.start("owner", "account", "job", request, execute))
        runCurrent()
        assertEquals(1, executions)
        jobs.close()
    }

    @Test
    fun resultsAreScopedAndConflictingIdsCannotStartWork() = runTest {
        val jobs = OAuthModelTestJobs(backgroundScope)
        jobs.start("owner", "account", "job", request) { result() }
        assertNull(jobs.find("other", "account", "job"))
        assertNull(jobs.find("owner", "other", "job"))
        for ((owner, account, input) in listOf(
            Triple("other", "account", request),
            Triple("owner", "other", request),
            Triple("owner", "account", request.copy(prompt = "changed")),
        )) {
            val failure = assertFailsWith<GatewayError> {
                jobs.start(owner, account, "job", input) { error("must not execute") }
            }
            assertEquals("model_test_id_conflict", failure.code)
        }
        jobs.close()
    }

    @Test
    fun capacityIsBoundedAndRunningJobsNeverExpire() = runTest {
        var clock = 0L
        val jobs = OAuthModelTestJobs(backgroundScope, now = { clock }, retentionMs = 100, capacity = 1)
        val release = CompletableDeferred<Unit>()
        jobs.start("owner", "account", "first", request) { release.await(); result() }
        runCurrent()
        clock = 1_000
        assertEquals("running", jobs.find("owner", "account", "first")?.status)
        assertEquals("model_test_capacity", assertFailsWith<GatewayError> {
            jobs.start("owner", "account", "second", request) { result() }
        }.code)
        release.complete(Unit)
        runCurrent()
        clock += 100
        assertNull(jobs.find("owner", "account", "first"))
        assertEquals("running", jobs.start("owner", "account", "second", request) { result() }.status)
        jobs.close()
    }

    @Test
    fun failureIsQueryableWithoutExposingExceptionContents() = runTest {
        val jobs = OAuthModelTestJobs(backgroundScope)
        jobs.start("owner", "account", "job", request) { error("private credential") }
        runCurrent()
        val failed = jobs.find("owner", "account", "job")!!
        assertEquals("failed", failed.status)
        assertTrue(failed.errorMessage!!.contains("请勿自动重试"))
        assertTrue(!failed.errorMessage.contains("private credential"))
        jobs.close()
    }

    @Test
    fun shutdownWaitsForOwnedWorkToBeCancelledAndRejectsNewJobs() = runTest {
        val jobs = OAuthModelTestJobs(backgroundScope)
        val cancelled = CompletableDeferred<Unit>()
        jobs.start("owner", "account", "job", request) {
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        runCurrent()
        jobs.close()
        assertTrue(cancelled.isCompleted)
        assertEquals("failed", jobs.find("owner", "account", "job")?.status)
        assertEquals("model_test_stopping", assertFailsWith<GatewayError> {
            jobs.start("owner", "account", "another", request) { result() }
        }.code)
    }
}
