package dev.soven.prismllm.api

import dev.soven.prismllm.shared.domain.KeyCredentialResolver

import dev.soven.prismllm.shared.error.AnthropicErrorBody
import dev.soven.prismllm.shared.error.AnthropicErrorEnvelope
import dev.soven.prismllm.shared.error.ErrorBody
import dev.soven.prismllm.shared.error.ErrorEnvelope
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.GeminiErrorEnvelope
import dev.soven.prismllm.shared.error.anthropicErrorType
import dev.soven.prismllm.shared.error.toAnthropicEnvelope
import dev.soven.prismllm.shared.error.toEnvelope
import dev.soven.prismllm.shared.error.toGeminiEnvelope

import dev.soven.prismllm.config.GatewayConfig
import dev.soven.prismllm.config.TrustedProxyNetwork
import dev.soven.prismllm.db.DatabaseFactory
import dev.soven.prismllm.proxy.GatewayMetrics
import dev.soven.prismllm.proxy.ReasoningCarryCache
import dev.soven.prismllm.proxy.RequestFinalizer
import dev.soven.prismllm.proxy.ChannelQuotaCharge
import dev.soven.prismllm.proxy.routing.RoutingLiveTraceStore
import dev.soven.prismllm.proxy.RequestDrain
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.proxy.isGeminiRequestPath
import dev.soven.prismllm.requestlog.infra.RequestLogWriter
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyWindow
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.domain.key.KeyAttemptSignal
import dev.soven.prismllm.channel.persistence.KeyProbeLease
import dev.soven.prismllm.proxy.UpstreamOccupancy
import dev.soven.prismllm.proxy.routing.CacheAffinityRouter
import dev.soven.prismllm.proxy.routing.startRouteCandidateStatsRefresh
import dev.soven.prismllm.pricing.persistence.ModelPriceRepository
import dev.soven.prismllm.pricing.persistence.ModelDefaultPriceRepository
import dev.soven.prismllm.pricing.domain.ModelPricingService
import dev.soven.prismllm.routing.readmodel.UpstreamModelCatalog
import dev.soven.prismllm.proxy.ModelPriceReferenceService
import dev.soven.prismllm.proxy.UpstreamHeaderCatalogService
import dev.soven.prismllm.proxy.fingerprint.FingerprintDetector
import dev.soven.prismllm.admin.persistence.AdminSessionRepository
import dev.soven.prismllm.admin.persistence.AdminUserRepository
import dev.soven.prismllm.admin.persistence.RedactionRepository
import dev.soven.prismllm.shared.redaction.RedactionConversationCache
import dev.soven.prismllm.admin.persistence.AdminAuditRepository
import dev.soven.prismllm.repo.ChannelHealthDirectoryRepository
import dev.soven.prismllm.repo.PricingChannelNames
import dev.soven.prismllm.repo.RequestLogCurrentNames
import dev.soven.prismllm.repo.ModelRoutePinRepository
import dev.soven.prismllm.repo.RoutingConfigurationSnapshotRepository
import dev.soven.prismllm.channel.persistence.ChannelRepository
import dev.soven.prismllm.channel.persistence.KeyAutoDisablePendingException
import dev.soven.prismllm.quota.persistence.ClientKeyRepository
import dev.soven.prismllm.quota.persistence.ClientKeyQuotaRepository
import dev.soven.prismllm.resilience.persistence.CooldownStateRepository
import dev.soven.prismllm.requestlog.persistence.RequestLogRepository
import dev.soven.prismllm.requestlog.persistence.RequestBodyCompressionStateRepository
import dev.soven.prismllm.requestlog.persistence.RetentionSettingsRepository
import dev.soven.prismllm.channel.persistence.ModelTestSettingsRepository
import dev.soven.prismllm.admin.persistence.WebSearchSettingsRepository
import dev.soven.prismllm.admin.persistence.ChannelEgressSettingsRepository
import dev.soven.prismllm.admin.persistence.SystemPromptSettingsRepository
import dev.soven.prismllm.admin.persistence.NotificationRepository
import dev.soven.prismllm.admin.persistence.UpstreamModelSyncSettingsRepository
import dev.soven.prismllm.channel.persistence.KeyStateObserver
import dev.soven.prismllm.notification.NotificationCredentials
import dev.soven.prismllm.notification.NotificationRuntime
import dev.soven.prismllm.notification.NotificationTransport
import dev.soven.prismllm.notification.SafeNotificationTransport
import dev.soven.prismllm.notification.notificationEvent
import dev.soven.prismllm.channel.persistence.UpstreamRequestSettingsRepository
import dev.soven.prismllm.channel.persistence.UpstreamHeaderCatalogRepository
import dev.soven.prismllm.channel.persistence.KeyAutoDisableRepository
import dev.soven.prismllm.channel.persistence.KeyStateAudit
import dev.soven.prismllm.channel.persistence.ChannelKeyStateChangedException
import dev.soven.prismllm.channel.persistence.ChannelKeyConfigChangedException
import dev.soven.prismllm.channel.persistence.ChannelModelProtocolsInvalidException
import dev.soven.prismllm.channel.persistence.ChannelModelsChangedException
import dev.soven.prismllm.channel.persistence.ChannelKeyDailyUsageRepository
import dev.soven.prismllm.channel.domain.ChannelEgressConfigurationException
import dev.soven.prismllm.channel.persistence.EgressProxyPool
import dev.soven.prismllm.channel.domain.ChannelProxyHostNotAllowedException
import dev.soven.prismllm.requestlog.infra.LogRetentionService
import dev.soven.prismllm.quota.infra.ClientKeyQuotaService
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimiter
import dev.soven.prismllm.quota.infra.RequestLimitService
import dev.soven.prismllm.security.AdminSessions
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.shared.crypto.CredentialCipher
import dev.soven.prismllm.shared.crypto.PasswordHasher
import dev.soven.prismllm.channel.infra.quota.ChannelQuotaProviderRegistry
import dev.soven.prismllm.channel.infra.quota.ChannelQuotaService
import dev.soven.prismllm.channel.infra.ChannelKeyDailyQuotaService
import dev.soven.prismllm.resilience.CandidateCooldown
import dev.soven.prismllm.resilience.CooldownStateWriter
import dev.soven.prismllm.resilience.KeyAvailabilityGate
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respondText
import io.ktor.server.response.header
import io.ktor.server.routing.routing
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicReference

private const val REQUEST_ID_HEADER = "X-Request-Id"
private const val CLOUDFLARE_CONNECTING_IP_HEADER = "CF-Connecting-IP"
private const val FORWARDED_FOR_HEADER = "X-Forwarded-For"
private const val REAL_IP_HEADER = "X-Real-IP"
private const val FORWARDED_HEADER = "Forwarded"
private const val MAX_USER_AGENT_LOG_LENGTH = 512
/** 多实例部署时，其他实例保存的白名单最多 30 秒内收敛到本实例。 */
private const val CHANNEL_PROXY_ALLOWLIST_REFRESH_INTERVAL_MS = 30_000L

