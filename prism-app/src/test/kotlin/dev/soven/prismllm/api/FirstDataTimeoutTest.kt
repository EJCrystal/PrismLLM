package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.preparePost
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
                client.preparePost("https://example.test").executeStream(100) { response, stopTimer ->
                    assertEquals("invalid", response.bodyAsText())
                    stopTimer()
                    delay(300)
                    throw GatewayError(response.status, "bad_request", "invalid")
                }
            }
            assertEquals(HttpStatusCode.BadRequest, error.status)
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
