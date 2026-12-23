package dev.soven.prismllm.api

import dev.soven.prismllm.requestlog.domain.requestOutcome

import dev.soven.prismllm.channel.domain.ChannelQuotaSettings
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.ChannelEgressProxy
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelQuotaCredentialSource

import dev.soven.prismllm.admin.domain.AdminAuditRecord
import dev.soven.prismllm.admin.domain.UpstreamModelSyncSettingsRecord
import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyUsage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.admin.domain.RedactionRequestRecord
import dev.soven.prismllm.admin.domain.RedactionStatsRecord
import dev.soven.prismllm.admin.domain.RedactionValueRecord
import dev.soven.prismllm.shared.redaction.REDACTION_CATEGORIES
import dev.soven.prismllm.shared.redaction.REDACTION_KINDS
import dev.soven.prismllm.shared.redaction.RedactionAction
import dev.soven.prismllm.shared.redaction.RedactionRule
import dev.soven.prismllm.shared.redaction.RedactionSettings
import dev.soven.prismllm.pricing.domain.ModelPriceRecord
import dev.soven.prismllm.pricing.domain.ModelPriceTier
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.pricing.domain.DefaultModelPriceRecord
import dev.soven.prismllm.channel.domain.ModelTestSettingsRecord
import dev.soven.prismllm.shared.domain.UpstreamCredential
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.channel.domain.UpstreamRequestSettingsRecord
import dev.soven.prismllm.channel.domain.UpstreamHeaderCatalogSnapshot
import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.admin.domain.IqTestRunRecord
import dev.soven.prismllm.admin.domain.FingerprintTestRunRecord
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.plugin.iq.IqJudgeInfo
import dev.soven.prismllm.plugin.iq.IqJudgePluginFailure
import dev.soven.prismllm.config.GatewayConfig
import dev.soven.prismllm.proxy.IqBenchmark
import dev.soven.prismllm.proxy.IqTestEvaluation
import dev.soven.prismllm.proxy.IqVerdict
import dev.soven.prismllm.proxy.analyzePelicanStructure
import dev.soven.prismllm.proxy.evaluateIqTest
import dev.soven.prismllm.proxy.evaluateLegacyCandy
import dev.soven.prismllm.proxy.ModelConnectivityTestResult
import dev.soven.prismllm.proxy.resolveTimeoutMs
import dev.soven.prismllm.proxy.fingerprint.FingerprintAnalysis
import dev.soven.prismllm.proxy.fingerprint.FingerprintSamplePayload
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.quota.domain.ClientKeyQuotaUsage
import dev.soven.prismllm.requestlog.domain.CleanupResult
import dev.soven.prismllm.requestlog.domain.RetentionPolicy
import dev.soven.prismllm.requestlog.domain.UsageGroup
import dev.soven.prismllm.requestlog.domain.UsageReport
import dev.soven.prismllm.requestlog.domain.UsageTotal
import dev.soven.prismllm.requestlog.domain.UsageTrendPoint
import dev.soven.prismllm.channel.domain.key.KeyAutoDisableSettingsRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.domain.key.KeyDisablePolicy
import dev.soven.prismllm.channel.domain.key.KeyDisableRule
import dev.soven.prismllm.spi.iq.IqJudgeResult
import dev.soven.prismllm.spi.iq.IqJudgeVerdict
import dev.soven.prismllm.spi.iq.IqStructureCheck
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 管理面登录请求。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class LoginRequest(val username: String, val password: String)

/**
 * 当前管理员信息。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class MeResponse(
    val username: String,
    val avatarDataUrl: String? = null,
)

/**
 * 管理员头像更新请求。空值表示恢复默认首字母头像。
 */
@Serializable
data class AvatarRequest(val avatarDataUrl: String? = null)

/**
 * 管理员修改密码请求。
 */
@Serializable
data class ChangePasswordRequest(
    val currentPassword: String,
    val newPassword: String,
)

/**
 * 渠道写请求。credential 为空时表示保持原凭据。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class ChannelModelMappingRequest(
    val upstreamModel: String,
    val canonicalModelId: String? = null,
    val mappingSource: String? = null,
    /** 省略或 null：创建时继承、更新时保留原覆盖；空数组恢复继承；非空数组为覆盖。 */
    val protocols: List<String>? = null,
)

/**
 * 渠道密钥写请求。id 为空表示新建；credential 为空表示保持原凭据。
 */
@Serializable
data class ChannelKeyRateLimitRequest(
    val enabled: Boolean? = null,
    val requestsPerMinute: Int? = null,
    val maxConcurrentRequests: Int? = null,
    val dailyRequestLimit: Long? = null,
    val dailyTokenLimit: Long? = null,
    val dailyUsdLimit: String? = null,
    val dailyResetTimezone: String? = null,
    val dailyResetTime: String? = null,
)

/**
 * 渠道密钥写请求。id 为空表示新建；credential 为空表示保持原凭据。
 *
 * state 只接受 ACTIVE 与 MANUAL_DISABLED：自动停用状态只能由系统写入，
 * 客户端通过显式提交 ACTIVE 执行人工恢复；省略时保持已有状态。
 */
@Serializable
data class ChannelKeyRequest(
    val id: String? = null,
    val name: String,
    val credential: String? = null,
    val state: ChannelKeyState? = null,
    val models: List<String> = emptyList(),
    val rateLimit: ChannelKeyRateLimitRequest? = null,
    val stateVersion: Long? = null,
    val configVersion: Long? = null,
    val egressProxyId: String? = null,
    val clearEgressProxy: Boolean = false,
    val quota: ChannelQuotaSettingsRequest? = null,
    val autoSyncModels: Boolean? = null,
)

@Serializable
data class ChannelRequest(
    val name: String,
    val baseUrl: String,
    val credential: String? = null,
    val authType: String? = null,
    val protocols: List<String>? = null,
    val enabled: Boolean = true,
    val models: List<String>? = null,
    val modelMappings: List<ChannelModelMappingRequest>? = null,
    val keys: List<ChannelKeyRequest>? = null,
    val requestOverrides: UpstreamRequestOverrides? = null,
    /** Optional protocol-specific overrides; omitted entries inherit authType. */
    val protocolAuthTypes: Map<String, String>? = null,
    /** Optional protocol-specific base URLs; omitted entries inherit baseUrl. */
    val protocolBaseUrls: Map<String, String>? = null,
    val quota: ChannelQuotaSettingsRequest? = null,
    val egressProxies: List<ChannelEgressProxyRequest>? = null,
    val expectedModelMappingRevision: Long? = null,
)

@Serializable
data class ChannelEgressProxyRequest(
    val id: String = "",
    val name: String,
    val url: String,
    val username: String? = null,
    val password: String? = null,
    val clearAuthentication: Boolean = false,
    val expectedRevision: Long? = null,
) {
    override fun toString(): String = "ChannelEgressProxyRequest(id=$id, authentication=[REDACTED])"
}

@Serializable
data class ChannelEgressProxyResponse(
    val id: String,
    val name: String,
    val url: String,
    val username: String? = null,
    val passwordSet: Boolean = false,
    val revision: Long = 0,
    val bindings: List<EgressProxyBindingResponse> = emptyList(),
)

@Serializable
data class EgressProxyBindingResponse(val channelId: String, val channelName: String, val keyId: String, val keyName: String, val state: String)

fun ChannelEgressProxy.toResponse() = ChannelEgressProxyResponse(id, name, url, authentication?.username, authentication != null, revision)

/** 写入凭据后只返回 credentialSet；省略或留空保留，clearCredential 显式清除。 */
@Serializable
data class ChannelQuotaSettingsRequest(
    val providerId: String = "",
    val config: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    val credentialSource: ChannelQuotaCredentialSource = ChannelQuotaCredentialSource.CHANNEL_KEY,
    val credential: String? = null,
    val clearCredential: Boolean = false,
) {
    fun toSettings() = ChannelQuotaSettings(providerId, config, credentialSource)
    override fun toString() = "ChannelQuotaSettingsRequest(providerId=$providerId, credential=[REDACTED])"
}

@Serializable
data class ChannelQuotaSettingsResponse(
    val providerId: String = "",
    val config: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    val credentialSource: ChannelQuotaCredentialSource = ChannelQuotaCredentialSource.CHANNEL_KEY,
    val credentialSet: Boolean = false,
)

/**
 * 渠道读响应。永不回显上游凭据。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class ChannelResponse(
    val id: String,
    val name: String,
    val baseUrl: String,
    val authType: String,
    val protocols: List<String>,
    val enabled: Boolean,
    val credentialSet: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val models: List<String>,
    val modelMappings: List<ChannelModelMappingResponse>,
    val keys: List<ChannelKeyResponse> = emptyList(),
    val egressProxies: List<ChannelEgressProxyResponse> = emptyList(),
    val modelMappingRevision: Long = 0,
    val requestOverrides: UpstreamRequestOverrides = UpstreamRequestOverrides(),
    val protocolAuthTypes: Map<String, String> = emptyMap(),
    val protocolBaseUrls: Map<String, String> = emptyMap(),
    val quota: ChannelQuotaSettingsResponse = ChannelQuotaSettingsResponse(),
    val provider: String? = null,
    /** 是否配置了渠道级密钥自动禁用策略；false 表示继承全局设置。 */
    val keyDisablePolicySet: Boolean = false,
    /** inherit、custom 或 disabled，供渠道列表直接展示。 */
    val keyDisableMode: String = "inherit",
)

