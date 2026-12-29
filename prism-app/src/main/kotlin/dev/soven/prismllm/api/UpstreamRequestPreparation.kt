package dev.soven.prismllm.api

import dev.soven.prismllm.admin.domain.SystemPromptSettingsRecord
import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.asChatUpstream
import dev.soven.prismllm.proxy.ChannelProxy
import dev.soven.prismllm.proxy.PassthroughFields
import dev.soven.prismllm.proxy.UpstreamRequestPolicy
import dev.soven.prismllm.proxy.applyUpstreamAuthentication
import dev.soven.prismllm.proxy.applyUpstreamCredential
import dev.soven.prismllm.proxy.channelProxyClient
import dev.soven.prismllm.proxy.passthroughResponseHeaders
import dev.soven.prismllm.proxy.preparePassthroughFields
import dev.soven.prismllm.proxy.upstreamRequestUrl
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.queryString
import io.ktor.server.response.header
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 流式与非流式上游调用共用的准备结果：URL、凭据、鉴权、请求头策略、请求体与出口代理。 */
internal data class PreparedUpstreamRequest(
    val upstreamUrl: String,
    val upstreamModel: String,
    val credential: String,
    val authType: String,
    val policy: UpstreamRequestPolicy?,
    val passthrough: PassthroughFields? = null,
    val body: OutgoingContent.ByteArrayContent,
    val egressProxy: Proxy?,
)

internal fun HttpRequestBuilder.applyPreparedRequest(
    prepared: PreparedUpstreamRequest,
    call: ApplicationCall,
    upstreamProtocol: GatewayProtocol,
    traceparent: String,
    stream: Boolean,
) {
    val incoming = call.request.headers
    header("traceparent", traceparent)
    if (prepared.policy == null) {
        applyUpstreamCredential(prepared.credential, prepared.authType)
        checkNotNull(prepared.passthrough).applyTo(this)
    } else {
        applyUpstreamAuthentication(
            prepared.credential, prepared.authType, upstreamProtocol,
            incoming["anthropic-version"], incoming["anthropic-beta"],
        )
        if (stream) header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        prepared.policy.applyHeaders(this)
    }
    setBody(prepared.body)
}

/** 只在确定返回本次响应时写入，避免重试把失败渠道的状态带给客户端。 */
internal fun ApplicationCall.forwardPassthroughResponseHeaders(
    candidate: RouteCandidate,
    protocol: GatewayProtocol,
    upstream: HttpResponse,
) {
    if (!candidate.channel.requestPassthrough || protocol != GatewayProtocol.RESPONSES) return
    upstream.headers.passthroughResponseHeaders().forEach { (name, value) -> response.header(name, value) }
}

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
    stream: Boolean,
    webSocket: Boolean = false,
): PreparedUpstreamRequest {
    val upstreamUrl = upstreamRequestUrl(
        candidate.channel.baseUrlFor(upstreamProtocol),
        upstreamProtocol,
        candidate.upstreamModel,
        stream = stream,
    )
    val credential = decryptCredential(app, candidate)
    val authType = candidate.channel.authTypeFor(upstreamProtocol)
    if (candidate.channel.requestPassthrough) {
        check(protocol == upstreamProtocol && protocol in candidate.channel.protocols && alias == candidate.upstreamModel)
        val bytes = checkNotNull(state.passthroughBody)
        val egressProxy = channelEgressProxy(app, candidate.channel, candidate.credential)
        return PreparedUpstreamRequest(
            upstreamUrl = upstreamUrl,
            upstreamModel = candidate.upstreamModel,
            credential = credential,
            authType = authType,
            policy = null,
            passthrough = preparePassthroughFields(
                call.request.headers, call.request.queryString(), upstreamUrl, protocol,
                candidate.channel.requestPassthroughHeaders, channelProxy = egressProxy != null,
                webSocket = webSocket,
            ),
            // Content-Type 已按入站原值写入请求头，避免 Ktor 根据请求体重新序列化它。
            body = ByteArrayContent(bytes),
            egressProxy = egressProxy,
        )
    }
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
    return PreparedUpstreamRequest(
        upstreamUrl = upstreamUrl,
        upstreamModel = candidate.upstreamModel,
        credential = credential,
        authType = authType,
        policy = policy,
        body = TextContent(bodyJson.toString(), ContentType.Application.Json),
        egressProxy = egressProxy,
    )
}

/** 构造已应用全局覆盖、渠道覆盖与系统提示词策略的出站请求策略。 */
private fun outboundRequestPolicy(
    call: ApplicationCall,
    candidate: RouteCandidate,
    upstreamProtocol: GatewayProtocol,
    authType: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    systemPromptSettings: SystemPromptSettingsRecord,
    inboundProtocol: GatewayProtocol,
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

internal suspend fun <Result> withUpstreamClient(
    app: GatewayApplication,
    proxy: Proxy?,
    passthrough: PassthroughFields? = null,
    block: suspend (HttpClient) -> Result,
): Result =
    if (proxy is ChannelProxy) {
        // 仅专属请求可绑定原始查询串。不能让拦截器随池化客户端跨请求复用。
        val interceptor = passthrough?.proxyQueryInterceptor
        if (interceptor != null) {
            channelProxyClient(proxy, app.config.connectTimeoutMs, interceptor).use { block(it) }
        } else {
            app.channelProxyClients.useClient(proxy, block)
        }
    } else {
        block(upstreamClient(app, proxy?.address() as InetSocketAddress?))
    }

internal fun upstreamDeadlineExceeded(retryable: Boolean = false) =
    GatewayError(HttpStatusCode.GatewayTimeout, "upstream_timeout", "上游响应超时", "timeout_error", retryable = retryable)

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
