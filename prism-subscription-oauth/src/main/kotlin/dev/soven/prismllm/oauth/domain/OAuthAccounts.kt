package dev.soven.prismllm.oauth.domain

import dev.soven.prismllm.shared.domain.OAuthProvider
import dev.soven.prismllm.shared.domain.UpstreamCredential
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.saturatedAdd
import kotlinx.serialization.Serializable

/**
 * 订阅账号的刷新状态。REAUTH_REQUIRED 表示 refresh token 已失效，只能由管理员重新导入。
 *
 * @author 文杰
 * @since 2026-11-06
 */
enum class OAuthAuthState(val value: String) {
    ACTIVE("ACTIVE"),
    REAUTH_REQUIRED("REAUTH_REQUIRED"),
    ;

    companion object {
        fun fromValue(value: String): OAuthAuthState? = entries.firstOrNull { it.value == value }
    }
}

enum class OAuthAccountAuthMethod(val value: String) {
    OAUTH("oauth"),
    AGY("agy"),
    ;

    companion object {
        fun fromValue(value: String): OAuthAccountAuthMethod? = entries.firstOrNull { it.value == value }
    }
}

/** 同一渠道同一优先级档位内的订阅账号排序策略。 */
enum class OAuthRoutingStrategy(val value: String) {
    ROUND_ROBIN("round_robin"),
    DRAIN("drain"),
    LEAST_USED("least_used"),
    PACE("pace"),
    ;

    companion object {
        fun fromValue(value: String): OAuthRoutingStrategy? =
            entries.firstOrNull { it.value == value.trim().lowercase() }
    }
}

/**
 * 账号自己的上游模型目录条目。不同账号的开通方式不同，上游返回的模型集合也不同，
 * 因此目录按账号保存；[upstreamModel] 是实际可调用的变体 id，
 * [canonicalModelId] 是聚合后的对外模型 id（与渠道映射规则一致）。
 */
@Serializable
data class OAuthAccountModelCatalogEntry(
    val upstreamModel: String,
    val canonicalModelId: String? = null,
    /** 上游展示名（如 ChatGPT 目录的 display_name）；无展示语义时为 null。 */
    val displayName: String? = null,
)

/**
 * 独立的订阅账号。长期 refresh token、短期 access token、调度策略、额度与渠道关联
 * 都保存在账号自身，不再依附于 channel_keys。
 *
 * @author 文杰
 * @since 2026-11-06
 */
