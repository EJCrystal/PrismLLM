package dev.soven.prismllm.api

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

@Tag("component")
class HealthRoutesTest {
    @Test
    fun `shutdown during a database probe takes precedence over either result`() {
        for (pingResult in listOf(true, false)) {
            testApplication {
                val app = mockk<GatewayApplication>(relaxed = true)
                var shuttingDown = false
                every { app.shuttingDown } answers { shuttingDown }
                every { app.durableWriteOutbox.storageReady } returns true
                coEvery { app.databaseFactory.ping() } coAnswers {
                    shuttingDown = true
                    pingResult
                }
                routing { healthRoutes(app) }

                val response = client.get("/health/ready")
                assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
                assertEquals("shutting down", response.bodyAsText())
                verify(exactly = 1) { app.metrics.databaseReady(false) }
            }
        }
    }
}
