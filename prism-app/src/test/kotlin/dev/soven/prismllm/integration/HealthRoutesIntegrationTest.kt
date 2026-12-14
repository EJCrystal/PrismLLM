package dev.soven.prismllm.integration

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("shard-4")
class HealthRoutesIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun `health stays responsive while a business call blocks with one Netty call thread`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val server = embeddedServer(Netty, configure = {
            connector { host = "127.0.0.1"; port = 0 }
            connectionGroupSize = 1
            workerGroupSize = 1
            callGroupSize = 1
            enableHttp2 = false
        }) {
            app.install(this)
            routing {
                get("/test/blocking-database-call") {
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    call.respondText("released")
                }
            }
        }
        val client = HttpClient(CIO)
        try {
            server.start(wait = false)
            val base = "http://127.0.0.1:" + server.engine.resolvedConnectors().single().port
            val blocked = async { client.get("$base/test/blocking-database-call") }
            withTimeout(2_000) { entered.await() }
            withTimeout(1_500) {
                assertEquals(HttpStatusCode.OK, client.get("$base/health/live").status)
                assertEquals(HttpStatusCode.OK, client.get("$base/health/ready").status)
            }
            assertEquals(1L, release.count)
            release.countDown()
            assertEquals("released", blocked.await().bodyAsText())
            app.beginShutdown()
            val notReady = withTimeout(1_000) { client.get("$base/health/ready") }
            assertEquals(HttpStatusCode.ServiceUnavailable, notReady.status)
            assertTrue(notReady.bodyAsText().contains("shutting down"))
        } finally {
            release.countDown()
            client.close()
            server.stop(0, 1_000)
        }
    }
}