@Serializable
data class ChannelKeyRateLimitResponse(
    val enabled: Boolean = false,
    val requestsPerMinute: Int? = null,
    val maxConcurrentRequests: Int? = null,
    val dailyRequestLimit: Long? = null,
    val dailyTokenLimit: Long? = null,
    val dailyUsdLimit: String? = null,
    val dailyResetTimezone: String = "UTC",
    val dailyResetTime: String = "00:00",
)

fun ChannelKeyRateLimitPolicy.toResponse() = ChannelKeyRateLimitResponse(
    enabled = enabled,
    requestsPerMinute = requestsPerMinute,
    maxConcurrentRequests = maxConcurrentRequests,
    dailyRequestLimit = dailyRequestLimit,
    dailyTokenLimit = dailyTokenLimit,
    dailyUsdLimit = dailyUsdLimit?.stripTrailingZeros()?.toPlainString(),
    dailyResetTimezone = resetSchedule.timezoneId,
    dailyResetTime = resetSchedule.timeText,
)

@Serializable
data class ChannelKeyDailyUsageResponse(
    val requests: Long = 0,
    val tokens: Long = 0,
    val usdCost: String = "0",
)

fun ChannelKeyDailyUsage.toResponse() = ChannelKeyDailyUsageResponse(
    requests = requests,
    tokens = tokens,
    usdCost = usdCost.stripTrailingZeros().toPlainString(),
)

@Serializable
data class ChannelKeyResponse(
    val id: String,
    val name: String,
    val egressProxyId: String? = null,
    val state: ChannelKeyState,
    val credentialSet: Boolean,
    val models: List<String>,
    val rateLimit: ChannelKeyRateLimitResponse = ChannelKeyRateLimitResponse(),
    val dailyUsage: ChannelKeyDailyUsageResponse = ChannelKeyDailyUsageResponse(),
    val stateVersion: Long = 0,
    val configVersion: Long = 0,
    val autoDisableUntil: Long? = null,
    /** 临时停用到期后的探测租约；未到期时这条密钥仍不参与路由，管理台据此与后端口径对齐。 */
    val probeUntil: Long? = null,
    val autoDisableReason: String? = null,
    val quota: ChannelQuotaSettingsResponse? = null,
    val autoSyncModels: Boolean = false,
    val modelsSyncedAt: Long? = null,
)

fun ChannelKeyRecord.toResponse(
    dailyUsage: ChannelKeyDailyUsageResponse = ChannelKeyDailyUsageResponse(),
) = ChannelKeyResponse(
    id = id,
    name = name,
    egressProxyId = egressProxyId,
    state = state,
    credentialSet = credentialSet,
    models = models,
    rateLimit = rateLimit.toResponse(),
    dailyUsage = dailyUsage,
    stateVersion = stateVersion,
    configVersion = configVersion,
    autoDisableUntil = autoDisableUntil,
    probeUntil = probeUntil,
    autoDisableReason = autoDisableReason,
    autoSyncModels = autoSyncModels,
    modelsSyncedAt = modelsSyncedAt,
    quota = quota?.let { ChannelQuotaSettingsResponse(it.providerId, it.config, it.credentialSource, quotaCredential != null) },
)

/**
 * 自动禁用设置。新客户端提交 rules；旧客户端仍可提交四个标量字段，
 * 后端会把它们翻译成两条兼容规则。
 */
@Serializable
data class KeyAutoDisableSettingsRequest(
    val enabled: Boolean,
    val rules: List<KeyDisableRule>? = null,
    val authFailureThreshold: Int? = null,
    val failureThreshold: Int? = null,
    val failureWindowMinutes: Int? = null,
)

@Serializable
data class KeyAutoDisableSettingsResponse(
    val enabled: Boolean,
    val rules: List<KeyDisableRule>,
    val revision: Long,
    val updatedAt: Long,
    // 旧管理台读取的兼容字段；实际判定只使用 rules。
    val authFailureThreshold: Int,
    val failureThreshold: Int,
    val failureWindowMinutes: Int,
)

fun KeyAutoDisableSettingsRecord.toResponse() = KeyAutoDisableSettingsResponse(
    enabled = policy.enabled,
    rules = policy.rules,
    revision = revision,
    updatedAt = updatedAt,
    authFailureThreshold = policy.rules.firstOrNull {
        it.id != "insufficient_balance" && 401 in it.statusCodes && it.streak
    }?.threshold ?: 3,
    failureThreshold = policy.rules.firstOrNull { it.includeTransportFailures }?.threshold
        ?: policy.rules.firstOrNull { !it.streak }?.threshold ?: 5,
    failureWindowMinutes = policy.rules.firstOrNull { it.includeTransportFailures }?.windowMinutes
        ?: policy.rules.firstOrNull { !it.streak }?.windowMinutes ?: 5,
)

/**
 * 渠道覆盖的自动禁用策略。`override` 为 null 表示继承全局设置；
 * [effective] 是解析后的实际生效策略（自定义模式已把全局规则拼在后面），
 * [globalPolicy] 是当前全局设置，管理台用它展示「未命中时回落到哪些规则」。
 */
@Serializable
data class ChannelKeyDisablePolicyResponse(
    val channelId: String,
    /** inherit、custom 或 disabled。 */
    val mode: String,
    val override: KeyDisablePolicy? = null,
    val globalPolicy: KeyDisablePolicy,
    val effective: KeyDisablePolicy,
)

/** `override` 为 null 时恢复继承全局设置；[KeyDisablePolicy] 自带校验，非法规则在保存时失败。 */
@Serializable
data class ChannelKeyDisablePolicyRequest(val override: KeyDisablePolicy? = null)

/** 手动解除冷却的范围：channel 清整个渠道，key 清密钥及其候选，candidate 只清单个候选。 */
@Serializable
data class ClearCooldownRequest(
    val scope: String,
    val keyId: String? = null,
    val upstreamModel: String? = null,
)

@Serializable
data class ChannelModelMappingResponse(
    val upstreamModel: String,
    val canonicalModelId: String? = null,
    val mappingSource: String? = null,
    val protocols: List<String>? = null,
)

fun ChannelRecord.toResponse(
    dailyUsage: Map<String, ChannelKeyDailyUsage> = emptyMap(),
) = ChannelResponse(
    id = id,
    name = name,
    baseUrl = baseUrl,
    authType = authType,
    protocolAuthTypes = protocolAuthTypes,
    protocolBaseUrls = protocolBaseUrls,
    protocols = protocols.map { it.value },
    enabled = enabled,
    credentialSet = keys.any { it.credentialSet },
    createdAt = createdAt,
    updatedAt = updatedAt,
    models = models,
    modelMappings = modelMappings.map {
        ChannelModelMappingResponse(
            upstreamModel = it.upstreamModel,
            canonicalModelId = it.canonicalModelId,
            mappingSource = it.mappingSource,
            protocols = it.protocols?.map { protocol -> protocol.value },
        )
    },
    keys = keys.map { key ->
        key.toResponse(dailyUsage[key.id]?.toResponse() ?: ChannelKeyDailyUsageResponse())
    },
    egressProxies = egressProxies.map { it.toResponse() },
    modelMappingRevision = modelMappingRevision,
    requestOverrides = requestOverrides,
    quota = ChannelQuotaSettingsResponse(quota.providerId, quota.config, quota.credentialSource, quotaCredential != null),
    keyDisablePolicySet = keyDisablePolicySet,
    keyDisableMode = keyDisableMode.value,
)

@Serializable
data class QuotaProviderResponse(val id: String, val displayName: String, val apiVersion: Int)

@Serializable
data class UpstreamRequestSettingsRequest(val overrides: UpstreamRequestOverrides)

@Serializable
data class HeaderProfilePinRequest(val version: String)

@Serializable
data class UpstreamHeaderCatalogResponse(
    val revision: String,
    val checkedAt: Long,
    val successAt: Long?,
    val lastError: String?,
    val refreshing: Boolean,
    val autoRefreshEnabled: Boolean,
    val refreshIntervalMs: Long,
    val profiles: List<UpstreamHeaderProfile>,
    val history: Map<String, List<UpstreamHeaderProfile>>,
    val pins: Map<String, String>,
)

@Serializable
data class UpstreamRequestSettingsResponse(
    val overrides: UpstreamRequestOverrides,
    val profiles: List<UpstreamHeaderProfile>,
    val updatedAt: Long,
    val headerCatalog: UpstreamHeaderCatalogResponse,
)

fun UpstreamHeaderCatalogSnapshot.toResponse() = UpstreamHeaderCatalogResponse(
    revision = revision,
    checkedAt = checkedAt,
    successAt = successAt,
    lastError = lastError,
    refreshing = refreshing,
    autoRefreshEnabled = autoRefreshEnabled,
    refreshIntervalMs = refreshIntervalMs,
    profiles = profiles,
    history = history,
    pins = pins,
)

