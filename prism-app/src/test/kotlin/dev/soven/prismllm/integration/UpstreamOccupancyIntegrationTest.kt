package dev.soven.prismllm.integration

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Tag("integration")
@Tag("shard-1")
@Tag("channel")
class UpstreamOccupancyIntegrationTest : GatewayIntegrationTestBase() {
    /** 关闭网关后，Exposed 不能继续持有已绑定监控注册表的连接池。 */
    @Test
    fun closingGatewayUnregistersItsDatabase() {
        val database = app.databaseFactory.database
        TransactionManager.managerFor(database)
        app.close()
        assertFailsWith<IllegalStateException> { TransactionManager.managerFor(database) }
    }

    /** 管理台仅返回当前实例的数值快照，连接池计数由 Hikari 暴露。 */
    @Test
    fun readinessIsOnlyVisibleToAdministrators() = testApplication {
        application { app.install(this) }
        val url = "/admin/api/readiness"
        assertEquals(HttpStatusCode.Unauthorized, client.get(url).status)
        val (cookie, _) = client.loginAdmin()
        val status = client.get(url) { header(HttpHeaders.Cookie, cookie) }
        assertEquals("no-store", status.headers[HttpHeaders.CacheControl])
        assertEquals("READY", Json.parseToJsonElement(status.bodyAsText()).jsonObject.getValue("status").jsonPrimitive.content)
    }

    @Test
    fun runtimeStatusRequiresAdminAndDoesNotExposeStoragePaths() = testApplication {
        application { app.install(this) }
        val url = "/admin/api/runtime-status"
        assertEquals(HttpStatusCode.Unauthorized, client.get(url).status)
        val (cookie, _) = client.loginAdmin()
        val response = client.get(url) { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val status = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(app.config.databasePoolSize.toString(), status.getValue("maxConnections").jsonPrimitive.content)
        assertEquals("true", status.getValue("storageReady").jsonPrimitive.content)
        for (key in listOf("activeStreams", "pendingWrites", "unpersistedWrites", "oldestPendingMs")) {
            assertEquals("0", status.getValue(key).jsonPrimitive.content, key)
        }
        assertTrue(status.values.none { it.jsonPrimitive.isString })
        assertTrue(status.getValue("heapUsedBytes").jsonPrimitive.content.toLong() > 0)
        val metrics = app.metrics.scrape()
        assertTrue(metrics.contains("hikaricp_connections_active"))
        assertTrue(metrics.contains("gateway_durable_write_oldest_seconds 0.0"))
    }

    /** 首数据未到达时流式请求已经占用资源，结束后应立即归零。 */
    @Test
    fun activeStreamsIncludeTheWaitForFirstData() = runBlocking {
        exposeAsModel("live", createChannel("held", "concurrency-hold") to "m1")
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()
            val release = fake.holdChatRequests()
            val stream = async {
                client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"live","stream":true,"messages":[{"role":"user","content":"hello"}]}""")
                }.bodyAsText()
            }
            try {
                withTimeout(2_000) { while (fake.requests.isEmpty()) delay(5) }
                val status = client.get("/admin/api/runtime-status") { header(HttpHeaders.Cookie, cookie) }
                assertEquals("1", Json.parseToJsonElement(status.bodyAsText()).jsonObject.getValue("activeStreams").jsonPrimitive.content)
            } finally {
                release.complete(Unit)
            }
            assertTrue(stream.await().contains("[DONE]"))
            assertEquals(0, app.metrics.activeStreams.get())
        }
    }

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
