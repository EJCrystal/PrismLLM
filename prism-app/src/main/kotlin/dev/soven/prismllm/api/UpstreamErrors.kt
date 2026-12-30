package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.key.KeyRuleRequestAction
import dev.soven.prismllm.protocol.ShapeRefusal
import dev.soven.prismllm.proxy.parseRateLimitResetMs
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun clientDisconnected(): GatewayError =
    GatewayError(
        HttpStatusCode(499, "Client Closed Request"),
        "client_disconnect",
        "客户端连接中断",
        "api_error",
    )

private const val MAX_KEY_MATCH_BODY_CHARS = 8_192

private data class ParsedUpstreamError(
    val code: String? = null,
    val type: String? = null,
    val status: String? = null,
    val message: String? = null,
    val isStructured: Boolean = false,
)

private fun parseUpstreamError(body: String): ParsedUpstreamError = runCatching {
    val root = Json.parseToJsonElement(body).jsonObject
    val error = root["error"] as? JsonObject
    val isStructured = error != null || root.containsKey("error") || root.containsKey("message") || root.containsKey("detail")
    val code = (error?.get("code") as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
        ?: (root["code"] as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
    val type = (error?.get("type") as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
        ?: (root["type"] as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
    val status = (error?.get("status") as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
        ?: (root["status"] as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
    val message = (error?.get("message") as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
        ?: (root["message"] as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
        ?: (root["detail"] as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
    ParsedUpstreamError(code = code, type = type, status = status, message = message, isStructured = isStructured)
}.getOrDefault(ParsedUpstreamError(isStructured = false))

// 常见中转商在内部渠道故障时返回的伪 400 特征错误码
private val UPSTREAM_ERROR_CODES = setOf(
    "upstream_error",
    "one_api_error",
    "new_api_error",
    "channel_error",
    "no_available_channel",
    "upstream_unavailable",
    "all_channels_failed",
    "all_upstreams_failed",
    "provider_error",
    "upstream_timeout",
)

// 已知的标准客户端错误类型与状态，避免兜底文本匹配误伤常规参数错误
private val KNOWN_CLIENT_ERROR_TYPES = setOf(
    "invalid_request_error",
    "client_error",
)

private val KNOWN_CLIENT_ERROR_STATUSES = setOf(
    "invalid_argument",
    "failed_precondition",
    "out_of_range",
)

private fun isUpstreamPseudo400(statusCode: Int, parsed: ParsedUpstreamError, body: String): Boolean {
    if (statusCode != 400) return false
    // 1. 如果显式包含上游故障特征码或类型，直接判定为伪 400
    val codeMatch = parsed.code?.lowercase()?.let { it in UPSTREAM_ERROR_CODES } == true
    val typeMatch = parsed.type?.lowercase()?.let { it in UPSTREAM_ERROR_CODES } == true
    if (codeMatch || typeMatch) {
        return true
    }
    // 2. 如果存在明确的标准客户端错误类型（如 invalid_request_error）或 Gemini 客户端状态（如 INVALID_ARGUMENT），排除匹配
    if (parsed.type?.lowercase() in KNOWN_CLIENT_ERROR_TYPES) {
        return false
    }
    if (parsed.status?.lowercase() in KNOWN_CLIENT_ERROR_STATUSES) {
        return false
    }
    // 3. 目标文本提取：结构化响应仅匹配显式错误消息字段；只有非结构化纯文本响应才对整个 body 进行兜底匹配
    val targetMessage = if (parsed.isStructured) {
        parsed.message?.lowercase() ?: return false
    } else {
        body.lowercase()
    }
    return targetMessage.contains("模型请求失败") ||
        targetMessage.contains("请稍后重试或更换模型") ||
        targetMessage.contains("无可用渠道") ||
        targetMessage.contains("all upstream channels failed") ||
        targetMessage.contains("all channels failed") ||
        targetMessage.contains("upstream error") ||
        targetMessage.contains("no channel available") ||
        targetMessage.contains("no available upstream")
}

/** Chat 的 HTTP 200 错误信封按原文匹配密钥规则，错误分类和诊断只读取 error。 */
internal fun chatEnvelopeError(json: JsonObject, retryAfterMs: Long?, rawBody: String): GatewayError? {
    val error = json["error"]?.takeUnless { it == JsonNull } ?: return null
    val fields = error as? JsonObject
    fun field(name: String) = (fields?.get(name) as? JsonPrimitive)?.contentOrNull?.lowercase()
    val status = sequenceOf(field("status"), field("status_code"), field("code"))
        .mapNotNull { it?.toIntOrNull() }.firstOrNull { it in 400..599 }
        ?: when (field("code")) {
            "rate_limit_exceeded", "rate_limit_error", "insufficient_quota" -> 429
            "invalid_api_key" -> 401
            "model_not_found" -> 404
            else -> when (field("type")) {
                "invalid_request_error", "client_error" -> 400
                "authentication_error" -> 401
                "permission_error" -> 403
                "rate_limit_error", "rate_limit_exceeded" -> 429
                else -> 500
            }
        }
    val body = JsonObject(mapOf("error" to error)).toString()
    val retryAfter = retryAfterMs ?: if (status == 429) parseRateLimitResetMs(body) else null
    return upstreamException(
        HttpStatusCode.fromValue(status), body, retryAfter, GatewayProtocol.CHAT_COMPLETIONS,
        ruleBody = rawBody,
    )
}

/** 原生响应没有可重试候选时照常交付错误信封，按失败结算。 */
internal suspend fun handleChatError(
    app: GatewayApplication,
    candidate: RouteCandidate,
    state: ProxyState,
    error: GatewayError,
    canFailOver: Boolean,
    convertJson: Boolean = false,
    onRetry: (suspend (preserveBody: Boolean) -> String?)? = null,
) {
    val (resolved, action) = resolveRequestRuleAction(app, candidate, error, state)
    val forced = action == KeyRuleRequestAction.FAILOVER
    if (!state.committed && (convertJson || forced || (canFailOver && resolved.retryable))) {
        state.pendingChatResponse = onRetry?.invoke(!convertJson && !forced)?.let { PendingChatResponse(resolved, it) }
        state.streamError = resolved
        throw resolved
    }
    state.markChatFailed(resolved)
}

internal fun ProxyState.markChatFailed(error: GatewayError) {
    errorCode = "chat_failed"
    streamError = error
    upstreamErrorBody = error.upstreamDiagnosticBody
}

internal fun upstreamException(
    status: HttpStatusCode,
    body: String,
    retryAfterMs: Long?,
    protocol: GatewayProtocol,
    allowNativeMessagesError: Boolean = true,
    ruleBody: String? = null,
): GatewayError {
    val nativeResponseBody = body.takeIf {
        (allowNativeMessagesError && protocol == GatewayProtocol.MESSAGES && isAnthropicErrorBody(it)) ||
            (protocol == GatewayProtocol.GEMINI && isGeminiErrorBody(it))
    }
    val parsedError = parseUpstreamError(body)
    val upstreamCode = parsedError.code ?: parsedError.type ?: parsedError.status
    val isPseudo400 = isUpstreamPseudo400(status.value, parsedError, body)
    // 422 与命中 shape refusal 词表的 400 说明上游读不懂请求的形状，换一个候选渠道可能就能服务：
    // 这类错误可重试，但不让当前渠道冷却。伪 400 是渠道自身故障，仍按原逻辑处理。
    val shapeRefused = !isPseudo400 && ShapeRefusal.matches(status.value, body)
    val mapped = when {
        nativeResponseBody != null && !isPseudo400 -> status
        status.value == 429 -> HttpStatusCode.TooManyRequests
        isPseudo400 -> HttpStatusCode.BadGateway
        status.value in setOf(400, 404, 422) -> status
        else -> HttpStatusCode.BadGateway
    }
    val message = when {
        isPseudo400 -> "上游服务不可用"
        status.value == 401 || status.value == 403 -> "上游凭据无效或无权访问"
        status.value == 429 -> "上游限流"
        status.value >= 500 -> "上游服务不可用"
        else -> "上游返回错误 ${status.value}"
    }
    val retryable = isPseudo400 || shapeRefused || status.value == 429 || status.value >= 500 ||
        status.value == 401 || status.value == 403 || status.value == 404
    val diagnosticBody = body.take(MAX_KEY_MATCH_BODY_CHARS)
    return GatewayError(
        status = mapped,
        code = "upstream_error",
        message = message,
        type = "api_error",
        upstreamCode = upstreamCode,
        retryable = retryable,
        retryAfterMs = retryAfterMs.takeIf { retryable },
        upstreamStatus = status.value,
        nativeResponseBody = nativeResponseBody.takeUnless { isPseudo400 },
        upstreamErrorBody = ruleBody?.take(MAX_KEY_MATCH_BODY_CHARS) ?: diagnosticBody,
        upstreamDiagnosticBody = diagnosticBody,
        shapeRefused = shapeRefused,
    )
}

private fun isAnthropicErrorBody(body: String): Boolean = runCatching {
    val root = Json.parseToJsonElement(body).jsonObject
    val error = root["error"] as? JsonObject ?: return false
    root["type"]?.jsonPrimitive?.contentOrNull == "error" &&
        error["type"]?.jsonPrimitive?.contentOrNull != null &&
        error["message"]?.jsonPrimitive?.contentOrNull != null
}.getOrDefault(false)

internal fun retryAfterMillis(value: String?): Long? =
    value
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it >= 0 }
        ?.coerceAtMost(86_400L)
        ?.times(1_000L)

private fun isGeminiErrorBody(body: String): Boolean = runCatching {
    val error = (Json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject
    (error?.get("code") as? JsonPrimitive)?.intOrNull != null && error["message"] is JsonPrimitive
}.getOrDefault(false)