fun UpstreamRequestSettingsRecord.toResponse(catalog: UpstreamHeaderCatalogSnapshot) = UpstreamRequestSettingsResponse(
    overrides = overrides,
    profiles = catalog.profiles,
    updatedAt = updatedAt,
    headerCatalog = catalog.toResponse(),
)

/**
 * 调用方密钥写请求。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class ClientKeyRequest(
    val name: String,
    val enabled: Boolean = true,
    val expiresAt: Long? = null,
    val configVersion: Long? = null,
    val dailyTokenLimit: Long? = null,
    val dailyUsdLimit: String? = null,
    val dailyRequestLimit: Long? = null,
    val dailyResetTimezone: String? = null,
    val dailyResetTime: String? = null,
    val maxConcurrentRequests: Int? = null,
    val requestsPerMinute: Int? = null,
    val accessPolicy: ClientKeyAccessPolicyDto? = null,
    val ipPolicy: ClientKeyIpPolicyDto? = null,
)

/**
 * 调用方密钥读响应。只包含展示前缀。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class ClientKeyResponse(
    val id: String,
    val name: String,
    val keyPrefix: String,
    val enabled: Boolean,
    val expiresAt: Long?,
    val dailyTokenLimit: Long?,
    val dailyUsdLimit: String?,
    val dailyRequestLimit: Long?,
    val dailyResetTimezone: String,
    val dailyResetTime: String,
    val maxConcurrentRequests: Int?,
    val requestsPerMinute: Int?,
    val quotaUsage: ClientKeyQuotaUsageResponse,
    val createdAt: Long,
    val rotatedAt: Long?,
    val revokedAt: Long?,
    val accessPolicy: ClientKeyAccessPolicyDto,
    val ipPolicy: ClientKeyIpPolicyDto,
    val configVersion: Long,
)

/** 映射调用方密钥的完整管理读响应，尚未加载额度时使用默认用量。 */
fun ClientKeyRecord.toResponse() = ClientKeyResponse(
    id = id,
    name = name,
    keyPrefix = keyPrefix,
    enabled = enabled,
    expiresAt = expiresAt,
    dailyTokenLimit = quotas.dailyTokens,
    dailyUsdLimit = quotas.dailyUsdLimit?.stripTrailingZeros()?.toPlainString(),
    dailyRequestLimit = quotas.dailyRequestLimit,
    dailyResetTimezone = quotas.resetSchedule.timezoneId,
    dailyResetTime = quotas.resetSchedule.timeText,
    maxConcurrentRequests = quotas.maxConcurrentRequests,
    requestsPerMinute = quotas.requestsPerMinute,
    quotaUsage = ClientKeyQuotaUsageResponse(),
    createdAt = createdAt,
    rotatedAt = rotatedAt,
    revokedAt = revokedAt,
    accessPolicy = accessPolicy.toDto(),
    ipPolicy = ipPolicy.toDto(),
    configVersion = configVersion,
)

/** 映射调用方密钥的完整管理读响应及已加载的额度用量。 */
fun ClientKeyRecord.toResponse(usage: ClientKeyQuotaUsageResponse) = ClientKeyResponse(
    id = id,
    name = name,
    keyPrefix = keyPrefix,
    enabled = enabled,
    expiresAt = expiresAt,
    dailyTokenLimit = quotas.dailyTokens,
    dailyUsdLimit = quotas.dailyUsdLimit?.stripTrailingZeros()?.toPlainString(),
    dailyRequestLimit = quotas.dailyRequestLimit,
    dailyResetTimezone = quotas.resetSchedule.timezoneId,
    dailyResetTime = quotas.resetSchedule.timeText,
    maxConcurrentRequests = quotas.maxConcurrentRequests,
    requestsPerMinute = quotas.requestsPerMinute,
    quotaUsage = usage,
    createdAt = createdAt,
    rotatedAt = rotatedAt,
    revokedAt = revokedAt,
    accessPolicy = accessPolicy.toDto(),
    ipPolicy = ipPolicy.toDto(),
    configVersion = configVersion,
)

fun quotaUsageResponse(usage: ClientKeyQuotaUsage) = ClientKeyQuotaUsageResponse(
    dailyTokens = usage.dailyTokens,
    dailyUsdCost = usage.dailyUsdCost.stripTrailingZeros().toPlainString(),
    dailyRequests = usage.dailyRequests,
    concurrentRequests = usage.concurrentRequests,
    currentMinuteRequests = usage.currentMinuteRequests,
)

@Serializable
data class ClientKeyQuotaUsageResponse(
    val dailyTokens: Long = 0,
    val dailyUsdCost: String = "0",
    val dailyRequests: Long = 0,
    val concurrentRequests: Int = 0,
    val currentMinuteRequests: Int = 0,
)

/**
 * 管理面实时占用快照。计数只在当前实例内存中，进程重启或换实例后归零。
 *
 * @author 文杰
 * @since 2026-11-06
 */
@Serializable
data class OccupancyResponse(
    val sampledAt: Long,
    val channels: List<ChannelOccupancyResponse> = emptyList(),
    val clientKeys: List<ClientKeyOccupancyResponse> = emptyList(),
)

@Serializable
data class ChannelOccupancyResponse(
    val channelId: String,
    val concurrentRequests: Int,
    val keys: List<ChannelKeyOccupancyResponse> = emptyList(),
)

@Serializable
data class ChannelKeyOccupancyResponse(
    val keyId: String,
    val concurrentRequests: Int,
    val models: List<ChannelModelOccupancyResponse> = emptyList(),
)

@Serializable
data class ChannelModelOccupancyResponse(
    val upstreamModel: String,
    val concurrentRequests: Int,
)

@Serializable
data class ClientKeyOccupancyResponse(
    val clientKeyId: String,
    val concurrentRequests: Int,
)

@Serializable
data class UsageReportResponse(
    val from: Long,
    val to: Long,
    val granularity: String,
    val total: UsageTotalResponse,
    val trend: List<UsageTrendResponse>,
    val byClientKey: List<UsageGroupResponse>,
    val byChannel: List<UsageGroupResponse>,
    val byModel: List<UsageGroupResponse>,
    val byChannelKey: List<UsageGroupResponse>,
    val byProtocol: List<UsageGroupResponse>,
    val byErrorCode: List<UsageGroupResponse>,
)

@Serializable
data class UsageTotalResponse(
    val requests: Long,
    val errors: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cachedTokens: Long,
    val cachedWriteTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val activeClientKeys: Long,
    val failovers: Long,
    val avgFirstTokenMs: Long? = null,
    val avgTotalMs: Long? = null,
    /** 费用合计（USD）；没有任何可计费请求时为 null。 */
    val costUsd: String? = null,
    val successfulLatencySamples: Long = 0,
    val p50TotalMs: Double? = null,
    val p90TotalMs: Double? = null,
    val p99TotalMs: Double? = null,
)

@Serializable
data class UsageGroupResponse(
    val id: String,
    val name: String? = null,
    val requests: Long,
    val errors: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cachedTokens: Long,
    val cachedWriteTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val failovers: Long,
    val avgFirstTokenMs: Long? = null,
    val avgTotalMs: Long? = null,
    val costUsd: String? = null,
)

@Serializable
data class UsageTrendResponse(
    val bucketStart: Long,
    val requests: Long,
    val errors: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cachedTokens: Long,
    val cachedWriteTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val costUsd: String? = null,
)

@Serializable
data class RetentionPolicyResponse(
    val retentionDays: Int,
    val batchSize: Int,
    val cleanupEnabled: Boolean,
    val requestBodyLoggingEnabled: Boolean = false,
    val requestBodyLogLimitKiB: Int = 64,
    val cleanupIntervalMs: Long,
    val cutoff: Long,
)

@Serializable
data class UpdateRetentionPolicyRequest(
    val cleanupEnabled: Boolean,
    val requestBodyLoggingEnabled: Boolean? = null,
    val requestBodyLogLimitKiB: Int? = null,
)

@Serializable
data class CleanupResultResponse(val deleted: Long, val cutoff: Long)

@Serializable
data class RequestBodyCompressionStatusResponse(
    val state: String,
    val mode: String? = null,
    val cursorLogId: Long,
    val scannedRows: Long,
    val processedRows: Long,
    val failedRows: Long,
    val bytesBefore: Long,
    val bytesAfter: Long,
    val lastVerifiedAt: Long? = null,
    val lastVerifiedRows: Long? = null,
    val remainingRows: Long,
    val error: String? = null,
    val updatedAt: Long,
    val completedAt: Long? = null,
)

internal fun RequestBodyCompressionStatus.toResponse() = RequestBodyCompressionStatusResponse(
    state = state,
    mode = mode,
    cursorLogId = cursorLogId,
    scannedRows = scannedRows,
    processedRows = processedRows,
    failedRows = failedRows,
    bytesBefore = bytesBefore,
    bytesAfter = bytesAfter,
    lastVerifiedAt = lastVerifiedAt,
    lastVerifiedRows = lastVerifiedRows,
    remainingRows = remainingRows,
    error = error,
    updatedAt = updatedAt,
    completedAt = completedAt,
)

