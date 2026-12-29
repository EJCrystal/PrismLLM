package dev.soven.prismllm.channel.domain

import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyQuotaTarget
import dev.soven.prismllm.channel.domain.key.ChannelKeyDisableMode
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.crypto.EncryptedCredential
import dev.soven.prismllm.shared.domain.DailyResetSchedule
import dev.soven.prismllm.shared.domain.MAX_DAILY_COST_LIMIT
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamCredential
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.domain.effectiveBaseUrl
import java.math.BigDecimal

/**
 * 渠道记录。上游凭据只以密文形式存在，读取时按需解密。
 *
 * @author 文杰
 * @since 2026-10-21
 */
data class ChannelModelRecord(
    val upstreamModel: String,
    val canonicalModelId: String? = null,
    val mappingSource: String? = null,
    /** 休眠的人工映射保留在目录中，但不能参与路由。 */
    val catalogActive: Boolean = true,
    /** 可选的模型级出站协议覆盖；为 null 时继承渠道协议。 */
    val protocols: List<GatewayProtocol>? = null,
) {
    init {
        require(protocols == null || protocols.isNotEmpty()) {
            "channel model protocols override must be null or non-empty"
        }
    }
    /**
     * 对外暴露、也是数据面请求匹配的模型 ID。
     *
     * 映射只按 canonical ID 对外时，上游名不再是合法请求名；没有 canonical ID 时沿用上游名。
     */
    val publicModelId: String get() = canonicalModelId ?: upstreamModel
}

/**
 * 渠道密钥对应上游分组的主动限流规则。规则作用于该密钥支持的全部模型。
 */
data class ChannelKeyRateLimitPolicy(
    val enabled: Boolean = false,
    val requestsPerMinute: Int? = null,
    val maxConcurrentRequests: Int? = null,
    val dailyRequestLimit: Long? = null,
    val dailyTokenLimit: Long? = null,
    val dailyUsdLimit: BigDecimal? = null,
    val resetSchedule: DailyResetSchedule = DailyResetSchedule(),
    /** 重置规则代次；规则变更时递增，用于隔离切换前后的账本与结算。 */
    val resetRevision: Long = 0,
) {
    init {
        require(requestsPerMinute == null || requestsPerMinute in 1..1_000_000) {
            "每分钟请求数必须在 1..1000000 之间"
        }
        require(maxConcurrentRequests == null || maxConcurrentRequests in 1..100_000) {
            "最大并发请求数必须在 1..100000 之间"
        }
        require(dailyRequestLimit == null || dailyRequestLimit >= 0) {
            "每日请求数上限必须是非负整数"
        }
        require(dailyTokenLimit == null || dailyTokenLimit >= 0) {
            "每日 token 上限必须是非负整数"
        }
        require(
            dailyUsdLimit == null ||
                (dailyUsdLimit.signum() >= 0 && dailyUsdLimit.scale() <= 8 && dailyUsdLimit < MAX_DAILY_COST_LIMIT),
        ) {
            "每日费用上限必须是非负数字，最多 8 位小数且小于 10000000000"
        }
        require(!enabled || hasAnyLimit) {
            "启用限流时至少需要配置每分钟请求数、最大并发请求数或任一每日上限"
        }
    }

    val hasAnyLimit: Boolean
        get() = requestsPerMinute != null || maxConcurrentRequests != null ||
            dailyRequestLimit != null || dailyTokenLimit != null || dailyUsdLimit != null

    val hasDailyLimit: Boolean
        get() = dailyRequestLimit != null || dailyTokenLimit != null || dailyUsdLimit != null

    val configured: Boolean
        get() = enabled && hasAnyLimit
}

/**
 * 渠道下的上游密钥。凭据只以密文形式存在，模型集合表示该密钥可调用的上游模型。
 */
data class ChannelKeyRecord(
    override val id: String,
    override val channelId: String,
    override val name: String,
    val credentialCiphertext: String,
    val credentialNonce: String,
    val credentialKeyVersion: Int,
    val state: ChannelKeyState,
    override val models: List<String> = emptyList(),
    override val rateLimit: ChannelKeyRateLimitPolicy = ChannelKeyRateLimitPolicy(),
    val createdAt: Long,
    val updatedAt: Long,
    val stateVersion: Long = 0,
    val autoDisabledAt: Long? = null,
    val autoDisableReason: String? = null,
    val autoDisableUntil: Long? = null,
    /** 临时停用到期后的探测租约；非空且未到期时其他请求不得再探测。 */
    val probeUntil: Long? = null,
    /** null 表示尚未单独配置；不继承渠道的账户身份。 */
    val quota: ChannelQuotaSettings? = null,
    val quotaCredential: EncryptedCredential? = null,
    val egressProxyId: String? = null,
    val autoSyncModels: Boolean = false,
    val modelsSyncedAt: Long? = null,
    /** 密钥配置版本；规则/授权/状态变更递增，用于拒绝旧配置快照覆盖。 */
    override val configVersion: Long = 0,
) : UpstreamCredential, ChannelKeyDailyQuotaTarget {

    override val enabled: Boolean get() = state == ChannelKeyState.ACTIVE
    val credentialSet: Boolean get() = credentialCiphertext.isNotBlank()

    /** 只有临时停用会到期自动恢复。 */
    val autoRecoverable: Boolean get() = state == ChannelKeyState.AUTO_TEMPORARY

    /**
     * 是否允许路由。临时停用到期即视为可用，不依赖后台清理任务；
     * 人工停用与永久停用永不自动放行。
     */
    override fun isRoutable(now: Long): Boolean = state.isRoutableAt(autoDisableUntil, probeUntil, now)

    /**
     * 临时停用密钥在 [now] 之后变得可路由的时间点，条件是 [isRoutable] 里两个时间都要满足：
     * 停用到期时间与仍在生效的探测租约，取较晚者。
     *
     * 返回 null 表示这条密钥不会自行恢复（人工/永久停用、缺少到期时间，或 [now] 时已可路由），
     * 调用方据此决定是否给出重试提示。
     */
    fun recoveryAt(now: Long): Long? {
        if (state != ChannelKeyState.AUTO_TEMPORARY) return null
        if (isRoutable(now)) return null
        val until = autoDisableUntil ?: return null
        return maxOf(until, probeUntil ?: until)
    }

    override fun supports(upstreamModel: String): Boolean = upstreamModel in models
}

