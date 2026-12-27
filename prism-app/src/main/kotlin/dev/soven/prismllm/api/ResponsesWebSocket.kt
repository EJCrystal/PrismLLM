package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.domain.channelKey
import dev.soven.prismllm.proxy.ChannelProxy
import dev.soven.prismllm.proxy.configureChannelProxy
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.serviceUnavailable
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.utf8Size
import java.util.concurrent.TimeUnit

private val responses = GatewayProtocol.RESPONSES

/** 连接名额独立于每轮的请求配额，覆盖握手、等待首帧和轮次之间的空闲期。 */
internal class ResponsesWebSocketLimits(private val totalLimit: Int, private val keyLimit: Int) {
    private val byKey = mutableMapOf<String, Int>()
    private var total = 0

    @Synchronized
    fun acquire(keyId: String, maxConcurrentRequests: Int?, callJob: Job) {
        val count = byKey[keyId] ?: 0
        if (count >= minOf(keyLimit, maxConcurrentRequests ?: keyLimit)) {
            throw GatewayError(HttpStatusCode.TooManyRequests, "key_websocket_limit_exceeded", "调用方 WebSocket 连接已满", "rate_limit_error")
        }
        if (total >= totalLimit) throw serviceUnavailable("websocket_capacity_exceeded", "网关 WebSocket 连接已满")
        byKey[keyId] = count + 1
        total++
        // Netty 的升级请求等待 WebSocket 会话结束。绑定请求 Job，握手失败和取消也会释放。
        callJob.invokeOnCompletion { release(keyId) }
    }

    @Synchronized
    private fun release(keyId: String) {
        val count = byKey.getValue(keyId)
        if (count == 1) byKey.remove(keyId) else byKey[keyId] = count - 1
        total--
    }
}

internal fun Route.responsesWebSocketRoute(app: GatewayApplication) {
    route("/v1/responses", HttpMethod.Get) {
        // 在写入 101 之前完成握手鉴权。长连接中每轮仍走 handleProxyRequest 复核权限。
        install(createRouteScopedPlugin("ResponsesWebSocketAuth") {
            onCall { call ->
                val key = authenticate(call, app, responses)
                val headers = call.request.headers
                if (headers[HttpHeaders.SecWebSocketVersion] != "13" || headers[HttpHeaders.SecWebSocketKey].isNullOrBlank()) {
                    throw badRequest("invalid_websocket_handshake", "需要有效的 WebSocket 握手")
                }
                if (app.requestDrain.shuttingDown) throw serviceUnavailable("gateway_shutting_down", "网关正在停止")
                // 完全没有可用 WS 路由时，在升级前拒绝，允许客户端自行选择 HTTP。
                val models = app.modelCatalog.listDirectModels(key.accessPolicy.toRoutingAccessScope())
                if (models.none { it.channel.responsesWebSocket && it.channel.requestPassthrough && responses in it.channel.protocols }) {
                    throw GatewayError(HttpStatusCode.UpgradeRequired, "websocket_not_supported", "没有可用的原生 Responses WebSocket 渠道")
                }
                app.responsesWebSocketLimits.acquire(key.id, key.quotas.maxConcurrentRequests, checkNotNull(call.coroutineContext[Job]))
            }
        })
        webSocket {
            val lease = app.requestDrain.acquire(checkNotNull(currentCoroutineContext()[Job]))
                ?: return@webSocket close(CloseReason(CloseReason.Codes.GOING_AWAY, "Gateway stopping"))
            lease.use { ResponsesWebSocketConnection(app, this).run() }
        }
    }
}

internal class ResponsesWebSocketTurn(
    val connection: ResponsesWebSocketConnection,
    val bytes: ByteArray,
    val json: JsonObject,
)