data class OAuthAccountRecord(
    override val id: String,
    override val name: String,
    val provider: OAuthProvider,
    val accountEmail: String? = null,
    val accountPlan: String? = null,
    /** 长期凭据只以密文形式在进程内传递，禁止解密后写入日志或响应。 */
    val refreshTokenCiphertext: String?,
    val refreshTokenNonce: String?,
    val refreshTokenKeyVersion: Int?,
    val authMethod: OAuthAccountAuthMethod = OAuthAccountAuthMethod.OAUTH,
    val agyProfileId: String? = null,
    val accessTokenCiphertext: String? = null,
    val accessTokenNonce: String? = null,
    val accessTokenKeyVersion: Int? = null,
    val accessTokenExpiresAt: Long? = null,
    val tokenType: String = "Bearer",
    val scope: String? = null,
    val authState: OAuthAuthState = OAuthAuthState.ACTIVE,
    override val enabled: Boolean = true,
    override val priority: Int = 1,
    /** 空列表表示继承所关联渠道的全部模型。 */
    override val models: List<String> = emptyList(),
    /**
     * 该账号从上游同步到的模型目录；null 表示尚未同步，沿用渠道目录。
     * 非 null 时，即使渠道里有该模型，只要目录里没有，账号也不能调度。
     */
    val modelCatalog: List<OAuthAccountModelCatalogEntry>? = null,
    val modelCatalogSyncedAt: Long? = null,
    val channelIds: Set<String> = emptySet(),
    val providerChannelPending: Boolean = false,
    val refreshFailureCount: Int = 0,
    val lastRefreshError: String? = null,
    val lastRefreshedAt: Long? = null,
    /** 账号级出口代理；刷新 access token 与调用上游必须使用同一个代理。 */
    val proxyUrl: String? = null,
    val policy: OAuthAccountPolicy = OAuthAccountPolicy(),
    /** ChatGPT 账号 id，来自 access token JWT，用于读取上游额度。 */
    val chatgptAccountId: String? = null,
    /** 最近一次上游额度读数；从未读取或读取失败时为 null。 */
    val quota: OAuthQuotaSnapshot? = null,
    val createdAt: Long,
    val updatedAt: Long,
    /** refresh token 的获取时间：首次导入/登录与重新授权时更新，日常 token 刷新不改变。 */
    val authorizedAt: Long = createdAt,
    val autoSyncModels: Boolean = false,
) : UpstreamCredential {
    override val isOAuth: Boolean get() = true
    val isAgy: Boolean get() = authMethod == OAuthAccountAuthMethod.AGY
    override val nativeProtocols: List<GatewayProtocol>?
        get() = listOf(GatewayProtocol.CHAT_COMPLETIONS).takeIf { isAgy }

    /**
     * 账号能调度的上游变体：既要在显式授权列表内（空列表表示不限制），
     * 也要在该账号自己同步到的目录内（未同步时不限制，沿用渠道目录）。
     */
    override fun supports(upstreamModel: String): Boolean =
        (models.isEmpty() || upstreamModel in models) &&
            (modelCatalog == null || modelCatalog.any { it.upstreamModel == upstreamModel })

    /**
     * 停用的账号不参与路由；等待重新授权的账号仍保留为候选，让数据面返回
     * `subscription_account_unavailable` 并继续尝试其他候选，而不是误报模型不存在。
     */
    override fun isRoutable(now: Long): Boolean = enabled

    val hasAccessToken: Boolean
        get() = accessTokenCiphertext != null && accessTokenNonce != null &&
            accessTokenKeyVersion != null && accessTokenExpiresAt != null

    val hasRefreshToken: Boolean
        get() = refreshTokenCiphertext != null && refreshTokenNonce != null && refreshTokenKeyVersion != null

    /**
     * 下次应该刷新的时间。短寿命 token 把提前量压到寿命的一半，避免每次请求都触发刷新。
     */
    fun refreshDueAt(refreshAheadMs: Long): Long {
        val expiresAt = accessTokenExpiresAt ?: return Long.MIN_VALUE
        val issuedAt = lastRefreshedAt ?: return expiresAt - refreshAheadMs
        val lifetime = (expiresAt - issuedAt).coerceAtLeast(0)
        val ahead = minOf(refreshAheadMs, maxOf(60_000, lifetime / 2))
        return expiresAt - ahead
    }
}

/**
 * 上游额度窗口。`usedPercent` 是 0..100 的使用比例，`resetsAt` 是 epoch millis。
 *
 * @author 文杰
 * @since 2026-11-06
 */
@Serializable
data class OAuthQuotaWindow(
    val usedPercent: Double,
    val windowSeconds: Int? = null,
    val resetsAt: Long? = null,
) {
    val remainingPercent: Double
        get() = (100.0 - usedPercent).coerceIn(0.0, 100.0)

    /** 窗口已用尽，且重置时间还没到。 */
    fun isExhausted(now: Long): Boolean = usedPercent >= 100.0 && (resetsAt == null || resetsAt > now)
}

/**
 * 上游额度快照。ChatGPT 的 `/wham/usage` 给出 5 小时与每周两个窗口，
 * 以及账号是否仍被允许请求、credits 余额和可重置额度次数。
 *
 * @author 文杰
 * @since 2026-11-06
 */
