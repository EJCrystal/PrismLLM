package dev.soven.prismllm.api

import dev.soven.prismllm.admin.domain.SystemPromptSettingsRecord
import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.asChatUpstream
import dev.soven.prismllm.proxy.ChannelProxy
import dev.soven.prismllm.proxy.UpstreamRequestPolicy
import dev.soven.prismllm.proxy.upstreamRequestUrl
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 流式与非流式上游调用共用的准备结果：URL、凭据、鉴权、请求头策略、请求体与出口代理。 */
internal data class PreparedUpstreamRequest(
    val upstreamUrl: String,
    val upstreamModel: String,
    val credential: String,
    val authType: String,
    val policy: UpstreamRequestPolicy,
    val body: String,
    val egressProxy: Proxy?,
)

/**
 * 上游请求准备：URL、凭据解密、请求头策略、跨协议请求转换、出口代理、
 * Code Assist project 与模型目录准备，以及调用与准备阶段的预算划分。
 * 流式与非流式只差 stream 标志；流式跨协议到 Chat 上游时改用非流式请求体换取用量统计。
 */
internal suspend fun prepareUpstreamRequest(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
    candidate: RouteCandidate,
    alias: String,
    state: ProxyState,
    protocol: GatewayProtocol,
    upstreamProtocol: GatewayProtocol,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    clientKeyId: String?,
    stream: Boolean,
): PreparedUpstreamRequest {
    val upstreamUrl = upstreamRequestUrl(
        candidate.channel.baseUrlFor(upstreamProtocol),
        upstreamProtocol,
        candidate.upstreamModel,
        stream = stream,
    )
    val credential = decryptCredential(app, candidate)
    val authType = candidate.channel.authTypeFor(upstreamProtocol)
    val policy = outboundRequestPolicy(
        call, candidate, upstreamProtocol, authType, globalOverrides, headerProfiles, state.systemPromptSettings,
        inboundProtocol = protocol,
    )
    val convertedRequest = if (protocol == upstreamProtocol) {
        requestJson
    } else {
        ProtocolConversion.convertRequest(
            protocol,
            upstreamProtocol,
            requestJson,
            candidate.upstreamModel,
            carry = app.reasoningCarryCache.scoped(candidate.channel.id),
        )
    }
    val flaggedRequest = withUpstreamStreamFlag(convertedRequest, upstreamProtocol, stream = stream)
    val usageRequest = if (stream && upstreamProtocol == GatewayProtocol.CHAT_COMPLETIONS && protocol != upstreamProtocol) {
        flaggedRequest.asChatUpstream(candidate.upstreamModel)
    } else {
        flaggedRequest
    }
    val bodyJson = policy.body(usageRequest, candidate.upstreamModel, app.config.requestBodyLimitBytes)
    val egressProxy = channelEgressProxy(app, candidate.channel, candidate.credential)
    val body = bodyJson.toString()
    return PreparedUpstreamRequest(
        upstreamUrl = upstreamUrl,
        upstreamModel = candidate.upstreamModel,
        credential = credential,
        authType = authType,
        policy = policy,
        body = body.toString(),
        egressProxy = egressProxy,
    )
}

/** 构造已应用全局覆盖、渠道覆盖与系统提示词策略的出站请求策略。 */
internal fun outboundRequestPolicy(
    call: ApplicationCall,
    candidate: RouteCandidate,
    upstreamProtocol: GatewayProtocol,
    authType: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    systemPromptSettings: SystemPromptSettingsRecord,
    inboundProtocol: GatewayProtocol? = null,
): UpstreamRequestPolicy = UpstreamRequestPolicy(
    global = globalOverrides,
    channel = candidate.channel.requestOverrides,
    protocol = upstreamProtocol,
    authType = authType,
    profiles = headerProfiles,
    baseUrl = candidate.channel.baseUrlFor(upstreamProtocol),
    systemPrompt = systemPromptSettings.replacementFor(candidate.channel.id, upstreamProtocol),
    conversation = call.attributes[UPSTREAM_CONVERSATION],
    nativeResponsesHeaders = if (inboundProtocol == GatewayProtocol.RESPONSES && inboundProtocol == upstreamProtocol) {
        call.request.headers
    } else null,
)

internal fun upstreamClient(app: GatewayApplication, proxy: InetSocketAddress?): HttpClient =
    proxy?.let { address ->
        app.accountEgressClients.computeIfAbsent(address.hostString + ":" + address.port) { _ ->
            HttpClient(Java) {
                engine {
                    config { proxy(ProxySelector.of(address)) }
                }
                // 与共享客户端保持一致：整次请求由调用方的 withTimeout 控制。
                install(HttpTimeout) {
                    connectTimeoutMillis = app.config.connectTimeoutMs
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
            }
        }
    } ?: app.httpClient

internal suspend fun <Result> withUpstreamClient(app: GatewayApplication, proxy: Proxy?, block: suspend (HttpClient) -> Result): Result =
    if (proxy is ChannelProxy) {
        app.channelProxyClients.useClient(proxy, block)
    } else {
        block(upstreamClient(app, proxy?.address() as InetSocketAddress?))
    }

internal fun upstreamDeadlineExceeded() =
    GatewayError(HttpStatusCode.GatewayTimeout, "upstream_timeout", "上游响应超时", "timeout_error")

/** 对话阶段可用的剩余预算；准备阶段耗尽时立即按超时处理。 */
internal fun remainingMs(deadlineNanos: Long): Long =
    ((deadlineNanos - System.nanoTime()) / 1_000_000).coerceAtLeast(0)

internal suspend fun decryptCredential(app: GatewayApplication, candidate: RouteCandidate): String = try {
    app.channelCredentials.resolveCredential(candidate.credential)
} catch (cause: CancellationException) {
    throw cause
} catch (cause: Throwable) {
    if (cause is VirtualMachineError) throw cause
    throw GatewayError(
        HttpStatusCode.BadGateway,
        "upstream_credential_invalid",
        "渠道凭据无法解密",
        retryable = false,
    )
}

internal fun transportFailure(committed: Boolean): GatewayError =
    GatewayError(
        HttpStatusCode.BadGateway,
        if (committed) "stream_interrupted" else "upstream_unreachable",
        if (committed) "上游连接中断" else "无法连接上游",
        "api_error",
        retryable = !committed,
    )

/** Gemini carries streaming in the URL action; other protocols need an explicit JSON flag. */
private fun withUpstreamStreamFlag(request: JsonObject, protocol: GatewayProtocol, stream: Boolean): JsonObject =
    if (protocol == GatewayProtocol.GEMINI) request
    else JsonObject(request + ("stream" to JsonPrimitive(stream)))
