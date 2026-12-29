package dev.soven.prismllm.channel.persistence

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq

/**
 * 渠道表。
 *
 * @author 文杰
 * @since 2026-10-21
 */
object Channels : Table("channels") {
    val id = varchar("id", 36)
    val name = varchar("name", 100).uniqueIndex()
    val baseUrl = varchar("base_url", 500)
    val authType = varchar("auth_type", 20)
    val protocolAuthTypes = text("protocol_auth_types").default("{}")
    val protocolBaseUrls = text("protocol_base_urls").default("{}")
    val protocols = varchar("protocols", 100)
    val requestOverrides = text("request_overrides").default("{}")
    val requestPassthrough = bool("request_passthrough").default(false)
    val requestPassthroughHeaders = text("request_passthrough_headers").default("[]")
    val responsesWebSocket = bool("responses_websocket").default(false)
    val egressProxies = text("egress_proxies").default("[]")
    val quotaSettings = text("quota_settings").default("{}")
    val quotaCredentialCiphertext = text("quota_credential_ciphertext").default("")
    val quotaCredentialNonce = text("quota_credential_nonce").default("")
    val quotaCredentialKeyVersion = integer("quota_credential_key_version").default(1)
    val enabled = bool("enabled")
    val kind = varchar("kind", 16).default("custom")
    /** 渠道覆盖的密钥自动禁用策略 JSON；为空表示继承全局设置。 */
    val keyDisablePolicy = text("key_disable_policy").nullable()
    /** 渠道策略版本；每次写入递增，用于让该渠道下的旧计数失效。 */
    val keyDisablePolicyRevision = long("key_disable_policy_revision").default(0)
    val modelMappingRevision = long("model_mapping_revision").default(0)
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    /** 旧订阅专用 provider 渠道只保留历史数据，渠道目录、路由与密钥额度共用此条件。 */
    internal fun isCustom() = kind eq "custom"

    override val primaryKey = PrimaryKey(id)
}

/**
 * 渠道下的上游密钥。同一渠道的密钥共用基础地址、鉴权方式和协议。
 */
object ChannelKeys : Table("channel_keys") {
    val id = varchar("id", 36)
    val channelId = varchar("channel_id", 36).references(Channels.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 100)
    val egressProxyId = varchar("egress_proxy_id", 36).nullable()
    val credentialCiphertext = text("credential_ciphertext")
    val credentialNonce = text("credential_nonce")
    val credentialKeyVersion = integer("credential_key_version")
    /** 四态：ACTIVE / MANUAL_DISABLED / AUTO_TEMPORARY / AUTO_PERMANENT。 */
    val state = varchar("state", 20)
    val stateVersion = long("state_version").default(0)
    val autoDisabledAt = long("auto_disabled_at").nullable()
    val autoDisableReason = varchar("auto_disable_reason", 40).nullable()
    val autoDisableUntil = long("auto_disable_until").nullable()
    /** 临时停用到期后的探测租约；同一密钥同时只允许一个探测请求。 */
    val probeUntil = long("probe_until").nullable()
    val autoSyncModels = bool("auto_sync_models").default(false)
    val modelsSyncedAt = long("models_synced_at").nullable()
    val quotaResetRevision = long("quota_reset_revision").default(0)
    val configVersion = long("config_version").default(0)
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex(channelId, name)
    }
}