fun UsageReport.toResponse() = UsageReportResponse(
    from = from,
    to = to,
    granularity = granularity,
    total = total.toResponse(),
    trend = trend.map { it.toResponse() },
    byClientKey = byClientKey.map { it.toResponse() },
    byChannel = byChannel.map { it.toResponse() },
    byModel = byModel.map { it.toResponse() },
    byChannelKey = byChannelKey.map { it.toResponse() },
    byProtocol = byProtocol.map { it.toResponse() },
    byErrorCode = byErrorCode.map { it.toResponse() },
)

fun UsageTotal.toResponse() = UsageTotalResponse(
    requests = requests,
    errors = errors,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    cachedTokens = cachedTokens,
    cachedWriteTokens = cachedWriteTokens,
    reasoningTokens = reasoningTokens,
    totalTokens = totalTokens,
    activeClientKeys = activeClientKeys,
    failovers = failovers,
    avgFirstTokenMs = avgFirstTokenMs,
    avgTotalMs = avgTotalMs,
    costUsd = costUsd?.stripTrailingZeros()?.toPlainString(),
    successfulLatencySamples = successfulLatencySamples,
    p50TotalMs = p50TotalMs,
    p90TotalMs = p90TotalMs,
    p99TotalMs = p99TotalMs,
)

fun UsageGroup.toResponse() = UsageGroupResponse(
    id = id,
    name = name,
    requests = requests,
    errors = errors,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    cachedTokens = cachedTokens,
    cachedWriteTokens = cachedWriteTokens,
    reasoningTokens = reasoningTokens,
    totalTokens = totalTokens,
    failovers = failovers,
    avgFirstTokenMs = avgFirstTokenMs,
    avgTotalMs = avgTotalMs,
    costUsd = costUsd?.stripTrailingZeros()?.toPlainString(),
)

fun UsageTrendPoint.toResponse() = UsageTrendResponse(
    bucketStart = bucketStart,
    requests = requests,
    errors = errors,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    cachedTokens = cachedTokens,
    cachedWriteTokens = cachedWriteTokens,
    reasoningTokens = reasoningTokens,
    totalTokens = totalTokens,
    costUsd = costUsd?.stripTrailingZeros()?.toPlainString(),
)

fun RetentionPolicy.toResponse(
    now: Long,
    requestBodyLoggingEnabled: Boolean = false,
    requestBodyLogLimitKiB: Int = 64,
) = RetentionPolicyResponse(
    retentionDays = retentionDays,
    batchSize = batchSize,
    cleanupEnabled = cleanupEnabled,
    requestBodyLoggingEnabled = requestBodyLoggingEnabled,
    requestBodyLogLimitKiB = requestBodyLogLimitKiB,
    cleanupIntervalMs = cleanupIntervalMs,
    cutoff = now - retentionDays * 86_400_000L,
)

fun CleanupResult.toResponse() = CleanupResultResponse(deleted, cutoff)

/**
 * 新建或轮换调用方密钥响应。key 只在本次响应返回一次。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class ClientKeyCreatedResponse(
    val id: String,
    val name: String,
    val key: String,
    val keyPrefix: String,
    val enabled: Boolean,
    val expiresAt: Long?,
    val dailyTokenLimit: Long?,
    val dailyUsdLimit: String?,
    val dailyRequestLimit: Long?,
    val dailyResetTimezone: String,
    val dailyResetTime: String,
    val maxConcurrentRequests: Int?,
    val requestsPerMinute: Int?,
    val createdAt: Long,
    val rotatedAt: Long?,
    val revokedAt: Long?,
    val accessPolicy: ClientKeyAccessPolicyDto,
    val ipPolicy: ClientKeyIpPolicyDto,
    val configVersion: Long,
)

/** 创建或轮换时一次性回显凭据与完整访问范围。 */
fun ClientKeyRecord.toCreatedResponse(rawKey: String) = ClientKeyCreatedResponse(
    id = id,
    name = name,
    key = rawKey,
    keyPrefix = keyPrefix,
    enabled = enabled,
    expiresAt = expiresAt,
    dailyTokenLimit = quotas.dailyTokens,
    dailyUsdLimit = quotas.dailyUsdLimit?.stripTrailingZeros()?.toPlainString(),
    dailyRequestLimit = quotas.dailyRequestLimit,
    dailyResetTimezone = quotas.resetSchedule.timezoneId,
    dailyResetTime = quotas.resetSchedule.timeText,
    maxConcurrentRequests = quotas.maxConcurrentRequests,
    requestsPerMinute = quotas.requestsPerMinute,
    createdAt = createdAt,
    rotatedAt = rotatedAt,
    revokedAt = revokedAt,
    accessPolicy = accessPolicy.toDto(),
    ipPolicy = ipPolicy.toDto(),
    configVersion = configVersion,
)

/**
 * 管理面写操作审计读响应。
 */
@Serializable
data class AdminAuditLogResponse(
    val id: Long,
    val actor: String?,
    val action: String,
    val method: String,
    val path: String,
    val statusCode: Int,
    val result: String,
    val requestId: String,
    val sourceIp: String?,
    val errorCode: String?,
    val createdAt: Long,
    val details: JsonObject? = null,
)

fun AdminAuditRecord.toResponse() = AdminAuditLogResponse(
    id = id,
    actor = actor,
    action = action,
    method = method,
    path = path,
    statusCode = statusCode,
    result = result,
    requestId = requestId,
    sourceIp = sourceIp,
    errorCode = errorCode,
    createdAt = createdAt,
    details = details,
)

/**
 * 模型计费单价写请求。价格单位是每百万 token，使用字符串避免浮点误差。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ModelPriceRequest(
    val channelId: String,
    val upstreamModel: String,
    val currency: String = "USD",
    val inputPricePerMillion: String? = null,
    val outputPricePerMillion: String? = null,
    val cachedInputPricePerMillion: String? = null,
    val cachedInputWritePricePerMillion: String? = null,
    val pricingMode: String = PricingMode.TOKEN.value,
    val perRequestPrice: String? = null,
    val priceTiers: List<ModelPriceTierRequest> = emptyList(),
)

@Serializable
data class ModelPriceTierRequest(
    val upToTokens: Long? = null,
    val inputPricePerMillion: String,
    val outputPricePerMillion: String,
    val cachedInputPricePerMillion: String? = null,
    val cachedInputWritePricePerMillion: String? = null,
)

@Serializable
data class ModelPriceTierResponse(
    val upToTokens: Long?,
    val inputPricePerMillion: String,
    val outputPricePerMillion: String,
    val cachedInputPricePerMillion: String? = null,
    val cachedInputWritePricePerMillion: String? = null,
)

/**
 * 模型计费单价读响应。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ModelPriceResponse(
    val id: String,
    val channelId: String,
    val channelName: String,
    val upstreamModel: String,
    val currency: String,
    val inputPricePerMillion: String,
    val outputPricePerMillion: String,
    val cachedInputPricePerMillion: String?,
    val cachedInputWritePricePerMillion: String? = null,
    val pricingMode: String = PricingMode.TOKEN.value,
    val perRequestPrice: String? = null,
    val priceTiers: List<ModelPriceTierResponse> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
)

fun ModelPriceRecord.toResponse() = ModelPriceResponse(
    id = id,
    channelId = channelId,
    channelName = channelName,
    upstreamModel = upstreamModel,
    currency = currency,
    inputPricePerMillion = inputPricePerMillion.toPlainString(),
    outputPricePerMillion = outputPricePerMillion.toPlainString(),
    cachedInputPricePerMillion = cachedInputPricePerMillion?.toPlainString(),
    cachedInputWritePricePerMillion = cachedInputWritePricePerMillion?.toPlainString(),
    pricingMode = pricingMode.value,
    perRequestPrice = perRequestPrice?.toPlainString(),
    priceTiers = priceTiers.map { it.toResponse() },
    createdAt = createdAt,
    updatedAt = updatedAt,
)

/**
 * 模型默认单价写请求。价格单位是每百万 token，使用字符串避免浮点误差。
 */
@Serializable
data class ModelDefaultPriceRequest(
    val modelId: String,
    val currency: String = "USD",
    val inputPricePerMillion: String? = null,
    val outputPricePerMillion: String? = null,
    val cachedInputPricePerMillion: String? = null,
    val cachedInputWritePricePerMillion: String? = null,
    val pricingMode: String = PricingMode.TOKEN.value,
    val perRequestPrice: String? = null,
    val priceTiers: List<ModelPriceTierRequest> = emptyList(),
)
/**
 * 模型默认单价读响应。
 */
@Serializable
data class ModelDefaultPriceResponse(
    val id: String,
    val modelId: String,
    val currency: String,
    val inputPricePerMillion: String,
    val outputPricePerMillion: String,
    val cachedInputPricePerMillion: String?,
    val cachedInputWritePricePerMillion: String? = null,
    val pricingMode: String = PricingMode.TOKEN.value,
    val perRequestPrice: String? = null,
    val priceTiers: List<ModelPriceTierResponse> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
)