private fun JsonObject.stringValue(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun parseEvent(text: String): JsonObject? = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

private fun upstreamClosed() = GatewayError(HttpStatusCode.BadGateway, "upstream_websocket_closed", "上游 WebSocket 已断开")
private fun upstreamEventTooLarge() = GatewayError(HttpStatusCode.BadGateway, "upstream_event_too_large", "上游 WebSocket 消息超过大小限制")

private fun ChannelResult<String>.getOrThrowEvent(): String =
    getOrNull() ?: throw (exceptionOrNull() as? GatewayError ?: upstreamClosed())

/** 每个下游独占一个上游。只允许一轮生成在途，不在连接间转移或重放请求。 */
internal class ResponsesWebSocketConnection(
    private val app: GatewayApplication,
    private val downstream: DefaultWebSocketServerSession,
) {
    private var bound: RouteCandidate? = null
    private var remote: ResponsesUpstream? = null
    private val responseIds = linkedSetOf<String>()

    private fun RouteCandidate.sameConnection(previous: RouteCandidate): Boolean =
        key == previous.key && channel.baseUrlFor(responses) == previous.channel.baseUrlFor(responses) &&
            channel.authTypeFor(responses) == previous.channel.authTypeFor(responses) &&
            channel.requestPassthroughHeaders == previous.channel.requestPassthroughHeaders &&
            channel.egressProxies == previous.channel.egressProxies &&
            channelKey?.egressProxyId == previous.channelKey?.egressProxyId &&
            channelKey?.configVersion == previous.channelKey?.configVersion &&
            channelKey?.credentialCiphertext == previous.channelKey?.credentialCiphertext

    fun eligible(candidates: List<RouteCandidate>): List<RouteCandidate> {
        val previous = bound
        val allowed = candidates.filter { candidate ->
            val channel = candidate.channel
            channel.responsesWebSocket && channel.requestPassthrough && responses in channel.protocolsFor(candidate.upstreamModel) &&
                (previous == null || candidate.sameConnection(previous))
        }
        if (allowed.isEmpty() && previous != null) throw badRequest("websocket_route_changed", "当前连接的模型、渠道或凭据已不可用，请重新连接")
        if (allowed.isEmpty() && candidates.isNotEmpty()) throw badRequest("websocket_not_supported", "该模型没有启用原生 Responses WebSocket 透传的渠道")
        return allowed
    }

    suspend fun run() {
        try {
            while (!app.requestDrain.shuttingDown) {
                val frame = withTimeoutOrNull(app.config.idleTimeoutMs) { nextCreate() } ?: break
                val event = clientEvent(frame)
                if (event.stringValue("type") != "response.create") throw badRequest("invalid_websocket_event", "需要 response.create 文本事件")
                if ("previous_response_id" in event && event["previous_response_id"] != JsonNull &&
                    event.stringValue("previous_response_id") !in responseIds) {
                    throw badRequest("previous_response_not_found", "当前连接没有对应的历史响应")
                }
                handleProxyRequest(app, downstream.call, responses, nativeStream = true,
                    wsTurn = ResponsesWebSocketTurn(this, frame.data, event))
            }
        } catch (e: GatewayError) {
            if (e.code != "client_disconnect") reject(e)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reject(GatewayError(HttpStatusCode.InternalServerError, "internal_error", "WebSocket 请求处理失败"))
        } finally {
            remote?.close()
        }
    }

    private suspend fun reject(error: GatewayError) {
        val payload = buildJsonObject {
            put("type", "error")
            put("status", error.status.value)
            putJsonObject("error") {
                put("type", error.type)
                put("code", error.code)
                put("message", error.message)
            }
        }
        try {
            withTimeoutOrNull(1_000) {
                downstream.send(payload.toString())
                val code = if (error.status.value < 500) CloseReason.Codes.VIOLATED_POLICY else CloseReason.Codes.INTERNAL_ERROR
                downstream.close(CloseReason(code, error.code.take(100)))
            }
        } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
            // 另一端已完成关闭。
        }
    }

    private fun clientEvent(frame: Frame): JsonObject {
        if (frame !is Frame.Text) throw badRequest("invalid_websocket_frame", "仅支持 UTF-8 JSON 文本消息")
        if (frame.data.size > app.config.requestBodyLimitBytes) throw badRequest("request_too_large", "消息超过请求大小限制")
        val text = try {
            frame.data.decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw badRequest("invalid_websocket_frame", "消息不是有效的 UTF-8 文本")
        }
        return parseEvent(text) ?: throw badRequest("invalid_json", "消息必须是 JSON 对象")
    }

    private suspend fun nextCreate(): Frame? {
        val upstream = remote ?: return downstream.incoming.receiveCatching().getOrNull()
        while (true) {
            val next = select<Frame?> {
                upstream.events.onReceiveCatching { result ->
                    val text = result.getOrThrowEvent()
                    downstream.send(text)
                    null
                }
                downstream.incoming.onReceiveCatching { it.getOrNull() ?: throw clientDisconnected() }
            }
            if (next != null) return next
        }
    }

    suspend fun exchange(
        turn: ResponsesWebSocketTurn,
        candidate: RouteCandidate,
        open: () -> ResponsesUpstream,
        onEvent: (JsonObject) -> Unit,
    ) {
        val upstream = remote ?: open().also {
            remote = it
            withTimeout(app.config.connectTimeoutMs) { it.opened.await() }
            bound = candidate
        }
        upstream.send(turn.bytes)
        var currentId: String? = null
        var cancelled = false
        var first = true
        while (true) {
            val text = withTimeout(if (first) app.config.firstTokenTimeoutMs else app.config.idleTimeoutMs) {
                select<String?> {
                    upstream.events.onReceiveCatching { it.getOrThrowEvent() }
                    downstream.incoming.onReceiveCatching { incoming ->
                        val frame = incoming.getOrNull() ?: throw clientDisconnected()
                        val control = clientEvent(frame)
                        if (control.stringValue("type") != "response.cancel" || cancelled ||
                            control.keys.any { it !in setOf("type", "response_id") } ||
                            ("response_id" in control && (currentId == null || control.stringValue("response_id") != currentId))) {
                            throw badRequest("invalid_websocket_event", "生成中仅允许取消当前响应")
                        }
                        upstream.send(frame.data)
                        cancelled = true
                        null
                    }
                }
            } ?: continue
            first = false
            val event = parseEvent(text) ?: throw GatewayError(HttpStatusCode.BadGateway, "upstream_invalid_response", "上游 WebSocket 事件无效")
            val type = event.stringValue("type") ?: throw GatewayError(HttpStatusCode.BadGateway, "upstream_invalid_response", "上游 WebSocket 事件缺少类型")
            val id = (event["response"] as? JsonObject)?.stringValue("id")
            if (id != null && id.length in 1..512) currentId = id
            onEvent(event)
            downstream.send(text)
            if (type in terminalEvents) {
                if (type == "response.completed" || type == "response.done") {
                    currentId?.let { responseIds.add(it) }
                    if (responseIds.size > 64) responseIds.remove(responseIds.first())
                }
                return
            }
        }
    }

    private companion object {
        val terminalEvents = setOf("response.completed", "response.done", "response.failed", "response.incomplete",
            "response.cancelled", "response.canceled", "error")
    }
}

