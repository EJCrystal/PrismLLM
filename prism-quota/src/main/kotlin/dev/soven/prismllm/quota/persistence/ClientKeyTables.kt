package dev.soven.prismllm.quota.persistence

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

/**
 * 调用方密钥表。
 *
 * @author 文杰
 * @since 2026-10-21
 */
object ClientKeys : Table("client_keys") {
    val id = varchar("id", 36)
    val name = varchar("name", 100)
    val keyHash = varchar("key_hash", 64).uniqueIndex()
    val keyPrefix = varchar("key_prefix", 20)
    val enabled = bool("enabled")
    val expiresAt = long("expires_at").nullable()
    val dailyTokenLimit = long("daily_token_limit").nullable()
    val dailyUsdLimit = decimal("daily_usd_limit", 18, 8).nullable()
    val dailyRequestLimit = long("daily_request_limit").nullable()
    val dailyResetTimezone = varchar("daily_reset_timezone", 64).nullable()
    val dailyResetTime = varchar("daily_reset_time", 5).nullable()
    val quotaResetRevision = long("quota_reset_revision").default(0)
    val configVersion = long("config_version").default(0)
    val maxConcurrentRequests = integer("max_concurrent_requests").nullable()
    val requestsPerMinute = integer("requests_per_minute").nullable()
    val createdAt = long("created_at")
    val rotatedAt = long("rotated_at").nullable()
    val revokedAt = long("revoked_at").nullable()
    val accessChannelsRestricted = bool("access_channels_restricted").default(false)
    val accessChannelKeysRestricted = bool("access_channel_keys_restricted").default(false)
    val accessModelsRestricted = bool("access_models_restricted").default(false)
    val accessChannelsDenied = bool("access_channels_denied").default(false)
    val accessChannelKeysDenied = bool("access_channel_keys_denied").default(false)
    val strictPassthrough = bool("strict_passthrough").default(false)
    val accessModelsDenied = bool("access_models_denied").default(false)
    val ipAllowlist = text("ip_allowlist").default("[]")
    val ipDenylist = text("ip_denylist").default("[]")

    override val primaryKey = PrimaryKey(id)
}

/**
 * 调用方密钥的每日额度账本。period 为按密钥重置规则计算的窗口开始日期序号。
 */
object ClientKeyQuotaUsages : Table("client_key_quota_usage") {
    val clientKeyId = varchar("client_key_id", 36).references(ClientKeys.id, onDelete = ReferenceOption.CASCADE)
    val resetRevision = long("reset_revision")
    val period = long("period")
    val tokens = long("tokens").default(0)
    val usdCost = decimal("usd_cost", 18, 8).default(java.math.BigDecimal.ZERO)
    val requests = long("requests").default(0)

    override val primaryKey = PrimaryKey(clientKeyId, resetRevision, period)
}