fun DefaultModelPriceRecord.toResponse() = ModelDefaultPriceResponse(
    id = id,
    modelId = modelId,
    currency = currency,
    inputPricePerMillion = inputPricePerMillion.toPlainString(),
    outputPricePerMillion = outputPricePerMillion.toPlainString(),
    cachedInputPricePerMillion = cachedInputPricePerMillion?.toPlainString(),
    cachedInputWritePricePerMillion = cachedInputWritePricePerMillion?.toPlainString(),
    pricingMode = pricingMode.value,
    perRequestPrice = perRequestPrice?.toPlainString(),
    priceTiers = priceTiers.map { it.toResponse() },
    createdAt = createdAt,
    updatedAt = updatedAt,
)

/**
 * 同一渠道内多个上游模型批量套用单价。
 */
@Serializable
data class ModelPriceBatchRequest(
    val channelId: String,
    val upstreamModels: List<String>,
    val currency: String = "USD",
    val inputPricePerMillion: String? = null,
    val outputPricePerMillion: String? = null,
    val cachedInputPricePerMillion: String? = null,
    val cachedInputWritePricePerMillion: String? = null,
    val pricingMode: String = PricingMode.TOKEN.value,
    val perRequestPrice: String? = null,
    val priceTiers: List<ModelPriceTierRequest> = emptyList(),
)

private fun ModelPriceTier.toResponse() = ModelPriceTierResponse(
    upToTokens = upToTokens,
    inputPricePerMillion = inputPricePerMillion.toPlainString(),
    outputPricePerMillion = outputPricePerMillion.toPlainString(),
    cachedInputPricePerMillion = cachedInputPricePerMillion?.toPlainString(),
    cachedInputWritePricePerMillion = cachedInputWritePricePerMillion?.toPlainString(),
)

/**
 * 模型参考单价响应。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ModelPriceReferenceResponse(
    val model: String,
    val matchedModel: String,
    val currency: String,
    val inputPricePerMillion: String,
    val outputPricePerMillion: String,
    val cachedInputPricePerMillion: String? = null,
    val provider: String? = null,
    val source: String,
)

/**
 * 请求日志读响应。
 *
 * @author 文杰
 * @since 2026-10-21
 */
@Serializable
data class RequestLogResponse(
    val id: Long,
    val requestId: String,
    val traceId: String?,
    val clientKeyId: String?,
    val clientKeyName: String?,
    val clientIp: String? = null,
    val clientUserAgent: String? = null,
    val alias: String,
    val channelId: String?,
    val channelName: String?,
    val channelKeyId: String? = null,
    val channelKeyName: String? = null,
    val upstreamModel: String?,
    val protocol: String,
    val upstreamProtocol: String? = null,
    val stream: Boolean?,
    val statusCode: Int,
    val firstTokenMs: Long?,
    val totalMs: Long,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cachedTokens: Long?,
    val cachedWriteTokens: Long? = null,
    val reasoningTokens: Long?,
    val reasoningEffort: String?,
    val totalTokens: Long?,
    val usageKnown: Boolean,
    val costAmount: String?,
    val costCurrency: String?,
    val inputPricePerMillion: String?,
    val outputPricePerMillion: String?,
    val cachedInputPricePerMillion: String?,
    val cachedInputWritePricePerMillion: String? = null,
    val pricingMode: String = PricingMode.TOKEN.value,
    val perRequestPrice: String? = null,
    val priceTiers: List<ModelPriceTierResponse> = emptyList(),
    val errorCode: String?,
    val failureStage: String?,
    val errorMessage: String?,
    val upstreamErrorCode: String?,
    val upstreamErrorBody: String?,
    val createdAt: Long,
    val upstreamAttempts: Int?,
    val attempts: List<UpstreamAttemptResponse> = emptyList(),
    val outcome: String = "other",
    val requestBodySizeBytes: Long? = null,
    val requestBodySizeExact: Boolean = true,
    val requestBodyCaptured: Boolean = false,
    val requestBodyTruncated: Boolean = false,
    val redactionComparisonAvailable: Boolean = false,
)

@Serializable
data class RequestLogBodyResponse(val body: String)

@Serializable
data class RedactionBodyComparisonResponse(
    val before: String,
    val after: String,
    val expiresAt: Long,
)

/** 单次上游尝试或路由跳过的日志明细。 */
@Serializable
data class UpstreamAttemptResponse(
    val index: Int,
    val channelId: String? = null,
    val channelName: String? = null,
    val channelKeyId: String? = null,
    val channelKeyName: String? = null,
    val upstreamModel: String? = null,
    val upstreamReportedModel: String? = null,
    val upstreamProtocol: String? = null,
    val statusCode: Int? = null,
    val upstreamErrorStatusCode: Int? = null,
    val errorCode: String? = null,
    val upstreamErrorCode: String? = null,
    val errorMessage: String? = null,
    val elapsedMs: Long,
    val firstTokenMs: Long? = null,
    val committed: Boolean = false,
    val retryable: Boolean = false,
    val skipped: Boolean = false,
    val skipReason: String? = null,
    val failoverFromIndex: Int? = null,
    val failoverReason: String? = null,
)

fun RequestLogRecord.toResponse() = RequestLogResponse(
    outcome = requestOutcome(),
    id = id,
    requestId = requestId,
    traceId = traceId,
    clientKeyId = clientKeyId,
    clientKeyName = clientKeyName,
    clientIp = clientIp,
    clientUserAgent = clientUserAgent,
    alias = alias,
    channelId = channelId,
    channelName = channelName,
    channelKeyId = channelKeyId,
    channelKeyName = channelKeyName,
    upstreamModel = upstreamModel,
    protocol = protocol.value,
    upstreamProtocol = upstreamProtocol?.value,
    stream = stream,
    statusCode = statusCode,
    firstTokenMs = firstTokenMs,
    totalMs = totalMs,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    cachedTokens = cachedTokens,
    cachedWriteTokens = cachedWriteTokens,
    reasoningTokens = reasoningTokens,
    reasoningEffort = reasoningEffort,
    totalTokens = totalTokens,
    usageKnown = usageKnown,
    costAmount = costAmount?.toPlainString(),
    costCurrency = costCurrency,
    inputPricePerMillion = inputPricePerMillion?.toPlainString(),
    outputPricePerMillion = outputPricePerMillion?.toPlainString(),
    cachedInputPricePerMillion = cachedInputPricePerMillion?.toPlainString(),
    cachedInputWritePricePerMillion = cachedInputWritePricePerMillion?.toPlainString(),
    pricingMode = pricingMode.value,
    perRequestPrice = perRequestPrice?.toPlainString(),
    priceTiers = priceTiers.map { it.toResponse() },
    errorCode = errorCode,
    failureStage = failureStage?.value,
    errorMessage = errorMessage,
    upstreamErrorCode = upstreamErrorCode,
    upstreamErrorBody = upstreamErrorBody,
    createdAt = createdAt,
    upstreamAttempts = upstreamAttempts,
    attempts = attempts.map { attempt ->
        UpstreamAttemptResponse(
            index = attempt.index,
            channelId = attempt.channelId,
            channelName = attempt.channelName,
            channelKeyId = attempt.channelKeyId,
            channelKeyName = attempt.channelKeyName,
            upstreamModel = attempt.upstreamModel,
            upstreamReportedModel = attempt.upstreamReportedModel,
            upstreamProtocol = attempt.upstreamProtocol?.value,
            statusCode = attempt.statusCode,
            upstreamErrorStatusCode = attempt.upstreamErrorStatusCode,
            errorCode = attempt.errorCode,
            upstreamErrorCode = attempt.upstreamErrorCode,
            errorMessage = attempt.errorMessage,
            elapsedMs = attempt.elapsedMs,
            firstTokenMs = attempt.firstTokenMs,
            committed = attempt.committed,
            retryable = attempt.retryable,
            skipped = attempt.skipped,
            skipReason = attempt.skipReason,
            failoverFromIndex = attempt.failoverFromIndex,
            failoverReason = attempt.failoverReason,
        )
    },
    requestBodySizeBytes = requestBodySizeBytes,
    requestBodySizeExact = requestBodySizeExact,
    requestBodyCaptured = requestBodyCaptured,
    requestBodyTruncated = requestBodyTruncated,
)

/**
 * 上游渠道返回的一个模型。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ChannelModelResponse(
    val id: String,
    val name: String? = null,
    val ownedBy: String? = null,
    val authorized: Boolean = false,
    val canonicalModelId: String? = null,
    val mappingSource: String? = null,
    val protocols: List<String>? = null,
)

/**
 * 上游渠道的模型列表响应。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ChannelModelsResponse(
    val `object`: String = "list",
    val data: List<ChannelModelResponse>,
)

/**
 * models.dev 目录中的一个模型 ID。
 */
@Serializable
data class ModelsDevModelResponse(
    val id: String,
    val canonicalId: String,
    val provider: String,
    val providerId: String,
    val developer: String,
    val developerId: String,
)

/**
 * 渠道模型的规范 ID 自动匹配请求。
 */
@Serializable
data class ModelSuggestionRequest(val models: List<String>)

