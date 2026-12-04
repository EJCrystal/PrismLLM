package dev.soven.prismllm.integration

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
        try {
            testApplication {
                application { app.install(this) }
                val (cookie, _) = client.loginAdmin()
                val response = client.get("/admin/api/occupancy") { header(HttpHeaders.Cookie, cookie) }
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                val channels = Json.parseToJsonElement(response.bodyAsText()).jsonObject["channels"]!!.jsonArray
                assertEquals(2, channels.size)
                channels.forEach { channel ->
                    assertEquals(setOf("channelId", "concurrentRequests", "keys"), channel.jsonObject.keys)
                    channel.jsonObject["keys"]!!.jsonArray.forEach { key ->
                        assertEquals(setOf("keyId", "concurrentRequests", "models"), key.jsonObject.keys)
                    }
                }
                val first = channels.first().jsonObject
                assertEquals("channel-a", first["channelId"]!!.jsonPrimitive.content)
                assertEquals("4", first["concurrentRequests"]!!.jsonPrimitive.content)
                val keys = first["keys"]!!.jsonArray
                assertEquals(2, keys.size)
                val firstKey = keys.first().jsonObject
                assertEquals("key-a", firstKey["keyId"]!!.jsonPrimitive.content)
                assertEquals("3", firstKey["concurrentRequests"]!!.jsonPrimitive.content)
                val models = firstKey["models"]!!.jsonArray
                assertEquals(listOf("model-z", "model-b"), models.map { it.jsonObject["upstreamModel"]!!.jsonPrimitive.content })
                assertEquals(listOf("2", "1"), models.map { it.jsonObject["concurrentRequests"]!!.jsonPrimitive.content })
                assertEquals("1", keys[1].jsonObject["concurrentRequests"]!!.jsonPrimitive.content)
                assertEquals("account-a", channels.last().jsonObject["keys"]!!.jsonArray.single().jsonObject["keyId"]!!.jsonPrimitive.content)
            }
        } finally {
            slots.forEach(app.upstreamOccupancy::end)
        }
        assertTrue(app.upstreamOccupancy.snapshot().isEmpty())
    }
}