/** OkHttp 为两端各自协商握手和控制帧。上游事件队列有界，关闭时唤醒阻塞的读取线程。 */
internal class ResponsesUpstream(
    builder: HttpRequestBuilder,
    proxy: ChannelProxy?,
    connectTimeoutMs: Long,
    queryInterceptor: okhttp3.Interceptor?,
    private val upstreamBodyLimitBytes: Int,
) : WebSocketListener(), AutoCloseable {
    val opened = CompletableDeferred<Unit>()
    val events = Channel<String>(1)
    private val client = OkHttpClient.Builder().apply {
        followRedirects(false)
        followSslRedirects(false)
        retryOnConnectionFailure(false)
        connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        pingInterval(20, TimeUnit.SECONDS)
        if (proxy != null) configureChannelProxy(proxy, connectTimeoutMs) else proxy(java.net.Proxy.NO_PROXY)
        if (queryInterceptor != null) addInterceptor(queryInterceptor)
        addInterceptor(limitUpstreamWebSocketFrames(upstreamBodyLimitBytes))
    }.build()
    private val socket = client.newWebSocket(Request.Builder().apply {
        url(builder.url.buildString())
        builder.headers.build().forEach { name, values -> values.forEach { addHeader(name, it) } }
    }.build(), this)

    fun send(bytes: ByteArray) {
        if (!socket.send(bytes.decodeToString())) throw upstreamClosed()
    }

    override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.utf8Size() > upstreamBodyLimitBytes) {
            events.close(upstreamEventTooLarge())
            webSocket.cancel()
        } else if (events.trySendBlocking(text).isFailure) {
            webSocket.cancel()
        }
    }
    override fun onMessage(webSocket: WebSocket, bytes: ByteString) { events.close(); webSocket.cancel() }
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { events.close(); webSocket.close(1000, null) }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        opened.completeExceptionally(GatewayError(HttpStatusCode.BadGateway, "upstream_websocket_handshake_failed",
            "上游 WebSocket 握手失败", upstreamStatus = response?.code))
        events.close(if (t is UpstreamEventTooLarge) upstreamEventTooLarge() else null)
    }
    override fun close() {
        events.cancel()
        socket.cancel()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