data class OAuthQuotaSnapshot(
    val primary: OAuthQuotaWindow? = null,
    val secondary: OAuthQuotaWindow? = null,
    val allowed: Boolean? = null,
    val creditsBalance: Double? = null,
    val creditsUnlimited: Boolean = false,
    val resetCredits: Int? = null,
    /** Antigravity 按模型家族分组的额度；ChatGPT 没有分组，留空。 */
    val groups: List<OAuthQuotaGroup> = emptyList(),
    val checkedAt: Long,
    val error: String? = null,
) {
    /** 额度用尽后仍可继续消耗 credits，不应按用尽处理。 */
    val hasCredits: Boolean
        get() = creditsUnlimited || (creditsBalance ?: 0.0) > 0.0

    /**
     * 额度用尽时预计恢复的时间。上游没有给出重置时间时，按 [fallbackMs] 保守拦截，
     * 至少不会在读数过期前继续打一个已知用尽的账号；[fallbackMs] 为 0 表示不拦截。
     */
    fun blockedUntil(now: Long, fallbackMs: Long = 0): Long? {
        if (hasCredits) return null
        val windows = listOfNotNull(primary, secondary)
        val exhausted = windows.filter { it.isExhausted(now) }
        if (exhausted.isEmpty()) return null
        val resets = exhausted.mapNotNull { it.resetsAt }
        if (resets.isNotEmpty()) return resets.maxOrNull()?.takeIf { it > now }
        return fallbackMs.takeIf { it > 0 }?.let { saturatedAdd(now, it) }
    }

    /** 读数是否仍可作为调度依据；过期读数只展示，不拦截。 */
    fun isFresh(now: Long, maxAgeMs: Long): Boolean = checkedAt > 0 && now - checkedAt <= maxAgeMs
}

/** 一组模型家族的上游额度，例如 Gemini 与 Claude/GPT 各自有 5h、weekly 窗口。 */
@Serializable
data class OAuthQuotaGroup(
    val name: String,
    val windows: List<OAuthQuotaWindow> = emptyList(),
)

/**
 * 解密后的短期 access token。
 *
 * @author 文杰
 * @since 2026-11-06
 */
data class OAuthAccessToken(
    val accessToken: String,
    val expiresAt: Long,
    val tokenType: String = "Bearer",
)

/**
 * 订阅账号级调度策略。窗口按账号统计，不区分模型，与上游订阅配额的作用域一致。
 * [windowLimit] 为 null 表示不限制窗口，只保留并发与 429 冷却。
 *
 * @author 文杰
 * @since 2026-11-06
 */
data class OAuthAccountPolicy(
    val windowLimit: Int? = null,
    val windowSeconds: Int = 10_800,
    val maxConcurrentRequests: Int = 1,
) {
    init {
        require(windowLimit == null || windowLimit in 1..100_000) {
            "账号窗口请求数必须在 1..100000 之间"
        }
        require(windowSeconds in 60..604_800) {
            "账号窗口时长必须在 60..604800 秒之间"
        }
        require(maxConcurrentRequests in 1..1_000) {
            "账号最大并发请求数必须在 1..1000 之间"
        }
    }
}

/**
 * 账号级调度状态快照。窗口命中是准入时间戳（epoch millis），按时间升序。
 *
 * @author 文杰
 * @since 2026-11-06
 */
data class OAuthWindowSnapshot(
    val accountId: String,
    val hits: List<Long> = emptyList(),
    val cooldownUntil: Long? = null,
    val consecutiveRateLimits: Int = 0,
    val updatedAt: Long,
)

/** 从数据库恢复的账号级状态，同时带回恢复时使用的策略。 */
data class OAuthStoredWindowState(
    val snapshot: OAuthWindowSnapshot,
    val policy: OAuthAccountPolicy,
)

/**
 * 账号级调度的实时视图，只用于管理面看板，不参与路由判定。
 */
data class OAuthAccountRuntimeState(
    val windowUsed: Int = 0,
    val cooldownUntil: Long? = null,
    val consecutiveRateLimits: Int = 0,
    val activeRequests: Int = 0,
    val quotaBlockedUntil: Long? = null,
)
