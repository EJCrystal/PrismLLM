package dev.soven.prismllm.integration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.AppenderBase
import dev.soven.prismllm.shared.domain.FailureStage
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseBodyReadyForSend
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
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

    @Test
    fun `streaming disconnect after commit stays 499 client_disconnect without error log`() = runBlocking {
        val upstream = embeddedServer(Netty, configure = {
            connector {
                host = "127.0.0.1"
                port = 0
            }
            connectionGroupSize = 1
            workerGroupSize = 1
            callGroupSize = 2
            enableHttp2 = false
        }) {
            routing {
                post("/v1/chat/completions") {
                    streamSlowChatCompletion(call)
                }
            }
        }.start(false)
        val gateway = embeddedServer(Netty, configure = {
            connector {
                host = "127.0.0.1"
                port = 0
            }
            connectionGroupSize = 1
            workerGroupSize = 1
            callGroupSize = 2
            enableHttp2 = false
        }) { app.install(this) }.start(false)
        val events = ConcurrentLinkedQueue<ILoggingEvent>()
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        val appender = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                event.prepareForDeferredProcessing()
                events.add(event)
            }
        }.apply { context = rootLogger.loggerContext; start() }
        rootLogger.addAppender(appender)
        try {
            val upstreamPort = upstream.engine.resolvedConnectors().single().port
            val channel = createChannelWithBaseUrl(
                "stream-disconnect-channel",
                "http://127.0.0.1:$upstreamPort/v1",
            )
            exposeAsModel(MODEL, channel to UPSTREAM_MODEL)
            val key = createClientKey()
            val requestId = UUID.randomUUID().toString()
            val port = gateway.engine.resolvedConnectors().single().port
            val body = """{"model":"$MODEL","stream":true,"messages":[{"role":"user","content":"hi"}]}"""
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val request = listOf(
                "POST /v1/chat/completions HTTP/1.1",
                "Host: 127.0.0.1:$port",
                "Authorization: Bearer $key",
                "X-Request-Id: $requestId",
                "Content-Type: application/json",
                "Content-Length: " + bodyBytes.size,
                "Connection: close",
                "",
                body,
            ).joinToString("\r\n")
            Socket().use { socket ->
                socket.soTimeout = 5_000
                socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
                socket.getOutputStream().write(request.toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                val buffer = ByteArray(1024)
                val read = socket.getInputStream().read(buffer)
                assertTrue(read > 0, "gateway did not start streaming")
                socket.setSoLinger(true, 0)
            }

            val log = awaitRequestLog(timeoutMs = 5_000)
            assertEquals(requestId, log.requestId)
            assertEquals(499, log.statusCode)
            assertEquals("client_disconnect", log.errorCode)
            assertEquals(FailureStage.CLIENT, log.failureStage)
            val errorEvents = events.filter { event ->
                event.level == Level.ERROR && (
                    event.formattedMessage.contains("/v1/chat/completions") ||
                        (event.throwableProxy?.let(ThrowableProxyUtil::asString)?.contains("客户端连接中断") == true)
                    )
            }
            assertTrue(
                errorEvents.isEmpty(),
                errorEvents.joinToString("\n") { event ->
                    event.formattedMessage + (event.throwableProxy?.let(ThrowableProxyUtil::asString) ?: "")
                },
            )
        } finally {
            rootLogger.detachAppender(appender)
            appender.stop()
            gateway.stop(0, 1_000)
            upstream.stop(0, 1_000)
        }
    }

    private suspend fun streamSlowChatCompletion(call: ApplicationCall) {
        call.respondBytesWriter(ContentType.Text.EventStream) {
            repeat(40) { index ->
                writeFully(
                    ("""data: {"id":"slow","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"chunk$index"},"finish_reason":null}]}""" + "\n\n").toByteArray(Charsets.UTF_8),
                )
                flush()
                delay(50)
            }
            writeFully(("data: [DONE]" + "\n\n").toByteArray(Charsets.UTF_8))
            flush()
        }
    }

    private companion object {
        const val MODEL = "closed-client-chat"
        const val UPSTREAM_MODEL = "gpt-4o-mini"
    }
}
