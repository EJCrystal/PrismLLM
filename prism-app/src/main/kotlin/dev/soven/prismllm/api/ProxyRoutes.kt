package dev.soven.prismllm.api

import dev.soven.prismllm.admin.domain.SystemPromptSettingsRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyDecision
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitDecision
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitReason
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.domain.key.KeyAttemptSignal
import dev.soven.prismllm.channel.domain.key.KeyRuleRequestAction
import dev.soven.prismllm.channel.persistence.KeyAutoDisableRepository
import dev.soven.prismllm.channel.persistence.KeyProbeLease
import dev.soven.prismllm.domain.channelKey
import dev.soven.prismllm.domain.effective
import dev.soven.prismllm.requestlog.domain.AttemptBilling
import dev.soven.prismllm.requestlog.domain.ForwardingDetails
import dev.soven.prismllm.pricing.persistence.PricingTierCodec
import dev.soven.prismllm.pricing.domain.BillingRequest
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.pricing.domain.BILLING_CURRENCY
import dev.soven.prismllm.pricing.domain.PricingCalculator
import dev.soven.prismllm.pricing.domain.ResolvedModelPrice
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.ProtocolConversionException
import dev.soven.prismllm.protocol.ReasoningEffort
import dev.soven.prismllm.protocol.ReasoningMode
import dev.soven.prismllm.proxy.CandidateAttemptResources
import dev.soven.prismllm.proxy.ChannelQuotaCharge
import dev.soven.prismllm.proxy.CodexTurnMetadata
import dev.soven.prismllm.proxy.UpstreamConversation
import dev.soven.prismllm.proxy.routing.RoutingLiveTraceHandle
import dev.soven.prismllm.proxy.search.WebSearchService
import dev.soven.prismllm.proxy.search.addUsage
import dev.soven.prismllm.proxy.search.hasBuiltInWebSearch
import dev.soven.prismllm.proxy.search.prepareResponsesSearchRequest
import dev.soven.prismllm.proxy.search.syntheticWebSearchName
import dev.soven.prismllm.proxy.trackResponse
import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.quota.domain.quotaTokensFromUsage
import dev.soven.prismllm.quota.infra.RequestLimitLease
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.resilience.CandidateCooldown
import dev.soven.prismllm.resilience.FailureKind
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.candidate.RouteCandidateKey
import dev.soven.prismllm.routing.domain.scheduling.CandidateLoadKey
import dev.soven.prismllm.shared.crypto.ClientKeyHasher
import dev.soven.prismllm.shared.domain.FailureStage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.TraceContextFactory
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import dev.soven.prismllm.shared.error.serviceUnavailable
import dev.soven.prismllm.shared.error.unauthorized
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readAvailable
import java.math.BigDecimal
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

private val proxyLogger = LoggerFactory.getLogger("dev.soven.prismllm.api.ProxyRoutes")
private val USER_AGENT_WHITESPACE = Regex("[\\r\\n\\t]+")
internal val UPSTREAM_CONVERSATION = AttributeKey<UpstreamConversation>("UpstreamConversation")
internal var sseKeepaliveIntervalMs: Long = 10_000L

/**
 * 原生协议数据面。负责调用方鉴权、别名路由、流式透传和请求日志。
 *
 * @author 文杰
 * @since 2026-10-21
 */
fun Route.proxyRoutes(app: GatewayApplication) {
    responsesWebSocketRoute(app)
    get("/v1/models") {
        val clientKey = authenticate(call, app)
        val models = listExposedModelIds(app, scope = clientKey.accessPolicy.toRoutingAccessScope())
        call.respond(
            buildJsonObject {
                put("object", "list")
                put(
                    "data",
                    buildJsonArray {
                        models.forEach { model ->
                            add(
                                buildJsonObject {
                                    put("id", model)
                                    put("object", "model")
                                    put("created", 0)
                                    put("owned_by", "PrismLLM")
                                },
                            )
                        }
                    },
                )
            },
        )
    }

    GatewayProtocol.entries.forEach { protocol ->
        val endpointPath = protocol.endpointPath ?: return@forEach
        post("/v1$endpointPath") {
            handleProxy(app, call, protocol)
        }
    }
    get("/v1beta/models") {
        val clientKey = authenticate(call, app, GatewayProtocol.GEMINI)
        val models = listExposedModelIds(app, GatewayProtocol.GEMINI, clientKey.accessPolicy.toRoutingAccessScope())
        call.respond(buildJsonObject {
            put("models", buildJsonArray {
                models.forEach { model ->
                    add(buildJsonObject {
                        put("name", "models/$model")
                        put("displayName", model)
                        put("supportedGenerationMethods", buildJsonArray {
                            add(JsonPrimitive("generateContent"))
                            add(JsonPrimitive("streamGenerateContent"))
                        })
                    })
                }
            })
        })
    }
    listOf("/v1beta", "/v1").forEach { version ->
        post("$version/models/{modelAction...}") {
            val modelAction = call.parameters.getAll("modelAction")?.joinToString("/").orEmpty()
            val action = modelAction.substringAfterLast(':', "")
            if (action !in setOf("generateContent", "streamGenerateContent")) {
                throw notFound("unsupported_gemini_action", "仅支持 generateContent 和 streamGenerateContent")
            }
            val model = modelAction.substringBeforeLast(':').takeIf { it.isNotBlank() }
                ?: throw badRequest("invalid_model", "模型名不能为空")
            handleProxy(app, call, GatewayProtocol.GEMINI, model, action == "streamGenerateContent")
        }
    }
}

private suspend fun handleProxy(
    app: GatewayApplication,
    call: ApplicationCall,
    protocol: GatewayProtocol,
    nativeModel: String? = null,
    nativeStream: Boolean? = null,
) {
    val lease = app.requestDrain.acquire(checkNotNull(currentCoroutineContext()[Job]))
        ?: throw serviceUnavailable("gateway_shutting_down", "网关正在停止，请稍后重试")
    lease.use {
        lease.trackResponse(call)
        handleProxyRequest(app, call, protocol, nativeModel, nativeStream)
    }
}