@Serializable
data class ModelSuggestionItem(
    val model: String,
    val candidates: List<ModelsDevModelResponse>,
)

@Serializable
data class ModelSuggestionsResponse(
    val loaded: Boolean,
    val error: String? = null,
    val data: List<ModelSuggestionItem>,
)

/**
 * 渠道保存前的上游模型发现请求。编辑时可只传 channelId，复用已保存的凭据。
 */
@Serializable
data class ChannelModelDiscoveryRequest(
    val baseUrl: String,
    val credential: String? = null,
    val channelId: String? = null,
    val keyId: String? = null,
    val authType: String? = null,
    val protocols: List<String>? = null,
    val requestOverrides: UpstreamRequestOverrides? = null,
    val protocolAuthTypes: Map<String, String>? = null,
    val protocolBaseUrls: Map<String, String>? = null,
    // 保留字段以便显式拒绝旧版临时代理草稿，避免 ignoreUnknownKeys 静默忽略后回退直连。
    val egressProxy: ChannelEgressProxyRequest? = null,
    val egressProxyId: String? = null,
    val clearEgressProxy: Boolean = false,
)

/**
 * 协议探测请求。model 为空时使用上游 /models 的第一个模型。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ProtocolProbeRequest(val model: String? = null, val keyId: String? = null)

/**
 * 单个协议的探测结果。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ProtocolProbeResultResponse(
    val protocol: String,
    val supported: Boolean,
    val statusCode: Int? = null,
    val message: String,
)

/**
 * 渠道协议探测响应。
 *
 * @author 文杰
 * @since 2026-10-22
 */
@Serializable
data class ProtocolProbeResponse(
    val model: String,
    val keyId: String? = null,
    val keyName: String? = null,
    val results: List<ProtocolProbeResultResponse>,
)

/** 模型连通性测试与检测功能的全局默认设置。 */
@Serializable
data class ModelTestSettingsRequest(
    val defaultPrompt: String,
    val defaultReasoningEffort: String? = null,
    val iqTestEnabled: Boolean? = null,
    val fingerprintTestEnabled: Boolean? = null,
)

@Serializable
data class ModelTestSettingsResponse(
    val defaultPrompt: String,
    val defaultReasoningEffort: JsonElement = JsonNull,
    val iqTestEnabled: Boolean = true,
    val fingerprintTestEnabled: Boolean = true,
    val iqTestAvailable: Boolean = true,
    val fingerprintTestAvailable: Boolean = true,
    val updatedAt: Long,
)

fun ModelTestSettingsRecord.toResponse(
    iqTestAvailable: Boolean = true,
    fingerprintTestAvailable: Boolean = true,
) = ModelTestSettingsResponse(
    defaultPrompt = defaultPrompt,
    defaultReasoningEffort = JsonNull,
    iqTestEnabled = iqTestAvailable && iqTestEnabled,
    fingerprintTestEnabled = fingerprintTestAvailable && fingerprintTestEnabled,
    iqTestAvailable = iqTestAvailable,
    fingerprintTestAvailable = fingerprintTestAvailable,
    updatedAt = updatedAt,
)

/** 上游模型目录定时同步的全局 cron 设置。 */
@Serializable
data class UpstreamModelSyncSettingsRequest(
    val cronExpression: String,
)

@Serializable
data class UpstreamModelSyncSettingsResponse(
    val cronExpression: String,
    val timeZone: String,
    val updatedAt: Long,
)

fun UpstreamModelSyncSettingsRecord.toResponse(timeZone: String) = UpstreamModelSyncSettingsResponse(
    cronExpression = cronExpression,
    timeZone = timeZone,
    updatedAt = updatedAt,
)

/** 对指定渠道模型发送一次真实请求。 */
@Serializable
data class ChannelModelTestRequest(
    val model: String,
    val protocol: String,
    val keyId: String? = null,
    val prompt: String? = null,
    val reasoningEffort: String? = null,
)

@Serializable
data class ChannelModelTestUsageResponse(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cachedTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val totalTokens: Long? = null,
)

fun Usage.toTestResponse() = ChannelModelTestUsageResponse(
    inputTokens = input,
    outputTokens = output,
    cachedTokens = cached,
    reasoningTokens = reasoning,
    totalTokens = total,
)

@Serializable
data class ChannelModelTestResponse(
    val success: Boolean,
    val model: String,
    val protocol: String,
    val keyId: String? = null,
    val keyName: String? = null,
    val statusCode: Int? = null,
    val latencyMs: Long,
    val prompt: String,
    val reasoningEffort: JsonElement = JsonNull,
    val responseText: String? = null,
    val errorMessage: String? = null,
    val usage: ChannelModelTestUsageResponse? = null,
    val upstreamReportedModel: String? = null,
)

fun ModelConnectivityTestResult.toResponse(
    model: String,
    protocol: GatewayProtocol,
    keyId: String?,
    keyName: String?,
    prompt: String,
) = ChannelModelTestResponse(
    success = success,
    model = model,
    protocol = protocol.value,
    keyId = keyId,
    keyName = keyName,
    statusCode = statusCode,
    latencyMs = latencyMs,
    prompt = prompt,
    reasoningEffort = JsonNull,
    responseText = responseText,
    errorMessage = errorMessage,
    usage = usage?.toTestResponse(),
    upstreamReportedModel = upstreamReportedModel,
)

/** 智商检测的内置题目定义，供管理台展示默认提示词、判分口径与超时口径。 */
@Serializable
data class IqBenchmarkDefinitionResponse(
    val id: String,
    val label: String,
    val summary: String,
    val prompt: String,
    val grading: String,
    /** 通常耗时提示，例如「图形题通常需要 30–120 秒」。 */
    val durationHint: String,
    /** 题目内置的默认超时；未配置 IQ_TEST_TIMEOUT_MS 时即为生效值。 */
    val defaultTimeoutMs: Long,
    /** 单次检测允许的最大超时（硬上限），单次请求的 timeoutMs 不能超过它。 */
    val maxTimeoutMs: Long,
    /** 实际生效的默认超时：IQ_TEST_TIMEOUT_MS > 题目默认值。 */
    val effectiveTimeoutMs: Long,
)

fun IqBenchmark.toDefinitionResponse(configuredDefaultMs: Long? = null) = IqBenchmarkDefinitionResponse(
    id = value,
    label = label,
    summary = summary,
    prompt = prompt,
    grading = grading,
    durationHint = durationHint,
    defaultTimeoutMs = timeoutMs,
    maxTimeoutMs = GatewayConfig.IQ_TEST_TIMEOUT_MAX_MS,
    effectiveTimeoutMs = resolveTimeoutMs(null, configuredDefaultMs),
)

/** 可供智商检测选择的渠道模型与可用凭据。 */
@Serializable
data class IqTestTargetCredentialResponse(
    val id: String,
    val name: String,
)

@Serializable
data class IqTestTargetResponse(
    val channelId: String,
    val channelName: String,
    val channelEnabled: Boolean,
    val model: String,
    val protocols: List<String>,
    val credentials: List<IqTestTargetCredentialResponse>,
)

@Serializable
data class IqTestRunRequest(
    val channelId: String,
    val model: String,
    val benchmark: String,
    val keyId: String? = null,
    val protocol: String? = null,
    val judgeId: String? = null,
    /** 可选的本次提示词；留空时使用题目内置提示词。 */
    val prompt: String? = null,
    val useQuestionBank: Boolean = false,
    /** 可选的本次超时覆盖；留空使用部署默认值或题目默认值，最多 600000 毫秒。 */
    val timeoutMs: Long? = null,
)

/** 智商检测已受理；前端凭 jobId 轮询后台任务状态。 */
@Serializable
data class IqTestJobResponse(
    val jobId: String,
    val status: String,
    val runId: Long? = null,
    val error: String? = null,
)

@Serializable
data class IqTestCheckResponse(
    val id: String,
    val label: String,
    val passed: Boolean,
    val detail: String? = null,
    /** 为 false 时只是提示，不参与自动判定。 */
    val decisive: Boolean = true,
)

fun IqStructureCheck.toResponse() = IqTestCheckResponse(
    id = id,
    label = label,
    passed = passed,
    detail = detail,
    decisive = decisive,
)

@Serializable
data class IqJudgeResultResponse(
    val judgeId: String,
    val judgeLabel: String,
    val verdict: String,
    val label: String,
    val reason: String? = null,
    val score: Double? = null,
    val details: Map<String, String> = emptyMap(),
    val checkedAt: Long? = null,
)

@Serializable
data class IqJudgeInfoResponse(
    val id: String,
    val label: String,
    val description: String,
    val builtIn: Boolean,
    val apiVersion: Int,
)

@Serializable
data class IqJudgeFailureResponse(
    val source: String,
    val message: String,
)

@Serializable
data class IqJudgesResponse(
    val judges: List<IqJudgeInfoResponse>,
    val failures: List<IqJudgeFailureResponse>,
    val defaultJudgeId: String,
)

@Serializable
data class IqTestManualVerdictRequest(
    val verdict: String,
    val score: Int? = null,
    val note: String? = null,
)

