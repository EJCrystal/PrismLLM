package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitReason
import dev.soven.prismllm.protocol.UsageParser
import dev.soven.prismllm.protocol.asChatUpstream
import dev.soven.prismllm.protocol.extractReportedModel
import dev.soven.prismllm.protocol.responsesToChatRequest
import dev.soven.prismllm.proxy.applyUpstreamAuthentication
import dev.soven.prismllm.proxy.search.ChatCaller
import dev.soven.prismllm.proxy.search.ConversationPart
import dev.soven.prismllm.proxy.search.SearchConversation
import dev.soven.prismllm.proxy.search.SearchConversationResult
import dev.soven.prismllm.proxy.search.WebSearchService
import dev.soven.prismllm.proxy.search.addUsage
import dev.soven.prismllm.proxy.search.prepareResponsesSearchRequest
import dev.soven.prismllm.proxy.search.syntheticWebSearchName
import dev.soven.prismllm.proxy.search.webSearchAllowedDomains
import dev.soven.prismllm.proxy.upstreamRequestUrl
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** 单次请求使用的搜索运行时：设置已合并管理台值与环境变量默认值。 */
internal data class WebSearchRuntime(
    val service: WebSearchService,
    val maxRounds: Int,
) {
    val available: Boolean get() = service.available
}

/** 搜索代理每轮上游调用都会占用并结算一次每日额度；首轮复用路由阶段已取得的租约。 */
internal class SearchQuotaHooks(
    private val initialLease: ChannelKeyDailyLease?,
    private val acquire: suspend () -> ChannelKeyDailyLease?,
    private val settleCharge: suspend (ChannelKeyDailyLease, Usage?, Boolean) -> Unit,
) {
    private var nextLease: ChannelKeyDailyLease? = initialLease
    private val leases = mutableListOf<ChannelKeyDailyLease>()

    suspend fun acquireForCall(): ChannelKeyDailyLease? {
        val lease = nextLease
        if (lease != null) {
            nextLease = null
            leases += lease
            return lease
        }
        val acquired = acquire()
        if (acquired != null) leases += acquired
        return acquired
    }

    suspend fun settle(lease: ChannelKeyDailyLease, usage: Usage?, succeeded: Boolean) {
        settleCharge(lease, usage, succeeded)
    }

    fun exhaustedLeases(): List<ChannelKeyDailyLease> {
        val all = if (initialLease != null && leases.none { it === initialLease }) leases + initialLease else leases
        return all.filter { it.requestExhausted }
    }
}

internal class SearchQuotaDeniedException(
    val settlementPending: Boolean = false,
    val reason: ChannelKeyRateLimitReason? = null,
    val retryAfterMs: Long = 0,
) : RuntimeException(null, null, false, false) {
    val errorCode: String get() = if (settlementPending) "quota_settlement_pending" else "key_rate_limit_exceeded"
}

/**
 * Responses 内置 web_search 的代理路径：把请求转成 Chat，注入普通 web_search
 * 函数工具，由网关代跑搜索并多轮续写，最后再编码回 Responses。
 */
internal suspend fun proxySearchStream(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
    candidate: RouteCandidate,
    alias: String,
    deadlineNanos: Long,
    state: ProxyState,
    traceparent: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    webSearch: WebSearchRuntime,
    quotaHooks: SearchQuotaHooks? = null,
) {
    val responseId = "resp_" + UUID.randomUUID().toString().replace("-", "").take(24)
    val createdAt = System.currentTimeMillis() / 1000
    val emitter = SearchSseEmitter(alias, responseId, createdAt)
    state.committed = true
    state.statusCode = HttpStatusCode.OK.value
    try {
        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
            suspend fun emit(line: String, markStreaming: Boolean) {
                val written = writeSseLine(line)
                state.liveTrace?.streamProgress(written.toLong(), markStreaming)
            }
            // 先发 response.created，客户端立即拿到首个事件；搜索与文本产出时再增量发送。
            emitter.created().forEach { emit(it, markStreaming = false) }
            val result = try {
                runSearchConversation(
                    app, call, requestJson, candidate, deadlineNanos, state, traceparent, globalOverrides,
                    headerProfiles, webSearch, quotaHooks,
                ) { part ->
                    emitter.part(part).forEach { emit(it, markStreaming = true) }
                }
            } catch (e: GatewayError) {
                state.errorCode = e.code
                emitter.failed(e).forEach { emit(it, markStreaming = false) }
                return@respondBytesWriter
            }
            emitter.completed(result).forEach { emit(it, markStreaming = false) }
        }
    } catch (e: ChannelWriteException) {
        throw clientDisconnected()
    }
}

