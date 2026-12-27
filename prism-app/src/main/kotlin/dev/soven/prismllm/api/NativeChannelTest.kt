package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.proxy.*
import dev.soven.prismllm.protocol.extractReportedModel
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamCredential
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.http.content.ByteArrayContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** 管理台生成固定、有限输出的请求。绝不把管理员的 Cookie 或请求头带到渠道。 */
internal suspend fun testNativeChannel(
    app: GatewayApplication, channel: ChannelRecord, key: UpstreamCredential,
    protocol: GatewayProtocol, model: String, prompt: String, transport: String,
): ModelConnectivityTestResult {
    val ws = transport == "websocket"
    val responses = protocol == GatewayProtocol.RESPONSES
    if (!channel.requestPassthrough || transport !in setOf("http", "websocket") ||
        (ws && (!responses || !channel.responsesWebSocket))) {
        throw badRequest("invalid_test_transport", "请先启用渠道的原生 Responses WebSocket 透传")
    }
    val started = System.nanoTime()
    val proxy = channelEgressProxy(app, channel, key)
    val url = upstreamRequestUrl(channel, protocol, model)
    val auth = channel.authTypeFor(protocol)
    val secret = resolveSavedCredential(app.channelCredentials, key)
    val raw = buildModelTestBody(protocol, model, prompt, 128)
    val fields = preparePassthroughFields(Headers.build {
        if (protocol == GatewayProtocol.MESSAGES) append("anthropic-version", "2023-06-01")
        if (ws) append("OpenAI-Beta", "responses_websockets=2026-02-06")
    }, "", url, protocol, channel.requestPassthroughHeaders, proxy != null, ws)
    fun HttpRequestBuilder.configure() {
        url(url)
        applyUpstreamCredential(secret, auth)
        fields.applyTo(this)
    }
    var status: Int? = null
    fun result(json: JsonObject?, error: String?) = ModelConnectivityTestResult(
        success = error == null, statusCode = status, latencyMs = (System.nanoTime() - started) / 1_000_000,
        responseText = json?.let { extractModelTestResponseText(protocol, it)?.take(4096) },
        errorMessage = error, usage = extractModelTestUsage(protocol, json),
        upstreamReportedModel = json?.let { extractReportedModel(protocol, it) },
    )
    return try {
        withTimeoutOrNull(45_000L) {
            if (ws) {
                val event = JsonObject((Json.parseToJsonElement(raw).jsonObject - "stream") + ("type" to JsonPrimitive("response.create")))
                ResponsesUpstream(HttpRequestBuilder().apply { configure() }, proxy, app.config.connectTimeoutMs,
                    fields.proxyQueryInterceptor, app.config.upstreamBodyLimitBytes).use { upstream ->
                    upstream.opened.await()
                    status = 101
                    upstream.send(event.toString().toByteArray())
                    for (text in upstream.events) {
                        val frame = Json.parseToJsonElement(text).jsonObject
                        when (frame["type"]?.jsonPrimitive?.content) {
                            "response.completed", "response.done" -> return@withTimeoutOrNull result(frame.getValue("response").jsonObject, null)
                            "error", "response.failed", "response.incomplete", "response.cancelled", "response.canceled" ->
                                return@withTimeoutOrNull result(null, "WebSocket 返回失败事件")
                        }
                    }
                    result(null, "WebSocket 未收到完成事件")
                }
            } else withUpstreamClient(app, proxy, fields) { client ->
                client.preparePost {
                    configure()
                    setBody(ByteArrayContent(raw.toByteArray()))
                }.execute { response ->
                    status = response.status.value
                    if (!response.status.isSuccess()) return@execute result(null, "上游 HTTP $status")
                    val body = readBoundedBody(response.bodyAsChannel(), minOf(1024 * 1024, app.config.upstreamBodyLimitBytes))
                    val json = if (responses) parseResponsesStreamText(body) else Json.parseToJsonElement(body).jsonObject
                    if (json == null || json["error"] is JsonObject) result(null, "上游响应未正常完成") else result(json, null)
                }
            }
        } ?: result(null, "渠道测试超时")
    } catch (e: CancellationException) {
        throw e
    } catch (e: GatewayError) {
        status = e.upstreamStatus ?: status
        result(null, if (ws && status != 101) "WebSocket 握手失败" else "上游响应异常")
    } catch (_: Exception) {
        result(null, "连接失败或上游响应格式无效")
    }
}