fun IqJudgeInfo.toResponse() = IqJudgeInfoResponse(
    id = id,
    label = displayName,
    description = description,
    builtIn = builtIn,
    apiVersion = apiVersion,
)

fun IqJudgePluginFailure.toResponse() = IqJudgeFailureResponse(source, message)

@Serializable
data class IqTestRunResponse(
    val id: Long,
    val benchmark: String,
    val benchmarkLabel: String,
    val verdict: String,
    val verdictLabel: String,
    val success: Boolean,
    val channelId: String,
    val channelName: String,
    val channelKeyId: String? = null,
    val channelKeyName: String? = null,
    val model: String,
    val upstreamModel: String,
    val protocol: String,
    val statusCode: Int? = null,
    val latencyMs: Long,
    val createdAt: Long,
    val prompt: String? = null,
    val responseText: String? = null,
    val html: String? = null,
    val checks: List<IqTestCheckResponse> = emptyList(),
    val expectedAnswer: Int? = null,
    val matchedAnswer: Int? = null,
    val questionId: Long? = null,
    val questionTitle: String? = null,
    val answerType: String? = null,
    val expectedAnswerValue: String? = null,
    val actualAnswer: String? = null,
    val errorMessage: String? = null,
    val usage: ChannelModelTestUsageResponse? = null,
    val upstreamReportedModel: String? = null,
    val judgeResult: IqJudgeResultResponse? = null,
    val manualVerdict: String? = null,
    val manualScore: Int? = null,
    val manualNote: String? = null,
    val manualUpdatedAt: Long? = null,
)

fun IqTestRunRecord.toResponse(includeDetail: Boolean): IqTestRunResponse {
    val benchmarkType = IqBenchmark.fromValue(benchmark)
    val structure = if (includeDetail && benchmarkType == IqBenchmark.PELICAN) {
        analyzePelicanStructure(responseText)
    } else {
        null
    }
    val automaticJudge = toJudgeResult()
    val evaluation: IqTestEvaluation? = if (includeDetail && benchmarkType != null) {
        if (benchmarkType == IqBenchmark.CANDY && judgeId != null && success) {
            // 旧版路由总会写入 judgeId；新版糖果题不再解析判分器，据此保留旧记录的结论与预览。
            evaluateLegacyCandy(responseText, verdict, expectedAnswer, matchedAnswer)
        } else {
            evaluateIqTest(
                benchmark = benchmarkType,
                success = success,
                responseText = responseText,
                errorMessage = errorMessage,
                structure = structure,
                judgeResult = automaticJudge,
                manualVerdict = manualVerdict,
                answerType = answerType,
                expectedAnswerValue = expectedAnswerValue,
            )
        }
    } else {
        null
    }
    val effectiveVerdict = evaluation?.verdict?.value ?: verdict
    return IqTestRunResponse(
        id = id,
        benchmark = benchmarkType?.value ?: benchmark,
        benchmarkLabel = benchmarkType?.label ?: benchmark,
        verdict = effectiveVerdict,
        verdictLabel = effectiveVerdictLabel(effectiveVerdict, benchmarkType, manualVerdict),
        success = success,
        channelId = channelId,
        channelName = channelName,
        channelKeyId = channelKeyId,
        channelKeyName = channelKeyName,
        model = model,
        upstreamModel = upstreamModel,
        protocol = protocol,
        statusCode = statusCode,
        latencyMs = latencyMs,
        createdAt = createdAt,
        prompt = prompt.takeIf { includeDetail },
        responseText = responseText.takeIf { includeDetail },
        html = evaluation?.html.takeIf { includeDetail },
        checks = if (includeDetail) evaluation?.checks?.map { it.toResponse() }.orEmpty() else emptyList(),
        questionId = questionId,
        questionTitle = questionTitle,
        answerType = answerType,
        expectedAnswerValue = expectedAnswerValue.takeIf { includeDetail },
        actualAnswer = actualAnswer.takeIf { includeDetail },
        expectedAnswer = evaluation?.expectedAnswer.takeIf { includeDetail },
        matchedAnswer = evaluation?.matchedAnswer.takeIf { includeDetail },
        errorMessage = errorMessage,
        usage = usage?.toTestResponse(),
        upstreamReportedModel = upstreamReportedModel,
        judgeResult = toJudgeResponse(),
        manualVerdict = manualVerdict,
        manualScore = manualScore,
        manualNote = manualNote,
        manualUpdatedAt = manualUpdatedAt,
    )
}

private fun IqTestRunRecord.toJudgeResult(): IqJudgeResult? {
    val verdict = judgeVerdict
        ?.let { value -> runCatching { IqJudgeVerdict.valueOf(value.uppercase()) }.getOrNull() }
        ?: return null
    return IqJudgeResult(
        verdict = verdict,
        label = judgeResultLabel ?: judgeLabel ?: judgeId ?: "判分器",
        reason = judgeReason,
        score = judgeScore,
        details = parseJudgeDetails(judgeDetails),
    )
}

private fun IqTestRunRecord.toJudgeResponse(): IqJudgeResultResponse? {
    val id = judgeId ?: return null
    val resultVerdict = judgeVerdict ?: return null
    return IqJudgeResultResponse(
        judgeId = id,
        judgeLabel = judgeLabel ?: id,
        verdict = resultVerdict,
        label = judgeResultLabel ?: resultVerdict,
        reason = judgeReason,
        score = judgeScore,
        details = parseJudgeDetails(judgeDetails),
        checkedAt = judgeCheckedAt,
    )
}

private fun parseJudgeDetails(value: String?): Map<String, String> {
    if (value.isNullOrBlank()) return emptyMap()
    return runCatching {
        Json.parseToJsonElement(value).jsonObject.mapValues { (_, element) ->
            element.jsonPrimitive.contentOrNull ?: element.toString()
        }
    }.getOrDefault(emptyMap())
}

private fun effectiveVerdictLabel(
    verdict: String,
    benchmark: IqBenchmark?,
    manualVerdict: String?,
): String {
    if (manualVerdict != null) {
        return when (manualVerdict) {
            IqVerdict.PASSED.value -> "人工通过"
            IqVerdict.INCORRECT.value -> "人工未通过"
            else -> iqVerdictLabel(verdict, benchmark)
        }
    }
    return iqVerdictLabel(verdict, benchmark)
}

private fun iqVerdictLabel(verdict: String, benchmark: IqBenchmark?): String = when (verdict) {
    IqVerdict.PASSED.value -> "通过"
    IqVerdict.INCORRECT.value -> "未通过"
    IqVerdict.REVIEW.value -> "需人工查看"
    IqVerdict.FAILED.value -> "失败"
    else -> verdict
}

/** 指纹检测参考库信息；页面用它说明闭集规模和构建时间。 */
@Serializable
data class FingerprintDetectorInfoResponse(
    val modelCount: Int,
    val bankBuiltAt: String,
    val detectorSha256: String,
)

/** 指纹检测请求：与智商检测共用渠道模型与凭据选择。 */
@Serializable
data class FingerprintRunRequest(
    val channelId: String,
    val model: String,
    val keyId: String? = null,
    val protocol: String? = null,
    val jobId: String? = null,
)

@Serializable
data class FingerprintTestJobResponse(
    val jobId: String,
    val status: String,
    val runId: Long? = null,
    val error: String? = null,
)

/** 一次指纹检测的采样摘要与排名结果；列表只返回摘要，详情才带完整排名与回答。 */
@Serializable
data class FingerprintRunResponse(
    val id: Long,
    val channelId: String,
    val channelName: String,
    val channelKeyId: String? = null,
    val channelKeyName: String? = null,
    val model: String,
    val protocol: String,
    val success: Boolean,
    val statusCode: Int? = null,
    val latencyMs: Long,
    val decision: String,
    val prediction: String? = null,
    val predictionName: String? = null,
    val probability: Double? = null,
    val usedOutputs: Int,
    val totalOutputs: Int,
    val createdAt: Long,
    val errorMessage: String? = null,
    val usage: ChannelModelTestUsageResponse? = null,
    val analysis: FingerprintAnalysis? = null,
    val samples: List<FingerprintSamplePayload> = emptyList(),
)

fun FingerprintTestRunRecord.toResponse(includeDetail: Boolean): FingerprintRunResponse = FingerprintRunResponse(
    id = id,
    channelId = channelId,
    channelName = channelName,
    channelKeyId = channelKeyId,
    channelKeyName = channelKeyName,
    model = model,
    protocol = protocol,
    success = success,
    statusCode = statusCode,
    latencyMs = latencyMs,
    decision = decision,
    prediction = prediction,
    predictionName = predictionName,
    probability = probability,
    usedOutputs = usedOutputs,
    totalOutputs = totalOutputs,
    createdAt = createdAt,
    errorMessage = errorMessage,
    usage = usage?.toTestResponse(),
    analysis = if (includeDetail) {
        runCatching { FINGERPRINT_JSON.decodeFromString<FingerprintAnalysis>(analysisJson) }.getOrNull()
    } else {
        null
    },
    samples = if (includeDetail) {
        runCatching { FINGERPRINT_JSON.decodeFromString<List<FingerprintSamplePayload>>(samplesJson) }
            .getOrDefault(emptyList())
    } else {
        emptyList()
    },
)