internal suspend fun proxySearchJson(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
    candidate: RouteCandidate,
    alias: String,
    deadlineNanos: Long,
    state: ProxyState,
    traceparent: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    webSearch: WebSearchRuntime,
    quotaHooks: SearchQuotaHooks? = null,
) {
    val result = runSearchConversation(
        app, call, requestJson, candidate, deadlineNanos, state, traceparent, globalOverrides, headerProfiles,
        webSearch, quotaHooks,
    )
    val responseId = "resp_" + UUID.randomUUID().toString().replace("-", "").take(24)
    val createdAt = System.currentTimeMillis() / 1000
    state.committed = true
    state.statusCode = HttpStatusCode.OK.value
    try {
        try {
            call.respondText(
                renderSearchResponse(result, alias, responseId, createdAt).toString(),
                ContentType.Application.Json,
                HttpStatusCode.OK,
            )
        } catch (e: ClosedByteChannelException) {
            throw clientDisconnected()
        }
    } catch (e: ChannelWriteException) {
        throw clientDisconnected()
    }
}

private suspend fun runSearchConversation(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
    candidate: RouteCandidate,
    deadlineNanos: Long,
    state: ProxyState,
    traceparent: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    webSearch: WebSearchRuntime,
    quotaHooks: SearchQuotaHooks? = null,
    onPart: suspend (dev.soven.prismllm.proxy.search.ConversationPart) -> Unit = {},
): dev.soven.prismllm.proxy.search.SearchConversationResult {
    val toolName = syntheticWebSearchName(requestJson)
    val prepared = prepareResponsesSearchRequest(requestJson, toolName)
    val chatRequest = responsesToChatRequest(prepared).asChatUpstream(candidate.upstreamModel)
    val messages = (chatRequest["messages"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
    val startedAt = System.nanoTime()
    val caller = searchChatCaller(
        app, call, candidate, chatRequest, state, startedAt, traceparent, globalOverrides, headerProfiles, quotaHooks,
    )
    // 第一轮之后不再强制调用工具，避免 tool_choice=required 让每一轮都被迫搜索。
    val followUpCaller = searchChatCaller(
        app, call, candidate, withAutoToolChoice(chatRequest, toolName), state, startedAt, traceparent, globalOverrides,
        headerProfiles, quotaHooks,
    )
    val finalRequest = withoutSyntheticTool(chatRequest, toolName)
    val finalCaller = searchChatCaller(
        app, call, candidate, finalRequest, state, startedAt, traceparent, globalOverrides, headerProfiles, quotaHooks,
    )
    // 重试时保留前一候选已产生的用量：token 已经消耗，不能因为换候选而丢失。
    val previousUsage = state.usage
    var attemptUsage: Usage? = null
    try {
        return withTimeout(remainingMs(deadlineNanos)) {
            SearchConversation(
                toolName,
                webSearch.service,
                webSearch.maxRounds,
                webSearchAllowedDomains(requestJson),
            )
                .run(messages, caller, followUpCaller, finalCaller, onPart) { roundUsage ->
                    attemptUsage = addUsage(attemptUsage, roundUsage)
                    state.attemptUsage = attemptUsage
                    state.liveTrace?.updateUsage(addUsage(previousUsage, attemptUsage))
                }
                .also { result ->
                    state.attemptUsage = result.usage
                    state.liveTrace?.updateUsage(addUsage(previousUsage, result.usage))
                }
        }
    } catch (e: TimeoutCancellationException) {
        throw GatewayError(
            HttpStatusCode.GatewayTimeout, "upstream_timeout", "上游响应超时", "timeout_error",
            retryable = true,
        )
    } catch (e: SearchQuotaDeniedException) {
        state.quotaDenied = true
        state.quotaDeniedReason = e.reason
        state.quotaDeniedRetryAfterMs = e.retryAfterMs
        val error = if (e.settlementPending) {
            GatewayError(
                HttpStatusCode.ServiceUnavailable,
                "quota_settlement_pending",
                "用量结算正在恢复，请稍后重试",
                "api_error",
                retryable = true,
            )
        } else {
            val reason = checkNotNull(e.reason)
            val (code, message) = when (reason) {
                ChannelKeyRateLimitReason.DAILY_REQUESTS -> "daily_request_quota_exceeded" to "上游密钥每日请求数已达上限"
                ChannelKeyRateLimitReason.DAILY_TOKENS -> "daily_token_quota_exceeded" to "上游密钥每日 token 上限已达上限"
                ChannelKeyRateLimitReason.DAILY_USD -> "daily_cost_quota_exceeded" to "上游密钥每日 USD 费用已达上限"
                ChannelKeyRateLimitReason.CONCURRENCY -> "upstream_key_rate_limit_exceeded" to "上游密钥并发已达上限"
                ChannelKeyRateLimitReason.REQUESTS_PER_MINUTE -> "upstream_key_rate_limit_exceeded" to "上游密钥每分钟请求数已达上限"
            }
            GatewayError(
                HttpStatusCode.TooManyRequests,
                code,
                message,
                "rate_limit_error",
                retryable = true,
                retryAfterMs = e.retryAfterMs,
            )
        }
        throw error
    } catch (e: dev.soven.prismllm.proxy.search.WebSearchException) {
        throw GatewayError(
            HttpStatusCode.BadGateway, "upstream_invalid_response",
            e.message ?: "上游返回了无效响应", "api_error",
            retryable = true,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e is GatewayError) throw e
        throw GatewayError(
            HttpStatusCode.BadGateway, "web_search_failed",
            "web_search 代理失败: ${e.message ?: e::class.simpleName}", "api_error",
            retryable = false,
        )
    }
}

/**
 * 后续搜索轮次把强制调用降级为 auto，让模型可以在已有结果上直接回答。
 * 只降级 `required` 和强制合成搜索函数；客户端强制调用自己的函数时保持原样。
 */
internal fun withAutoToolChoice(request: JsonObject, syntheticName: String): JsonObject {
    val choice = request["tool_choice"]
    val forcedSynthetic = choice is JsonObject &&
        (((choice["function"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull == syntheticName)
    val required = (choice as? JsonPrimitive)?.contentOrNull == "required"
    if (!forcedSynthetic && !required) return request
    return buildJsonObject {
        request.forEach { (key, value) ->
            if (key == "tool_choice") put(key, JsonPrimitive("auto")) else put(key, value)
        }
    }
}

/** 收尾调用不再向模型暴露合成搜索工具，并把强制调用该工具的 tool_choice 降级为 auto。 */
private fun withoutSyntheticTool(request: JsonObject, toolName: String): JsonObject {
    val tools = (request["tools"] as? JsonArray).orEmpty().filter { raw ->
        val function = (raw as? JsonObject)?.get("function") as? JsonObject
        (function?.get("name") as? JsonPrimitive)?.contentOrNull != toolName
    }
    val choice = request["tool_choice"]
    val forcedSynthetic = choice is JsonObject &&
        (((choice["function"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull == toolName)
    val adjustedChoice = when {
        forcedSynthetic -> JsonPrimitive("auto")
        choice is JsonPrimitive && choice.contentOrNull == "required" && tools.isEmpty() -> JsonPrimitive("auto")
        else -> choice
    }
    return buildJsonObject {
        request.forEach { (key, value) ->
            when (key) {
                "tools" -> if (tools.isNotEmpty()) put("tools", JsonArray(tools))
                "tool_choice" -> if (adjustedChoice != null) put("tool_choice", adjustedChoice)
                else -> put(key, value)
            }
        }
    }
}

private suspend fun searchChatCaller(
    app: GatewayApplication,
    call: ApplicationCall,
    candidate: RouteCandidate,
    baseRequest: JsonObject,
    state: ProxyState,
    startedAt: Long,
    traceparent: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    quotaHooks: SearchQuotaHooks? = null,
): ChatCaller {
    val upstreamProtocol = GatewayProtocol.CHAT_COMPLETIONS
    val upstreamUrl = upstreamRequestUrl(candidate.channel.baseUrlFor(upstreamProtocol), upstreamProtocol, candidate.upstreamModel)
    val credential = decryptCredential(app, candidate)
    val egressProxy = channelEgressProxy(app, candidate.channel, candidate.credential)
    val authType = candidate.channel.authTypeFor(upstreamProtocol)
    val policy = outboundRequestPolicy(
        call, candidate, upstreamProtocol, authType, globalOverrides, headerProfiles, state.systemPromptSettings,
    )
    return ChatCaller { messages ->
        val body = buildJsonObject {
            baseRequest.forEach { (key, value) ->
                if (key !in setOf("messages", "stream", "stream_options")) put(key, value)
            }
            put("messages", JsonArray(messages))
            put("stream", false)
        }
        val requestBody = policy.body(body, candidate.upstreamModel, app.config.requestBodyLimitBytes).toString()
        val quotaLease = quotaHooks?.acquireForCall()
        var succeeded = false
        var parsedUsage: Usage? = null
        try {
            withUpstreamClient(app, egressProxy) { egressClient ->
                app.upstreamOccupancy.track(candidate.channel.id, candidate.credential.id, candidate.upstreamModel) {
                    state.upstreamCallStarted = true
                    state.liveTrace?.attemptStarted(candidate, upstreamProtocol.value, state.usage)
                    egressClient.preparePost(upstreamUrl) {
                        applyUpstreamAuthentication(
                            credential = credential,
                            authType = authType,
                            protocol = upstreamProtocol,
                            anthropicVersion = call.request.headers["anthropic-version"],
                            anthropicBeta = call.request.headers["anthropic-beta"],
                        )
                        header("traceparent", traceparent)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        policy.applyHeaders(this)
                        setBody(TextContent(requestBody, ContentType.Application.Json))
                    }.execute { response ->
                        state.upstreamStatus = response.status.value
                        val text = readBoundedBody(response.bodyAsChannel(), minOf(app.config.upstreamBodyLimitBytes, SEARCH_BODY_LIMIT_BYTES), search = true)
                        if (state.attemptFirstTokenMs == null) {
                            val firstTokenMs = (System.nanoTime() - startedAt) / 1_000_000
                            state.attemptFirstTokenMs = firstTokenMs
                            state.firstTokenMs = firstTokenMs
                            state.liveTrace?.firstToken(firstTokenMs)
                        }
                        if (!response.status.isSuccess()) {
                            // 失败响应也可能携带已产生的用量；解析后仍要按原租约结算。
                            runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()?.let { errorJson ->
                                parsedUsage = UsageParser.fromJson(errorJson)
                                parsedUsage?.let { usage ->
                                    state.attemptUsage = addUsage(state.attemptUsage, usage)
                                    state.liveTrace?.updateUsage(addUsage(state.usage, state.attemptUsage))
                                }
                            }
                            val rawError = upstreamException(
                                response.status,
                                text,
                                retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                                upstreamProtocol,
                                allowNativeMessagesError = false,
                            )
                            throw applyRequestRuleAction(app, candidate, rawError, state)
                        }
                        val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                            ?: throw GatewayError(
                                HttpStatusCode.BadGateway, "upstream_invalid_response", "上游返回了无效 JSON", "api_error",
                                retryable = true,
                            )
                        state.upstreamReportedModel = extractReportedModel(upstreamProtocol, json)
                        parsedUsage = UsageParser.fromJson(json)
                        succeeded = true
                        json
                    }
                }
            }
        } finally {
            if (quotaLease != null) {
                quotaHooks?.settle(quotaLease, parsedUsage, succeeded)
            }
        }
    }
}
