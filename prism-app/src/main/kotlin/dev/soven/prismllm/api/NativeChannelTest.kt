package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.ResponsesOutcome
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
    val full = transport == "websocket_session"
    val ws = full || transport == "websocket"
    val responses = protocol == GatewayProtocol.RESPONSES
    if (!channel.requestPassthrough || (!ws && transport != "http") ||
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
    var phase = if (ws) "握手" else "请求"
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
                    fields.proxyQueryInterceptor, minOf(1024 * 1024, app.config.upstreamBodyLimitBytes)).use { upstream ->
                    upstream.opened.await()
                    status = 101
                    val response = probeSession(upstream, event, full) { phase = it }
                    result(response, null)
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
                    if (!validProbeResponse(protocol, json)) result(null, "上游响应未正常完成") else result(json, null)
                }
            }
        } ?: result(null, "渠道测试超时（$phase）")
    } catch (_: InvalidProbeResponse) {
        result(null, "WebSocket 检测失败（$phase）")
    } catch (e: CancellationException) {
        throw e
    } catch (e: GatewayError) {
        status = e.upstreamStatus ?: status
        result(null, if (ws && status != 101) "WebSocket 握手失败" else "上游响应异常")
    } catch (_: Exception) {
        result(null, "连接失败或上游响应格式无效（$phase）")
    }
}

internal fun validProbeResponse(protocol: GatewayProtocol, json: JsonObject?): Boolean {
    if (json == null || json["error"]?.let { it != JsonNull } == true) return false
    if (protocol == GatewayProtocol.CHAT_COMPLETIONS) {
        val choice = (json["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val refusal = (choice?.get("message") as? JsonObject)?.get("refusal") as? JsonPrimitive
        if (refusal?.isString == true && refusal.content.isNotBlank()) return true
    }
    if (protocol == GatewayProtocol.RESPONSES) {
        if (ResponsesOutcome.fromBody(json) != ResponsesOutcome.COMPLETED) return false
        return !extractModelTestResponseText(protocol, json).isNullOrBlank() ||
            ((json["output"] as? JsonArray)?.any { it is JsonObject && it["type"] != null } == true) ||
            extractModelTestUsage(protocol, json)?.known == true
    }
    return !extractModelTestResponseText(protocol, json).isNullOrBlank()
}