internal val FINGERPRINT_JSON = Json { ignoreUnknownKeys = true }

@Serializable
data class RedactionRuleResponse(
    val kind: String,
    val prefix: String = "",
    val regex: String = "",
)

@Serializable
data class RedactionKindResponse(
    val id: String,
    val label: String,
    val group: String,
)

@Serializable
data class RedactionCategoryResponse(
    val id: String,
    val label: String,
    val defaultOn: Boolean,
)

@Serializable
data class RedactionSettingsResponse(
    val enabled: Boolean,
    val secretsEnabled: Boolean,
    val personalEnabled: Boolean,
    val categories: Map<String, Boolean>,
    val action: String,
    val actions: Map<String, String>,
    val customWords: List<String>,
    val customWordsCaseInsensitive: Boolean,
    val customWordsWhole: Boolean,
    val allowlist: List<String>,
    val rules: List<RedactionRuleResponse>,
    val updatedAt: Long,
    val kinds: List<RedactionKindResponse>,
    val categoryOptions: List<RedactionCategoryResponse>,
    val requestBodyLoggingEnabled: Boolean = true,
)

@Serializable
data class UpdateRedactionSettingsRequest(
    val enabled: Boolean = false,
    val secretsEnabled: Boolean = true,
    val personalEnabled: Boolean = false,
    val categories: Map<String, Boolean> = emptyMap(),
    val action: String = "mask",
    val actions: Map<String, String> = emptyMap(),
    val customWords: List<String> = emptyList(),
    val customWordsCaseInsensitive: Boolean = true,
    val customWordsWhole: Boolean = false,
    val allowlist: List<String> = emptyList(),
    val rules: List<RedactionRuleResponse> = emptyList(),
)

@Serializable
data class RedactionPreviewRequest(
    val text: String,
    val mode: String = "text",
    val settings: UpdateRedactionSettingsRequest? = null,
)

@Serializable
data class RedactionPreviewHitResponse(
    val kind: String,
    val placeholder: String,
    val action: String,
    val count: Int,
    val values: List<String> = emptyList(),
)

@Serializable
data class RedactionPreviewResponse(
    val maskedText: String,
    val restoredText: String,
    val hits: List<RedactionPreviewHitResponse>,
    val blocked: Boolean,
    val unrecoveredPlaceholders: List<String> = emptyList(),
)

@Serializable
data class RedactionKindCountResponse(val kind: String, val count: Long)

@Serializable
data class RedactionGroupCountResponse(
    val id: String? = null,
    val name: String,
    val requests: Long,
    val maskedCount: Long,
)

@Serializable
data class RedactionDailyPointResponse(
    val bucketStart: Long,
    val requests: Long,
    val maskedCount: Long,
    val warnedCount: Long = 0,
    val blockedRequests: Long = 0,
)

@Serializable
data class RedactionValueResponse(
    val placeholder: String,
    val kind: String,
    val count: Long,
    val restoredCount: Long,
    val lastSeenAt: Long,
    val requestCount: Long = 0,
    val unrecoveredRequests: Long = 0,
)

@Serializable
data class RedactionStatsResponse(
    val from: Long,
    val to: Long,
    val days: Int,
    val requests: Long,
    val maskedCount: Long,
    val warnedCount: Long,
    val distinctValues: Long,
    val restoredCount: Long,
    val unrecoveredCount: Long,
    val blockedRequests: Long,
    val byKind: List<RedactionKindCountResponse>,
    val byModel: List<RedactionGroupCountResponse>,
    val byClientKey: List<RedactionGroupCountResponse>,
    val daily: List<RedactionDailyPointResponse>,
    val topValues: List<RedactionValueResponse>,
    val hourly: List<RedactionDailyPointResponse> = emptyList(),
    val availableModels: List<String> = emptyList(),
    val availableClientKeys: List<RedactionGroupCountResponse> = emptyList(),
)

@Serializable
data class RedactionRequestHitResponse(
    val placeholder: String,
    val kind: String,
    val action: String,
    val requestCount: Int,
    val restoredCount: Int,
    val comparisonAvailable: Boolean = false,
)

@Serializable
data class RedactionHitComparisonValueResponse(
    val before: String,
    val truncated: Boolean = false,
)

@Serializable
data class RedactionHitComparisonResponse(
    val placeholder: String,
    val kind: String,
    val values: List<RedactionHitComparisonValueResponse>,
    val expiresAt: Long,
)

@Serializable
data class RedactionRequestResponse(
    val id: Long,
    val requestId: String,
    val createdAt: Long,
    val clientKeyId: String? = null,
    val clientKeyName: String? = null,
    val modelAlias: String,
    val protocol: String,
    val hitCount: Int,
    val maskedCount: Int,
    val warnedCount: Int,
    val restoredCount: Int,
    val unrecoveredCount: Int,
    val blocked: Boolean,
    val kinds: Map<String, Int>,
    val hits: List<RedactionRequestHitResponse>,
    val redactionComparisonAvailable: Boolean = false,
)

fun RedactionSettings.toResponse(requestBodyLoggingEnabled: Boolean = true): RedactionSettingsResponse = RedactionSettingsResponse(
    enabled = enabled,
    secretsEnabled = secretsEnabled,
    personalEnabled = personalEnabled,
    categories = categories,
    action = action.name.lowercase(),
    actions = actions.mapValues { it.value.name.lowercase() },
    customWords = customWords,
    customWordsCaseInsensitive = customWordsCaseInsensitive,
    customWordsWhole = customWordsWhole,
    allowlist = allowlist,
    rules = rules.map { RedactionRuleResponse(it.kind, it.prefix, it.regex) },
    updatedAt = updatedAt,
    kinds = REDACTION_KINDS.map { RedactionKindResponse(it.id, it.label, it.group) },
    categoryOptions = REDACTION_CATEGORIES.map { RedactionCategoryResponse(it.id, it.label, it.defaultOn) },
    requestBodyLoggingEnabled = requestBodyLoggingEnabled,
)

fun UpdateRedactionSettingsRequest.toDomain(): RedactionSettings {
    val parsedAction = RedactionAction.parse(action) ?: throw IllegalArgumentException("默认处理方式必须是 mask、warn 或 block")
    val parsedActions = actions.entries.associate { (kind, value) ->
        kind to (RedactionAction.parse(value) ?: throw IllegalArgumentException("类型 $kind 的处理方式无效"))
    }
    return RedactionSettings(
        enabled = enabled,
        secretsEnabled = secretsEnabled,
        personalEnabled = personalEnabled,
        categories = categories,
        action = parsedAction,
        actions = parsedActions,
        customWords = customWords,
        customWordsCaseInsensitive = customWordsCaseInsensitive,
        customWordsWhole = customWordsWhole,
        allowlist = allowlist,
        rules = rules.map { RedactionRule(it.kind, it.prefix, it.regex) },
    )
}

fun RedactionStatsRecord.toResponse(): RedactionStatsResponse = RedactionStatsResponse(
    from = from,
    to = to,
    days = days,
    requests = requests,
    maskedCount = maskedCount,
    warnedCount = warnedCount,
    distinctValues = distinctValues,
    restoredCount = restoredCount,
    unrecoveredCount = unrecoveredCount,
    blockedRequests = blockedRequests,
    byKind = byKind.map { RedactionKindCountResponse(it.kind, it.count) },
    byModel = byModel.map { RedactionGroupCountResponse(it.id, it.name, it.requests, it.maskedCount) },
    byClientKey = byClientKey.map { RedactionGroupCountResponse(it.id, it.name, it.requests, it.maskedCount) },
    daily = daily.map {
        RedactionDailyPointResponse(it.bucketStart, it.requests, it.maskedCount, it.warnedCount, it.blockedRequests)
    },
    topValues = topValues.map { it.toResponse() },
    hourly = hourly.map {
        RedactionDailyPointResponse(it.bucketStart, it.requests, it.maskedCount, it.warnedCount, it.blockedRequests)
    },
    availableModels = availableModels,
    availableClientKeys = availableClientKeys.map {
        RedactionGroupCountResponse(it.id, it.name, it.requests, it.maskedCount)
    },
)

fun RedactionValueRecord.toResponse(): RedactionValueResponse =
    RedactionValueResponse(placeholder, kind, count, restoredCount, lastSeenAt, requestCount, unrecoveredRequests)

fun RedactionRequestRecord.toResponse(): RedactionRequestResponse = RedactionRequestResponse(
    id = id,
    requestId = requestId,
    createdAt = createdAt,
    clientKeyId = clientKeyId,
    clientKeyName = clientKeyName,
    modelAlias = modelAlias,
    protocol = protocol,
    hitCount = hitCount,
    maskedCount = maskedCount,
    warnedCount = warnedCount,
    restoredCount = restoredCount,
    unrecoveredCount = unrecoveredCount,
    blocked = blocked,
    kinds = kinds,
    hits = hits.map {
        RedactionRequestHitResponse(
            placeholder = it.placeholder,
            kind = it.kind,
            action = it.action,
            requestCount = it.requestCount,
            restoredCount = it.restoredCount,
        )
    },
)
