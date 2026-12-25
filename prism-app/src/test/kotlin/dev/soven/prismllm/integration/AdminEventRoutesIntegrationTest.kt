package dev.soven.prismllm.integration

import io.ktor.client.request.get
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

@Tag("shard-2")
class AdminEventRoutesIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun eventsRequireAnAdminSession() = runBlocking {
        testApplication {
            application { app.install(this) }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/events").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/events") {
                header(HttpHeaders.Authorization, "Bearer not-an-admin-session")
            }.status)
        }
    }

    @Test
    fun eventsAreCommittedNotificationsAndOccupancySnapshotsAndStopOnLogout() = runBlocking {
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) { app.install(this) }.start(false)
        val port = server.engine.resolvedConnectors().first().port
        val admin = HttpClient(Java) {
            defaultRequest { url("http://127.0.0.1:$port") }
            install(ContentNegotiation) { json() }
        }
        try {
            val (cookie, csrf) = admin.loginAdmin()
            withTimeout(15_000) {
                admin.prepareGet("/admin/api/events") { header(HttpHeaders.Cookie, cookie) }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                    assertEquals("no", response.headers["X-Accel-Buffering"])
                    val stream = response.bodyAsChannel()
                    val baseline = app.adminEvents.providerVersion()
                    assertEquals("ready", stream.nextEvent { payload ->
                        assertEquals(baseline, payload.getValue("providerVersion").jsonPrimitive.content)
                    })
                    suspend fun checkSnapshots(version: String) {
                        for (path in listOf("channels", "model-prices", "model-default-prices")) {
                            val snapshot = admin.get("/admin/api/$path") { header(HttpHeaders.Cookie, cookie) }
                            assertEquals(HttpStatusCode.OK, snapshot.status)
                            assertEquals("no-store", snapshot.headers[HttpHeaders.CacheControl])
                            assertEquals(version, snapshot.headers["X-Prism-Provider-Version"])
                        }
                    }
                    checkSnapshots(baseline)
                    repeat(31) { assertTrue(app.adminEvents.tryConnect()) }
                    assertFalse(app.adminEvents.tryConnect())
                    repeat(31) { app.adminEvents.disconnect() }
                    assertEquals("occupancy", stream.nextEvent { payload ->
                        assertTrue(payload.getValue("channels").jsonArray.isEmpty())
                        assertTrue(payload.getValue("clientKeys").jsonArray.isEmpty())
                    })

                    app.requestLogWriter.submit(requestLog("admin-event-log", System.currentTimeMillis()))
                    assertEquals("request-logs", stream.nextEvent())
                    assertTrue(app.requestLogRepository.list(10).any { it.requestId == "admin-event-log" })

                    val routingTrace = app.routingLiveTraces.start(
                        requestId = "admin-event-routing",
                        clientKeyId = "event-caller",
                        clientKeyName = "事件调用方",
                        modelId = "event-model",
                        protocol = "chat_completions",
                        stream = false,
                    )
                    assertEquals("routing", stream.nextEvent())
                    routingTrace.finish(200, null, null, 20, null, false)
                    assertEquals("routing", stream.nextEvent())

                    val slot = app.upstreamOccupancy.begin("event-channel", "event-key", "event-model-a")
                    assertEquals("occupancy", stream.nextEvent { payload ->
                        val channel = payload.getValue("channels").jsonArray.single().jsonObject
                        assertEquals(1, channel.getValue("concurrentRequests").jsonPrimitive.int)
                        assertEquals(setOf("channelId", "concurrentRequests", "keys"), channel.keys)
                        val key = channel.getValue("keys").jsonArray.single().jsonObject
                        assertEquals(setOf("keyId", "concurrentRequests", "models"), key.keys)
                        val model = key.getValue("models").jsonArray.single().jsonObject
                        assertEquals("event-model-a", model.getValue("upstreamModel").jsonPrimitive.content)
                        assertEquals(1, model.getValue("concurrentRequests").jsonPrimitive.int)
                    })
                    app.upstreamOccupancy.end(slot)
                    val nextSlot = app.upstreamOccupancy.begin("event-channel", "event-key", "event-model-b")
                    // 采样线程可能在 end 与 begin 之间读到一次合法空快照：跳过它，直到出现模型 B。
                    var sawModelB = false
                    while (!sawModelB) {
                        assertEquals("occupancy", stream.nextEvent { payload ->
                            val channels = payload.getValue("channels").jsonArray
                            if (channels.isEmpty()) return@nextEvent
                            val channel = channels.single().jsonObject
                            assertEquals(1, channel.getValue("concurrentRequests").jsonPrimitive.int)
                            val key = channel.getValue("keys").jsonArray.single().jsonObject
                            val model = key.getValue("models").jsonArray.single().jsonObject
                            assertEquals("event-model-b", model.getValue("upstreamModel").jsonPrimitive.content)
                            sawModelB = true
                        })
                    }
                    app.upstreamOccupancy.end(nextSlot)
                    assertEquals("occupancy", stream.nextEvent { payload ->
                        assertTrue(payload.getValue("channels").jsonArray.isEmpty())
                        assertTrue(payload.getValue("clientKeys").jsonArray.isEmpty())
                    })

                    app.adminEvents.providersChanged()
                    assertEquals("providers", stream.nextEvent())
                    val current = app.adminEvents.providerVersion()
                    assertNotEquals(baseline, current)
                    checkSnapshots(current)

                    assertEquals(HttpStatusCode.NoContent, admin.post("/admin/api/logout") {
                        header(HttpHeaders.Cookie, cookie)
                        header("X-CSRF-Token", csrf)
                    }.status)
                    assertEquals("session-expired", stream.nextEvent())
                }
            }
        } finally {
            admin.close()
            server.stop(0, 1_000)
        }
    }

    private suspend fun ByteReadChannel.nextEvent(onPayload: (JsonObject) -> Unit = {}): String {
        var event: String? = null
        var payload = JsonObject(emptyMap())
        while (true) {
            val line = readUTF8Line()
            assertNotNull(line, "event stream ended before the expected event")
            if (line.startsWith("event: ")) event = line.removePrefix("event: ")
            if (line.startsWith("data: ")) payload = Json.parseToJsonElement(line.removePrefix("data: ")).jsonObject
            if (line.isEmpty() && event != null && event != "heartbeat") {
                onPayload(payload)
                return event
            }
            if (line.isEmpty()) event = null
        }
    }
}
