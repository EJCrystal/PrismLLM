package dev.soven.prismllm.proxy

import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.error.badRequest
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.parseHeaderValue
import okhttp3.Interceptor
import java.net.URI
import java.net.URISyntaxException

internal const val CODEX_TURN_STATE = "x-codex-turn-state"
internal const val REASONING_INCLUDED = "x-reasoning-included"

// 仅按完整字段名放行。反向代理也可能注入凭据，不能信任自定义头或整个厂商前缀。
private val commonHeaders = setOf("accept", "user-agent", "idempotency-key", "x-client-request-id")
private val openAiHeaders = commonHeaders + setOf("openai-beta", "session-id", "session_id", "thread-id")
private val responsesHeaders = openAiHeaders + setOf(
    "originator", "version", "x-codex-window-id", "x-codex-turn-metadata", CODEX_TURN_STATE,
    "x-codex-beta-features", "x-codex-exclude", "x-codex-exclude-stream-fields",
)
private val messagesHeaders = commonHeaders + setOf("anthropic-version", "anthropic-beta")
private val geminiHeaders = commonHeaders + "x-goog-api-client"

private val extraHeaderName = Regex("[a-z0-9][a-z0-9._-]{0,127}")
private val protectedHeaders = MANAGED_HEADERS + setOf(
    "keep-alive", "http2-settings", "origin", "referer", "via", "forwarded", "true-client-ip",
    "x-request-id", "x-correlation-id", "baggage", "b3", "tracestate", "x-real-ip", "x-client-ip",
    "openai-organization", "openai-project", "chatgpt-account-id", REASONING_INCLUDED,
)
private val protectedPrefixes = listOf(
    "proxy-", "sec-", "cf-", "cloudfront-", "x-amz-", "x-amzn-", "x-envoy-", "x-prism-", "x-prismllm-",
    "x-forwarded-", "x-original-", "x-remote-", "x-b3-", "x-datadog-", "x-cloud-trace-", "x-goog-iap-",
    "x-ssl-", "x-tls-", "x-vercel-", "x-ms-client-", "x-apigateway-",
)
private val protectedParts = setOf(
    "key", "apikey", "auth", "authorization", "authuser", "authenticate", "authenticated", "bearer",
    "token", "secret", "password", "passwd", "credential", "credentials", "signature", "cookie", "jwt",
    "csrf", "xsrf", "session", "identity", "user", "account", "internal", "private", "principal", "cert",
    "trace", "traceparent", "tracestate", "baggage", "forwarded", "proxy", "ip", "email", "oauth", "sso",
)
private val sensitiveSuffixes = listOf("apikey", "token", "secret", "password", "credential", "signature", "cookie", "sessionid")

private fun allowedExtraHeader(name: String): Boolean {
    if (!extraHeaderName.matches(name)) return false
    val canonical = name.replace('_', '-').replace('.', '-')
    return canonical !in protectedHeaders && protectedPrefixes.none(canonical::startsWith) &&
        canonical.split('-').none { part -> part in protectedParts || sensitiveSuffixes.any(part::endsWith) }
}

internal fun normalizePassthroughHeaders(names: List<String>): List<String> {
    if (names.size > 64) throw badRequest("invalid_passthrough_headers", "额外透传请求头不能超过 64 个")
    return names.mapIndexed { index, name ->
        val lower = name.trim(' ', '\t').lowercase()
        if (!allowedExtraHeader(lower)) {
            throw badRequest("invalid_passthrough_headers", "第 ${index + 1} 个额外透传请求头名称无效或受保护")
        }
        lower
    }.distinct()
}

private val privateParameters = setOf(
    "key", "api_key", "apikey", "api-key", "x-api-key", "x-goog-api-key",
    "token", "access_token", "auth", "authorization", "signature",
)

private fun Headers.connectionTokens(): Set<String> = getAll(HttpHeaders.Connection).orEmpty()
    .flatMap { it.split(',') }.mapTo(mutableSetOf()) { it.trim().lowercase() }

private val jsonMediaType = Regex("application/(?:[a-z0-9][a-z0-9!#$&^_.+-]*[+])?json", RegexOption.IGNORE_CASE)

/** 只解析校验，发送时保留客户端的参数顺序、引号和大小写。 */
private fun Headers.passthroughContentType(connectionTokens: Set<String>): String {
    val values = getAll(HttpHeaders.ContentType)
    if (values == null || "content-type" in connectionTokens) return ContentType.Application.Json.toString()
    fun invalid(): Nothing = throw badRequest("invalid_passthrough_content_type", "透传需要单个有效的 UTF-8 JSON Content-Type")
    val raw = values.singleOrNull()?.takeIf(::validHeaderValue) ?: invalid()
    val parsed = parseHeaderValue(raw).singleOrNull() ?: invalid()
    if (!jsonMediaType.matches(parsed.value)) invalid()
    val charsets = parsed.params.filter { it.name.equals("charset", ignoreCase = true) }
    if (charsets.size > 1 || charsets.any { it.value.lowercase() !in setOf("utf-8", "utf8") }) invalid()
    return raw
}