object ChannelEgressProxies : Table("channel_egress_proxies") {
    val id = varchar("id", 36)
    val name = varchar("name", 100)
    val url = varchar("url", 500)
    val username = varchar("username", 255).nullable()
    val passwordCiphertext = text("password_ciphertext")
    val passwordNonce = text("password_nonce")
    val passwordKeyVersion = integer("password_key_version")
    val passwordAadId = varchar("password_aad_id", 36)
    val originChannelId = varchar("origin_channel_id", 36).references(Channels.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val revision = long("revision").default(0)

    override val primaryKey = PrimaryKey(id)
}

/** 每个密钥独立的账户额度配置；无记录表示未配置，不继承其他账户凭据。 */
object ChannelKeyQuotaSettings : Table("channel_key_quota_settings") {
    val keyId = varchar("key_id", 36).references(ChannelKeys.id, onDelete = ReferenceOption.CASCADE)
    val settings = text("settings").default("{}")
    val credentialCiphertext = text("credential_ciphertext").default("")
    val credentialNonce = text("credential_nonce").default("")
    val credentialKeyVersion = integer("credential_key_version").default(1)
    val updatedAt = long("updated_at")
    override val primaryKey = PrimaryKey(keyId)
}

/** 渠道密钥显式授权的上游模型。 */
object ChannelKeyModels : Table("channel_key_models") {
    val keyId = varchar("key_id", 36).references(ChannelKeys.id, onDelete = ReferenceOption.CASCADE)
    val upstreamModel = varchar("upstream_model", 200)
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(keyId, upstreamModel)
}

/** 渠道密钥对应上游分组的主动限流规则。未配置行表示不限制。 */
object ChannelKeyRateLimits : Table("channel_key_rate_limits") {
    val keyId = varchar("key_id", 36).references(ChannelKeys.id, onDelete = ReferenceOption.CASCADE)
    val enabled = bool("enabled")
    val requestsPerMinute = integer("requests_per_minute").nullable()
    val maxConcurrentRequests = integer("max_concurrent_requests").nullable()
    val dailyRequestLimit = long("daily_request_limit").nullable()
    val dailyTokenLimit = long("daily_token_limit").nullable()
    val dailyUsdLimit = decimal("daily_usd_limit", 18, 8).nullable()
    val dailyResetTimezone = varchar("daily_reset_timezone", 64).nullable()
    val dailyResetTime = varchar("daily_reset_time", 5).nullable()
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(keyId)
}

/** 渠道密钥按重置周期累计的每日请求数、token 与 USD 费用。 */
object ChannelKeyDailyUsages : Table("channel_key_daily_usage") {
    val channelKeyId = varchar("channel_key_id", 36).references(ChannelKeys.id, onDelete = ReferenceOption.CASCADE)
    val resetRevision = long("reset_revision")
    val period = long("period")
    val requests = long("requests").default(0)
    val tokens = long("tokens").default(0)
    val usdCost = decimal("usd_cost", 18, 8).default(java.math.BigDecimal.ZERO)

    override val primaryKey = PrimaryKey(channelKeyId, resetRevision, period)
}

/** 自动禁用统计按密钥聚合，规则修改后通过 revision 开始新一轮计数。 */
object ChannelKeyHealth : Table("channel_key_health") {
    val keyId = varchar("key_id", 36).references(ChannelKeys.id, onDelete = ReferenceOption.CASCADE)
    val policyRevision = long("policy_revision")

    /** 计数所属策略作用域：`global` 或 `channel:<channelId>`；作用域变化即丢弃旧计数。 */
    val policyScope = varchar("policy_scope", 80).default("global")
    val authFailureStreak = integer("auth_failure_streak")
    val recentFailures = text("recent_failures")

    /** 按规则 id 分桶的失败时间戳；为空表示尚未累计。 */
    val ruleCounters = text("rule_counters").nullable()

    override val primaryKey = PrimaryKey(keyId)
}

object KeyAutoDisableSettings : Table("key_auto_disable_settings") {
    val id = integer("id")
    val enabled = bool("enabled")
    val authFailureThreshold = integer("auth_failure_threshold")
    val failureThreshold = integer("failure_threshold")
    val failureWindowMinutes = integer("failure_window_minutes")
    val revision = long("revision")
    val updatedAt = long("updated_at")

    /** 规则列表 JSON；为空表示使用代码内置的默认规则。 */
    val rules = text("rules").nullable()

    override val primaryKey = PrimaryKey(id)
}

/**
 * 渠道显式授权的上游模型。只有这里的模型参与目录、直连路由和别名路由。
 */
object ChannelModels : Table("channel_models") {
    val channelId = varchar("channel_id", 36).references(Channels.id, onDelete = ReferenceOption.CASCADE)
    val upstreamModel = varchar("upstream_model", 200)
    val canonicalModelId = varchar("canonical_model_id", 200).nullable()
    val mappingSource = varchar("mapping_source", 32).nullable()
    val catalogActive = bool("catalog_active").default(true)
    val protocols = varchar("protocols", 100).nullable()
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(channelId, upstreamModel)
}

/** 渠道模型连通性测试的全局默认值。 */
object ModelTestSettings : Table("model_test_settings") {
    val id = integer("id")
    val defaultPrompt = text("default_prompt")
    val iqTestEnabled = bool("iq_test_enabled").default(true)
    val fingerprintTestEnabled = bool("fingerprint_test_enabled").default(true)
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}