internal data class RequestAccessLogMetadata(
    val requestId: String,
    val clientIp: String,
    val clientIpSource: String,
    val peerIp: String,
    val userAgent: String,
)

internal fun requestAccessLogMetadata(
    requestId: String?,
    cloudflareConnectingIp: String?,
    forwardedFor: String?,
    realIp: String?,
    forwarded: String?,
    peerIp: String?,
    userAgent: String?,
    trustedProxyNetworks: List<TrustedProxyNetwork> = emptyList(),
): RequestAccessLogMetadata {
    val peer = sanitizeLogValue(peerIp)
    val candidates = if (trustedProxyNetworks.any { it.contains(peerIp) }) {
        listOf(
            "cf-connecting-ip" to firstHeaderValue(cloudflareConnectingIp),
            "x-forwarded-for" to forwardedForClientIp(forwardedFor, trustedProxyNetworks),
            "x-real-ip" to firstHeaderValue(realIp),
            "forwarded" to forwardedIp(forwarded, trustedProxyNetworks),
            "peer" to peer.takeUnless { it == "-" },
        )
    } else {
        listOf("peer" to peer.takeUnless { it == "-" })
    }
    val (source, address) = candidates.firstOrNull { !it.second.isNullOrBlank() }
        ?: ("unknown" to "-")
    return RequestAccessLogMetadata(
        requestId = sanitizeLogValue(requestId),
        clientIp = address ?: "-",
        clientIpSource = source,
        peerIp = peer,
        userAgent = sanitizeLogValue(userAgent, MAX_USER_AGENT_LOG_LENGTH),
    )
}

internal fun requestAccessLogMetadata(
    call: io.ktor.server.application.ApplicationCall,
    trustedProxyNetworks: List<TrustedProxyNetwork>,
): RequestAccessLogMetadata =
    requestAccessLogMetadata(
        requestId = call.response.headers[REQUEST_ID_HEADER] ?: call.request.headers[REQUEST_ID_HEADER],
        cloudflareConnectingIp = call.request.headers[CLOUDFLARE_CONNECTING_IP_HEADER],
        forwardedFor = joinedHeaderValues(call.request.headers, FORWARDED_FOR_HEADER),
        realIp = call.request.headers[REAL_IP_HEADER],
        forwarded = joinedHeaderValues(call.request.headers, FORWARDED_HEADER),
        peerIp = call.request.local.remoteAddress,
        userAgent = call.request.headers[HttpHeaders.UserAgent],
        trustedProxyNetworks = trustedProxyNetworks,
    )

internal fun joinedHeaderValues(headers: io.ktor.http.Headers, name: String): String? =
    headers.getAll(name)?.joinToString(",")

private fun firstHeaderValue(value: String?): String? =
    value
        ?.split(',')
        ?.asSequence()
        ?.mapNotNull(::parseHeaderIp)
        ?.firstOrNull()

private fun forwardedForClientIp(
    value: String?,
    trustedProxyNetworks: List<TrustedProxyNetwork>,
): String? =
    value
        ?.split(',')
        ?.asReversed()
        ?.asSequence()
        ?.mapNotNull(::parseHeaderIp)
        ?.firstOrNull { address -> trustedProxyNetworks.none { it.contains(address) } }

private fun forwardedIp(value: String?, trustedProxyNetworks: List<TrustedProxyNetwork>): String? =
    value
        ?.split(',')
        ?.asReversed()
        ?.asSequence()
        ?.mapNotNull { element ->
            element.split(';')
                .asSequence()
                .map(String::trim)
                .filter { it.startsWith("for=", ignoreCase = true) }
                .mapNotNull { it.substringAfter('=', "").let(::parseHeaderIp) }
                .firstOrNull()
        }
        ?.firstOrNull { address -> trustedProxyNetworks.none { it.contains(address) } }

private fun parseHeaderIp(value: String): String? {
    val candidate = value.trim().trim('"')
    val address = when {
        candidate.startsWith('[') -> {
            val end = candidate.indexOf(']')
            if (end <= 1) return null
            val portSuffix = candidate.substring(end + 1)
            if (portSuffix.isNotEmpty() && (!portSuffix.startsWith(':') || !isValidPort(portSuffix.substring(1)))) {
                return null
            }
            candidate.substring(1, end)
        }
        candidate.count { it == ':' } == 1 && candidate.contains('.') -> {
            val host = candidate.substringBeforeLast(':')
            if (!isValidPort(candidate.substringAfterLast(':'))) return null
            host
        }
        else -> candidate
    }
    val normalizedAddress = address.trim()
    return normalizedAddress.takeIf(TrustedProxyNetwork::isIpAddress)
}

private fun isValidPort(value: String): Boolean =
    value.isNotEmpty() && value.all { it in '0'..'9' } && value.toIntOrNull() in 0..65535

private fun sanitizeLogValue(value: String?, maxLength: Int = 128): String {
    val normalized = value
        ?.replace(Regex("[\\r\\n\\t]+"), " ")
        ?.trim()
        ?.takeUnless { it.isNullOrBlank() }
        ?: return "-"
    return escapeLogValue(normalized, maxLength)
}

private fun escapeLogValue(value: String, maxLength: Int): String {
    val escaped = StringBuilder(minOf(value.length, maxLength))
    for (character in value) {
        val replacement = when (character) {
            '%' -> "%25"
            ' ' -> "%20"
            '=' -> "%3D"
            else -> character.toString()
        }
        if (escaped.length + replacement.length > maxLength) break
        escaped.append(replacement)
    }
    return escaped.toString().ifEmpty { "-" }
}

/**
 * 网关运行时装配。负责数据库迁移、管理员初始化、插件安装和资源生命周期。
 *
 * @author 文杰
 * @since 2026-10-21
 */
