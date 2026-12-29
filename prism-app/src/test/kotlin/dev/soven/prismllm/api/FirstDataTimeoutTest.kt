package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.preparePost
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class FirstDataTimeoutTest {
    @Test
    fun processingAFastErrorCanOutlastTheFirstDataDeadline() = runTest {
        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { respond("invalid", HttpStatusCode.BadRequest) }
            }
        }
        client.use {
            val error = assertFailsWith<GatewayError> {
                client.preparePost("https://example.test").executeStream(100) { response, firstDataReady ->
                    assertEquals("invalid", response.bodyAsText())
                    firstDataReady()
                    delay(300)
                    throw GatewayError(response.status, "bad_request", "invalid")
                }
            }
            assertEquals(HttpStatusCode.BadRequest, error.status)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun connectionFailureBeforeHeadersReturnsImmediatelyAndNextStreamCanOutlastTheDeadline() = runTest {
        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { throw IOException("connection failed") }
                addHandler { respond("ok") }
            }
        }
        client.use {
            val request = client.preparePost("https://example.test")
            assertFailsWith<IOException> {
                request.executeStream(100) { _, _ -> error("unexpected response") }
            }
            assertEquals(0L, testScheduler.currentTime)
            request.executeStream(100) { response, firstDataReady ->
                firstDataReady()
                delay(300)
                assertEquals("ok", response.bodyAsText())
            }
        }
    }

    @Test
    fun timeoutCancelsTheStreamBeforeItCanCommitAndWaitsForCleanup() = runTest {
        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { respond("late") }
            }
        }
        var committed = false
        var cleanedUp = false
        client.use {
            val failure = assertFailsWith<GatewayError> {
                client.preparePost("https://example.test").executeStream(100) { _, firstDataReady ->
                    try {
                        delay(101)
                        firstDataReady()
                        committed = true
                    } finally {
                        cleanedUp = true
                    }
                }
            }
            assertEquals("upstream_timeout", failure.code)
            assertTrue(failure.retryable)
            assertTrue(cleanedUp)
            assertFalse(committed)
        }
    }

    @Test
    fun earlyReadFailureAndParentCancellationDoNotBecomeFirstDataTimeouts() = runTest {
        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { respond("") }
            }
        }
        client.use {
            val request = client.preparePost("https://example.test")
            val early = assertFailsWith<GatewayError> {
                request.executeStream(100) { _, _ -> throw GatewayError(HttpStatusCode.BadGateway, "empty", "empty") }
            }
            assertEquals("empty", early.code)
            assertNull(withTimeoutOrNull(10) { request.executeStream(100) { _, _ -> awaitCancellation() } })
            val timeout = assertFailsWith<GatewayError> {
                request.executeStream(100) { _, _ -> awaitCancellation() }
            }
            assertEquals("upstream_timeout", timeout.code)
            assertTrue(timeout.retryable)
        }
    }
}