/** 只解码参数名用于过滤，保留其余片段本身。不能用 Parameters 重建查询串，会合并大小写及交错重复的键。 */
private fun passthroughQuery(raw: String, upstreamUrl: String): String {
    if (raw.isEmpty()) return ""
    val valid = try {
        raw.all { it in '!'..'~' } && URI("?$raw").rawQuery == raw
    } catch (_: URISyntaxException) {
        false
    }
    if (!valid) throw badRequest("invalid_passthrough_query", "请求查询参数编码无效")
    // Netty 解析入站鉴权参数时会跳过名称前的等号。过滤时必须和入口一致。
    fun name(part: String) = part.trimStart('=').substringBefore('=')
        .decodeURLQueryComponent(plusIsSpace = true).trim().lowercase()
    // Gemini 流式端点已带 alt=sse，调用方也可能用 ?key= 完成网关鉴权。
    val reserved = privateParameters + upstreamUrl.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.map(::name)
    return raw.splitToSequence('&').filterNot { name(it) in reserved }.joinToString("&")
}

private fun URLBuilder.appendPassthroughQuery(query: String) {
    // Ktor 将无值的已编码条目直接写入查询串，避免按键重排。此处只接受上面校验过的查询部分。
    if (query.isNotEmpty()) encodedParameters.appendAll(query, emptyList())
}

internal class PassthroughFields(
    private val headers: Headers,
    private val query: String,
    val proxyQueryInterceptor: Interceptor?,
    val forwardedCount: Int,
    val filteredCount: Int,
    val queryHandling: String,
) {
    fun applyTo(request: HttpRequestBuilder) {
        request.headers.appendAll(headers)
        request.url.appendPassthroughQuery(query)
    }
}

/** 仅复制业务字段。目标地址、鉴权、追踪和 HTTP 消息边界由网关负责。 */
internal fun preparePassthroughFields(
    incoming: Headers,
    rawQuery: String,
    upstreamUrl: String,
    protocol: GatewayProtocol,
    extraHeaders: List<String> = emptyList(),
    channelProxy: Boolean = false,
    webSocket: Boolean = false,
): PassthroughFields {
    val query = passthroughQuery(rawQuery, upstreamUrl)
    val proxyQuery = if ((channelProxy || webSocket) && '\'' in query) {
        quotedProxyQuery(URLBuilder(upstreamUrl).apply { appendPassthroughQuery(query) }.build(), if (webSocket) "GET" else "POST")
    } else null
    val allowed = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> openAiHeaders
        GatewayProtocol.RESPONSES -> responsesHeaders
        GatewayProtocol.MESSAGES -> messagesHeaders
        GatewayProtocol.GEMINI -> geminiHeaders
    }
    val connectionTokens = incoming.connectionTokens()
    val extra = extraHeaders.map { it.lowercase() }.filterTo(mutableSetOf(), ::allowedExtraHeader)
    val headers = Headers.build {
        if (!webSocket) append(HttpHeaders.ContentType, incoming.passthroughContentType(connectionTokens))
        incoming.forEach { name, values ->
            val lower = name.lowercase()
            if ((lower in allowed || lower in extra) && lower !in MANAGED_HEADERS && lower !in connectionTokens) {
                appendAll(name, values)
            }
        }
    }
    val names = incoming.names()
    val forwarded = names.count { name ->
        headers.contains(name) && !(name.equals(HttpHeaders.ContentType, true) && "content-type" in connectionTokens)
    }
    return PassthroughFields(headers, query, proxyQuery, forwarded, names.size - forwarded, when {
        rawQuery.isEmpty() -> "none"
        rawQuery == query -> "preserved"
        else -> "filtered"
    })
}

/** 状态仅属于本次上游响应。忽略空值、重复的状态头及 Connection 声明的逐跳字段。 */
internal fun Headers.passthroughResponseHeaders(): Map<String, String> {
    val hopByHop = connectionTokens()
    val turnState = getAll(CODEX_TURN_STATE)?.singleOrNull()
    val reasoning = getAll(REASONING_INCLUDED).orEmpty()
    return buildMap {
        if (CODEX_TURN_STATE !in hopByHop && !turnState.isNullOrBlank() && validHeaderValue(turnState)) {
            put(CODEX_TURN_STATE, turnState)
        }
        if (REASONING_INCLUDED !in hopByHop && reasoning.isNotEmpty() &&
            reasoning.all { it.trim().equals("true", ignoreCase = true) }
        ) {
            put(REASONING_INCLUDED, "true")
        }
    }
}
