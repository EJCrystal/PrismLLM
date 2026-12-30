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
    fun `storage readiness is sampled once after the database probe`() = testApplication {
        val app = mockk<GatewayApplication>(relaxed = true)
        var storage = false
        every { app.shuttingDown } returns false
        every { app.durableWriteOutbox.storageReady } answers { storage }
        coEvery { app.databaseFactory.ping() } coAnswers {
            storage = !storage
            true
        }
        routing { healthRoutes(app) }
        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)
        val response = client.get("/health/ready")
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertEquals("durable storage unavailable", response.bodyAsText())
        verify(exactly = 2) { app.durableWriteOutbox.storageReady }
        verify(exactly = 2) { app.metrics.databaseReady(true) }
    }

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
