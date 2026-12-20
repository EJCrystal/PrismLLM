package dev.soven.prismllm.integration

import dev.soven.prismllm.shared.domain.FailureStage
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseBodyReadyForSend
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("integration")
@Tag("shard-2")
class ClientDisconnectIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun `closed response channel is persisted as client disconnect`() = runBlocking {
        val channel = createChannel("closed-client-channel", "ok")
        exposeAsModel(MODEL, channel to UPSTREAM_MODEL)
        val key = createClientKey()
        val requestId = UUID.randomUUID().toString()
        val failNextWrite = AtomicBoolean(true)

        testApplication {
            application {
                app.install(this)
                install(createApplicationPlugin("closed-response-channel") {
                    on(ResponseBodyReadyForSend) { _, _ ->
                        if (failNextWrite.compareAndSet(true, false)) {
                            throw ClosedByteChannelException()
                        }
                    }
                })
            }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("X-Request-Id", requestId)
                contentType(ContentType.Application.Json)
                setBody("""{"model":"$MODEL","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            val body = response.bodyAsText()
            assertEquals(499, response.status.value, body)
            assertTrue(body.contains("client_disconnect"), body)

            val log = awaitRequestLog()
            assertEquals(requestId, log.requestId)
            assertEquals(499, log.statusCode)
            assertEquals("client_disconnect", log.errorCode)
            assertEquals(FailureStage.CLIENT, log.failureStage)
        }
    }

    private companion object {
        const val MODEL = "closed-client-chat"
        const val UPSTREAM_MODEL = "gpt-4o-mini"
    }
}