internal suspend fun handleProxyRequest(
    app: GatewayApplication,
    call: ApplicationCall,
    protocol: GatewayProtocol,
    nativeModel: String? = null,
    nativeStream: Boolean? = null,
    wsTurn: ResponsesWebSocketTurn? = null,
) {
    val traceContext = TraceContextFactory.fromHeaderOrCreate(call.request.headers["traceparent"])
    if (wsTurn == null) {
        call.response.header("traceparent", traceContext.traceparent)
        call.response.header("X-Trace-Id", traceContext.traceId)
    }
    // 在任何提前抛出的错误前捕获来源信息，保证失败请求的日志同样带 IP 与 User-Agent。
    val clientAccess = requestAccessLogMetadata(call, app.config.trustedProxyNetworks)
    // 复用访问日志的 IP 解析（信任代理、XFF 反向遍历）；UA 单独清洗，避免日志转义把空格变成 %20。
    val clientUserAgent = call.request.headers[HttpHeaders.UserAgent]
        ?.replace(USER_AGENT_WHITESPACE, " ")
        ?.trim()
        ?.take(300)
        ?.takeUnless { it.isEmpty() }
    val requestBodyCapture = RequestBodyCapture(
        app.retentionSettingsRepository.isRequestBodyLoggingEnabled(),
        app.retentionSettingsRepository.requestBodyLogLimitBytes(),
    )

    // 同一 WebSocket 握手下的各轮必须独立结算，不能复用握手的请求 ID。
    val requestId = call.request.headers["X-Request-Id"]?.takeIf { wsTurn == null }
        ?.take(64)
        ?.takeIf { it.isNotBlank() }
        ?: UUID.randomUUID().toString()
    if (wsTurn == null) call.response.header("X-Request-Id", requestId)

    val startedAt = System.nanoTime()
    val state = ProxyState()
    var clientKey: ClientKeyRecord? = null
    var requestLimitLease: RequestLimitLease? = null
    val channelQuotaCharges = mutableListOf<ChannelQuotaCharge>()
    var keyOutcomePending = false
    var quotaSettlementPending = false
    var alias = "unknown"
    var channelId: String? = null
    var channelName: String? = null
    var channelKeyId: String? = null
    var channelKeyName: String? = null
    var upstreamModel: String? = null
    var upstreamProtocol: GatewayProtocol? = null
    var pricingModelId: String? = null
    var pricingSnapshot: ResolvedModelPrice? = null
    var pricingSnapshotCaptured = false
    var streamMode: Boolean? = null
    var reasoningEffort: String? = null
    var loggedReasoningMode: ReasoningMode? = null
    var statusCode = HttpStatusCode.InternalServerError.value
    var errorCode: String? = null
    var failureStage: FailureStage? = null
    var errorMessage: String? = null
    var upstreamErrorCode: String? = null
    var upstreamErrorBody: String? = null
    var upstreamAttempts = 0
    val attemptEvents = mutableListOf<UpstreamAttemptRecord>()
    val skippedEvents = mutableMapOf<RouteCandidate, UpstreamAttemptRecord>()
    var recordedAttempts = 0
    var phase = FailureStage.REQUEST
    var liveTrace: RoutingLiveTraceHandle? = null

    if (!app.durableWriteOutbox.storageReady) {
        throw serviceUnavailable("durable_storage_unavailable", "持久补偿存储不可用，请检查磁盘")
    }
    try {
        clientKey = authenticate(call, app, protocol)
        requestLimitLease = app.requestLimitService.acquire(clientKey)
        val received = if (wsTurn == null) {
            call.receiveLimitedJson(app.config.requestBodyLimitBytes, requestBodyCapture)
        } else {
            requestBodyCapture.begin()
            requestBodyCapture.append(wsTurn.bytes, wsTurn.bytes.size)
            requestBodyCapture.complete()
            ReceivedJson(wsTurn.json, wsTurn.bytes)
        }
        val requestJson = received.json
        val headers = call.request.headers
        val codex = CodexTurnMetadata(headers::get, requestJson)
        val conversation = UpstreamConversation.fromRequest(headers::get, requestJson, clientKey.id, codex)
        call.attributes.put(UPSTREAM_CONVERSATION, conversation)
        val reasoning = ReasoningEffort.inspect(requestJson, protocol)
        reasoningEffort = reasoning.effort
        val reasoningMode = reasoning.mode
        // 握手头不会随轮次更新，只有首帧缺少档位时才可用它兜底。
        loggedReasoningMode = codex.logMode(protocol, reasoningMode, allowHeader = wsTurn == null || wsTurn.isFirst)
        val totalTimeoutMs = if (reasoningMode == ReasoningMode.PERSISTENT) {
            app.config.persistentTotalTimeoutMs ?: app.config.totalTimeoutMs
        } else app.config.totalTimeoutMs
        // 读取请求和鉴权耗时仍计入本轮预算，切换候选时不重置。
        val deadlineNanos = startedAt + totalTimeoutMs * 1_000_000
        val modelElement = requestJson["model"] as? JsonPrimitive
        alias = nativeModel ?: modelElement
            ?.takeIf { it.isString }
            ?.content
            ?.takeIf { it.isNotBlank() }
            ?: throw badRequest("invalid_model", "model 必须是非空字符串")
        val accessScope = clientKey.accessPolicy.toRoutingAccessScope()
        val streamElement = requestJson["stream"]
        val stream = nativeStream ?: when (streamElement) {
            null -> false
            is JsonPrimitive -> {
                if (streamElement.isString) throw badRequest("invalid_stream", "stream 必须是布尔值")
                streamElement.booleanOrNull ?: throw badRequest("invalid_stream", "stream 必须是布尔值")
            }
            else -> throw badRequest("invalid_stream", "stream 必须是布尔值")
        }
        streamMode = stream
        if (stream) app.metrics.activeStreams.incrementAndGet()
        if (!reasoning.validEffort) {
            throw badRequest(
                "invalid_reasoning_effort",
                "无效的推理强度，支持的标准档位为 ${ReasoningEffort.knownEfforts.joinToString("、")}",
            )
        }
        val trace = app.routingLiveTraces.start(
            requestId = requestId,
            clientKeyId = clientKey.id,
            clientKeyName = clientKey.name,
            modelId = alias,
            protocol = protocol.value,
            stream = streamMode == true,
        )
        liveTrace = trace
        state.liveTrace = trace
        phase = FailureStage.ROUTING
        // 路由与「为什么不可用」的判定共用一次目录快照：分开查询会在凭据恢复的瞬间
        // 得出「无候选却又查不出原因」的自相矛盾结论，进而把已配置的模型误报成 404。
        val availability = app.modelCatalog.resolve(alias, protocol, scope = accessScope)
        trace.route(availability.routeFingerprint)
        if (availability.accessDenied) {
            val code = if (availability.modelAccessDenied) "model_access_denied" else "route_access_denied"
            val message = if (availability.modelAccessDenied) "调用方密钥无权访问模型 $alias"
                else "调用方密钥无权使用模型 $alias 的渠道或密钥"
            if (wsTurn == null) call.response.header("X-Prism-Error-Code", code)
            throw GatewayError(HttpStatusCode.Forbidden, code, message, "permission_error")
        }
        if (availability.passthroughModelMismatch) {
            throw badRequest("passthrough_model_mismatch", "请求透传要求模型 ID 与上游模型名一致")
        }
        val candidates = wsTurn?.connection?.eligible(availability.candidates) ?: availability.candidates
        if (candidates.any { it.channel.requestPassthrough }) state.passthroughBody = received.bytes
        if (candidates.isEmpty()) {
            // 当前协议本来就没有路可走（渠道既不原生支持也无法转换）时优先报协议错误，
            // 否则会把「换个协议就能用」误导成「凭据暂时不可用」。
            if (!availability.protocolReachable) {
                if (!availability.configured) throw notFound("model_not_found", "模型 $alias 不存在或没有可用渠道")
                throw protocolNotSupported(alias, protocol)
            }
            // 模型已配置但凭据全部停用时，客户端重试或等自动恢复就能成功，不能用 404 通知其改配置。
            throw serviceUnavailable(
                "model_credentials_unavailable",
                "模型 $alias 已配置，但当前没有可用的上游凭据",
                availability.retryAt?.let { it - System.currentTimeMillis() }?.takeIf { it > 0 },
            )
        }
        // 搜索准备只在目录已完成存在性和授权分类、且存在授权候选后执行。
        // 搜索设置每次请求读取一次：管理台保存后立即生效，未保存时沿用环境变量默认值。
        // 读取失败只代表搜索不可用，不能影响本来可以透传的请求；也不回退环境变量，避免意外重新开启搜索。
        val hasStandardChannel = candidates.any { !it.channel.requestPassthrough }
        val webSearchRuntime = if (hasStandardChannel && protocol == GatewayProtocol.RESPONSES &&
            reasoningMode == ReasoningMode.STANDARD &&
            hasBuiltInWebSearch(requestJson)
        ) {
            val settings = try {
                app.webSearchSettingsRepository.load().effective(app.config.webSearch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            settings?.let {
                WebSearchRuntime(WebSearchService.fromConfig(it, app.searchHttpClient), it.maxRounds)
            }
        } else {
            null
        }
        val globalOverrides = if (hasStandardChannel) app.upstreamRequestSettingsRepository.load().overrides
            else UpstreamRequestOverrides()
        if (hasStandardChannel) state.systemPromptSettings = app.systemPromptSettingsRepository.load()
        val headerProfiles = if (hasStandardChannel) app.upstreamHeaderCatalogService.profiles() else emptyList()

        phase = FailureStage.ROUTING

        /** 记录候选在路由阶段被跳过的事件，保持与实际上游尝试的相对顺序。 */
        fun markSkipped(candidate: RouteCandidate, reason: String) {
            if (skippedEvents.containsKey(candidate)) return
            val event = UpstreamAttemptRecord(
                index = 0,
                channelId = candidate.channel.id,
                channelName = candidate.channel.name,
                channelKeyId = candidate.credential.id,
                channelKeyName = candidate.credential.name,
                upstreamModel = candidate.upstreamModel,
                upstreamProtocol = if (protocol in candidate.channel.protocols) {
                    protocol
                } else {
                    candidate.channel.protocols.firstOrNull { ProtocolConversion.supports(protocol, it) }
                },
                elapsedMs = 0,
                skipped = true,
                skipReason = reason,
            )
            attemptEvents += event
            skippedEvents[candidate] = event
            state.liveTrace?.skip(candidate, reason)
        }

        var lastError: GatewayError? = null
        var conversionError: ProtocolConversionException? = null
        var retryFrom: String? = null
        var retryFromAttemptIndex: Int? = null
        var retryReason: String? = null
        var rateLimitRetryAfterMs: Long? = null
        var rateLimitReason: ChannelKeyRateLimitReason? = null
        val rateLimitedCandidates = mutableSetOf<RouteCandidate>()
        fun rememberRateLimitDenial(candidate: RouteCandidate, reason: ChannelKeyRateLimitReason, retryAfterMs: Long) {
            rateLimitedCandidates += candidate
            val current = rateLimitRetryAfterMs
            if (current == null || retryAfterMs < current) {
                rateLimitRetryAfterMs = retryAfterMs
                rateLimitReason = reason
            }
        }
        fun rememberQuotaDenial(candidate: RouteCandidate, state: ProxyState) {
            state.quotaDeniedReason?.let { reason ->
                app.metrics.upstreamKeyRateLimitSkipped(candidate.channel.name, reason.metricValue)
                rememberRateLimitDenial(candidate, reason, state.quotaDeniedRetryAfterMs)
            } ?: run {
                quotaSettlementPending = true
            }
        }

        // 冷却候选暂缓常规尝试；账号级窗口与并发是硬限制，不进入 fail-open。
        val blocked = mutableSetOf<RouteCandidateKey>()
        for (candidate in candidates) {
            if (app.candidateCooldown.isBlocked(candidate.channel.id, candidate.credential.id, candidate.upstreamModel)) {
                app.metrics.upstreamCooldownSkipped(candidate.channel.name)
                blocked.add(candidate.key)
                markSkipped(candidate, RouteSkipReasons.COOLDOWN)
                continue
            }
        }

        // 有备用渠道时沿用原有快速回退。只有单一候选时短暂等候，并在准入锁内再次检查。
        candidates.singleOrNull()?.channelKey?.let { key ->
            val start = System.nanoTime()
            val budget = minOf(app.config.keyOutcomeWaitMs, remainingMs(deadlineNanos))
            val result = app.durableWriteOutbox.awaitPendingSuccess(key.id, budget)
            if (result != OutcomeWait.NONE) app.metrics.keyOutcomeWait(result.name.lowercase(), System.nanoTime() - start)
        }
        val activeByCredential = app.upstreamOccupancy.snapshot().entries
            .groupBy { it.key.channelId to it.key.keyId }
            .mapValues { (_, entries) -> entries.sumOf { it.value } }
        val schedulerOccupancy = activeByCredential.entries.associate { (key, value) ->
            CandidateLoadKey(key.first, key.second) to value
        }
        val affinityKey = app.cacheAffinityRouter.affinityKey(
            clientKeyId = clientKey.id,
            model = alias,
            routeFingerprint = availability.routeFingerprint ?: 0,
            promptCacheKey = (requestJson["prompt_cache_key"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            sessionId = conversation.threadId.takeIf { conversation.stable },
        )
        fun schedule(pool: List<RouteCandidate>) = app.candidateScheduler.schedule(
            candidates = pool,
            pinnedChannelId = availability.pinnedChannelId,
            preferredChannelIds = availability.preferredChannelIds,
            stats = app.routeCandidateStats,
            occupancy = schedulerOccupancy,
            stream = stream,
        )
        val fullSchedule = schedule(candidates)
        val regularSchedule = if (blocked.isEmpty()) fullSchedule else schedule(candidates.filterNot { it.key in blocked })
        val scoreSampledAt = System.currentTimeMillis()
        // Session affinity may break ties after quality and idle preference, but cannot override preferred channels.
        val routed = app.cacheAffinityRouter.order(
            affinityKey,
            regularSchedule.candidates,
            pinnedChannelId = availability.pinnedChannelId,
            scores = regularSchedule.scores,
            preferredChannelIds = availability.preferredChannelIds,
        )
        trace.configureCandidates(
            candidates = routed.candidates,
            scores = regularSchedule.scores,
            sampledAt = scoreSampledAt,
        )

        /**
         * 尝试单个候选并把结果记入冷却。返回 null 表示响应已完成，返回异常交由外层决定是否继续。
         */
        suspend fun runAttempt(
            candidate: RouteCandidate,
            resources: CandidateAttemptResources,
        ): GatewayError? {
            val permit = checkNotNull(resources.cooldownPermit)
            if (remainingMs(deadlineNanos) == 0L) throw upstreamDeadlineExceeded()
            // 首 token 软阈值按本次尝试计时，不继承前面候选消耗掉的时间。
            val attemptStartedNanos = System.nanoTime()
            state.attemptUsage = null
            state.quotaDenied = false
            state.quotaDeniedReason = null
            state.quotaDeniedRetryAfterMs = 0
            state.attemptFirstTokenMs = null
            state.upstreamStatus = null
            state.upstreamReportedModel = null
            state.upstreamCallStarted = false
            state.streamError = null
            state.upstreamErrorBody = null
            state.responsesStreamRuleBody = null
            state.hasResponsesJsonOutcome = false
            state.hasIncompleteResponsesCompletion = false
            state.outputLimitReached = false
            state.errorCode = null
            upstreamProtocol = null
            channelId = candidate.channel.id
            channelName = candidate.channel.name
            channelKeyId = candidate.credential.id
            channelKeyName = candidate.credential.name
            upstreamModel = candidate.upstreamModel
            // 普通模式下，双协议渠道也可走 Chat 搜索代理。Ultra 和 Persistent 由原生 Responses 上游处理搜索。
            val searchRuntime = webSearchRuntime?.takeIf { it.available && !candidate.channel.requestPassthrough }
                ?.takeIf { GatewayProtocol.CHAT_COMPLETIONS in candidate.channel.protocols }
            val webSearchProxy = searchRuntime != null
            val plan = forwardingPlan(candidate, protocol, alias, webSearchProxy, wsTurn != null)
            val attemptProtocol = plan.protocol
            attemptProtocol?.takeIf { it != protocol }?.let { target ->
                app.metrics.protocolConversion(protocol.value, target.value)
            }
            // 先解析候选价格，成功后才提交快照；解析失败时保留前一候选已产生用量的计价信息。
            // 标记本次请求已做过价格预检，结算阶段不再重复查价或重复计入结算失败指标。
            pricingSnapshotCaptured = true
            val resolvedPricing = try {
                withTimeout(remainingMs(deadlineNanos)) {
                    app.modelPricingService.resolve(
                        candidate.channel.id, candidate.upstreamModel, candidate.pricingModelId,
                    )
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                app.metrics.requestSettlementFailed("pricing")
                throw serviceUnavailable("pricing_unavailable", "价格查询暂时不可用，请稍后重试")
            }
            if (remainingMs(deadlineNanos) == 0L) throw upstreamDeadlineExceeded()
            pricingModelId = candidate.pricingModelId
            var dailyLease: ChannelKeyDailyLease? = null
            var searchQuotaHooks: SearchQuotaHooks? = null
            var attemptSucceeded = false
            var attemptCost = BigDecimal.ZERO
            var quotaError: GatewayError? = null
            upstreamAttempts += 1
            phase = FailureStage.UPSTREAM
            val pendingRetryFrom = retryFrom
            val pendingRetryFromAttemptIndex = retryFromAttemptIndex
            val pendingRetryReason = retryReason
            var forwarding: ForwardingDetails? = null
            var attemptRecorded = false
            fun recordAttempt(status: Int?, error: GatewayError?, committed: Boolean, errorCode: String? = null) {
                if (attemptRecorded) return
                attemptRecorded = true
                if (!state.upstreamCallStarted) {
                    upstreamAttempts -= 1
                    return
                }
                // 只有真正发出上游尝试才消费故障切换上下文；中途跳过的候选不应吞掉上一条失败尝试的切换来源。
                val failoverFromIndex = pendingRetryFromAttemptIndex
                val failoverReason = safeTraceErrorCode(pendingRetryReason)
                pendingRetryFrom?.let { from ->
                    app.metrics.upstreamRetry(from, candidate.channel.name, pendingRetryReason ?: "upstream_error")
                    if (retryFrom == from) {
                        retryFrom = null
                        retryFromAttemptIndex = null
                        retryReason = null
                    }
                }
                skippedEvents.remove(candidate)?.let { attemptEvents.remove(it) }
                upstreamProtocol = attemptProtocol
                val upstreamError = state.streamError ?: error
                pricingSnapshot = resolvedPricing
                recordedAttempts += 1
                val amount = attemptPrice(state.attemptUsage, resolvedPricing, attemptSucceeded)?.amount
                attemptCost = amount ?: BigDecimal.ZERO
                val attempt = UpstreamAttemptRecord(
                    index = recordedAttempts,
                    channelId = candidate.channel.id,
                    channelName = candidate.channel.name,
                    channelKeyId = candidate.credential.id,
                    channelKeyName = candidate.credential.name,
                    upstreamModel = candidate.upstreamModel,
                    upstreamReportedModel = state.upstreamReportedModel,
                    upstreamProtocol = attemptProtocol,
                    statusCode = state.upstreamStatus ?: status,
                    upstreamErrorStatusCode = upstreamError?.upstreamStatus,
                    errorCode = errorCode ?: error?.code,
                    upstreamErrorCode = upstreamError?.upstreamCode?.take(200),
                    errorMessage = upstreamError?.message?.asLogMessage(),
                    elapsedMs = (System.nanoTime() - attemptStartedNanos) / 1_000_000,
                    firstTokenMs = state.attemptFirstTokenMs,
                    committed = committed,
                    retryable = error?.retryable ?: false,
                    failoverFromIndex = failoverFromIndex,
                    failoverReason = failoverReason,
                    forwardingMode = plan.mode,
                    modelRewritten = plan.modelRewritten,
                    forwarding = forwarding,
                    outputLimitReached = state.outputLimitReached,
                    billing = attemptBilling(state.attemptUsage, resolvedPricing, attemptSucceeded, amount),
                )
                attemptEvents += attempt
                state.liveTrace?.attemptFinished(attempt, addUsage(state.usage, state.attemptUsage))
                app.routeCandidateStats.record(attempt, stream)
                app.notificationRuntime.observe(attempt)
            }
            return try {
                app.keyAvailabilityGate.withReader(candidate.credential.id) {
                    val channelKey = candidate.channelKey
                    if (channelKey != null) {
                        if (app.durableWriteOutbox.hasPendingOutcome(channelKey.id)) {
                            keyOutcomePending = true
                            throw CandidateUnavailableException(RouteSkipReasons.KEY_PENDING_OUTCOME)
                        }
                        if (!app.keyAutoDisableRepository.isAvailable(channelKey)) {
                            throw CandidateUnavailableException(RouteSkipReasons.KEY_DISABLED)
                        }
                    }
                    // 定价、可用性和请求转换都在本地预检完成后再占用每日请求名额。
                    val preparedRequest = if (searchRuntime == null) {
                        prepareUpstreamRequest(
                            app, call, requestJson, candidate, alias, state, protocol, attemptProtocol ?: protocol,
                            globalOverrides, headerProfiles, clientKey?.id, stream = stream,
                            webSocket = wsTurn != null,
                        )
                    } else {
                        val probeRequest = prepareResponsesSearchRequest(requestJson, syntheticWebSearchName(requestJson))
                        ProtocolConversion.convertRequest(
                            protocol,
                            attemptProtocol ?: protocol,
                            probeRequest,
                            candidate.upstreamModel,
                        )
                        null
                    }
                    forwarding = preparedRequest.describeForwarding(stream, wsTurn != null)
                    if (channelKey != null && channelKey.state == ChannelKeyState.AUTO_TEMPORARY) {
                        val leaseMs = maxOf(
                            KeyAutoDisableRepository.PROBE_LEASE_MS,
                            app.config.firstTokenTimeoutMs + 5_000,
                            totalTimeoutMs + 5_000,
                        )
                        val probeLease = resources.claimProbe {
                            app.keyAutoDisableRepository.claimProbe(channelKey, leaseMs = leaseMs)
                        }
                        if (probeLease == null) throw CandidateUnavailableException(RouteSkipReasons.KEY_PROBE_BUSY)
                    }
                    if (channelKey != null) {
                        when (val dailyDecision = app.channelKeyDailyQuotaService.acquire(channelKey)) {
                            ChannelKeyDailyDecision.SettlementPending -> {
                                quotaSettlementPending = true
                                markSkipped(candidate, RouteSkipReasons.KEY_QUOTA_SETTLEMENT_PENDING)
                                quotaError = GatewayError(
                                    HttpStatusCode.BadGateway,
                                    "no_candidate",
                                    "密钥用量结算待恢复，请尝试其他候选",
                                    "api_error",
                                    retryable = true,
                                )
                                return@withReader
                            }
                            is ChannelKeyDailyDecision.Denied -> {
                                app.metrics.upstreamKeyRateLimitSkipped(candidate.channel.name, dailyDecision.reason.metricValue)
                                rememberRateLimitDenial(candidate, dailyDecision.reason, dailyDecision.retryAfterMs)
                                markSkipped(candidate, rateLimitSkipReason(dailyDecision.reason))
                                quotaError = GatewayError(
                                    HttpStatusCode.BadGateway,
                                    "no_candidate",
                                    "密钥准入被限流，请尝试其他候选",
                                    "api_error",
                                    retryable = true,
                                )
                                return@withReader
                            }
                            is ChannelKeyDailyDecision.Allowed -> dailyLease = dailyDecision.lease
                        }
                    }
                    if (wsTurn != null) {
                        proxyWebSocketTurn(app, wsTurn, checkNotNull(preparedRequest), candidate, permit, alias,
                            startedAt, attemptStartedNanos, deadlineNanos, state, traceContext.traceparent)
                    } else if (searchRuntime != null) {
                        val searchQuota = if (candidate.channelKey?.rateLimit?.hasDailyLimit == true) SearchQuotaHooks(
                            initialLease = dailyLease,
                            acquire = {
                                val key = candidate.channelKey
                                if (key == null) null else when (
                                    val decision = app.channelKeyDailyQuotaService.acquire(key)
                                ) {
                                    ChannelKeyDailyDecision.SettlementPending ->
                                        throw SearchQuotaDeniedException(settlementPending = true)
                                    is ChannelKeyDailyDecision.Denied -> throw SearchQuotaDeniedException(
                                        reason = decision.reason,
                                        retryAfterMs = decision.retryAfterMs,
                                    )
                                    is ChannelKeyDailyDecision.Allowed -> decision.lease
                                }
                            },
                            settleCharge = { lease, usage, succeeded ->
                                val tokens = usage?.let {
                                    quotaTokensFromUsage(it.total, it.input, it.output)
                                } ?: 0L
                                val cost = calculateAttemptCost(usage, resolvedPricing, succeeded)
                                if (tokens > 0 || cost.signum() > 0) {
                                    channelQuotaCharges += ChannelQuotaCharge(lease, tokens, cost)
                                }
                            },
                        ) else null
                        searchQuotaHooks = searchQuota
                        if (stream) {
                            proxySearchStream(
                                app, call, requestJson, candidate, alias, deadlineNanos, state,
                                traceContext.traceparent, globalOverrides, headerProfiles, searchRuntime, searchQuota,
                            )
                        } else {
                            proxySearchJson(
                                app, call, requestJson, candidate, alias, deadlineNanos, state,
                                traceContext.traceparent, globalOverrides, headerProfiles, searchRuntime, searchQuota,
                            )
                        }
                    } else if (stream) {
                        proxyStream(
                            app,
                            call,
                            requestJson,
                            candidate,
                            permit,
                            alias,
                            startedAt,
                            attemptStartedNanos,
                            deadlineNanos,
                            state,
                            protocol,
                            attemptProtocol ?: protocol,
                            traceContext.traceparent,
                            allowUpstreamErrorFailover = upstreamAttempts < app.config.maxAttempts && upstreamAttempts < candidates.size,
                            globalOverrides = globalOverrides,
                            headerProfiles = headerProfiles,
                            clientKeyId = clientKey?.id,
                            preparedInput = preparedRequest,
                        )
                    } else {
                        proxyJson(
                            app, call, requestJson, alias, candidate, deadlineNanos, state, protocol,
                            attemptProtocol ?: protocol, traceContext.traceparent, globalOverrides, headerProfiles,
                            clientKey?.id,
                            preparedInput = preparedRequest,
                        )
                    }
                }
                val pendingQuotaError = quotaError
                if (pendingQuotaError != null) {
                    upstreamAttempts -= 1
                    return pendingQuotaError
                }
                if (state.quotaDenied) {
                    // 流式搜索的后续轮次被拒：响应已提交，无法故障转移；仍记录限流统计与停用结果。
                    rememberQuotaDenial(candidate, state)
                }
                statusCode = state.statusCode
                attemptSucceeded = state.errorCode == null && (state.committed || state.upstreamStatus in 200..299)
                app.metrics.upstreamAttempt(
                    candidate.channel.name,
                    state.statusCode < 400 && state.errorCode == null,
                )
                recordAttempt(state.statusCode, null, state.committed, state.errorCode)
                if (state.quotaDenied || state.errorCode == "responses_cancelled") {
                    // 每日额度拒绝、用户主动取消都不计入密钥故障冷却。
                } else if (state.errorCode == null || state.hasResponsesJsonOutcome) {
                    // Responses JSON 终态用于计费和请求日志。完整的 HTTP 2xx 响应说明渠道与密钥可用。
                    resources.recordCooldown { app.candidateCooldown.recordSuccess(it) }
                    recordKeyOutcome(app, candidate, KeyAttemptSignal.Success, requestId, resources.probeLease)
                } else {
                    if (state.hasIncompleteResponsesCompletion) {
                        // 上游正常结束了流，内层 incomplete 表示生成未完成，不能据此冷却渠道。
                        resources.recordCooldown { app.candidateCooldown.recordSuccess(it) }
                    } else {
                        resources.recordCooldown { app.candidateCooldown.recordFailure(it, FailureKind.TRANSPORT) }
                            ?.let { app.metrics.upstreamCooldownStarted(candidate.channel.name, it.reason) }
                    }
                    // 流已交付的上游错误仍独立交给密钥规则处理。
                    val terminalSignal = state.streamError?.toKeyAttemptSignal(state.upstreamStatus)
                        ?: (state.responsesStreamRuleBody ?: state.upstreamErrorBody)?.let {
                            KeyAttemptSignal.UpstreamResponse(
                                statusCode = state.upstreamStatus ?: HttpStatusCode.OK.value,
                                errorBody = it,
                                upstreamCode = state.errorCode,
                            )
                        }
                    if (terminalSignal != null) {
                        recordKeyOutcome(app, candidate, terminalSignal, requestId, resources.probeLease)
                    }
                }
                null
            } catch (e: CandidateUnavailableException) {
                upstreamAttempts -= 1
                markSkipped(candidate, e.skipReason)
                GatewayError(
                    HttpStatusCode.BadGateway, "no_candidate", "密钥已停用，请尝试其他候选", "api_error",
                    retryable = true,
                )
            } catch (e: SearchQuotaDeniedException) {
                if (state.upstreamCallStarted) {
                    recordAttempt(state.upstreamStatus ?: state.statusCode, null, state.committed, e.errorCode)
                } else {
                    upstreamAttempts -= 1
                }
                if (e.settlementPending) {
                    quotaSettlementPending = true
                    if (!state.upstreamCallStarted) markSkipped(candidate, RouteSkipReasons.KEY_QUOTA_SETTLEMENT_PENDING)
                    GatewayError(
                        HttpStatusCode.BadGateway,
                        "no_candidate",
                        "密钥用量结算待恢复，请尝试其他候选",
                        "api_error",
                        retryable = true,
                    )
                } else {
                    val reason = checkNotNull(e.reason)
                    app.metrics.upstreamKeyRateLimitSkipped(candidate.channel.name, reason.metricValue)
                    rememberRateLimitDenial(candidate, reason, e.retryAfterMs)
                    if (!state.upstreamCallStarted) markSkipped(candidate, rateLimitSkipReason(reason))
                    GatewayError(
                        HttpStatusCode.BadGateway,
                        "no_candidate",
                        "密钥准入被限流，请尝试其他候选",
                        "api_error",
                        retryable = true,
                    )
                }
            } catch (e: GatewayError) {
                if (e.code == "client_disconnect") {
                    recordAttempt(state.statusCode.takeIf { state.committed }, e, state.committed)
                    throw e
                }
                if (state.quotaDenied) {
                    rememberQuotaDenial(candidate, state)
                    recordAttempt(
                        state.upstreamStatus ?: state.statusCode.takeIf { state.committed },
                        e,
                        state.committed,
                        e.code,
                    )
                    return GatewayError(
                        HttpStatusCode.BadGateway,
                        "no_candidate",
                        "密钥准入被限流，请尝试其他候选",
                        "api_error",
                        retryable = true,
                    )
                }
                try {
                    currentCoroutineContext().ensureActive()
                } catch (cancelled: CancellationException) {
                    recordAttempt(state.upstreamStatus ?: state.statusCode.takeIf { state.committed }, null, state.committed, "client_cancelled")
                    throw cancelled
                }
                val resolvedError = applyRequestRuleAction(app, candidate, e, state)
                app.metrics.upstreamError(candidate.channel.name, resolvedError.code)
                val kind = classifyFailure(resolvedError)
                if (kind != null && !state.quotaDenied) {
                    resources.recordCooldown { app.candidateCooldown.recordFailure(it, kind, resolvedError.retryAfterMs) }
                        ?.let { trigger ->
                            app.metrics.upstreamCooldownStarted(candidate.channel.name, trigger.reason)
                            if (trigger.reason == CandidateCooldown.REASON_AUTH) {
                                proxyLogger.error(
                                    "上游凭据被拒绝，渠道 {} 密钥 {} 模型 {} 进入长冷却（{}ms），请检查密钥配置",
                                    candidate.channel.name,
                                    candidate.credential.name,
                                    candidate.upstreamModel,
                                    app.config.cooldown.authFailureMs,
                                )
                            }
                        }
                }
                val failureCommitted = state.committed || resolvedError.code == "stream_interrupted" || resolvedError.code == "stream_timeout"
                recordAttempt(
                    // 优先记录实际收到的 HTTP 状态码；流内错误事件里的状态码只是事件语义。
                    state.upstreamStatus ?: resolvedError.upstreamStatus ?: state.statusCode.takeIf { failureCommitted },
                    resolvedError,
                    failureCommitted,
                )
                val signal = resolvedError.toKeyAttemptSignal(state.upstreamStatus)
                if (signal != null) {
                    recordKeyOutcome(app, candidate, signal, requestId, resources.probeLease)
                }
                resolvedError
            } catch (e: ProtocolConversionException) {
                if (state.upstreamCallStarted) {
                    recordAttempt(
                        state.upstreamStatus,
                        GatewayError(
                            if (state.committed) HttpStatusCode.OK else HttpStatusCode.BadGateway,
                            if (state.committed) "protocol_conversion_failed" else "protocol_conversion_unsupported",
                            "${e.field}: ${e.message}",
                        ),
                        state.committed,
                    )
                }
                // 已收到上游 2xx 说明凭据可用；未调用上游的本地转换失败只归还探测。
                if (resources.probeLease != null && state.upstreamCallStarted && state.upstreamStatus in 200..299) {
                    recordKeyOutcome(app, candidate, KeyAttemptSignal.Success, requestId, resources.probeLease)
                }
                if (state.committed) {
                    // 响应已提交后才发生转换失败：保留真实原因，便于和普通流中断区分。
                    throw e
                }
                // 请求在本地转换阶段就失败时没有真正调用上游，不写入尝试明细，也不消耗尝试预算。
                if (!state.upstreamCallStarted) {
                    upstreamAttempts -= 1
                    conversionError = e
                    markSkipped(candidate, RouteSkipReasons.PROTOCOL_CONVERSION_UNSUPPORTED)
                    return GatewayError(
                        HttpStatusCode.BadGateway,
                        "no_candidate",
                        "协议转换不支持，尝试其他候选",
                        "api_error",
                        retryable = true,
                    )
                }
                conversionError = e
                GatewayError(
                    HttpStatusCode.BadGateway,
                    "no_candidate",
                    "协议转换不支持，尝试其他候选",
                    "api_error",
                    retryable = true,
                )
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    recordAttempt(
                        state.upstreamStatus ?: state.statusCode.takeIf { state.committed },
                        null,
                        state.committed,
                        "client_cancelled",
                    )
                    throw e
                }
                recordAttempt(
                    state.statusCode.takeIf { state.committed },
                    GatewayError(HttpStatusCode.InternalServerError, "internal_error", e.message ?: e::class.simpleName.toString()),
                    state.committed,
                )
                throw e
            } finally {
                val attemptUsage = state.attemptUsage
                if (attemptUsage != null) {
                    // 保留各上游尝试已上报的用量，与搜索多轮重试口径一致；失败尝试的用量仍归属产生它的渠道密钥租约。
                    state.usage = addUsage(state.usage, attemptUsage)
                }
                val lease = dailyLease
                if (searchRuntime == null && lease != null) {
                    val tokens = attemptUsage?.let {
                        quotaTokensFromUsage(it.total, it.input, it.output)
                    } ?: 0L
                    val cost = attemptCost
                    // 按次价格只在成功尝试产生；失败尝试无 usage 时费用为 0，成功请求即使无 usage 也计入按次价格。
                    if (tokens > 0 || cost.signum() > 0) {
                        channelQuotaCharges += ChannelQuotaCharge(lease, tokens, cost)
                    }
                }
                val channelKey = candidate.channelKey
                val exhaustedLeases = if (searchRuntime == null) {
                    listOfNotNull(dailyLease?.takeIf { it.requestExhausted })
                } else {
                    searchQuotaHooks?.exhaustedLeases().orEmpty()
                }
                if (channelKey != null) {
                    for (exhaustedLease in exhaustedLeases) {
                        withContext(NonCancellable) {
                            runCatching { app.channelKeyDailyQuotaService.disableAfterExhaustion(channelKey, exhaustedLease) }
                                .onFailure { cause ->
                                    proxyLogger.warn(
                                        "每日请求额度用尽后停用密钥失败，keyId={}, exceptionType={}",
                                        channelKey.id, cause.javaClass.simpleName,
                                    )
                                }
                        }
                    }
                }
            }
        }

        suspend fun admitAndAttempt(
            candidate: RouteCandidate,
            failOpen: Boolean,
        ): GatewayError? =
            CandidateAttemptResources(
                releaseCooldown = app.candidateCooldown::release,
                releaseRateLimit = app.channelKeyRateLimiter::release,
                releaseProbe = { lease ->
                    if (!app.durableWriteOutbox.hasPendingOutcome(lease.keyId)) {
                        app.keyAutoDisableRepository.releaseProbe(lease)
                    }
                },
                onReleaseFailure = { resource, cause ->
                    proxyLogger.error(
                        "候选资源归还失败，resource={}, keyId={}, requestId={}, exceptionType={}",
                        resource, candidate.credential.id, requestId, cause.javaClass.simpleName,
                    )
                },
            ).use { resources ->
                currentCoroutineContext().ensureActive()
                rateLimitedCandidates -= candidate
                val permit = resources.acquireCooldown {
                    if (failOpen) {
                        app.candidateCooldown.forceAcquire(candidate.channel.id, candidate.credential.id, candidate.upstreamModel)
                    } else {
                        app.candidateCooldown.acquire(candidate.channel.id, candidate.credential.id, candidate.upstreamModel)
                    }
                }
                if (permit == null) {
                    app.metrics.upstreamCooldownSkipped(candidate.channel.name)
                    blocked.add(candidate.key)
                    markSkipped(candidate, RouteSkipReasons.COOLDOWN)
                    return@use GatewayError(
                        HttpStatusCode.BadGateway, "no_candidate", "候选处于冷却，请尝试其他候选", "api_error",
                        retryable = true,
                    )
                }
                val rateDecision = resources.acquireRateLimit {
                    candidate.channelKey?.let { app.channelKeyRateLimiter.acquire(it) }
                        ?: ChannelKeyRateLimitDecision.Allowed(null)
                }
                if (rateDecision is ChannelKeyRateLimitDecision.Denied) {
                    app.metrics.upstreamKeyRateLimitSkipped(candidate.channel.name, rateDecision.reason.metricValue)
                    rememberRateLimitDenial(candidate, rateDecision.reason, rateDecision.retryAfterMs)
                    markSkipped(candidate, rateLimitSkipReason(rateDecision.reason))
                    return@use GatewayError(
                        HttpStatusCode.BadGateway, "no_candidate", "密钥准入被限流，请尝试其他候选", "api_error",
                        retryable = true,
                    )
                }
                runAttempt(candidate, resources)
            }

        var index = 0
        while (index < routed.candidates.size && upstreamAttempts < app.config.maxAttempts) {
            val candidate = routed.candidates[index++]
            val recordedBefore = recordedAttempts
            val error = admitAndAttempt(candidate, failOpen = false)
            if (error == null) {
                // 返回 null 只表示响应处理结束；提交后以 response.failed 等方式失败的流仍设置了 errorCode。
                if (state.errorCode == null) {
                    app.cacheAffinityRouter.recordSuccess(affinityKey, routed.version, candidate)
                } else {
                    app.cacheAffinityRouter.recordFailure(affinityKey, candidate)
                }
                return
            }
            // 本地准入拦截（冷却、窗口、额度、并发）不是凭据故障，不失效 home。
            if (error.code != "no_candidate") {
                app.cacheAffinityRouter.recordFailure(affinityKey, candidate)
                lastError = error
            }
            if (state.committed || (wsTurn == null && call.response.isCommitted)) throw error
            if (error.code == "no_candidate") continue
            if (wsTurn != null) throw error
            if (!error.retryable || upstreamAttempts >= app.config.maxAttempts) throw error
            retryFrom = candidate.channel.name
            retryFromAttemptIndex = recordedAttempts.takeIf { it > recordedBefore }
            retryReason = error.code
        }
        // 冷却 fail-open 只重试本模型已配置的候选，沿用完整候选池的评分顺序。
        val fallbackCandidates = if (blocked.isEmpty() || upstreamAttempts >= app.config.maxAttempts) {
            emptyList()
        } else {
            fullSchedule.candidates.filter { it.key in blocked }
        }
        if (fallbackCandidates.isNotEmpty()) {
            trace.configureCooldownFallback(fallbackCandidates, fullSchedule.scores, scoreSampledAt)
        }
        for (candidate in fallbackCandidates) {
            if (upstreamAttempts >= app.config.maxAttempts) break
            val recordedBefore = recordedAttempts
            val error = admitAndAttempt(candidate, failOpen = true)
            if (error == null) {
                if (state.errorCode == null) {
                    app.cacheAffinityRouter.recordSuccess(affinityKey, routed.version, candidate)
                } else {
                    app.cacheAffinityRouter.recordFailure(affinityKey, candidate)
                }
                return
            }
            if (error.code != "no_candidate") {
                app.cacheAffinityRouter.recordFailure(affinityKey, candidate)
                lastError = error
            }
            if (state.committed || (wsTurn == null && call.response.isCommitted)) throw error
            if (error.code == "no_candidate") continue
            if (wsTurn != null) throw error
            if (!error.retryable || upstreamAttempts >= app.config.maxAttempts) throw error
            retryFrom = candidate.channel.name
            retryFromAttemptIndex = recordedAttempts.takeIf { it > recordedBefore }
            retryReason = error.code
        }
        if (lastError == null && keyOutcomePending) {
            throw serviceUnavailable("key_outcome_pending", "密钥结果待确认，请稍后重试", 1000)
        }
        if (lastError == null && quotaSettlementPending) {
            throw serviceUnavailable("quota_settlement_pending", "用量结算正在恢复，请稍后重试")
        }
        if (
            lastError == null &&
            rateLimitRetryAfterMs != null &&
            rateLimitedCandidates.containsAll(candidates)
        ) {
            throw GatewayError(
                HttpStatusCode.TooManyRequests,
                "upstream_key_rate_limit_exceeded",
                when {
                    rateLimitReason == ChannelKeyRateLimitReason.CONCURRENCY -> "上游密钥分组并发请求数已达上限"
                    rateLimitReason == ChannelKeyRateLimitReason.DAILY_REQUESTS -> "上游密钥每日请求数已达上限"
                    rateLimitReason == ChannelKeyRateLimitReason.DAILY_TOKENS -> "上游密钥每日 token 上限已达上限"
                    rateLimitReason == ChannelKeyRateLimitReason.DAILY_USD -> "上游密钥每日 USD 费用已达上限"
                    else -> "上游密钥分组每分钟请求数已达上限"
                },
                "rate_limit_error",
                retryAfterMs = rateLimitRetryAfterMs,
            )
        }
        throw lastError ?: conversionError?.let { e ->
            badRequest("protocol_conversion_unsupported", "${e.field}: ${e.message}")
        } ?: GatewayError(
            HttpStatusCode.BadGateway,
            "no_candidate",
            "没有可用候选",
            "api_error",
        )
    } catch (e: TimeoutCancellationException) {
        statusCode = if (state.committed) HttpStatusCode.OK.value else HttpStatusCode.GatewayTimeout.value
        errorCode = if (state.committed) "stream_timeout" else "upstream_timeout"
        failureStage = if (state.committed) FailureStage.STREAMING else FailureStage.UPSTREAM
        errorMessage = if (state.committed) "上游流式响应超时" else "上游响应超时"
        throw upstreamDeadlineExceeded()
    } catch (e: GatewayError) {
        if (e.code == "client_disconnect") {
            statusCode = e.status.value
            errorCode = e.code
            failureStage = FailureStage.CLIENT
            errorMessage = e.message.asLogMessage()
            if (wsTurn == null && call.response.isCommitted) {
                proxyLogger.debug("client disconnected after response committed, requestId={}", requestId)
                return
            }
            throw e
        }
        if (e.status == HttpStatusCode.TooManyRequests && e.code in QUOTA_REJECTION_CODES) {
            app.metrics.quotaRejection(e.code)
        }
        statusCode = if (state.committed) HttpStatusCode.OK.value else e.status.value
        errorCode = if (state.committed) {
            if (e.code == "upstream_timeout") "stream_timeout" else "stream_interrupted"
        } else {
            e.code
        }
        failureStage = when {
            state.committed -> FailureStage.STREAMING
            phase == FailureStage.UPSTREAM -> FailureStage.UPSTREAM
            phase == FailureStage.ROUTING -> FailureStage.ROUTING
            else -> FailureStage.REQUEST
        }
        errorMessage = e.message.asLogMessage()
        upstreamErrorCode = e.upstreamCode?.take(200)
        upstreamErrorBody = sanitizeUpstreamErrorBody(e.upstreamDiagnosticBody)
        throw e
    } catch (e: CancellationException) {
        statusCode = if (state.committed) HttpStatusCode.OK.value else 499
        errorCode = "client_cancelled"
        failureStage = FailureStage.CLIENT
        errorMessage = "客户端取消请求"
        throw e
    } catch (e: ProtocolConversionException) {
        app.metrics.protocolConversionFailed(
            protocol.value,
            (upstreamProtocol ?: protocol).value,
            "unsupported_field",
        )
        statusCode = if (state.committed) HttpStatusCode.OK.value else HttpStatusCode.BadRequest.value
        errorCode = if (state.committed) "stream_interrupted" else "protocol_conversion_unsupported"
        failureStage = if (state.committed) FailureStage.STREAMING else FailureStage.REQUEST
        errorMessage = "${e.field}: ${e.message}".asLogMessage()
        if (state.committed) throw e
        throw badRequest("protocol_conversion_unsupported", "${e.field}: ${e.message}")
    } catch (e: Throwable) {
        statusCode = if (state.committed) HttpStatusCode.OK.value else HttpStatusCode.InternalServerError.value
        errorCode = if (state.committed) "stream_interrupted" else "internal_error"
        failureStage = when {
            state.committed -> FailureStage.STREAMING
            phase == FailureStage.UPSTREAM -> FailureStage.UPSTREAM
            else -> FailureStage.REQUEST
        }
        errorMessage = e.message.asLogMessage() ?: e::class.simpleName
        throw e
    } finally {
        if (streamMode == true) app.metrics.activeStreams.decrementAndGet()
        if (errorCode == null && state.errorCode != null) {
            failureStage = if (streamMode == true) FailureStage.STREAMING else FailureStage.UPSTREAM
            errorMessage = when (state.errorCode) {
                "responses_failed" -> "上游响应失败"
                "responses_incomplete" -> "上游响应未完成"
                "responses_cancelled" -> "客户端已取消生成"
                "messages_failed" -> "上游响应失败"
                "gemini_failed" -> "上游响应失败"
                "protocol_conversion_failed" -> "上游流无法转换为调用方协议"
                else -> "上游流未正常结束（缺少结束帧）"
            }
        }
        if (upstreamErrorBody == null) {
            upstreamErrorBody = sanitizeUpstreamErrorBody(state.upstreamErrorBody)
        }
        val usage = state.usage
        val totalMs = (System.nanoTime() - startedAt) / 1_000_000
        val finalAttempts = attemptEvents.toList()
        liveTrace?.finish(
            statusCode = statusCode,
            errorCode = errorCode ?: state.errorCode,
            failureStage = failureStage?.value,
            totalMs = totalMs,
            usage = usage,
            stream = streamMode ?: false,
        )
        app.requestFinalizer.finish(
            record = RequestLogRecord(
                requestId = requestId,
                traceId = traceContext.traceId,
                clientKeyId = clientKey?.id,
                clientKeyName = clientKey?.name,
                clientIp = clientAccess.clientIp.takeUnless { it == "-" }?.take(64),
                clientUserAgent = clientUserAgent,
                alias = alias,
                channelId = channelId,
                channelName = channelName,
                channelKeyId = channelKeyId,
                channelKeyName = channelKeyName,
                upstreamModel = upstreamModel,
                pricingModelId = pricingModelId,
                protocol = protocol,
                upstreamProtocol = upstreamProtocol,
                stream = streamMode,
                statusCode = statusCode,
                firstTokenMs = state.firstTokenMs,
                totalMs = totalMs,
                inputTokens = usage?.input,
                outputTokens = usage?.output,
                cachedTokens = usage?.cached,
                cachedWriteTokens = usage?.cacheWrite,
                reasoningTokens = usage?.reasoning,
                reasoningEffort = reasoningEffort,
                reasoningMode = loggedReasoningMode?.value,
                totalTokens = usage?.total,
                usageKnown = usage?.known ?: false,
                costAmount = null,
                costCurrency = null,
                inputPricePerMillion = null,
                outputPricePerMillion = null,
                cachedInputPricePerMillion = null,
                errorCode = errorCode ?: state.errorCode,
                failureStage = failureStage,
                errorMessage = errorMessage,
                upstreamErrorCode = upstreamErrorCode,
                upstreamErrorBody = upstreamErrorBody,
                createdAt = System.currentTimeMillis(),
                upstreamAttempts = upstreamAttempts,
                attempts = finalAttempts,
                requestBody = requestBodyCapture.body,
                requestBodySizeBytes = requestBodyCapture.sizeBytes,
                requestBodySizeExact = requestBodyCapture.sizeExact,
                requestBodyTruncated = requestBodyCapture.truncated,
            ),
            lease = requestLimitLease,
            channelQuotaCharges = channelQuotaCharges.toList(),
            elapsedMs = { (System.nanoTime() - startedAt) / 1_000_000 },
            priceSnapshot = pricingSnapshot,
            priceSnapshotCaptured = pricingSnapshotCaptured,
        )
    }
}

private fun String?.asLogMessage(): String? = this?.trim()?.take(1000)?.takeIf { it.isNotEmpty() }

/** 统计写入失败不改变已经完成的上游结果，也不触发重复请求。 */
private suspend fun recordKeyOutcome(
    app: GatewayApplication,
    candidate: RouteCandidate,
    signal: KeyAttemptSignal,
    requestId: String,
    probeLease: KeyProbeLease? = null,
) {
    val channelKey = candidate.channelKey ?: return
    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        try {
            val payload = app.durableWriteOutbox.outcomePayload(channelKey, signal, requestId, probeLease)
            app.appendDurableWrite(payload, replayImmediately = true)
        } catch (cause: Exception) {
            app.metrics.keyAutoDisableWriteFailed()
            proxyLogger.error(
                "密钥结果持久写入失败，keyId={}, requestId={}, exceptionType={}",
                channelKey.id, requestId, cause.javaClass.simpleName,
            )
        }
    }
}

internal suspend fun applyRequestRuleAction(
    app: GatewayApplication,
    candidate: RouteCandidate,
    error: GatewayError,
    state: ProxyState,
): GatewayError = resolveRequestRuleAction(app, candidate, error, state).first

internal suspend fun resolveRequestRuleAction(
    app: GatewayApplication,
    candidate: RouteCandidate,
    error: GatewayError,
    state: ProxyState,
): Pair<GatewayError, KeyRuleRequestAction> {
    if (state.committed) return error to KeyRuleRequestAction.DEFAULT
    val signal = error.toKeyAttemptSignal(state.upstreamStatus) ?: return error to KeyRuleRequestAction.DEFAULT
    val policy = try {
        app.keyAutoDisableRepository.loadEffectivePolicy(candidate.channel.id)
    } catch (cause: CancellationException) {
        throw cause
    } catch (_: Exception) {
        return error to KeyRuleRequestAction.DEFAULT
    }
    val matched = policy.matchFirst(signal)?.first ?: return error to KeyRuleRequestAction.DEFAULT
    val adjusted = when (matched.requestAction) {
        KeyRuleRequestAction.DEFAULT -> error
        KeyRuleRequestAction.FAILOVER -> error.withRetryable(true)
        KeyRuleRequestAction.FAIL_FAST -> error.withRetryable(false)
    }
    return adjusted to matched.requestAction
}

private fun GatewayError.withRetryable(retryable: Boolean): GatewayError {
    if (this.retryable == retryable) return this
    return GatewayError(
        status = status,
        code = code,
        message = message,
        type = type,
        upstreamCode = upstreamCode,
        retryable = retryable,
        retryAfterMs = retryAfterMs.takeIf { retryable },
        upstreamStatus = upstreamStatus,
        nativeResponseBody = nativeResponseBody,
        upstreamErrorBody = upstreamErrorBody,
        shapeRefused = shapeRefused,
        upstreamDiagnosticBody = upstreamDiagnosticBody,
    )
}

/** 把上游异常映射成规则引擎信号；流内提交前错误以实际收到的 HTTP 状态码（如 200）参与规则匹配，而传输故障保持为 TransportFailure。 */
private fun GatewayError.toKeyAttemptSignal(actualHttpStatus: Int? = null): KeyAttemptSignal? {
    if (code == "client_disconnect") return null
    if (code in setOf("upstream_unreachable", "upstream_empty_stream", "upstream_timeout", "stream_interrupted")) {
        return KeyAttemptSignal.TransportFailure(message)
    }
    val statusForRule = if (code == "upstream_error") {
        actualHttpStatus ?: upstreamStatus
    } else {
        upstreamStatus
    }
    return statusForRule?.let {
        KeyAttemptSignal.UpstreamResponse(
            statusCode = it,
            errorBody = upstreamErrorBody.orEmpty(),
            upstreamCode = upstreamCode,
        )
    }
}

private object RouteSkipReasons {
    const val COOLDOWN = "cooldown"
    const val KEY_RATE_LIMIT_RPM = "key_rate_limit_rpm"
    const val KEY_RATE_LIMIT_CONCURRENCY = "key_rate_limit_concurrency"
    const val KEY_RATE_LIMIT_DAILY_REQUESTS = "key_rate_limit_daily_requests"
    const val KEY_RATE_LIMIT_DAILY_TOKENS = "key_rate_limit_daily_tokens"
    const val KEY_RATE_LIMIT_DAILY_USD = "key_rate_limit_daily_usd"
    const val KEY_DISABLED = "key_disabled"
    const val KEY_PENDING_OUTCOME = "key_pending_outcome"
    const val KEY_PROBE_BUSY = "key_probe_busy"
    const val KEY_QUOTA_SETTLEMENT_PENDING = "key_quota_settlement_pending"
    const val PROTOCOL_CONVERSION_UNSUPPORTED = "protocol_conversion_unsupported"
}

private fun rateLimitSkipReason(reason: ChannelKeyRateLimitReason): String = when (reason) {
    ChannelKeyRateLimitReason.REQUESTS_PER_MINUTE -> RouteSkipReasons.KEY_RATE_LIMIT_RPM
    ChannelKeyRateLimitReason.CONCURRENCY -> RouteSkipReasons.KEY_RATE_LIMIT_CONCURRENCY
    ChannelKeyRateLimitReason.DAILY_REQUESTS -> RouteSkipReasons.KEY_RATE_LIMIT_DAILY_REQUESTS
    ChannelKeyRateLimitReason.DAILY_TOKENS -> RouteSkipReasons.KEY_RATE_LIMIT_DAILY_TOKENS
    ChannelKeyRateLimitReason.DAILY_USD -> RouteSkipReasons.KEY_RATE_LIMIT_DAILY_USD
}

private fun safeTraceErrorCode(value: String?): String? = value
    ?.trim()
    ?.takeIf { code -> code.length in 1..80 && code.all { it in 'a'..'z' || it in '0'..'9' || it == '_' } }

private class CandidateUnavailableException(val skipReason: String) : RuntimeException(null, null, false, false)

/**
 * 把上游异常映射为冷却分类的粗分类；null 表示不参与冷却记账（400/422 等请求侧错误）。
 */
private fun classifyFailure(e: GatewayError): FailureKind? = when (e.code) {
    "upstream_unreachable", "upstream_empty_stream", "upstream_timeout", "stream_interrupted" -> FailureKind.TRANSPORT
    "upstream_error" -> {
        val upstreamStatus = e.upstreamStatus
        when (upstreamStatus) {
            429 -> FailureKind.RATE_LIMITED
            401, 403 -> FailureKind.AUTH_REJECTED
            404 -> FailureKind.MODEL_NOT_FOUND
            null -> null
            // 形状拒绝只说明该上游读不懂请求，换候选即可，当前渠道不应因此冷却。
            // 其余情况（含 200 流内错误被规则设为 retryable 时）按瞬时故障冷却，避免反复打到同一坏渠道。
            else -> if (upstreamStatus >= 500 || (e.retryable && !e.shapeRefused)) FailureKind.SERVER_ERROR else null
        }
    }
    else -> null
}

private val QUOTA_REJECTION_CODES = setOf(
    "daily_token_quota_exceeded",
    "daily_request_quota_exceeded",
    "daily_cost_quota_exceeded",
    "concurrency_limit_exceeded",
    "key_rate_limit_exceeded",
)

internal class ProxyState {
    var systemPromptSettings = SystemPromptSettingsRecord()
    var committed = false
    var statusCode = HttpStatusCode.OK.value
    var usage: Usage? = null
    /** 当前候选尝试自身的用量；请求总用量在尝试结束时累加。 */
    var attemptUsage: Usage? = null
    var firstTokenMs: Long? = null
    /** 本次尝试的首 token 耗时，每次尝试开始时重置。 */
    var attemptFirstTokenMs: Long? = null
    /** 本次尝试收到的上游 HTTP 状态码；连接失败时为 null。 */
    var upstreamStatus: Int? = null
    /** 本次尝试的上游响应自报模型。 */
    var upstreamReportedModel: String? = null
    var upstreamCallStarted = false
    var streamError: GatewayError? = null
    var hasResponsesJsonOutcome = false
    var hasIncompleteResponsesCompletion = false
    var outputLimitReached = false
    /** 仅供密钥规则使用，禁止写入请求日志。 */
    var responsesStreamRuleBody: String? = null
    var errorCode: String? = null
    /** 搜索代理后续轮次被每日额度拒绝，用于避免将额度拒绝记入密钥故障冷却。 */
    var quotaDenied = false
    var quotaDeniedReason: ChannelKeyRateLimitReason? = null
    var quotaDeniedRetryAfterMs: Long = 0
    var upstreamErrorBody: String? = null
    var liveTrace: RoutingLiveTraceHandle? = null
    var passthroughBody: ByteArray? = null
}

internal suspend fun authenticate(
    call: ApplicationCall,
    app: GatewayApplication,
    protocol: GatewayProtocol? = null,
): ClientKeyRecord = authenticateClientKey(
    call, app.clientKeyRepository::findByHash, protocol,
    requestAccessLogMetadata(call, app.config.trustedProxyNetworks).clientIp,
)

internal suspend fun authenticateClientKey(
    call: ApplicationCall,
    findByHash: suspend (String) -> ClientKeyRecord?,
    protocol: GatewayProtocol? = null,
    clientIp: String? = call.request.local.remoteAddress,
): ClientKeyRecord {
    val authorization = call.request.headers[HttpHeaders.Authorization]
    val raw = if (authorization != null) {
        authorization.removePrefix("Bearer ").trim()
    } else if (protocol == GatewayProtocol.MESSAGES) {
        call.request.headers["x-api-key"]?.trim() ?: throw unauthorized()
    } else if (protocol == GatewayProtocol.GEMINI) {
        (call.request.headers["x-goog-api-key"] ?: call.request.queryParameters["key"])?.trim() ?: throw unauthorized()
    } else {
        throw unauthorized()
    }
    if (!raw.startsWith(ClientKeyHasher.PREFIX)) throw unauthorized()
    val record = findByHash(ClientKeyHasher.hash(raw)) ?: throw unauthorized()
    if (record.revokedAt != null) throw unauthorized("调用方密钥已撤销")
    if (!record.enabled) throw unauthorized("调用方密钥已禁用")
    val expiresAt = record.expiresAt
    if (expiresAt != null && expiresAt <= System.currentTimeMillis()) {
        throw unauthorized("调用方密钥已过期")
    }
    if (!record.ipPolicy.allows(clientIp)) {
        if (!call.response.isCommitted) call.response.header("X-Prism-Error-Code", "ip_access_denied")
        throw GatewayError(HttpStatusCode.Forbidden, "ip_access_denied", "当前 IP 不允许使用此调用方密钥", "permission_error")
    }
    return record
}

internal class RequestBodyCapture(
    val enabled: Boolean,
    private val maxBodyBytes: Int = MAX_LOGGED_REQUEST_BODY_BYTES,
) {
    private val prefix = if (enabled) java.io.ByteArrayOutputStream() else null
    var sizeBytes: Long? = null
        private set
    var sizeExact: Boolean = false
        private set
    val body: String?
        get() = if (sizeBytes == null) null else prefix?.toString(Charsets.UTF_8)
    val truncated: Boolean
        get() = prefix != null && sizeBytes != null && (sizeBytes!! > prefix.size() || !sizeExact)

    fun begin() {
        sizeBytes = 0
    }

    fun append(bytes: ByteArray, count: Int) {
        sizeBytes = (sizeBytes ?: 0) + count
        prefix?.let {
            val remaining = maxBodyBytes - it.size()
            if (remaining > 0) it.write(bytes, 0, minOf(count, remaining))
        }
    }

    fun complete() {
        sizeExact = true
    }
}

private const val MAX_LOGGED_REQUEST_BODY_BYTES = 64 * 1024

private data class ReceivedJson(val json: JsonObject, val bytes: ByteArray)

private suspend fun ApplicationCall.receiveLimitedJson(
    limit: Long,
    bodyCapture: RequestBodyCapture? = null,
): ReceivedJson {
    val declared = request.contentLength()
    if (declared != null && declared > limit) {
        throw GatewayError(
            HttpStatusCode.PayloadTooLarge,
            "request_too_large",
            "请求体超过 $limit 字节",
            "invalid_request_error",
        )
    }
    val channel = request.receiveChannel()
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    bodyCapture?.begin()
    while (true) {
        val count = channel.readAvailable(buffer, 0, minOf(buffer.size.toLong(), limit + 1 - output.size()).toInt())
        if (count == -1) break
        bodyCapture?.append(buffer, count)
        output.write(buffer, 0, count)
        if (output.size().toLong() > limit) {
            throw GatewayError(
                HttpStatusCode.PayloadTooLarge,
                "request_too_large",
                "请求体超过 $limit 字节",
                "invalid_request_error",
            )
        }
    }
    bodyCapture?.complete()
    val bytes = output.toByteArray()
    val element = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) }.getOrNull()
    if (element !is JsonObject) throw badRequest("invalid_json", "请求体必须是 JSON 对象")
    return ReceivedJson(element, bytes)
}

private fun protocolNotSupported(alias: String, protocol: GatewayProtocol): GatewayError =
    GatewayError(
        HttpStatusCode.BadRequest,
        "protocol_not_supported",
        "模型别名 $alias 没有支持 ${protocol.value} 的渠道",
        "invalid_request_error",
    )

/** 按本次上游尝试的用量与价格快照计算渠道扣费。 */
internal fun calculateAttemptCost(
    usage: Usage?,
    price: ResolvedModelPrice?,
    succeeded: Boolean,
): BigDecimal = attemptPrice(usage, price, succeeded)?.amount ?: BigDecimal.ZERO

private fun attemptPrice(usage: Usage?, price: ResolvedModelPrice?, succeeded: Boolean) = price?.let {
    PricingCalculator.calculate(
        BillingRequest(
            usageKnown = usage?.known ?: false,
            inputTokens = usage?.input,
            outputTokens = usage?.output,
            cachedTokens = usage?.cached,
            cachedWriteTokens = usage?.cacheWrite,
            succeeded = succeeded,
        ),
        price,
    )
}

internal fun attemptBilling(
    usage: Usage?,
    price: ResolvedModelPrice?,
    succeeded: Boolean,
    amount: BigDecimal? = attemptPrice(usage, price, succeeded)?.amount,
): AttemptBilling {
    val freeFailure = !succeeded && price?.pricingMode == PricingMode.PER_REQUEST &&
        price.currency == BILLING_CURRENCY && price.perRequestPrice != null
    return AttemptBilling(
        inputTokens = usage?.input, outputTokens = usage?.output, cachedTokens = usage?.cached,
        cachedWriteTokens = usage?.cacheWrite, totalTokens = usage?.total,
        costUsd = if (freeFailure) "0.00000000" else amount?.toPlainString(), pricingMode = price?.pricingMode?.value,
        inputRate = price?.inputPricePerMillion?.toPlainString(), outputRate = price?.outputPricePerMillion?.toPlainString(),
        cachedRate = price?.cachedInputPricePerMillion?.toPlainString(),
        writeRate = price?.cachedInputWritePricePerMillion?.toPlainString(),
        perRequestPrice = price?.perRequestPrice?.toPlainString(), source = price?.source?.name,
        tiersJson = price?.priceTiers?.takeIf { it.isNotEmpty() }?.let(PricingTierCodec::encode),
    )
}
