package dev.soven.prismllm.api

import dev.soven.prismllm.proxy.parseRateLimitResetMs

import dev.soven.prismllm.admin.domain.SystemPromptSettingsRecord

import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import dev.soven.prismllm.shared.error.serviceUnavailable
import dev.soven.prismllm.shared.error.toEnvelope
import dev.soven.prismllm.shared.error.unauthorized
import dev.soven.prismllm.shared.redaction.RedactionSession
import dev.soven.prismllm.shared.redaction.SseRestoreWriter
import dev.soven.prismllm.proxy.search.ConversationPart

import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.quota.domain.quotaTokensFromUsage
import dev.soven.prismllm.pricing.domain.BillingRequest
import dev.soven.prismllm.pricing.domain.PricingCalculator
import dev.soven.prismllm.pricing.domain.ResolvedModelPrice
import dev.soven.prismllm.proxy.ChannelQuotaCharge
import dev.soven.prismllm.shared.domain.FailureStage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.domain.channelKey
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.candidate.RouteCandidateKey
import dev.soven.prismllm.routing.domain.scheduling.CandidateLoadKey
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.domain.effective
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.Proxy
import dev.soven.prismllm.proxy.UpstreamRequestPolicy
import dev.soven.prismllm.proxy.UpstreamConversation
import io.ktor.util.AttributeKey
import dev.soven.prismllm.proxy.upstreamRequestUrl
import dev.soven.prismllm.quota.infra.RequestLimitLease
import dev.soven.prismllm.proxy.routing.RoutingLiveTraceHandle
import dev.soven.prismllm.protocol.ReasoningEffort
import dev.soven.prismllm.protocol.ShapeRefusal
import dev.soven.prismllm.shared.domain.TraceContextFactory
import dev.soven.prismllm.proxy.applyUpstreamAuthentication
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.protocol.UsageParser
import dev.soven.prismllm.protocol.extractReportedModel
import dev.soven.prismllm.protocol.MAX_PROTOCOL_EVENT_BYTES
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.ProtocolConversionException
import dev.soven.prismllm.protocol.asChatUpstream
import dev.soven.prismllm.protocol.responsesToChatRequest
import dev.soven.prismllm.proxy.search.ChatCaller
import dev.soven.prismllm.proxy.search.SearchConversation
import dev.soven.prismllm.proxy.search.SearchConversationResult
import dev.soven.prismllm.proxy.search.WebSearchService
import dev.soven.prismllm.proxy.search.addUsage
import dev.soven.prismllm.proxy.search.hasBuiltInWebSearch
import dev.soven.prismllm.proxy.search.prepareResponsesSearchRequest
import dev.soven.prismllm.proxy.search.syntheticWebSearchName
import dev.soven.prismllm.proxy.search.webSearchAllowedDomains
import dev.soven.prismllm.channel.persistence.KeyAutoDisableRepository
import dev.soven.prismllm.channel.persistence.KeyProbeLease
import dev.soven.prismllm.proxy.CandidateAttemptResources
import dev.soven.prismllm.proxy.trackResponse
import dev.soven.prismllm.resilience.CandidateCooldown
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitDecision
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitReason
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyDecision
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.resilience.CooldownPermit
import dev.soven.prismllm.resilience.FailureKind
import dev.soven.prismllm.channel.domain.key.KeyAttemptSignal
import dev.soven.prismllm.channel.domain.key.KeyDisablePolicy
import dev.soven.prismllm.channel.domain.key.KeyRuleRequestAction
import dev.soven.prismllm.shared.crypto.ClientKeyHasher
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import dev.soven.prismllm.proxy.ChannelProxy
import dev.soven.prismllm.proxy.channelProxyClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.cancel
import io.ktor.utils.io.charsets.TooLongLineException
import io.ktor.utils.io.core.readBytes
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.util.UUID
import org.slf4j.LoggerFactory

private val proxyLogger = LoggerFactory.getLogger("dev.soven.prismllm.api.ProxyRoutes")
private val USER_AGENT_WHITESPACE = Regex("[\\r\\n\\t]+")
private val UPSTREAM_CONVERSATION = AttributeKey<UpstreamConversation>("UpstreamConversation")
internal var sseKeepaliveIntervalMs: Long = 10_000L

/**
 * 原生协议数据面。负责调用方鉴权、别名路由、流式透传和请求日志。
 *
 * @author 文杰
 * @since 2026-10-21
 */
