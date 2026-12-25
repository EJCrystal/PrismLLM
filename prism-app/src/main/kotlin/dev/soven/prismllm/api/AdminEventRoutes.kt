package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.serviceUnavailable
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException

private val adminEventJson = Json { encodeDefaults = true }

internal suspend fun GatewayApplication.occupancySnapshot(): OccupancyResponse {
    val active = upstreamOccupancy.snapshot().entries.groupBy { it.key.channelId to it.key.keyId }
    val channels = active.keys.groupBy { it.first }.map { (channelId, slots) ->
        val keys = slots.sortedBy { it.second }.map { slot ->
            val models = active[slot].orEmpty().map { (modelSlot, count) ->
                ChannelModelOccupancyResponse(modelSlot.upstreamModel, count)
            }.sortedWith(compareByDescending<ChannelModelOccupancyResponse> { it.concurrentRequests }.thenBy { it.upstreamModel })
            ChannelKeyOccupancyResponse(
                keyId = slot.second,
                concurrentRequests = models.sumOf { it.concurrentRequests },
                models = models,
            )
        }
        ChannelOccupancyResponse(
            channelId = channelId,
            concurrentRequests = keys.sumOf { it.concurrentRequests },
            keys = keys,
        )
    }.sortedBy { it.channelId }
    val clientKeys = requestLimitService.clientKeyOccupancy().map { (clientKeyId, count) ->
        ClientKeyOccupancyResponse(clientKeyId, count)
    }.sortedBy { it.clientKeyId }
    return OccupancyResponse(System.currentTimeMillis(), channels, clientKeys)
}

internal fun Route.adminEventRoutes(app: GatewayApplication) {
    get("/events") {
        call.requireAdmin(app)
        if (app.shuttingDown) throw serviceUnavailable("gateway_stopping", "网关正在停止")
        if (!app.adminEvents.tryConnect()) {
            throw GatewayError(HttpStatusCode.TooManyRequests, "admin_event_limit", "实时连接过多，请稍后重试")
        }
        val token = call.request.cookies["gw_session"]
        try {
            call.response.headers.append("Cache-Control", "no-store")
            call.response.headers.append("X-Accel-Buffering", "no")
            call.respondTextWriter(ContentType.Text.EventStream) {
                try {
                    var logs = app.adminEvents.requestLogs
                    var providers = app.adminEvents.providers
                    var routing = app.adminEvents.routing
                    var previousOccupancy: OccupancyResponse? = null
                    var heartbeatAt = System.nanoTime()
                    val baseline = app.adminEvents.providerVersion(providers)
                    write("retry: 3000\nevent: ready\ndata: {\"providerVersion\":\"$baseline\"}\n\n")
                    flush()
                    while (currentCoroutineContext().isActive && !app.shuttingDown) {
                        if (app.sessions.get(token) == null) {
                            write("event: session-expired\ndata: {}\n\n")
                            flush()
                            break
                        }
                        val nextLogs = app.adminEvents.requestLogs
                        val nextProviders = app.adminEvents.providers
                        val nextRouting = app.adminEvents.routing
                        if (nextLogs != logs) {
                            write("event: request-logs\ndata: {}\n\n")
                            logs = nextLogs
                        }
                        if (nextProviders != providers) {
                            write("event: providers\ndata: {}\n\n")
                            providers = nextProviders
                        }
                        if (nextRouting != routing) {
                            write("event: routing\ndata: {}\n\n")
                            routing = nextRouting
                        }
                        val occupancy = app.occupancySnapshot()
                        if (occupancy.channels != previousOccupancy?.channels || occupancy.clientKeys != previousOccupancy?.clientKeys) {
                            write("event: occupancy\ndata: ${adminEventJson.encodeToString(occupancy)}\n\n")
                            previousOccupancy = occupancy
                        }
                        val now = System.nanoTime()
                        if (now - heartbeatAt >= 10_000_000_000L) {
                            write("event: heartbeat\ndata: {}\n\n")
                            heartbeatAt = now
                        }
                        flush()
                        delay(1_000)
                    }
                } catch (_: ClosedByteChannelException) {
                } catch (_: ChannelWriteException) {
                } catch (_: IOException) {
                }
            }
        } finally {
            app.adminEvents.disconnect()
        }
    }
}