data class ChannelRecord(
    val id: String,
    val name: String,
    val baseUrl: String,
    val authType: String,
    val protocols: List<GatewayProtocol>,
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val modelMappings: List<ChannelModelRecord> = emptyList(),
    val keys: List<ChannelKeyRecord> = emptyList(),
    val egressProxies: List<ChannelEgressProxy> = emptyList(),
    val requestOverrides: UpstreamRequestOverrides = UpstreamRequestOverrides(),
    val quota: ChannelQuotaSettings = ChannelQuotaSettings(),
    /** 仅供额度插件使用，不加入模型转发密钥集合。 */
    val quotaCredential: EncryptedCredential? = null,
    /** Optional per-protocol overrides; an absent entry inherits [authType]. */
    val protocolAuthTypes: Map<String, String> = emptyMap(),
    /** Optional per-protocol base URL overrides; an absent entry inherits [baseUrl]. */
    val protocolBaseUrls: Map<String, String> = emptyMap(),
    /** 渠道级密钥自动禁用策略的形态：继承全局、自定义（未命中回落全局）或关闭。 */
    val keyDisableMode: ChannelKeyDisableMode = ChannelKeyDisableMode.INHERIT,
    /** 共享模型映射和透传策略的乐观锁版本，单独启停渠道不影响版本。 */
    val modelMappingRevision: Long = 0,
    /** 仅接受同协议、同名模型，转发调用方原始请求体。 */
    val requestPassthrough: Boolean = false,
    /** 仅在该渠道透传时额外放行的业务请求头名称。 */
    val requestPassthroughHeaders: List<String> = emptyList(),
    /** 仅在已开启透传且支持原生 Responses 的渠道生效。 */
    val responsesWebSocket: Boolean = false,
) {
    /** 是否配置了渠道级策略；只有继承全局时为 false。 */
    val keyDisablePolicySet: Boolean get() = keyDisableMode != ChannelKeyDisableMode.INHERIT

    fun baseUrlFor(protocol: GatewayProtocol?): String = effectiveBaseUrl(baseUrl, protocolBaseUrls, protocol)

    fun canForwardModel(mapping: ChannelModelRecord): Boolean =
        !requestPassthrough || mapping.publicModelId == mapping.upstreamModel

    /** 解析该渠道下指定模型映射的有效协议列表；未配置覆盖时继承渠道协议。 */
    fun protocolsFor(mapping: ChannelModelRecord?): List<GatewayProtocol> {
        val override = mapping?.protocols ?: return protocols
        val allowed = protocols.toSet()
        return override.filter { it in allowed }.distinct()
    }

    /** 解析该渠道下指定上游模型的有效协议列表；未配置覆盖时继承渠道协议。 */
    fun protocolsFor(upstreamModel: String): List<GatewayProtocol> =
        protocolsFor(modelMappings.firstOrNull { it.upstreamModel == upstreamModel })

    val models: List<String> get() = modelMappings.filter { it.catalogActive }.map { it.upstreamModel }

    /** 展示用授权范围，不受短暂冷却、额度或渠道总开关影响，也不裁剪完整目录。 */

    /**
     * 支持指定上游模型的可路由密钥，按名称和 id 稳定排序。
     * 临时停用到期后重新参与路由，人工与永久停用永不参与。
     */
    fun keysFor(upstreamModel: String, now: Long = System.currentTimeMillis()): List<ChannelKeyRecord> = keys
        .asSequence()
        .filter { it.isRoutable(now) && it.supports(upstreamModel) }
        .sortedWith(compareBy({ it.name }, { it.id }))
        .toList()

    fun credentialsFor(upstreamModel: String, now: Long = System.currentTimeMillis()): List<UpstreamCredential> =
        keys
            .asSequence()
            .filter { it.isRoutable(now) && it.supports(upstreamModel) }
            .sortedWith(compareBy({ it.name }, { it.id }))
            .toList()

    fun routableCredentialCount(now: Long = System.currentTimeMillis()): Int {
        val authorized = models.toSet()
        return keys.count { credential ->
            credential.isRoutable(now) && authorized.any(credential::supports)
        }
    }
}
