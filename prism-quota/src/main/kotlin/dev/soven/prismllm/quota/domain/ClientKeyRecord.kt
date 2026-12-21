package dev.soven.prismllm.quota.domain

/**
 * 调用方密钥记录。只保存哈希和展示前缀。
 *
 * @author 文杰
 * @since 2026-10-21
 */
data class ClientKeyRecord(
    val id: String,
    val name: String,
    val keyHash: String,
    val keyPrefix: String,
    val enabled: Boolean,
    val expiresAt: Long?,
    val quotas: ClientKeyQuotaLimits = ClientKeyQuotaLimits(),
    val createdAt: Long,
    val rotatedAt: Long? = null,
    val revokedAt: Long? = null,
    val accessPolicy: ClientKeyAccessPolicy = ClientKeyAccessPolicy(),
    val ipPolicy: ClientKeyIpPolicy = ClientKeyIpPolicy(),
    /** 密钥配置版本；每次编辑递增，用于拒绝基于旧快照的覆盖写入。 */
    val configVersion: Long = 0,
)
