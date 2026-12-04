package dev.soven.prismllm.integration

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("integration")
@Tag("shard-1")
@Tag("channel")
class UpstreamOccupancyIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun aggregatesModelsIntoUniqueKeyAndChannelTotals() = runBlocking {
        val slots = listOf(
            app.upstreamOccupancy.begin("channel-a", "key-a", "model-z"),
            app.upstreamOccupancy.begin("channel-a", "key-a", "model-z"),
            app.upstreamOccupancy.begin("channel-a", "key-a", "model-b"),
            app.upstreamOccupancy.begin("channel-a", "key-b", "model-a"),
            app.upstreamOccupancy.begin("channel-b", "account-a", "model-a"),
        )
        val queueKey = createChannel("occupancy-queue", "ok").keys.single().copy(
            channelId = "channel-a",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, maxConcurrentRequests = 1),
        )
        val tickets = listOf("key-a", "key-c").map { keyId ->
            requireNotNull(app.channelKeyRateLimiter.enqueue(queueKey.copy(id = keyId)))
        }
        try {
            testApplication {
                application { app.install(this) }
                val (cookie, _) = client.loginAdmin()
                val response = client.get("/admin/api/occupancy") { header(HttpHeaders.Cookie, cookie) }
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                val channels = Json.parseToJsonElement(response.bodyAsText()).jsonObject["channels"]!!.jsonArray
                assertEquals(2, channels.size)
                val first = channels.first().jsonObject
                assertEquals("channel-a", first["channelId"]!!.jsonPrimitive.content)
                assertEquals("4", first["concurrentRequests"]!!.jsonPrimitive.content)
                assertEquals("2", first["waitingRequests"]!!.jsonPrimitive.content)
                val keys = first["keys"]!!.jsonArray
                assertEquals(3, keys.size)
                val firstKey = keys.first().jsonObject
                assertEquals("key-a", firstKey["keyId"]!!.jsonPrimitive.content)
                assertEquals("3", firstKey["concurrentRequests"]!!.jsonPrimitive.content)
                assertEquals("1", firstKey["waitingRequests"]!!.jsonPrimitive.content)
                val models = firstKey["models"]!!.jsonArray
                assertEquals(listOf("model-z", "model-b"), models.map { it.jsonObject["upstreamModel"]!!.jsonPrimitive.content })
                assertEquals(listOf("2", "1"), models.map { it.jsonObject["concurrentRequests"]!!.jsonPrimitive.content })
                assertEquals("1", keys[1].jsonObject["concurrentRequests"]!!.jsonPrimitive.content)
                val waitingKey = keys.last().jsonObject
                assertEquals("key-c", waitingKey["keyId"]!!.jsonPrimitive.content)
                assertEquals("0", waitingKey["concurrentRequests"]!!.jsonPrimitive.content)
                assertEquals("1", waitingKey["waitingRequests"]!!.jsonPrimitive.content)
                assertTrue(waitingKey["models"]!!.jsonArray.isEmpty())
                assertEquals("account-a", channels.last().jsonObject["keys"]!!.jsonArray.single().jsonObject["keyId"]!!.jsonPrimitive.content)
            }
        } finally {
            slots.forEach(app.upstreamOccupancy::end)
            tickets.forEach { app.channelKeyRateLimiter.removeFromQueue(it) }
        }
        assertTrue(app.upstreamOccupancy.snapshot().isEmpty())
        assertTrue(app.channelKeyRateLimiter.queueSnapshot().isEmpty())
    }
}