class GatewayApplication(
    val config: GatewayConfig,
    notificationTransport: NotificationTransport? = null,
    httpClientOverride: HttpClient? = null,
) : AutoCloseable {
    init {
        // 协议组合缺失只会在对应请求到达时才暴露，放到启动阶段拦截。
        ProtocolConversion.selfCheck()
    }

    private val logger = LoggerFactory.getLogger(GatewayApplication::class.java)
    private val closed = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var upstreamModelSyncJob: Job? = null
    private var routeCandidateStatsJob: Job? = null
    private val upstreamModelSyncWakeup = Channel<Unit>(Channel.CONFLATED)
    internal val upstreamModelSyncInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal suspend fun awaitUpstreamModelSyncReschedule() {
        upstreamModelSyncWakeup.receive()
    }

    internal fun requestUpstreamModelSyncReschedule() {
        upstreamModelSyncWakeup.trySend(Unit)
    }

    internal fun launchBackground(block: suspend CoroutineScope.() -> Unit) {
        scope.launch(block = block)
    }

    internal suspend fun startRequestBodyCompression(
        mode: RequestBodyCompressionMode,
        batchSize: Int,
        pauseMs: Long,
    ): RequestBodyCompressionStatus = requestBodyCompressionService.start(mode, batchSize, pauseMs, scope)

    internal suspend fun resumeRequestBodyCompression(
        batchSize: Int,
        pauseMs: Long,
    ): RequestBodyCompressionStatus = requestBodyCompressionService.resume(batchSize, pauseMs, scope)

    internal val requestDrain = RequestDrain()
    val shuttingDown: Boolean
        get() = requestDrain.shuttingDown
    /** 跨协议携带的 Responses 密封推理，按内容哈希暂存在进程内。 */
    val reasoningCarryCache = ReasoningCarryCache()
    val databaseFactory = DatabaseFactory(config)
    val credentialCipher = CredentialCipher(config.masterKey)
    val notificationRepository = NotificationRepository(databaseFactory.database)
    val notificationCredentials = NotificationCredentials(notificationRepository, credentialCipher)
    private val notificationKeyObserver = KeyStateObserver { change ->
        notificationRepository.enqueueInTransaction(change.notificationEvent())
    }
    val channelRepository = ChannelRepository(
        databaseFactory.database, credentialCipher, notificationKeyObserver,
        validateEgressUrl = { parseChannelProxy(this, it) },
    )
    val channelKeyDailyUsageRepository = ChannelKeyDailyUsageRepository(databaseFactory.database)
    val egressProxyPool = EgressProxyPool(databaseFactory.database)
    val modelRoutePinRepository = ModelRoutePinRepository(databaseFactory.database)
    val modelRouteResolver = dev.soven.prismllm.routing.readmodel.ModelRouteResolver()
    val candidateScheduler = dev.soven.prismllm.routing.domain.scheduling.CandidateScheduler()
    val routeCandidateStats = dev.soven.prismllm.proxy.routing.RouteCandidateStatsCache(databaseFactory.database)
    val clientKeyRepository = ClientKeyRepository(databaseFactory.database)
    val clientKeyQuotaRepository = ClientKeyQuotaRepository(databaseFactory.database)
    val clientKeyQuotaService = ClientKeyQuotaService(
        usageReader = { keyId, resetRevision, period ->
            clientKeyQuotaRepository.usage(keyId, period, resetRevision)
        },
        usageWriter = { keyId, resetRevision, period, tokens, cost ->
            clientKeyQuotaRepository.addUsage(keyId, period, tokens, cost, resetRevision = resetRevision)
        },
        consumeDailyRequest = { keyId, resetRevision, period, limit ->
            clientKeyQuotaRepository.tryConsumeDailyRequest(keyId, period, limit, resetRevision)
        },
    )
    val requestLimitService = RequestLimitService(
        clientKeyQuotaService,
        ensureSettled = ::ensureQuotaSettled,
    )
    val adminUserRepository = AdminUserRepository(databaseFactory.database)
    val adminSessionRepository = AdminSessionRepository(databaseFactory.database)
    val adminAuditRepository = AdminAuditRepository(databaseFactory.database)
    val keyStateAudit = KeyStateAudit { actor, action, method, path, statusCode, requestId, sourceIp, errorCode, details ->
        adminAuditRepository.recordInTransaction(
            actor = actor,
            action = action,
            method = method,
            path = path,
            statusCode = statusCode,
            requestId = requestId,
            sourceIp = sourceIp,
            errorCode = errorCode,
            details = details,
        )
    }
    val keyAvailabilityGate = KeyAvailabilityGate()
    val channelKeyRateLimiter = ChannelKeyRateLimiter()
    val upstreamOccupancy = UpstreamOccupancy()
    val requestLogRepository = RequestLogRepository(databaseFactory.database, RequestLogCurrentNames())
    internal val requestBodyCompressionStateRepository = RequestBodyCompressionStateRepository(databaseFactory.database)
    internal val requestBodyCompressionService = RequestBodyCompressionService(
        requestLogRepository,
        requestBodyCompressionStateRepository,
    )
    internal val durableWriteOutbox = DurableWriteOutbox(
        config.masterKey,
        config.durableWriteDirectory,
    )
    val keyAutoDisableRepository = KeyAutoDisableRepository(
        databaseFactory.database, keyStateAudit, keyStateObserver = notificationKeyObserver,
        hasPendingOutcome = durableWriteOutbox::hasPendingOutcome,
    )
    val channelKeyDailyQuotaService = ChannelKeyDailyQuotaService(
        store = channelKeyDailyUsageRepository,
        loadKey = { channelId, keyId -> channelRepository.find(channelId)?.keys?.firstOrNull { it.id == keyId } },
        disableKey = { key, until, reason, message ->
            keyAutoDisableRepository.disableForDailyQuota(key, until, reason, message)
        },
        ensureSettled = ::ensureChannelQuotaSettled,
    )
    val channelHealthRepository = dev.soven.prismllm.requestlog.infra.ChannelHealthRepository(
        databaseFactory.database,
        config.health,
        ChannelHealthDirectoryRepository(databaseFactory.database),
    )
    private var channelHealthIndexJob: Job? = null
    val retentionSettingsRepository = RetentionSettingsRepository(databaseFactory.database)
    val redactionRepository = RedactionRepository(databaseFactory.database)
    internal val redactionBodyComparisonCache = RedactionBodyComparisonCache()
    internal val redactionConversationCache = RedactionConversationCache()
    val modelTestSettingsRepository = ModelTestSettingsRepository(databaseFactory.database)
    val upstreamModelSyncSettingsRepository = UpstreamModelSyncSettingsRepository(databaseFactory.database)
    val webSearchSettingsRepository = WebSearchSettingsRepository(databaseFactory.database, credentialCipher)
    val channelEgressSettingsRepository = ChannelEgressSettingsRepository(databaseFactory.database)
    val channelProxyHostAllowlist = ChannelProxyHostAllowlist(channelEgressSettingsRepository)
    val systemPromptSettingsRepository = SystemPromptSettingsRepository(databaseFactory.database)
    val iqTestRunRepository = dev.soven.prismllm.admin.persistence.IqTestRunRepository(databaseFactory.database)
    internal val iqTestJobRepository = dev.soven.prismllm.admin.persistence.IqTestJobRepository(databaseFactory.database)

    /** 智商检测后台任务登记表；状态持久化在 PostgreSQL。 */
    internal val iqTestJobs = IqTestJobRegistry(iqTestJobRepository)
    val fingerprintTestRunRepository = dev.soven.prismllm.admin.persistence.FingerprintTestRunRepository(databaseFactory.database)
    internal val fingerprintTestJobRepository = dev.soven.prismllm.admin.persistence.FingerprintTestJobRepository(databaseFactory.database)
    val fingerprintDetector: FingerprintDetector? = if (config.fingerprintEnabled) {
        runCatching { FingerprintDetector.loadDefault() }
            .onFailure { logger.warn("指纹检测参考库加载失败，相关接口将返回 503", it) }
            .getOrNull()
    } else {
        null
    }
    val iqQuestionRepository = dev.soven.prismllm.admin.persistence.IqQuestionRepository(databaseFactory.database)
    val upstreamRequestSettingsRepository = UpstreamRequestSettingsRepository(databaseFactory.database)
    val upstreamHeaderCatalogRepository = UpstreamHeaderCatalogRepository(databaseFactory.database)
    val modelPriceRepository = ModelPriceRepository(databaseFactory.database, PricingChannelNames())
    val modelDefaultPriceRepository = ModelDefaultPriceRepository(databaseFactory.database)
    val modelPricingService = ModelPricingService(modelPriceRepository, modelDefaultPriceRepository)
    val sessions = AdminSessions(repository = adminSessionRepository)
    internal val adminEvents = AdminEvents()
    internal val routingLiveTraces = RoutingLiveTraceStore(onChange = adminEvents::routingChanged)
    internal val routingLiveScoringConfiguration = RoutingLiveScoringConfigurationCache()
    val cooldownStateRepository = CooldownStateRepository(databaseFactory.database)
    val cooldownStateWriter = CooldownStateWriter(cooldownStateRepository, scope)
    val candidateCooldown = CandidateCooldown(
        policy = config.cooldown,
        onChange = cooldownStateWriter::submit,
    )
    val metrics = GatewayMetrics()
    init {
        io.micrometer.core.instrument.Gauge.builder("gateway_durable_write_pending", durableWriteOutbox) {
            it.pendingCount().toDouble()
        }.register(metrics.registry)
        io.micrometer.core.instrument.Gauge.builder("gateway_durable_write_storage_ready", durableWriteOutbox) {
            if (it.storageReady) 1.0 else 0.0
        }.register(metrics.registry)
        io.micrometer.core.instrument.Gauge.builder("gateway_durable_write_unpersisted", durableWriteOutbox) {
            it.unpersistedCount().toDouble()
        }.register(metrics.registry)
    }
    private val notificationSender = notificationTransport ?: SafeNotificationTransport(notificationCredentials)
    val notificationRuntime = NotificationRuntime(
        repository = notificationRepository,
        transport = notificationSender,
        scope = scope,
        healthSnapshot = { channelHealthRepository.recentHealth() },
        channelNames = channelRepository::listNames,
        onDropped = metrics::notificationObservationDropped,
        onFailure = metrics::notificationFailed,
        onDelivery = metrics::notificationDelivery,
    )
    val requestLogWriter = RequestLogWriter(
        insertRecord = { record ->
            val logId = requestLogRepository.insertWithId(record)
            if (logId != null) {
                redactionBodyComparisonCache.attach(record.redactionComparisonCacheKey, logId)
                adminEvents.requestLogWritten()
            }
        },
        scope = scope,
        onWriteFailure = metrics::requestLogWriteFailed,
        onDropped = metrics::requestLogDropped,
    )
    internal val requestFinalizer = RequestFinalizer(
        resolvePrice = { record ->
            if (record.channelId == null || record.upstreamModel == null) null
            else modelPricingService.resolve(record.channelId, record.upstreamModel, record.pricingModelId)
        },
        settleUsage = requestLimitService::settle,
        settleChannelUsage = { lease, tokens, cost ->
            channelKeyDailyQuotaService.settle(lease, tokens, cost)
        },
        recordMetrics = { record ->
            metrics.request(
                if (record.channelId == null) "unresolved" else record.alias,
                record.channelId,
                record.statusCode,
                record.totalMs,
                failed = record.statusCode >= 400 || record.errorCode != null || record.failureStage != null,
            )
            if (record.usageKnown) {
                metrics.usage(
                    record.alias,
                    Usage(
                        input = record.inputTokens,
                        output = record.outputTokens,
                        cached = record.cachedTokens,
                        cacheWrite = record.cachedWriteTokens,
                        reasoning = record.reasoningTokens,
                        total = record.totalTokens,
                    ),
                )
            }
        },
        submitRecord = requestLogWriter::submit,
        onFailure = { record, stage, cause ->
            metrics.requestSettlementFailed(stage)
            logger.error(
                "request finalization failed, requestId={}, stage={}, exceptionType={}",
                record.requestId, stage, cause.javaClass.simpleName,
            )
        },
        persistRequest = { record, lease, channelQuotaCharges, tokens, cost ->
            var accepted = false
            try {
                val payload = durableWriteOutbox.requestPayload(
                    record,
                    lease?.clientKeyId,
                    lease?.quotaLease?.period,
                    tokens,
                    cost,
                    null,
                    lease?.quotaLease?.resetRevision ?: 0,
                    channelQuotaCharges,
                )
                try {
                    appendDurableWrite(payload)
                    accepted = true
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Exception) {
                    // append 失败时事件可能已进入内存补偿队列；只有未入队时才交给收尾流程回退结算。
                    if (!durableWriteOutbox.isPending(payload.id)) throw cause
                    accepted = true
                    metrics.requestSettlementFailed("durable_write")
                    logger.warn(
                        "request settlement queued for durable retry, requestId={}, exceptionType={}",
                        record.requestId, cause.javaClass.simpleName,
                    )
                }
            } finally {
                if (accepted) lease?.let { requestLimitService.release(it) }
            }
        },
    )
    val logRetentionService = LogRetentionService(
        requestLogRepository::deleteOlderThan,
        config.retention,
        cleanupAuxiliary = { cutoff -> redactionRepository.deleteOlderThan(cutoff) },
    )
    private val logRetentionJob = java.util.concurrent.atomic.AtomicReference<Job?>(null)
    private val logRetentionMutex = Mutex()
    private val keyAutoRecoveryJob = AtomicReference<Job?>(null)

    val httpClient = httpClientOverride ?: HttpClient(Java) {
        install(HttpTimeout) {
            connectTimeoutMillis = config.connectTimeoutMs
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        }
    }

    /**
     * 按账号出口创建的数据面客户端。账号配置了 proxy_url 时，对话请求与刷新 token
     * 必须走同一个代理，因此按代理地址复用一条客户端（含连接池），关闭网关时统一关闭。
     */
    val accountEgressClients = java.util.concurrent.ConcurrentHashMap<String, HttpClient>()

    /** 搜索后端不跟随跳转，避免把 API Key 带到别的站点。 */
    val searchHttpClient = HttpClient(Java) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        }
    }

    val manxueHtmlClassifier = dev.soven.prismllm.proxy.ManxueHtmlClassifier(
        httpClient = httpClient,
        baseUrl = config.manxueApiBaseUrl,
        timeoutMs = config.manxueTimeoutMs,
    )
    /** 判分器列表可由插件目录扩展；内置保留本地结构检查与满血分类。 */
    val iqJudgeRegistry = dev.soven.prismllm.plugin.iq.IqJudgeRegistry(
        pluginDirectory = if (config.iqTestEnabled) config.iqJudgePluginDir else null,
        builtIns = if (config.iqTestEnabled) {
            buildList {
                add(dev.soven.prismllm.plugin.iq.LocalStructureIqJudge())
                if (config.manxueEnabled) {
                    add(dev.soven.prismllm.plugin.iq.ManxueIqJudge(manxueHtmlClassifier))
                }
            }
        } else {
            emptyList()
        },
    )
    val iqJudgeService = dev.soven.prismllm.plugin.iq.IqJudgeService(
        registry = iqJudgeRegistry,
        timeoutMs = config.iqJudgeTimeoutMs,
    )

    val modelPriceReferenceService = ModelPriceReferenceService(httpClient)
    val upstreamHeaderCatalogService = UpstreamHeaderCatalogService(
        httpClient = httpClient,
        repository = upstreamHeaderCatalogRepository,
        refreshIntervalMs = config.upstreamHeaderRefreshIntervalMs,
        autoRefreshEnabled = config.upstreamHeaderRefreshEnabled,
        manifestUrl = config.upstreamHeaderCatalogUrl,
    )
    val routingConfiguration = RoutingConfigurationSnapshotRepository(
        databaseFactory.database,
        channelRepository,
        modelRoutePinRepository,
        modelRouteResolver,
    )
    val modelCatalog = UpstreamModelCatalog(routingConfiguration)
    /** 显式缓存键/会话的进程内亲和；路由 revision 变化会立即失效。 */
    val cacheAffinityRouter = CacheAffinityRouter(config.routingAffinity)
    /** 额度插件仅在管理面查询阶段使用，不参与请求转发。 */
    val channelQuotaProviderRegistry = ChannelQuotaProviderRegistry(config.quotaPluginDir)
    val channelCredentials = KeyCredentialResolver { credential ->
        val key = requireNotNull(credential as? dev.soven.prismllm.channel.domain.ChannelKeyRecord)
        credentialCipher.decrypt(key.credentialCiphertext, key.credentialNonce)
    }
    val channelQuotaService = ChannelQuotaService(channelQuotaProviderRegistry, credentialCipher, channelCredentials)
    fun install(app: Application) {
        databaseFactory.migrate()
        durableWriteOutbox.start(scope, databaseFactory::ping, ::replayDurableWrite)
        launchBackground {
            while (true) {
                kotlinx.coroutines.delay(60_000)
                redactionBodyComparisonCache.removeExpired()
            }
        }
        runBlocking { fingerprintTestJobRepository.interruptRunning() }
        channelHealthIndexJob = dev.soven.prismllm.requestlog.infra.startChannelHealthIndexer(
            { cutoff -> requestLogRepository.indexHealthBatch(cutoff) },
            scope,
        )
        runBlocking { upstreamRequestSettingsRepository.load() }
        runBlocking { redactionRepository.load() }
        runBlocking { channelProxyHostAllowlist.refresh() }
        runBlocking { upstreamHeaderCatalogService.initialize() }
        runBlocking { seedAdmin() }
        // 每次启动都处理 V54 留下的待搬迁账号；逐账号清除标记，上次失败的重启后继续。
        runBlocking { candidateCooldown.restore(cooldownStateRepository.loadAll()) }
        runBlocking { runCatching { routeCandidateStats.refresh() } }
        val resumedJobs = if (config.iqTestEnabled) runBlocking { iqTestJobs.running() } else emptyList()
        runBlocking {
            val storedCleanupEnabled = retentionSettingsRepository.loadCleanupEnabled()
            if (storedCleanupEnabled != null) {
                logRetentionService.setCleanupEnabled(storedCleanupEnabled)
                logger.info("request log cleanup setting from database: {}", storedCleanupEnabled)
            } else {
                logger.info(
                    "request log cleanup setting from environment: {}",
                    logRetentionService.currentPolicy().cleanupEnabled,
                )
            }
            retentionSettingsRepository.loadRequestBodyLoggingEnabled()
            requestBodyCompressionService.markInterruptedOnStartup()
        }

        app.install(ContentNegotiation) {
            json(gatewayJson)
        }
        app.install(StatusPages) {
            exception<ChannelEgressConfigurationException> { call, cause ->
                if (cause is ChannelProxyHostNotAllowedException) {
                    call.markAdminAuditError("channel_proxy_host_not_allowed")
                    call.respondGatewayError(
                        HttpStatusCode.BadRequest,
                        "channel_proxy_host_not_allowed",
                        cause.message ?: "渠道代理主机不在允许列表内",
                        "invalid_request_error",
                    )
                } else {
                    call.markAdminAuditError("invalid_channel_proxy")
                    call.respondGatewayError(HttpStatusCode.BadRequest, "invalid_channel_proxy", cause.message ?: "渠道出口代理配置无效", "invalid_request_error")
                }
            }
            exception<ChannelKeyStateChangedException> { call, cause ->
                call.markAdminAuditError("channel_key_state_changed")
                call.respondGatewayError(
                    HttpStatusCode.Conflict,
                    "channel_key_state_changed",
                    cause.message ?: "密钥状态已变化，请重新打开渠道编辑页面后再保存",
                    "invalid_request_error",
                )
            }
            exception<ChannelKeyConfigChangedException> { call, cause ->
                call.markAdminAuditError("channel_key_config_changed")
                call.respondGatewayError(
                    HttpStatusCode.Conflict,
                    "channel_key_config_changed",
                    cause.message ?: "密钥配置已变化，请重新打开渠道编辑页面后再保存",
                    "invalid_request_error",
                )
            }
            exception<ChannelModelsChangedException> { call, cause ->
                call.markAdminAuditError("channel_models_changed")
                call.respondGatewayError(HttpStatusCode.Conflict, "channel_models_changed", cause.message.orEmpty(), "invalid_request_error")
            }
            exception<ChannelModelProtocolsInvalidException> { call, cause ->
                call.markAdminAuditError("invalid_channel")
                call.respondGatewayError(
                    HttpStatusCode.BadRequest,
                    "invalid_channel",
                    cause.message ?: "模型协议覆盖无效",
                    "invalid_request_error",
                )
            }
            exception<UnsupportedMediaTypeException> { call, _ ->
                call.markAdminAuditError("unsupported_media_type")
                call.respondGatewayError(
                    HttpStatusCode.UnsupportedMediaType,
                    "unsupported_media_type",
                    "请求体必须是 JSON",
                    "invalid_request_error",
                )
            }
            exception<ContentTransformationException> { call, _ ->
                call.markAdminAuditError("invalid_request")
                call.respondGatewayError(
                    HttpStatusCode.BadRequest,
                    "invalid_request",
                    "请求体格式错误",
                    "invalid_request_error",
                )
            }
            exception<BadRequestException> { call, _ ->
                call.markAdminAuditError("invalid_request")
                call.respondGatewayError(
                    HttpStatusCode.BadRequest,
                    "invalid_request",
                    "请求体格式错误",
                    "invalid_request_error",
                )
            }
            exception<GatewayError> { call, cause ->
                call.markAdminAuditError(cause.code)
                if (cause.code == "client_disconnect" && call.response.isCommitted) {
                    val accessLog = requestAccessLogMetadata(call, config.trustedProxyNetworks)
                    logger.debug(
                        "client disconnected during response, requestId={}, method={}, path={}, clientIp={}",
                        accessLog.requestId,
                        call.request.httpMethod.value,
                        call.request.path(),
                        accessLog.clientIp,
                    )
                    throw ClosedByteChannelException(cause)
                }
                if (call.response.isCommitted) {
                    val accessLog = requestAccessLogMetadata(call, config.trustedProxyNetworks)
                    logger.warn(
                        "gateway error after response committed, code={}, requestId={}, clientIp={}, " +
                            "clientIpSource={}, peerIp={}, userAgent={}",
                        cause.code,
                        accessLog.requestId,
                        accessLog.clientIp,
                        accessLog.clientIpSource,
                        accessLog.peerIp,
                        accessLog.userAgent,
                    )
                    return@exception
                }
                cause.retryAfterMs?.let { retryAfterMs ->
                    val retryAfterSeconds = ((retryAfterMs + 999) / 1_000).coerceAtLeast(1)
                    call.response.header(HttpHeaders.RetryAfter, retryAfterSeconds.toString())
                }
                val nativeResponseBody = cause.nativeResponseBody
                if ((call.request.path() == "/v1/messages" || isGeminiRequestPath(call.request.path())) && nativeResponseBody != null) {
                    call.respondText(
                        nativeResponseBody,
                        ContentType.Application.Json,
                        cause.upstreamStatus?.let(HttpStatusCode::fromValue) ?: cause.status,
                    )
                    return@exception
                }
                if (call.request.path() == "/v1/messages") {
                    call.respondText(
                        gatewayJson.encodeToString(AnthropicErrorEnvelope.serializer(), cause.toAnthropicEnvelope()),
                        ContentType.Application.Json,
                        cause.status,
                    )
                    return@exception
                }
                if (isGeminiRequestPath(call.request.path())) {
                    call.respondText(
                        gatewayJson.encodeToString(GeminiErrorEnvelope.serializer(), cause.toGeminiEnvelope()),
                        ContentType.Application.Json, cause.status,
                    )
                    return@exception
                }
                call.respondText(
                    gatewayJson.encodeToString(ErrorEnvelope.serializer(), cause.toEnvelope()),
                    ContentType.Application.Json,
                    cause.status,
                )
            }
            exception<Throwable> { call, cause ->
                if (cause.isClientDisconnect()) {
                    val accessLog = requestAccessLogMetadata(call, config.trustedProxyNetworks)
                    logger.debug(
                        "client disconnected while writing response, requestId={}, method={}, path={}, clientIp={}",
                        accessLog.requestId,
                        call.request.httpMethod.value,
                        call.request.path(),
                        accessLog.clientIp,
                    )
                    return@exception
                }
                call.markAdminAuditError("internal_error")
                logger.error("unhandled request error", cause)
                if (!call.response.isCommitted) {
                    call.respondGatewayError(
                        HttpStatusCode.InternalServerError,
                        "internal_error",
                        "网关内部错误",
                        "api_error",
                    )
                }
            }
        }
        app.install(
            adminAuditPlugin(
                adminAuditRepository,
                logger,
                metrics::adminAuditWriteFailed,
                onMutation = adminEvents::providersChanged,
                persistAudit = ::persistAdminAudit,
                storageReady = { durableWriteOutbox.storageReady },
            ),
        )
        app.install(CORS) {
            allowMethod(HttpMethod.Get)
            allowMethod(HttpMethod.Post)
            allowMethod(HttpMethod.Put)
            allowMethod(HttpMethod.Delete)
            allowHeader(HttpHeaders.Authorization)
            allowHeader("x-api-key")
            allowHeader("x-goog-api-key")
            allowHeader("anthropic-version")
            allowHeader("anthropic-beta")
            allowHeader(HttpHeaders.ContentType)
            allowHeader("X-CSRF-Token")
            allowHeader("X-Request-Id")
            allowHeader("X-Prompt-Cache-Key")
            allowHeader("traceparent")
            exposeHeader("traceparent")
            exposeHeader("X-Trace-Id")
            exposeHeader("X-Request-Id")
            exposeHeader("X-Prism-Error-Code")
            config.corsOrigins.forEach { origin ->
                val uri = runCatching { URI(origin) }.getOrNull() ?: return@forEach
                val host = uri.host ?: return@forEach
                val hostWithPort = if (uri.port > 0) "$host:${uri.port}" else host
                allowHost(hostWithPort, schemes = listOf(uri.scheme))
            }
        }
        app.install(CallLogging) {
            level = Level.INFO
            filter { call ->
                call.request.path().startsWith("/v1/") || call.request.path().startsWith("/v1beta/")
            }
            disableDefaultColors()
            // Gemini accepts query credentials; keep the access-log contract independent of Ktor defaults.
            format { call ->
                val accessLog = requestAccessLogMetadata(call, config.trustedProxyNetworks)
                "${call.response.status() ?: "Unhandled"}: ${call.request.httpMethod.value} - " +
                    "${call.request.path()} in ${call.processingTimeMillis()}ms " +
                    "requestId=${accessLog.requestId} clientIp=${accessLog.clientIp} " +
                    "clientIpSource=${accessLog.clientIpSource} peerIp=${accessLog.peerIp} " +
                    "userAgent=${accessLog.userAgent}"
            }
        }
        app.install(MicrometerMetrics) {
            registry.close()
            registry = metrics.registry
            metrics.ownMeterBinders(meterBinders)
        }

        app.intercept(ApplicationCallPipeline.Call) {
            when (call.request.path()) {
                "/health/live", "/health/ready", "/metrics" -> proceed()
                else -> withContext(Dispatchers.IO) { proceed() }
            }
        }

        app.routing {
            healthRoutes(this@GatewayApplication)
            proxyRoutes(this@GatewayApplication)
            adminRoutes(this@GatewayApplication)
            adminUi(this@GatewayApplication)
        }
        app.monitor.subscribe(ApplicationStopped) { close() }
        modelPriceReferenceService.start(scope)
        if (config.upstreamHeaderRefreshEnabled) upstreamHeaderCatalogService.start(scope)
        startKeyAutoRecovery()
        startChannelProxyAllowlistRefresh()
        runBlocking { notificationRuntime.start() }
        if (upstreamModelSyncJob == null) upstreamModelSyncJob = startUpstreamModelSync(this, scope)
        if (routeCandidateStatsJob == null) routeCandidateStatsJob = startRouteCandidateStatsRefresh(routeCandidateStats, scope)
        runBlocking { syncLogRetentionJob() }
        resumeIqTestJobs(resumedJobs)
    }

    fun beginShutdown() {
        requestDrain.beginShutdown()
    }

    internal fun resumeIqTestJobs(jobs: List<IqTestJobSnapshot>) {
        if (jobs.isEmpty()) return
        logger.info("resuming {} unfinished iq test jobs", jobs.size)
        jobs.forEach { job ->
            launchBackground { resumeIqTestJob(this@GatewayApplication, job) }
        }
    }

    suspend fun drainRequests(timeoutMs: Long) {
        if (requestDrain.awaitDrained(timeoutMs)) return
        logger.warn("request drain timed out, timeoutMs={}", timeoutMs)
        requestDrain.cancelRemaining()
        if (!requestDrain.awaitFinalized(5_000)) {
            logger.warn("cancelled request finalization timed out")
        }
    }

    suspend fun updateLogCleanupEnabled(
        enabled: Boolean,
        requestBodyLoggingEnabled: Boolean? = null,
        requestBodyLogLimitKiB: Int? = null,
    ) = logRetentionMutex.withLock {
        withContext(NonCancellable) {
            retentionSettingsRepository.saveSettings(
                enabled,
                requestBodyLoggingEnabled ?: retentionSettingsRepository.isRequestBodyLoggingEnabled(),
                requestBodyLogLimitKiB,
            )
            logRetentionService.setCleanupEnabled(enabled)
            if (enabled) startLogRetentionJobLocked() else stopLogRetentionJobLocked()
        }
    }

    private suspend fun syncLogRetentionJob() = logRetentionMutex.withLock {
        if (logRetentionService.currentPolicy().cleanupEnabled) {
            startLogRetentionJobLocked()
        } else {
            stopLogRetentionJobLocked()
        }
    }

    private fun startLogRetentionJobLocked() {
        if (logRetentionJob.get() == null) {
            logRetentionJob.set(logRetentionService.start(scope))
        }
    }

    private suspend fun stopLogRetentionJobLocked() {
        logRetentionJob.getAndSet(null)?.cancelAndJoin()
    }

    private fun startKeyAutoRecovery() {
        if (keyAutoRecoveryJob.get() != null) return
        val intervalMs = config.keyAutoRecoveryIntervalMs
        logger.info("channel key auto recovery started, intervalMs={}", intervalMs)
        keyAutoRecoveryJob.set(scope.launch {
            delay(intervalMs)
            while (isActive) {
                try {
                    val recovered = keyAutoDisableRepository.recoverExpired()
                    recovered.forEach { candidateCooldown.clearKey(it.channelId, it.keyId) }
                    if (recovered.isNotEmpty()) {
                        logger.info("recovered {} expired channel keys", recovered.size)
                    }
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    logger.error("channel key auto recovery cleanup failed", cause)
                }
                delay(intervalMs)
            }
        })
    }

    /**
     * 其他实例保存白名单后，本实例通过周期性刷新收敛；30 秒是跨实例撤销/放行的最大延迟。
     * 数据面仍读取内存快照，不增加请求路径的数据库访问。
     */
    private fun startChannelProxyAllowlistRefresh() {
        scope.launch {
            while (isActive) {
                delay(CHANNEL_PROXY_ALLOWLIST_REFRESH_INTERVAL_MS)
                try {
                    channelProxyHostAllowlist.refresh()
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    logger.warn("channel egress allowlist refresh failed", cause)
                }
            }
        }
    }

    private suspend fun seedAdmin() {
        if (adminUserRepository.count() == 0L) {
            check(config.adminPassword.isNotBlank()) { "首次启动必须设置 ADMIN_PASSWORD" }
            adminUserRepository.create(config.adminUsername, PasswordHasher.hash(config.adminPassword))
            logger.info("created initial admin user {}", config.adminUsername)
        }
    }

    private suspend fun ensureQuotaSettled(clientKeyId: String, resetRevision: Long, period: Long): Boolean {
        try {
            for (event in durableWriteOutbox.pendingQuotaEvents(clientKeyId, resetRevision, period)) {
                if (!clientKeyQuotaRepository.hasQuotaReceipt(requireNotNull(event.quotaReceiptId))) {
                    settleDurableQuota(event)
                }
            }
            return true
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            metrics.requestSettlementFailed("quota")
            return false
        }
    }

    private suspend fun settleDurableQuota(payload: DurableWritePayload) {
        val clientKeyId = payload.clientKeyId ?: return
        val period = payload.period ?: return
        val cost = BigDecimal(payload.usdCost)
        if (payload.tokens <= 0 && cost.signum() <= 0) return
        clientKeyQuotaRepository.addUsage(
            clientKeyId,
            period,
            payload.tokens,
            cost,
            requireNotNull(payload.quotaReceiptId),
            payload.quotaRevision,
        )
    }

    private suspend fun ensureChannelQuotaSettled(channelKeyId: String, resetRevision: Long, period: Long): Boolean {
        try {
            for (event in durableWriteOutbox.pendingChannelQuotaEvents(channelKeyId, resetRevision, period)) {
                settleDurableChannelQuota(event, ChannelKeyDailyWindow(channelKeyId, period, resetRevision))
            }
            return true
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            metrics.requestSettlementFailed("channel_quota")
            return false
        }
    }

    private suspend fun settleDurableChannelQuota(
        payload: DurableWritePayload,
        only: ChannelKeyDailyWindow? = null,
    ) {
        if (payload.channelQuotaCharges.isNotEmpty()) {
            for (charge in payload.channelQuotaCharges) {
                if (only != null && (charge.channelKeyId != only.channelKeyId ||
                        charge.period != only.period || charge.resetRevision != only.resetRevision)
                ) continue
                val cost = BigDecimal(charge.usdCost)
                if (charge.tokens <= 0 && cost.signum() <= 0) continue
                channelKeyDailyQuotaService.settle(
                    ChannelKeyDailyLease(
                        channelId = charge.channelId,
                        channelKeyId = charge.channelKeyId,
                        period = charge.period,
                        resetRevision = charge.resetRevision,
                    ),
                    charge.tokens,
                    cost,
                    charge.receiptId,
                )
            }
            return
        }
        val channelId = payload.channelQuotaChannelId ?: return
        val channelKeyId = payload.channelQuotaKeyId ?: return
        val period = payload.channelQuotaPeriod ?: return
        val resetRevision = payload.channelQuotaRevision
        if (only != null && (channelKeyId != only.channelKeyId || period != only.period || resetRevision != only.resetRevision)) return
        val receiptId = payload.channelQuotaReceiptId ?: return
        val cost = BigDecimal(payload.usdCost)
        if (payload.tokens <= 0 && cost.signum() <= 0) return
        channelKeyDailyQuotaService.settle(
            ChannelKeyDailyLease(
                channelId = channelId,
                channelKeyId = channelKeyId,
                period = period,
                resetRevision = resetRevision,
            ),
            payload.tokens,
            cost,
            receiptId,
        )
    }

    private suspend fun replayDurableWrite(payload: DurableWritePayload) {
        when (payload.kind) {
            "request" -> {
                val record = requireNotNull(payload.requestLog).toRecord()
                var requestLogFailure: Exception? = null
                try {
                    val logId = requestLogRepository.insertWithId(record, requireNotNull(payload.logReceiptId))
                    if (logId != null) {
                        redactionBodyComparisonCache.attach(record.redactionComparisonCacheKey, logId)
                        adminEvents.requestLogWritten()
                    }
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Exception) {
                    requestLogFailure = cause
                }
                var quotaFailure: Exception? = null
                try {
                    settleDurableQuota(payload)
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Exception) {
                    metrics.requestSettlementFailed("quota")
                    quotaFailure = cause
                }
                var channelQuotaFailure: Exception? = null
                try {
                    settleDurableChannelQuota(payload)
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Exception) {
                    metrics.requestSettlementFailed("channel_quota")
                    channelQuotaFailure = cause
                }
                requestLogFailure?.let { throw it }
                quotaFailure?.let { throw it }
                channelQuotaFailure?.let { throw it }
            }
            "audit" -> {
                val audit = requireNotNull(payload.audit)
                adminAuditRepository.recordDurable(
                    audit.actor, audit.action, audit.method, audit.path, audit.statusCode,
                    audit.requestId, audit.sourceIp, audit.errorCode, audit.details, audit.createdAt, payload.id,
                )
            }
            "outcome" -> {
                val key = ChannelKeyRecord(
                    id = requireNotNull(payload.keyId), channelId = requireNotNull(payload.channelId), name = "",
                    credentialCiphertext = "", credentialNonce = "", credentialKeyVersion = 1,
                    state = ChannelKeyState.ACTIVE, createdAt = 0, updatedAt = 0,
                    stateVersion = payload.expectedStateVersion,
                )
                val signal = when (payload.signalType) {
                    "success" -> KeyAttemptSignal.Success
                    "ignored" -> KeyAttemptSignal.Ignored
                    "response" -> KeyAttemptSignal.UpstreamResponse(
                        requireNotNull(payload.httpStatus), payload.responseBody.orEmpty(), payload.upstreamCode,
                    )
                    "transport" -> KeyAttemptSignal.TransportFailure(payload.signalMessage.orEmpty())
                    else -> error("unknown durable key outcome")
                }
                val probeLease = payload.probeUntil?.let {
                    KeyProbeLease.restore(
                        requireNotNull(payload.probeChannelId), requireNotNull(payload.probeKeyId),
                        requireNotNull(payload.probeStateVersion), it,
                    )
                }
                // 普通结果不等待在途请求；只有最终需要停用密钥时才升级为写锁。
                // 写锁当前被长流占用时保留事件，下一轮非阻塞重试，避免持有全局回放锁等待。
                val reason = try {
                    keyAutoDisableRepository.recordOutcome(
                        key, signal, payload.requestId, allowDisable = false, probeLease = probeLease,
                        eventId = requireNotNull(payload.outcomeReceiptId), observedAt = payload.createdAt,
                    )
                } catch (_: KeyAutoDisablePendingException) {
                    keyAvailabilityGate.tryWithWriter(key.id) {
                        keyAutoDisableRepository.recordOutcome(
                            key, signal, payload.requestId, allowDisable = true, probeLease = probeLease,
                            eventId = requireNotNull(payload.outcomeReceiptId), observedAt = payload.createdAt,
                        )
                    } ?: throw DurableWriteDeferredException()
                }
                reason?.let { metrics.keyAutoDisabled(key.channelId, it) }
            }
            else -> error("unknown durable write kind")
        }
    }

    internal suspend fun appendDurableWrite(payload: DurableWritePayload, replayImmediately: Boolean = false) {
        try {
            durableWriteOutbox.append(payload)
        } catch (cause: IOException) {
            replayPendingWrites()
            if (durableWriteOutbox.isUnpersisted(payload.id)) throw cause
            return
        }
        if (replayImmediately) replayPendingWrites()
    }

    internal suspend fun persistAdminAudit(audit: DurableAdminAudit) {
        appendDurableWrite(DurableWritePayload(kind = "audit", audit = audit), replayImmediately = true)
    }

    internal suspend fun replayPendingWrites() {
        if (databaseFactory.ping()) durableWriteOutbox.replay(::replayDurableWrite)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        beginShutdown()
        runBlocking { upstreamModelSyncJob?.cancelAndJoin() }
        runBlocking { requestLogWriter.closeAndDrain(5_000) }
        runBlocking { cooldownStateWriter.closeAndDrain(1_000) }
        runBlocking { logRetentionJob.getAndSet(null)?.cancelAndJoin() }
        runBlocking { keyAutoRecoveryJob.getAndSet(null)?.cancelAndJoin() }
        runBlocking { notificationRuntime.closeAndDrain() }
        (notificationSender as? AutoCloseable)?.close()
        runBlocking { channelHealthIndexJob?.cancelAndJoin() }
        runBlocking { requestBodyCompressionService.stopAndJoin() }
        runBlocking {
            if (durableWriteOutbox.pendingCount() > 0) {
                withTimeoutOrNull(5_000) { replayPendingWrites() }
            }
            durableWriteOutbox.close()
        }
        scope.cancel()
        metrics.close()
        iqJudgeService.close()
        iqJudgeRegistry.close()
        accountEgressClients.values.forEach { runCatching { it.close() } }
        accountEgressClients.clear()
        httpClient.close()
        searchHttpClient.close()
        channelQuotaService.close()
        channelQuotaProviderRegistry.close()
        databaseFactory.close()
    }

    companion object {
        val gatewayJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.respondGatewayError(
    status: HttpStatusCode,
    code: String,
    message: String,
    type: String,
) {
    if (isGeminiRequestPath(request.path())) {
        respondText(
            GatewayApplication.gatewayJson.encodeToString(
                GeminiErrorEnvelope.serializer(), GatewayError(status, code, message, type).toGeminiEnvelope(),
            ), ContentType.Application.Json, status,
        )
        return
    }
    if (request.path() == "/v1/messages") {
        respondText(
            GatewayApplication.gatewayJson.encodeToString(
                AnthropicErrorEnvelope.serializer(),
                AnthropicErrorEnvelope(error = AnthropicErrorBody(anthropicErrorType(status, type), message)),
            ),
            ContentType.Application.Json,
            status,
        )
        return
    }
    respondText(
        GatewayApplication.gatewayJson.encodeToString(
            ErrorEnvelope.serializer(),
            ErrorEnvelope(ErrorBody(message, type, code)),
        ),
        ContentType.Application.Json,
        status,
    )
}