fun Route.proxyRoutes(app: GatewayApplication) {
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

private suspend fun handleProxyRequest(
    app: GatewayApplication,
    call: ApplicationCall,
    protocol: GatewayProtocol,
    nativeModel: String? = null,
    nativeStream: Boolean? = null,
) {
    val traceContext = TraceContextFactory.fromHeaderOrCreate(call.request.headers["traceparent"])
    call.response.header("traceparent", traceContext.traceparent)
    call.response.header("X-Trace-Id", traceContext.traceId)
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

    val requestId = call.request.headers["X-Request-Id"]
        ?.take(64)
        ?.takeIf { it.isNotBlank() }
        ?: UUID.randomUUID().toString()
    call.response.header("X-Request-Id", requestId)

    val startedAt = System.nanoTime()
    val deadlineNanos = startedAt + app.config.totalTimeoutMs * 1_000_000
    val state = ProxyState()
    var redactionComparisonCacheKey: String? = null
    var redactionHitComparisonCacheKey: String? = null
    var clientKey: ClientKeyRecord? = null
    var requestLimitLease: RequestLimitLease? = null
    val channelQuotaCharges = mutableListOf<ChannelQuotaCharge>()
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
        val redactionSettings = app.redactionRepository.load()
        val rawRequestJson = try {
            call.receiveLimitedJson(app.config.requestBodyLimitBytes, requestBodyCapture)
        } catch (cause: Throwable) {
            if (redactionSettings.isActive()) requestBodyCapture.replaceWith("")
            throw cause
        }
        val conversation = UpstreamConversation.fromRequest(
            { name -> call.request.headers[name] }, rawRequestJson, clientKey.id,
        )
        call.attributes.put(UPSTREAM_CONVERSATION, conversation)
        val requestJson = if (redactionSettings.isActive()) {
            val priorMappings = if (conversation.stable) {
                app.redactionConversationCache.get(clientKey.id, conversation.sessionId)
            } else emptyMap()
            val session = RedactionSession(redactionSettings, app.config.masterKey, priorMappings)
            val masked = try {
                session.maskRequest(rawRequestJson, captureHitValues = requestBodyCapture.enabled)
            } catch (cause: Throwable) {
                requestBodyCapture.replaceWith("")
                throw cause
            }
            if (masked.hitCount > 0) state.redaction = session
            if (masked.blocked) {
                requestBodyCapture.replaceWith("")
                throw GatewayError(
                    HttpStatusCode.BadRequest,
                    "redaction_blocked",
                    "请求包含被脱敏策略拦截的敏感信息：${masked.blockedKinds.joinToString("、")}",
                    "invalid_request_error",
                )
            }
            if (conversation.stable) {
                val captured = session.capturedMappings()
                if (captured.isNotEmpty()) {
                    app.redactionConversationCache.put(clientKey.id, conversation.sessionId, captured)
                }
            }
            if (session.hasRestorableBindings()) state.redaction = session
            if (masked.hitCount > 0) {
                requestBodyCapture.replaceWith(masked.element.toString())
            }
            if (masked.element != rawRequestJson && requestBodyCapture.enabled) {
                redactionComparisonCacheKey = app.redactionBodyComparisonCache.put(
                    rawRequestJson.toString(),
                    masked.element.toString(),
                )
                redactionHitComparisonCacheKey = app.redactionHitComparisonCache.put(
                    session.capturedHitComparisons(),
                )
            }
            masked.element
        } else {
            rawRequestJson
        }
        reasoningEffort = ReasoningEffort.fromRequest(requestJson, protocol)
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
        if (!ReasoningEffort.hasKnownRequestEffort(requestJson, protocol)) {
            throw badRequest(
                "invalid_reasoning_effort",
                "推理档位必须是 none、minimal、low、medium、high、xhigh 或 max",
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
            call.response.header("X-Prism-Error-Code", code)
            throw GatewayError(HttpStatusCode.Forbidden, code, message, "permission_error")
        }
        val candidates = availability.candidates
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
        val webSearchRuntime = if (protocol == GatewayProtocol.RESPONSES && hasBuiltInWebSearch(requestJson)) {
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
        val globalOverrides = app.upstreamRequestSettingsRepository.load().overrides
        state.systemPromptSettings = app.systemPromptSettingsRepository.load()
        val headerProfiles = app.upstreamHeaderCatalogService.profiles()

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
            upstreamProtocol = null
            channelId = candidate.channel.id
            channelName = candidate.channel.name
            channelKeyId = candidate.credential.id
            channelKeyName = candidate.credential.name
            upstreamModel = candidate.upstreamModel
            // 内置 web_search 无法转成 Chat；有搜索后端时，统一走“合成函数工具 + 多轮搜索”的 Chat 代理。
            // 同时支持原生 Responses 与 Chat 的渠道也走代理，保证配置搜索后端后内置 web_search 一定被执行。
            val searchRuntime = webSearchRuntime?.takeIf { it.available }
                ?.takeIf { GatewayProtocol.CHAT_COMPLETIONS in candidate.channel.protocols }
            val webSearchProxy = searchRuntime != null
            val attemptProtocol = if (webSearchProxy) {
                GatewayProtocol.CHAT_COMPLETIONS
            } else if (protocol in candidate.channel.protocols) {
                protocol
            } else {
                candidate.channel.protocols.firstOrNull { ProtocolConversion.supports(protocol, it) }
            }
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
            pricingSnapshot = resolvedPricing
            var dailyLease: ChannelKeyDailyLease? = null
            var searchQuotaHooks: SearchQuotaHooks? = null
            var attemptSucceeded = false
            var quotaError: GatewayError? = null
            upstreamAttempts += 1
            phase = FailureStage.UPSTREAM
            val pendingRetryFrom = retryFrom
            val pendingRetryFromAttemptIndex = retryFromAttemptIndex
            val pendingRetryReason = retryReason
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
                recordedAttempts += 1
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
                    if (channelKey != null && channelKey.state == ChannelKeyState.AUTO_TEMPORARY) {
                        val leaseMs = maxOf(
                            KeyAutoDisableRepository.PROBE_LEASE_MS,
                            app.config.firstTokenTimeoutMs + 5_000,
                            app.config.totalTimeoutMs + 5_000,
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
                    if (searchRuntime != null) {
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
                if (state.errorCode == null) {
                    resources.recordCooldown { app.candidateCooldown.recordSuccess(it) }
                    recordKeyOutcome(app, candidate, KeyAttemptSignal.Success, requestId, resources.probeLease)
                } else if (state.quotaDenied) {
                    // 搜索后续轮次被每日额度拒绝：前序用量已记录，不计入密钥故障冷却。
                } else {
                    // 首 token 之后才出现的流异常不算凭据失效，只进入渠道冷却；
                    // 若未在提交前记账（如 200 流内错误不重试并原样透传给调用方），仍需按规则记一次密钥结果。
                    resources.recordCooldown { app.candidateCooldown.recordFailure(it, FailureKind.TRANSPORT) }
                        ?.let { app.metrics.upstreamCooldownStarted(candidate.channel.name, it.reason) }
                    val terminalSignal = state.streamError?.toKeyAttemptSignal(state.upstreamStatus)
                        ?: state.upstreamErrorBody?.let {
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
                    val cost = calculateAttemptCost(attemptUsage, resolvedPricing, attemptSucceeded)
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
            if (state.committed || call.response.isCommitted) throw error
            if (error.code == "no_candidate") continue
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
            if (state.committed || call.response.isCommitted) throw error
            if (error.code == "no_candidate") continue
            if (!error.retryable || upstreamAttempts >= app.config.maxAttempts) throw error
            retryFrom = candidate.channel.name
            retryFromAttemptIndex = recordedAttempts.takeIf { it > recordedBefore }
            retryReason = error.code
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
            if (call.response.isCommitted) {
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
        upstreamErrorBody = sanitizeUpstreamErrorBody(e.upstreamErrorBody)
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
        if (errorCode == null && state.errorCode != null) {
            failureStage = FailureStage.STREAMING
            errorMessage = when (state.errorCode) {
                "responses_failed" -> "上游响应失败"
                "responses_incomplete" -> "上游响应未完成"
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
                redactionComparisonCacheKey = redactionComparisonCacheKey,
            ),
            lease = requestLimitLease,
            channelQuotaCharges = channelQuotaCharges.toList(),
            elapsedMs = { (System.nanoTime() - startedAt) / 1_000_000 },
            priceSnapshot = pricingSnapshot,
            priceSnapshotCaptured = pricingSnapshotCaptured,
        )
        state.redaction?.let { session ->
            val summary = session.summary()
            if (summary.hitCount > 0) {
                withContext(NonCancellable) {
                    runCatching {
                        app.redactionRepository.record(
                            requestId = requestId,
                            createdAt = System.currentTimeMillis(),
                            clientKeyId = clientKey?.id,
                            clientKeyName = clientKey?.name,
                            modelAlias = alias,
                            protocol = protocol.value,
                            summary = summary,
                        )
                    }.onSuccess { redactionId ->
                        if (redactionId != null) {
                            app.redactionBodyComparisonCache.attachRedaction(redactionComparisonCacheKey, redactionId)
                            app.redactionHitComparisonCache.attachRedaction(redactionHitComparisonCacheKey, redactionId)
                        }
                    }.onFailure { cause ->
                        proxyLogger.warn("redaction stats write failed, requestId={}", requestId, cause)
                    }
                }
            }
        }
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

private suspend fun applyRequestRuleAction(
    app: GatewayApplication,
    candidate: RouteCandidate,
    error: GatewayError,
    state: ProxyState,
): GatewayError = resolveRequestRuleAction(app, candidate, error, state).first

private suspend fun resolveRequestRuleAction(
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

private class ProxyState {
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
    var errorCode: String? = null
    /** 搜索代理后续轮次被每日额度拒绝，用于避免将额度拒绝记入密钥故障冷却。 */
    var quotaDenied = false
    var quotaDeniedReason: ChannelKeyRateLimitReason? = null
    var quotaDeniedRetryAfterMs: Long = 0
    var upstreamErrorBody: String? = null
    var liveTrace: RoutingLiveTraceHandle? = null
    var redaction: RedactionSession? = null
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
        call.response.header("X-Prism-Error-Code", "ip_access_denied")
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

    /** 脱敏开启后用替换后的请求体覆盖采样，避免管理台请求体日志保留原值。 */
    fun replaceWith(body: String) {
        val sink = prefix ?: return
        val bytes = body.toByteArray(Charsets.UTF_8)
        sink.reset()
        val take = minOf(bytes.size, maxBodyBytes)
        sink.write(bytes, 0, take)
        sizeBytes = bytes.size.toLong()
        sizeExact = true
    }
}

private const val MAX_LOGGED_REQUEST_BODY_BYTES = 64 * 1024

internal suspend fun ApplicationCall.receiveLimitedJson(
    limit: Long,
    bodyCapture: RequestBodyCapture? = null,
): JsonObject {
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
    return element as? JsonObject ?: throw badRequest("invalid_json", "请求体必须是 JSON 对象")
}

/** 单次请求使用的搜索运行时：设置已合并管理台值与环境变量默认值。 */
private data class WebSearchRuntime(
    val service: WebSearchService,
    val maxRounds: Int,
) {
    val available: Boolean get() = service.available
}

/** 搜索代理每轮上游调用都会占用并结算一次每日额度；首轮复用路由阶段已取得的租约。 */
private class SearchQuotaHooks(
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

private class SearchQuotaDeniedException(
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
private suspend fun proxySearchStream(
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
            val restorer = state.redaction?.let(::SearchPartRestorer)
            val restoredParts = ArrayList<ConversationPart>()
            suspend fun emitParts(parts: List<ConversationPart>, markStreaming: Boolean) {
                for (part in parts) {
                    restoredParts += part
                    emitter.part(part).forEach { emit(it, markStreaming = markStreaming) }
                }
            }
            val result = try {
                runSearchConversation(
                    app, call, requestJson, candidate, deadlineNanos, state, traceparent, globalOverrides,
                    headerProfiles, webSearch, quotaHooks,
                ) { part ->
                    emitParts(restorer?.accept(part) ?: listOf(part), markStreaming = true)
                }
            } catch (e: GatewayError) {
                state.errorCode = e.code
                restorer?.finish()?.let { emitParts(it, markStreaming = false) }
                emitter.failed(e).forEach { emit(it, markStreaming = false) }
                return@respondBytesWriter
            }
            restorer?.finish()?.let { emitParts(it, markStreaming = false) }
            val finalResult = if (restorer != null) result.copy(parts = restoredParts) else result
            emitter.completed(finalResult).forEach { emit(it, markStreaming = false) }
        }
    } catch (e: ChannelWriteException) {
        throw clientDisconnected()
    }
}

private suspend fun proxySearchJson(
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
                renderSearchResponse(restoreSearchResult(result, state.redaction), alias, responseId, createdAt).toString(),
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

private class SearchPartRestorer(private val session: RedactionSession) {
    private data class Pending(val refusal: Boolean, val tail: String)

    private var pending: Pending? = null

    fun accept(part: ConversationPart): List<ConversationPart> = when (part) {
        is ConversationPart.Text -> acceptText(part.text, refusal = false)
        is ConversationPart.Refusal -> acceptText(part.text, refusal = true)
        is ConversationPart.Search -> listOf(part.copy(query = session.restoreText(part.query)))
        is ConversationPart.ToolCall -> listOf(
            part.copy(arguments = session.restoreJsonOrText(part.arguments, escapedIfText = true)),
        )
    }

    fun finish(): List<ConversationPart> {
        val current = pending ?: return emptyList()
        pending = null
        val restored = session.restoreText(current.tail)
        if (restored.isEmpty()) return emptyList()
        return listOf(textPart(current.refusal, restored))
    }

    private fun acceptText(text: String, refusal: Boolean): List<ConversationPart> {
        val output = ArrayList<ConversationPart>(1)
        val previous = pending
        if (previous != null && previous.refusal != refusal) {
            output += textPart(previous.refusal, session.restoreText(previous.tail))
            pending = null
        }
        val combined = (pending?.tail ?: "") + text
        val tail = session.partialPlaceholderTail(combined)
        if (tail == null) {
            pending = null
            val restored = session.restoreText(combined)
            if (restored.isNotEmpty()) output += textPart(refusal, restored)
            return output
        }
        pending = Pending(refusal, tail)
        val prefix = combined.dropLast(tail.length)
        if (prefix.isNotEmpty()) {
            val restored = session.restoreText(prefix)
            if (restored.isNotEmpty()) output += textPart(refusal, restored)
        }
        return output
    }

    private fun textPart(refusal: Boolean, text: String): ConversationPart =
        if (refusal) ConversationPart.Refusal(text) else ConversationPart.Text(text)
}

private fun restoreSearchResult(
    result: SearchConversationResult,
    session: RedactionSession?,
): SearchConversationResult {
    if (session == null) return result
    val restorer = SearchPartRestorer(session)
    val parts = ArrayList<ConversationPart>()
    for (part in result.parts) parts += restorer.accept(part)
    parts += restorer.finish()
    return result.copy(parts = parts)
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

/** 搜索代理单轮模型响应的字节上限；超出时取消读取，避免上游超大响应耗尽堆内存。 */
private const val MAX_SEARCH_RESPONSE_BYTES = 8 * 1024 * 1024

private suspend fun readSearchResponseBody(response: HttpResponse): String {
    val channel = response.bodyAsChannel()
    val bytes = channel.readRemaining(MAX_SEARCH_RESPONSE_BYTES.toLong() + 1L).readBytes()
    if (bytes.size > MAX_SEARCH_RESPONSE_BYTES) {
        channel.cancel()
        throw GatewayError(
            HttpStatusCode.BadGateway,
            "upstream_invalid_response",
            "上游响应超过 ${MAX_SEARCH_RESPONSE_BYTES / (1024 * 1024)} MB 上限",
            "api_error",
            retryable = false,
        )
    }
    return bytes.toString(Charsets.UTF_8)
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
                    val response = egressClient.post(upstreamUrl) {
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
                    }
                    state.upstreamStatus = response.status.value
                    if (state.attemptFirstTokenMs == null) {
                        val firstTokenMs = (System.nanoTime() - startedAt) / 1_000_000
                        state.attemptFirstTokenMs = firstTokenMs
                        state.firstTokenMs = firstTokenMs
                        state.liveTrace?.firstToken(firstTokenMs)
                    }
                    val text = readSearchResponseBody(response)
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
        } finally {
            if (quotaLease != null) {
                quotaHooks?.settle(quotaLease, parsedUsage, succeeded)
            }
        }
    }
}

/** 流式与非流式上游调用共用的准备结果：URL、凭据、鉴权、请求头策略、请求体与出口代理。 */
private data class PreparedUpstreamRequest(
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
private suspend fun prepareUpstreamRequest(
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
private fun outboundRequestPolicy(
    call: ApplicationCall,
    candidate: RouteCandidate,
    upstreamProtocol: GatewayProtocol,
    authType: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    systemPromptSettings: SystemPromptSettingsRecord,
): UpstreamRequestPolicy = UpstreamRequestPolicy(
    global = globalOverrides,
    channel = candidate.channel.requestOverrides,
    protocol = upstreamProtocol,
    authType = authType,
    profiles = headerProfiles,
    baseUrl = candidate.channel.baseUrlFor(upstreamProtocol),
    systemPrompt = systemPromptSettings.replacementFor(candidate.channel.id, upstreamProtocol),
    conversation = call.attributes[UPSTREAM_CONVERSATION],
)

private suspend fun proxyStream(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
    candidate: RouteCandidate,
    permit: CooldownPermit,
    alias: String,
    startedAt: Long,
    attemptStartedNanos: Long,
    deadlineNanos: Long,
    state: ProxyState,
    protocol: GatewayProtocol,
    upstreamProtocol: GatewayProtocol,
    traceparent: String,
    allowUpstreamErrorFailover: Boolean,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    clientKeyId: String? = null,
    preparedInput: PreparedUpstreamRequest? = null,
) {
    val prepared = preparedInput ?: prepareUpstreamRequest(
        app, call, requestJson, candidate, alias, state, protocol, upstreamProtocol,
        globalOverrides, headerProfiles, clientKeyId, stream = true,
    )
    val converter = ProtocolConversion.streamConverter(
        protocol,
        upstreamProtocol,
        alias,
        carry = app.reasoningCarryCache.scoped(candidate.channel.id),
    )

    val occupancySlot = app.upstreamOccupancy.begin(candidate.channel.id, candidate.credential.id, prepared.upstreamModel)
    try {
        withTimeout(remainingMs(deadlineNanos)) {
            withUpstreamClient(app, prepared.egressProxy) { egressClient ->
                state.upstreamCallStarted = true
                state.liveTrace?.attemptStarted(candidate, upstreamProtocol.value, null)
                egressClient.preparePost(prepared.upstreamUrl) {
                    applyUpstreamAuthentication(
                        credential = prepared.credential,
                        authType = prepared.authType,
                        protocol = upstreamProtocol,
                        anthropicVersion = call.request.headers["anthropic-version"],
                        anthropicBeta = call.request.headers["anthropic-beta"],
                    )
                    header("traceparent", traceparent)
                    header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    prepared.policy.applyHeaders(this)
                    setBody(TextContent(prepared.body, ContentType.Application.Json))
                }.execute { response ->
                    state.upstreamStatus = response.status.value
                    if (!response.status.isSuccess()) {
                        val errorText = response.bodyAsText()
                        val rawError = upstreamException(
                            response.status,
                            // Code Assist 的错误同样是 {"error": ...} 信封，解包后才能按 Gemini 错误识别。
                            errorText,
                            retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                            upstreamProtocol,
                            allowNativeMessagesError = protocol == upstreamProtocol,
                        )
                        throw applyRequestRuleAction(app, candidate, rawError, state)
                    }
                    val upstream = response.bodyAsChannel()
                    val maxLineBytes = if (converter != null) MAX_PROTOCOL_EVENT_BYTES + 6 else Int.MAX_VALUE
                    val prefixLines = mutableListOf<String>()
                    val firstDataLine = try {
                        withTimeout(app.config.firstTokenTimeoutMs) {
                            var found: String? = null
                            while (found == null) {
                                val next = readProtocolLine(upstream, maxLineBytes) ?: break
                                prefixLines.add(next)
                                recordReportedModel(next, state, upstreamProtocol)
                                if (upstreamProtocol == GatewayProtocol.RESPONSES) {
                                    responsesStreamPreCommitException(
                                        next,
                                        retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                                    )?.let { error ->
                                        val (resolvedError, matchedAction) = resolveRequestRuleAction(app, candidate, error, state)
                                        state.streamError = resolvedError
                                        val shouldAbortAndThrow = when (matchedAction) {
                                            KeyRuleRequestAction.FAILOVER -> true
                                            KeyRuleRequestAction.FAIL_FAST -> resolvedError.upstreamStatus == 429
                                            KeyRuleRequestAction.DEFAULT -> if (allowUpstreamErrorFailover) {
                                                resolvedError.retryable || resolvedError.upstreamStatus == 429
                                            } else {
                                                resolvedError.upstreamStatus == 429 && resolvedError.retryable
                                            }
                                        }
                                        if (shouldAbortAndThrow) {
                                            recordUsage(next, state, upstreamProtocol)
                                            upstream.cancel(resolvedError)
                                            throw resolvedError
                                        }
                                    }
                                }
                                if (
                                    ((upstreamProtocol == GatewayProtocol.MESSAGES && isAnthropicStreamError(next)) ||
                                        (upstreamProtocol == GatewayProtocol.GEMINI && isGeminiStreamError(next)))
                                ) {
                                    val rawError = if (upstreamProtocol == GatewayProtocol.GEMINI) geminiStreamException(next)
                                        else anthropicStreamException(next)
                                    val (error, matchedAction) = resolveRequestRuleAction(app, candidate, rawError, state)
                                    state.streamError = error
                                    val shouldAbort = when (matchedAction) {
                                        KeyRuleRequestAction.FAILOVER -> error.retryable
                                        KeyRuleRequestAction.FAIL_FAST -> false
                                        KeyRuleRequestAction.DEFAULT -> allowUpstreamErrorFailover && error.retryable
                                    }
                                    if (shouldAbort) {
                                        upstream.cancel(error)
                                        throw error
                                    }
                                }
                                if (next.trim().startsWith("data:") && isFirstStreamData(next, upstreamProtocol)) {
                                    found = next
                                }
                            }
                            found
                        }
                    } catch (e: TimeoutCancellationException) {
                        response.call.cancel(e)
                        upstream.cancel(e)
                        throw GatewayError(
                            HttpStatusCode.GatewayTimeout,
                            "upstream_timeout",
                            "上游首 token 超时",
                            "timeout_error",
                            retryable = true,
                        )
                    } ?: throw GatewayError(
                        HttpStatusCode.BadGateway,
                        "upstream_empty_stream",
                        "上游没有返回流式数据",
                        retryable = true,
                    )

                    state.committed = true
                    state.statusCode = HttpStatusCode.OK.value

                    val completion = CompletableDeferred<Unit>()
                    val restoreWriter = state.redaction?.let(::SseRestoreWriter)
                    try {
                        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                            try {
                                val writeLock = Mutex()
                                var lastWriteNanos = System.nanoTime()
                                suspend fun writeRawLine(line: String) {
                                    writeLock.withLock {
                                        val written = writeSseLine(line)
                                        state.liveTrace?.streamProgress(written.toLong())
                                        lastWriteNanos = System.nanoTime()
                                    }
                                }
                                suspend fun emitLine(line: String) {
                                    if (restoreWriter == null) {
                                        writeRawLine(line)
                                    } else {
                                        restoreWriter.accept(line).forEach { writeRawLine(it) }
                                    }
                                }
                                coroutineScope {
                                    // 流提交后立刻写出一条 SSE 注释强制 flush 响应头，避免转换器过滤思考块期间
                                    // 长时间零字节输出触发 Netty 写超时或中间代理首包超时。
                                    writeRawLine(": connected")
                                    val keepaliveIntervalMs = sseKeepaliveIntervalMs
                                    val keepaliveJob = launch {
                                        while (isActive) {
                                            delay(keepaliveIntervalMs)
                                            val idleNs = System.nanoTime() - lastWriteNanos
                                            if (idleNs >= keepaliveIntervalMs * 1_000_000L) {
                                                writeLock.withLock {
                                                    if (System.nanoTime() - lastWriteNanos >= keepaliveIntervalMs * 1_000_000L) {
                                                        val written = writeSseLine(": keepalive")
                                                        state.liveTrace?.streamProgress(written.toLong(), markStreaming = false)
                                                        lastWriteNanos = System.nanoTime()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    try {
                                        var sawDone = false
                                        var streamFailure: GatewayError? = null
                                        var lastDataLine: String? = null
                                        for (line in prefixLines) {
                                            if (converter != null && line.trim().startsWith("data:")) lastDataLine = line
                                            converter?.feed(line)?.forEach { emitLine(it) } ?: emitLine(line)
                                            if (converter?.failed == true) {
                                                lastDataLine?.let { markTerminalStreamFailure(it, upstreamProtocol, state) }
                                                if (state.errorCode == null) state.errorCode = "protocol_conversion_failed"
                                                break
                                            }
                                            markFirstToken(line, upstreamProtocol, state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
                                            recordUsage(line, state, upstreamProtocol)
                                            if (isStreamDone(line, upstreamProtocol)) {
                                                markTerminalStreamFailure(line, upstreamProtocol, state)
                                                emitLine("")
                                                sawDone = true
                                                if (upstreamProtocol != GatewayProtocol.GEMINI) break
                                            }
                                        }
                                        if (converter?.failed != true && (!sawDone || upstreamProtocol == GatewayProtocol.GEMINI)) {
                                            while (true) {
                                                val line = try {
                                                    withTimeout(app.config.idleTimeoutMs) {
                                                        readProtocolLine(upstream, maxLineBytes)
                                                    }
                                                } catch (e: TimeoutCancellationException) {
                                                    throw GatewayError(
                                                        HttpStatusCode.GatewayTimeout,
                                                        "upstream_timeout",
                                                        "上游流式响应空闲超时",
                                                        "timeout_error",
                                                    )
                                                } catch (e: GatewayError) {
                                                    if (e.code != "upstream_event_too_large") throw e
                                                    streamFailure = e
                                                    converter?.fail(e.message)?.forEach { emitLine(it) }
                                                    break
                                                } ?: break
                                                recordReportedModel(line, state, upstreamProtocol)
                                                if (converter != null && line.trim().startsWith("data:")) lastDataLine = line
                                                converter?.feed(line)?.forEach { emitLine(it) } ?: emitLine(line)
                                                if (converter?.failed == true) {
                                                    lastDataLine?.let { markTerminalStreamFailure(it, upstreamProtocol, state) }
                                                    if (state.errorCode == null) state.errorCode = "protocol_conversion_failed"
                                                    break
                                                }
                                                markFirstToken(line, upstreamProtocol, state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
                                                recordUsage(line, state, upstreamProtocol)
                                                if (isStreamDone(line, upstreamProtocol)) {
                                                    markTerminalStreamFailure(line, upstreamProtocol, state)
                                                    emitLine("")
                                                    sawDone = true
                                                    if (upstreamProtocol != GatewayProtocol.GEMINI) break
                                                }
                                            }
                                        }
                                        converter?.finish()?.forEach { emitLine(it) }
                                        restoreWriter?.finish()?.forEach { writeRawLine(it) }
                                        if (converter?.failed == true && state.errorCode == null) {
                                            lastDataLine?.let { markTerminalStreamFailure(it, upstreamProtocol, state) }
                                            if (state.errorCode == null) state.errorCode = "protocol_conversion_failed"
                                        }
                                        if (streamFailure != null) {
                                            completion.completeExceptionally(streamFailure)
                                        } else {
                                            if (!sawDone && state.errorCode == null) state.errorCode = "stream_interrupted"
                                            completion.complete(Unit)
                                        }
                                    } finally {
                                        keepaliveJob.cancel()
                                    }
                                }
                            } catch (e: Throwable) {
                                completion.completeExceptionally(e)
                                throw e
                            }
                        }
                        completion.await()
                    } catch (e: Throwable) {
                        upstream.cancel(e)
                        throw e
                    }
                }
            }
        }
    } catch (e: ChannelWriteException) {
        throw clientDisconnected()
    } catch (e: TimeoutCancellationException) {
        throw GatewayError(
            HttpStatusCode.GatewayTimeout,
            "upstream_timeout",
            "上游响应超时",
            "timeout_error",
            retryable = !state.committed,
        )
    } catch (e: ProtocolConversionException) {
        throw e
    } catch (e: GatewayError) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw transportFailure(state.committed)
    } finally {
        app.upstreamOccupancy.end(occupancySlot)
    }
}

internal suspend fun readProtocolLine(
    upstream: ByteReadChannel,
    maxLineBytes: Int,
): String? = try {
    upstream.readUTF8Line(max = maxLineBytes)?.let { line ->
        line
    }
} catch (_: TooLongLineException) {
    throw GatewayError(
        HttpStatusCode.BadGateway,
        "upstream_event_too_large",
        "上游流单个事件超过大小上限",
        "upstream_error",
        retryable = false,
    )
}

private suspend fun proxyJson(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
    alias: String,
    candidate: RouteCandidate,
    deadlineNanos: Long,
    state: ProxyState,
    protocol: GatewayProtocol,
    upstreamProtocol: GatewayProtocol,
    traceparent: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    clientKeyId: String? = null,
    preparedInput: PreparedUpstreamRequest? = null,
) {
    val prepared = preparedInput ?: prepareUpstreamRequest(
        app, call, requestJson, candidate, alias, state, protocol, upstreamProtocol,
        globalOverrides, headerProfiles, clientKeyId, stream = false,
    )
    val occupancySlot = app.upstreamOccupancy.begin(candidate.channel.id, candidate.credential.id, prepared.upstreamModel)
    try {
        withTimeout(remainingMs(deadlineNanos)) {
            withUpstreamClient(app, prepared.egressProxy) { egressClient ->
                state.upstreamCallStarted = true
                state.liveTrace?.attemptStarted(candidate, upstreamProtocol.value, null)
                val response = egressClient.post(prepared.upstreamUrl) {
                    applyUpstreamAuthentication(
                        credential = prepared.credential,
                        authType = prepared.authType,
                        protocol = upstreamProtocol,
                        anthropicVersion = call.request.headers["anthropic-version"],
                        anthropicBeta = call.request.headers["anthropic-beta"],
                    )
                    header("traceparent", traceparent)
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    prepared.policy.applyHeaders(this)
                    setBody(TextContent(prepared.body, ContentType.Application.Json))
                }
                state.upstreamStatus = response.status.value
                val text = response.bodyAsText()
                if (!response.status.isSuccess()) {
                    val rawError = upstreamException(
                        response.status,
                        // Code Assist 的错误同样是 {"error": ...} 信封，解包后才能按 Gemini 错误识别。
                        text,
                        retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                        upstreamProtocol,
                        allowNativeMessagesError = protocol == upstreamProtocol,
                    )
                    throw applyRequestRuleAction(app, candidate, rawError, state)
                }
                val rawJson = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                val json = rawJson
                state.upstreamReportedModel = extractReportedModel(upstreamProtocol, json)
                val parsedUsage = runCatching {
                    json ?: return@runCatching null
                    when (upstreamProtocol) {
                        GatewayProtocol.CHAT_COMPLETIONS -> UsageParser.fromJson(json)
                        GatewayProtocol.RESPONSES -> UsageParser.fromResponsesJson(json)
                        GatewayProtocol.MESSAGES -> UsageParser.fromAnthropicJson(json)
                        GatewayProtocol.GEMINI -> UsageParser.fromGeminiJson(json)
                    }
                }.getOrNull()
                state.attemptUsage = parsedUsage
                state.liveTrace?.updateUsage(addUsage(state.usage, parsedUsage))
                val clientBody = if (protocol == upstreamProtocol) {
                    text
                } else {
                    val parsed = json ?: throw transportFailure(false)
                    ProtocolConversion.convertResponse(
                        protocol,
                        upstreamProtocol,
                        parsed,
                        model = alias,
                        carry = app.reasoningCarryCache.scoped(candidate.channel.id),
                    ).toString()
                }
                state.committed = true
                state.statusCode = response.status.value
                val restoredBody = state.redaction?.let { session ->
                    if (session.containsPlaceholderCandidate(clientBody)) session.restoreJsonText(clientBody) else clientBody
                } ?: clientBody
                try {
                    call.respondText(restoredBody, ContentType.Application.Json, response.status)
                } catch (e: ClosedByteChannelException) {
                    throw clientDisconnected()
                }
            }
        }
    } catch (e: ChannelWriteException) {
        throw clientDisconnected()
    } catch (e: TimeoutCancellationException) {
        throw GatewayError(
            HttpStatusCode.GatewayTimeout,
            "upstream_timeout",
            "上游响应超时",
            "timeout_error",
            retryable = !state.committed,
        )
    } catch (e: ProtocolConversionException) {
        throw e
    } catch (e: GatewayError) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw transportFailure(state.committed)
    } finally {
        app.upstreamOccupancy.end(occupancySlot)
    }
}

private fun protocolNotSupported(alias: String, protocol: GatewayProtocol): GatewayError =
    GatewayError(
        HttpStatusCode.BadRequest,
        "protocol_not_supported",
        "模型别名 $alias 没有支持 ${protocol.value} 的渠道",
        "invalid_request_error",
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
        channelProxyClient(proxy, app.config.connectTimeoutMs).use { block(it) }
    } else {
        block(upstreamClient(app, proxy?.address() as InetSocketAddress?))
    }

/**
 * 调用方显式声明的会话标识。不能用 x-request-id / traceparent 这类每次请求都变的
 * 标识，否则多轮对话每轮都会换上游会话。
 */
private fun upstreamDeadlineExceeded() =
    GatewayError(HttpStatusCode.GatewayTimeout, "upstream_timeout", "上游响应超时", "timeout_error")

/** 对话阶段可用的剩余预算；准备阶段耗尽时立即按超时处理。 */
private fun remainingMs(deadlineNanos: Long): Long =
    ((deadlineNanos - System.nanoTime()) / 1_000_000).coerceAtLeast(0)

private suspend fun decryptCredential(app: GatewayApplication, candidate: RouteCandidate): String = try {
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

private fun transportFailure(committed: Boolean): GatewayError =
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

private fun clientDisconnected(): GatewayError =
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

private fun upstreamException(
    status: HttpStatusCode,
    body: String,
    retryAfterMs: Long?,
    protocol: GatewayProtocol,
    allowNativeMessagesError: Boolean = true,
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
        upstreamErrorBody = body.take(MAX_KEY_MATCH_BODY_CHARS),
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

private fun retryAfterMillis(value: String?): Long? =
    value
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it >= 0 }
        ?.coerceAtMost(86_400L)
        ?.times(1_000L)

private suspend fun ByteWriteChannel.writeSseLine(line: String): Int {
    val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
    try {
        writeFully(bytes)
        flush()
    } catch (e: Exception) {
        if (e.isClientDisconnect()) throw clientDisconnected()
        throw e
    }
    return bytes.size
}

private fun markFirstToken(
    line: String,
    protocol: GatewayProtocol,
    state: ProxyState,
    startedAt: Long,
    attemptStartedNanos: Long,
    app: GatewayApplication,
    alias: String,
    candidate: RouteCandidate,
    permit: CooldownPermit,
) {
    if (state.firstTokenMs != null) return
    val payload = ssePayload(line) ?: return
    if (payload == "[DONE]") return
    val isFirst = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> true
        GatewayProtocol.RESPONSES -> isFirstResponsesToken(line)
        GatewayProtocol.MESSAGES -> isFirstAnthropicToken(line)
        GatewayProtocol.GEMINI -> isFirstGeminiToken(line)
    }
    if (isFirst) {
        val nowNanos = System.nanoTime()
        state.firstTokenMs = (nowNanos - startedAt) / 1_000_000
        app.metrics.firstToken(alias, candidate.channel.name, state.firstTokenMs!!)
        // 首 token 软阈值按本次尝试计时：快速兜底不应继承前面候选撞掉的秒数。
            val attemptFirstTokenMs = (nowNanos - attemptStartedNanos) / 1_000_000
            state.attemptFirstTokenMs = attemptFirstTokenMs
            state.liveTrace?.firstToken(state.firstTokenMs ?: attemptFirstTokenMs, attemptFirstTokenMs)
            if (app.candidateCooldown.recordFirstToken(
                permit,
                attemptFirstTokenMs,
            )
        ) {
            app.metrics.upstreamCooldownStarted(
                candidate.channel.name,
                CandidateCooldown.REASON_TTFT_SLOW,
            )
        }
    }
}

private fun recordUsage(line: String, state: ProxyState, protocol: GatewayProtocol) {
    val payload = ssePayload(line) ?: return
    if (payload == "[DONE]") return
    val json = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
    val usage = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> UsageParser.fromJson(json)
        GatewayProtocol.RESPONSES -> UsageParser.fromResponsesJson(json)
        GatewayProtocol.MESSAGES -> UsageParser.fromAnthropicJson(json)
        GatewayProtocol.GEMINI -> UsageParser.fromGeminiJson(json)
    }
    if (usage != null) {
        state.attemptUsage = state.attemptUsage?.mergeWith(usage, protocol) ?: usage
        state.liveTrace?.updateUsage(addUsage(state.usage, state.attemptUsage))
    }
}

private fun recordReportedModel(line: String, state: ProxyState, protocol: GatewayProtocol) {
    val payload = ssePayload(line) ?: return
    if (payload == "[DONE]") return
    // Metadata is best effort; do not catch cancellation or transport failures.
    val json = try {
        Json.parseToJsonElement(payload) as? JsonObject ?: return
    } catch (_: kotlinx.serialization.SerializationException) {
        return
    }
    extractReportedModel(protocol, json)?.let { state.upstreamReportedModel = it }
}

private fun isFirstStreamData(line: String, protocol: GatewayProtocol): Boolean = when (protocol) {
    GatewayProtocol.CHAT_COMPLETIONS -> true
    GatewayProtocol.RESPONSES -> isFirstResponsesToken(line)
    GatewayProtocol.MESSAGES -> isFirstAnthropicToken(line) || isStreamDone(line, protocol)
    GatewayProtocol.GEMINI -> isFirstGeminiToken(line) || isStreamDone(line, protocol)
}

private fun isFirstAnthropicToken(line: String): Boolean {
    val payload = ssePayload(line) ?: return false
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return type == "content_block_start" || type == "content_block_delta"
}

private fun isAnthropicStreamError(line: String): Boolean {
    val payload = ssePayload(line) ?: return false
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return type == "error"
}

private fun anthropicStreamException(line: String): GatewayError {
    val payload = ssePayload(line).orEmpty()
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["error"]
            ?.jsonObject?.get("type")?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    val status = when (type) {
        "invalid_request_error" -> HttpStatusCode.BadRequest
        "authentication_error" -> HttpStatusCode.Unauthorized
        "permission_error" -> HttpStatusCode.Forbidden
        "not_found_error" -> HttpStatusCode.NotFound
        "rate_limit_error" -> HttpStatusCode.TooManyRequests
        "overloaded_error" -> HttpStatusCode(529, "Overloaded")
        else -> HttpStatusCode.InternalServerError
    }
    return upstreamException(status, payload, retryAfterMs = null, protocol = GatewayProtocol.MESSAGES)
}

private fun responsesStreamPreCommitException(line: String, retryAfterMs: Long?): GatewayError? {
    val payload = ssePayload(line) ?: return null
    val root = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
    val eventType = (root["type"] as? JsonPrimitive)?.contentOrNull
    val error = when (eventType) {
        "response.failed" -> ((root["response"] as? JsonObject)?.get("error") as? JsonObject)
        "error" -> (root["error"] as? JsonObject) ?: root
        else -> null
    } ?: return null
    val code = (error["code"] as? JsonPrimitive)?.contentOrNull
    val type = (error["type"] as? JsonPrimitive)?.contentOrNull
    val upstreamCode = code?.takeIf { it.isNotBlank() } ?: type?.takeIf { it.isNotBlank() }
    val isRateLimit = sequenceOf(code, type)
        .filterNotNull()
        .any { it.lowercase() in RESPONSES_RATE_LIMIT_CODES }

    val diagnosticBody = extractResponsesDiagnosticPayload(payload)
    if (isRateLimit) {
        val retryAfter = retryAfterMs ?: parseRateLimitResetMs(error.toString())
        val message = sanitizeUpstreamErrorBody(
            (error["message"] as? JsonPrimitive)?.contentOrNull,
        ) ?: "上游限流"
        return GatewayError(
            status = HttpStatusCode.TooManyRequests,
            code = "upstream_error",
            message = message,
            type = "api_error",
            upstreamCode = upstreamCode,
            retryable = true,
            retryAfterMs = retryAfter,
            upstreamStatus = HttpStatusCode.TooManyRequests.value,
            upstreamErrorBody = diagnosticBody,
        )
    }

    val message = sanitizeUpstreamErrorBody(
        (error["message"] as? JsonPrimitive)?.contentOrNull,
    ) ?: "上游返回错误"
    return GatewayError(
        status = HttpStatusCode.BadGateway,
        code = "upstream_error",
        message = message,
        type = "api_error",
        upstreamCode = upstreamCode,
        retryable = false,
        retryAfterMs = retryAfterMs,
        upstreamStatus = HttpStatusCode.OK.value,
        nativeResponseBody = payload,
        upstreamErrorBody = diagnosticBody,
    )
}

private val RESPONSES_RATE_LIMIT_CODES = setOf("rate_limit_exceeded", "rate_limit_error")

private fun isFirstResponsesToken(line: String): Boolean {
    val payload = ssePayload(line) ?: return false
    if (payload == "[DONE]") return false
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return type in RESPONSES_END_EVENTS || type == "error" || type?.endsWith(".delta") == true
}

private fun markTerminalStreamFailure(
    line: String,
    protocol: GatewayProtocol,
    state: ProxyState,
) {
    val payload = ssePayload(line) ?: return
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> Unit
        GatewayProtocol.RESPONSES -> when (type) {
            "response.failed", "error" -> {
                state.errorCode = "responses_failed"
                state.upstreamErrorBody = extractResponsesDiagnosticPayload(payload)
            }
            "response.incomplete" -> {
                state.errorCode = "responses_incomplete"
                state.upstreamErrorBody = extractResponsesDiagnosticPayload(payload)
            }
        }
        GatewayProtocol.MESSAGES -> if (type == "error") {
            state.errorCode = "messages_failed"
            state.upstreamErrorBody = payload
            state.streamError = anthropicStreamException(line)
        }
        GatewayProtocol.GEMINI -> if (isGeminiStreamError(line)) {
            state.errorCode = "gemini_failed"
            state.upstreamErrorBody = payload
            state.streamError = geminiStreamException(line)
        }
    }
}

private fun extractResponsesDiagnosticPayload(payload: String): String {
    return runCatching {
        val root = Json.parseToJsonElement(payload).jsonObject
        val response = root["response"] as? JsonObject
        if (response != null && "output" in response) {
            val sanitizedResponse = JsonObject(response.filterKeys { it != "output" })
            val sanitizedRoot = JsonObject(root.toMutableMap().apply { put("response", sanitizedResponse) })
            Json.encodeToString(JsonObject.serializer(), sanitizedRoot)
        } else {
            payload
        }
    }.getOrDefault(payload)
}

private fun isStreamDone(line: String, protocol: GatewayProtocol): Boolean {
    val payload = ssePayload(line) ?: return false
    if (payload == "[DONE]") return true
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> false
        GatewayProtocol.RESPONSES -> type in RESPONSES_END_EVENTS || type == "error"
        GatewayProtocol.MESSAGES -> type == "message_stop" || type == "error"
        GatewayProtocol.GEMINI -> isGeminiStreamTerminal(line)
    }
}

private fun Usage.mergeWith(next: Usage, protocol: GatewayProtocol): Usage {
    val mergedInput = next.input ?: input
    val mergedOutput = next.output ?: output
    val total = next.total
        ?: if (protocol == GatewayProtocol.MESSAGES && (next.input != null || next.output != null)) {
            if (mergedInput != null && mergedOutput != null) mergedInput + mergedOutput else this.total
        } else {
            this.total
        }
    return Usage(
        input = mergedInput,
        output = mergedOutput,
        cached = next.cached ?: cached,
        cacheWrite = next.cacheWrite ?: cacheWrite,
        reasoning = next.reasoning ?: reasoning,
        total = total,
    )
}

private fun calculateAttemptCost(
    usage: Usage?,
    price: ResolvedModelPrice?,
    succeeded: Boolean,
): BigDecimal {
    if (price == null) return BigDecimal.ZERO
    return PricingCalculator.calculate(
        BillingRequest(
            usageKnown = usage?.known ?: false,
            inputTokens = usage?.input,
            outputTokens = usage?.output,
            cachedTokens = usage?.cached,
            cachedWriteTokens = usage?.cacheWrite,
            succeeded = succeeded,
        ),
        price,
    )?.amount ?: BigDecimal.ZERO
}

private fun ssePayload(line: String): String? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("data:")) return null
    return trimmed.removePrefix("data:").trim().takeIf { it.isNotEmpty() }
}

private val RESPONSES_END_EVENTS = setOf("response.completed", "response.failed", "response.incomplete")

private fun geminiSseJson(line: String): JsonObject? = ssePayload(line)?.let {
    runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
}

private fun isFirstGeminiToken(line: String): Boolean =
    (geminiSseJson(line)?.get("candidates") as? JsonArray)?.any { candidate ->
        val content = (candidate as? JsonObject)?.get("content") as? JsonObject
        (content?.get("parts") as? JsonArray)?.isNotEmpty() == true
    } == true

private fun isGeminiStreamError(line: String): Boolean = geminiSseJson(line)?.get("error") is JsonObject

private fun isGeminiStreamTerminal(line: String): Boolean {
    val json = geminiSseJson(line) ?: return false
    if (json["error"] is JsonObject) return true
    if ((json["promptFeedback"] as? JsonObject)?.get("blockReason") is JsonPrimitive) return true
    val candidates = json["candidates"] as? JsonArray ?: return false
    return candidates.isNotEmpty() && candidates.all {
        ((it as? JsonObject)?.get("finishReason") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
    }
}

private fun isGeminiErrorBody(body: String): Boolean = runCatching {
    val error = (Json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject
    (error?.get("code") as? JsonPrimitive)?.intOrNull != null && error["message"] is JsonPrimitive
}.getOrDefault(false)

private fun geminiStreamException(line: String): GatewayError {
    val status = ((geminiSseJson(line)?.get("error") as? JsonObject)?.get("code") as? JsonPrimitive)
        ?.intOrNull?.takeIf { it in 400..599 } ?: 500
    return upstreamException(HttpStatusCode.fromValue(status), ssePayload(line).orEmpty(), null, GatewayProtocol.GEMINI)
}
