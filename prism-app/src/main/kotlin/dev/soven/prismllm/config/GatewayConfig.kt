package dev.soven.prismllm.config

import java.nio.file.Path
import java.util.Base64
import dev.soven.prismllm.requestlog.domain.HealthPolicy
import dev.soven.prismllm.requestlog.domain.RetentionPolicy
import dev.soven.prismllm.resilience.CooldownPolicy
import dev.soven.prismllm.spi.iq.IqJudge

/**
 * 网关运行配置。所有值来自环境变量，启动期完成校验，运行期不再读取环境。
 *
 * @author 文杰
 * @since 2026-10-21
 */
data class GatewayConfig(
    val port: Int,
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val masterKey: ByteArray,
    val adminUsername: String,
    val adminPassword: String,
    val corsOrigins: List<String>,
    val requestBodyLimitBytes: Long,
    val connectTimeoutMs: Long,
    val firstTokenTimeoutMs: Long,
    val idleTimeoutMs: Long,
    val totalTimeoutMs: Long,
    val maxAttempts: Int,
    /** 显式缓存键/会话的进程内亲和；不影响没有稳定键的请求。 */
    val routingAffinity: RoutingAffinityConfig = RoutingAffinityConfig(),
    val drainTimeoutMs: Long,
    val staticDir: Path,
    val cookieSecure: Boolean,
    val retention: RetentionPolicy,
    val cooldown: CooldownPolicy = CooldownPolicy(),
    /** 渠道健康度大盘的延迟判定阈值；与冷却阈值独立，互不影响。 */
    val health: HealthPolicy = HealthPolicy(),
    val keyOutcomeWaitMs: Long = 150,
    val keyAutoRecoveryIntervalMs: Long = 30_000,
    val upstreamHeaderRefreshIntervalMs: Long = 3_600_000,
    val upstreamHeaderCatalogUrl: String? = null,
    val upstreamHeaderRefreshEnabled: Boolean = true,
    /** 可信额度插件 JAR 所在目录；不存在时视为空目录。 */
    val quotaPluginDir: Path = Path.of("plugins"),
    /** 部署级开关：是否启用智商检测功能及题库/运行接口。 */
    val iqTestEnabled: Boolean = true,
    /** 部署级开关：是否启用指纹检测参考库加载及运行接口。 */
    val fingerprintEnabled: Boolean = true,
    /** 智商检测的 HTML 作品是否交给满血AI 分类。关闭时 manxue 判分器不注册。 */
    val manxueEnabled: Boolean = true,
    val manxueApiBaseUrl: String = "https://manxue.ai",
    val manxueTimeoutMs: Long = 60_000,
    val iqDefaultJudge: String = "local",
    val iqJudgeTimeoutMs: Long = 60_000,
    val iqJudgePluginDir: Path = Path.of("plugins/iq-judges"),
    /**
     * 智商检测单次等待上游的默认超时；为空时使用题目内置默认值（图形题 180 秒、推理题 120 秒）。
     * 单次检测的 timeoutMs 仍可覆盖它，但任何来源都不能超过 [IQ_TEST_TIMEOUT_MAX_MS]。
     */
    val iqTestTimeoutMs: Long? = null,
    val trustedProxyNetworks: List<TrustedProxyNetwork> = emptyList(),
    /** Responses 内置 web_search 的网关代执行配置。 */
    val webSearch: WebSearchConfig = WebSearchConfig(),
    val databasePoolSize: Int = 10,
    val sseLineLimitBytes: Int = 4 * 1024 * 1024,
    val ssePrefixLimitBytes: Int = 2 * 1024 * 1024,
    val upstreamBodyLimitBytes: Int = 32 * 1024 * 1024,
    val responsesWsMaxConnections: Int = 128,
    val responsesWsMaxConnectionsPerKey: Int = 8,
    val durableWriteDirectory: Path = Path.of("data/compensation"),
    /** 动态参考价目录。后台预热和按需查询使用同一个数据源。 */
    val modelPriceCatalogUrl: String = DEFAULT_MODEL_PRICE_CATALOG_URL,
    /** 仅在部署方显式配置时覆盖 Persistent 请求的单次总超时。 */
    val persistentTotalTimeoutMs: Long? = null,
) {
    companion object {
        internal const val DEFAULT_MODEL_PRICE_CATALOG_URL = "https://models.dev/catalog.json"

        /** 智商检测单次等待上游的硬上限；题目默认、环境变量与单次请求覆盖都不能超过它。 */
        const val IQ_TEST_TIMEOUT_MAX_MS = 600_000L

        fun fromEnv(env: Map<String, String> = System.getenv()): GatewayConfig {
            fun value(name: String, default: String? = null): String =
                env[name]?.takeIf { it.isNotBlank() }
                    ?: default
                    ?: error("缺少必填环境变量 $name")

            fun longValue(name: String, default: Long): Long =
                value(name, default.toString()).toLongOrNull()
                    ?: error("环境变量 $name 必须是整数")

            fun byteLimit(name: String, defaultMiB: Int): Int {
                val bytes = longValue(name, defaultMiB * 1024L * 1024)
                require(bytes in 1 until Int.MAX_VALUE.toLong()) { "$name 必须在 1..2147483646 之间" }
                return bytes.toInt()
            }

            fun connectionLimit(name: String, default: Int) = longValue(name, default.toLong()).also {
                require(it in 1..100_000) { "$name 必须在 1..100000 之间" }
            }.toInt()

            val masterKeyText = value("GATEWAY_MASTER_KEY")
            val masterKey = runCatching { Base64.getDecoder().decode(masterKeyText) }
                .getOrElse { error("GATEWAY_MASTER_KEY 必须是 Base64 编码的 32 字节密钥") }
            require(masterKey.size == 32) { "GATEWAY_MASTER_KEY 必须是 Base64 编码的 32 字节密钥" }

            val maxAttempts = longValue("MAX_ATTEMPTS", 2).toInt()
            require(maxAttempts in 1..10) { "MAX_ATTEMPTS 必须在 1..10 之间" }
            val cooldownTransientBaseMs = longValue("COOLDOWN_TRANSIENT_BASE_MS", 30_000)
            val cooldownTransientMaxMs = longValue("COOLDOWN_TRANSIENT_MAX_MS", 600_000)
            val cooldownRateLimitDefaultMs = longValue("COOLDOWN_RATE_LIMIT_DEFAULT_MS", 30_000)
            val cooldownRateLimitMaxMs = longValue("COOLDOWN_RATE_LIMIT_MAX_MS", 60_000)
            val cooldownAuthFailureMs = longValue("COOLDOWN_AUTH_FAILURE_MS", 600_000)
            val ttftSlowThresholdMs = longValue("TTFT_SLOW_THRESHOLD_MS", 10_000)
            val ttftSlowStreak = longValue("TTFT_SLOW_STREAK", 3).toInt()
            // 大盘阈值与冷却阈值解耦，默认值固定；P50 默认值不会高于 P95 阈值。
            val healthSlowFirstTokenMs = longValue("HEALTH_SLOW_FIRST_TOKEN_MS", 30_000)
            val healthSlowP50FirstTokenMs = longValue("HEALTH_SLOW_P50_FIRST_TOKEN_MS", minOf(10_000L, healthSlowFirstTokenMs))
            val keyAutoRecoveryIntervalMs = longValue("KEY_AUTO_RECOVERY_INTERVAL_MS", 30_000)
            val upstreamHeaderRefreshIntervalMs = longValue("UPSTREAM_HEADER_REFRESH_INTERVAL_MS", 3_600_000)
            val manxueTimeoutMs = longValue("MANXUE_TIMEOUT_MS", 60_000)
            val iqJudgeTimeoutMs = longValue("IQ_JUDGE_TIMEOUT_MS", 60_000)
            require(iqJudgeTimeoutMs in 1_000..300_000) { "IQ_JUDGE_TIMEOUT_MS 必须在 1000..300000 之间" }
            // 留空时沿用题目各自的默认超时；显式配置时统一覆盖所有题目的默认值。
            val iqTestTimeoutMs = env["IQ_TEST_TIMEOUT_MS"]?.takeIf { it.isNotBlank() }?.let { raw ->
                raw.toLongOrNull() ?: error("环境变量 IQ_TEST_TIMEOUT_MS 必须是整数")
            }
            require(iqTestTimeoutMs == null || iqTestTimeoutMs in 1_000..IQ_TEST_TIMEOUT_MAX_MS) {
                "IQ_TEST_TIMEOUT_MS 必须在 1000..$IQ_TEST_TIMEOUT_MAX_MS 之间"
            }
            val iqDefaultJudge = value("IQ_DEFAULT_JUDGE", "local")
            require(Regex(IqJudge.ID_PATTERN).matches(iqDefaultJudge)) {
                "IQ_DEFAULT_JUDGE 必须是合法的判分器 ID"
            }
            require(cooldownTransientBaseMs in 1_000..3_600_000) { "COOLDOWN_TRANSIENT_BASE_MS 必须在 1000..3600000 之间" }
            require(cooldownTransientMaxMs in cooldownTransientBaseMs..86_400_000) {
                "COOLDOWN_TRANSIENT_MAX_MS 必须在 COOLDOWN_TRANSIENT_BASE_MS..86400000 之间"
            }
            require(cooldownRateLimitDefaultMs in 1_000..600_000) { "COOLDOWN_RATE_LIMIT_DEFAULT_MS 必须在 1000..600000 之间" }
            require(cooldownRateLimitMaxMs in cooldownRateLimitDefaultMs..3_600_000) {
                "COOLDOWN_RATE_LIMIT_MAX_MS 必须在 COOLDOWN_RATE_LIMIT_DEFAULT_MS..3600000 之间"
            }
            require(cooldownAuthFailureMs in 10_000..86_400_000) { "COOLDOWN_AUTH_FAILURE_MS 必须在 10000..86400000 之间" }
            require(ttftSlowThresholdMs in 100..600_000) { "TTFT_SLOW_THRESHOLD_MS 必须在 100..600000 之间" }
            require(ttftSlowStreak in 1..100) { "TTFT_SLOW_STREAK 必须在 1..100 之间" }
            require(healthSlowFirstTokenMs in 100..600_000) { "HEALTH_SLOW_FIRST_TOKEN_MS 必须在 100..600000 之间" }
            require(healthSlowP50FirstTokenMs in 100..healthSlowFirstTokenMs) {
                "HEALTH_SLOW_P50_FIRST_TOKEN_MS 必须在 100..HEALTH_SLOW_FIRST_TOKEN_MS 之间"
            }
            require(keyAutoRecoveryIntervalMs in 1_000..3_600_000) {
                "KEY_AUTO_RECOVERY_INTERVAL_MS 必须在 1000..3600000 之间"
            }
            require(upstreamHeaderRefreshIntervalMs in 60_000..604_800_000) {
                "UPSTREAM_HEADER_REFRESH_INTERVAL_MS 必须在 60000..604800000 之间"
            }
            require(manxueTimeoutMs in 1_000..300_000) { "MANXUE_TIMEOUT_MS 必须在 1000..300000 之间" }
            val manxueApiBaseUrl = value("MANXUE_API_BASE_URL", "https://manxue.ai")
            require(manxueApiBaseUrl.startsWith("http://") || manxueApiBaseUrl.startsWith("https://")) {
                "MANXUE_API_BASE_URL 必须以 http:// 或 https:// 开头"
            }

            val webSearchProvider = value("WEB_SEARCH_PROVIDER", "tavily").trim().lowercase()
            val webSearchApiKey = env["WEB_SEARCH_API_KEY"]?.trim()?.takeIf { it.isNotEmpty() }
            val webSearchBaseUrl = env["WEB_SEARCH_BASE_URL"]?.trim()?.takeIf { it.isNotEmpty() }
            val webSearchDefaultEnabled = webSearchApiKey != null ||
                webSearchProvider == "searxng" && webSearchBaseUrl != null
            val webSearchEnabled = value("WEB_SEARCH_ENABLED", webSearchDefaultEnabled.toString())
                .toBooleanStrictOrNull()
                ?: error("WEB_SEARCH_ENABLED 必须是 true 或 false")
            val webSearchMaxResults = longValue("WEB_SEARCH_MAX_RESULTS", 6).toInt()
            val webSearchTimeoutMs = longValue("WEB_SEARCH_TIMEOUT_MS", 15_000)
            val webSearchMaxRounds = longValue("WEB_SEARCH_MAX_ROUNDS", 6).toInt()
            val webSearchMaxPageChars = longValue("WEB_SEARCH_MAX_PAGE_CHARS", 1_500).toInt()
            require(webSearchMaxResults in 1..20) { "WEB_SEARCH_MAX_RESULTS 必须在 1..20 之间" }
            require(webSearchTimeoutMs in 1_000..120_000) { "WEB_SEARCH_TIMEOUT_MS 必须在 1000..120000 之间" }
            require(webSearchMaxRounds in 1..10) { "WEB_SEARCH_MAX_ROUNDS 必须在 1..10 之间" }
            require(webSearchMaxPageChars in 100..10_000) { "WEB_SEARCH_MAX_PAGE_CHARS 必须在 100..10000 之间" }
            if (webSearchEnabled) {
                require(webSearchProvider in setOf("tavily", "brave", "exa", "deepseek", "searxng")) {
                    "WEB_SEARCH_PROVIDER 必须是 tavily、brave、exa、deepseek 或 searxng"
                }
                if (webSearchProvider == "searxng") {
                    require(webSearchBaseUrl != null) { "SearXNG 需要配置 WEB_SEARCH_BASE_URL" }
                } else {
                    require(webSearchApiKey != null) { "WEB_SEARCH_API_KEY 不能为空" }
                }
                webSearchBaseUrlError(
                    webSearchProvider,
                    webSearchBaseUrl,
                    requireHttps = webSearchProvider != "searxng",
                )?.let { throw IllegalArgumentException("WEB_SEARCH_BASE_URL: $it") }
            }

            return GatewayConfig(
                port = longValue("PORT", 8080).toInt(),
                databaseUrl = value("DATABASE_URL", "jdbc:postgresql://localhost:5432/llm_gateway"),
                databaseUser = value("DATABASE_USER", "llm_gateway"),
                databasePassword = value("DATABASE_PASSWORD", "llm_gateway"),
                masterKey = masterKey,
                adminUsername = value("ADMIN_USERNAME", "admin"),
                adminPassword = value("ADMIN_PASSWORD"),
                corsOrigins = value("CORS_ORIGINS", "").split(',').map { it.trim() }.filter { it.isNotEmpty() },
                requestBodyLimitBytes = longValue("REQUEST_BODY_LIMIT_BYTES", 10L * 1024 * 1024),
                connectTimeoutMs = longValue("CONNECT_TIMEOUT_MS", 30_000),
                firstTokenTimeoutMs = longValue("FIRST_TOKEN_TIMEOUT_MS", 120_000),
                idleTimeoutMs = longValue("IDLE_TIMEOUT_MS", 60_000),
                totalTimeoutMs = longValue("TOTAL_TIMEOUT_MS", 600_000),
                persistentTotalTimeoutMs = env["PERSISTENT_TOTAL_TIMEOUT_MS"]?.takeIf { it.isNotBlank() }?.let {
                    val timeout = it.toLongOrNull()
                    require(timeout != null && timeout in 1..Long.MAX_VALUE / 1_000_000) {
                        "PERSISTENT_TOTAL_TIMEOUT_MS 必须为可换算为纳秒的正整数"
                    }
                    timeout
                },
                maxAttempts = maxAttempts,
                routingAffinity = RoutingAffinityConfig.fromEnv(env),
                drainTimeoutMs = longValue("DRAIN_TIMEOUT_MS", 30_000),
                staticDir = Path.of(value("STATIC_DIR", "web/dist")),
                databasePoolSize = longValue("DATABASE_POOL_SIZE", 10).also {
                    require(it in 1..1024) { "DATABASE_POOL_SIZE 必须在 1..1024 之间" }
                }.toInt(),
                sseLineLimitBytes = byteLimit("SSE_LINE_LIMIT_BYTES", 4),
                ssePrefixLimitBytes = byteLimit("SSE_PREFIX_LIMIT_BYTES", 2),
                upstreamBodyLimitBytes = byteLimit("UPSTREAM_BODY_LIMIT_BYTES", 32),
                responsesWsMaxConnections = connectionLimit("RESPONSES_WS_MAX_CONNECTIONS", 128),
                responsesWsMaxConnectionsPerKey = connectionLimit("RESPONSES_WS_MAX_CONNECTIONS_PER_KEY", 8),
                durableWriteDirectory = Path.of(value("DURABLE_WRITE_DIRECTORY", "data/compensation")),
                cookieSecure = value("COOKIE_SECURE", "false").toBooleanStrictOrNull()
                    ?: error("COOKIE_SECURE 必须是 true 或 false"),
                retention = RetentionPolicy(
                    retentionDays = longValue("REQUEST_LOG_RETENTION_DAYS", 30).toInt(),
                    batchSize = longValue("REQUEST_LOG_CLEANUP_BATCH_SIZE", 5_000).toInt(),
                    cleanupEnabled = value("REQUEST_LOG_CLEANUP_ENABLED", "true").toBooleanStrictOrNull()
                        ?: error("REQUEST_LOG_CLEANUP_ENABLED 必须是 true 或 false"),
                    cleanupIntervalMs = longValue("REQUEST_LOG_CLEANUP_INTERVAL_MS", 3_600_000),
                ),
                cooldown = CooldownPolicy(
                    transientBaseMs = cooldownTransientBaseMs,
                    transientMaxMs = cooldownTransientMaxMs,
                    rateLimitDefaultMs = cooldownRateLimitDefaultMs,
                    rateLimitMaxMs = cooldownRateLimitMaxMs,
                    authFailureMs = cooldownAuthFailureMs,
                    ttftSlowThresholdMs = ttftSlowThresholdMs,
                    ttftSlowStreak = ttftSlowStreak,
                ),
                health = HealthPolicy(
                    slowFirstTokenMs = healthSlowFirstTokenMs,
                    slowP50FirstTokenMs = healthSlowP50FirstTokenMs,
                ),
                keyOutcomeWaitMs = longValue("KEY_OUTCOME_WAIT_MS", 150).also {
                    require(it in 0L..5_000L) { "KEY_OUTCOME_WAIT_MS 必须在 0..5000 之间" }
                },
                keyAutoRecoveryIntervalMs = keyAutoRecoveryIntervalMs,
                upstreamHeaderRefreshIntervalMs = upstreamHeaderRefreshIntervalMs,
                upstreamHeaderCatalogUrl = env["UPSTREAM_HEADER_CATALOG_URL"]?.takeIf { it.isNotBlank() },
                upstreamHeaderRefreshEnabled = value("UPSTREAM_HEADER_REFRESH_ENABLED", "true")
                    .toBooleanStrictOrNull()
                    ?: error("UPSTREAM_HEADER_REFRESH_ENABLED 必须是 true 或 false"),
                quotaPluginDir = Path.of(value("QUOTA_PLUGIN_DIR", "plugins")),
                iqTestEnabled = value("IQ_TEST_ENABLED", "true").toBooleanStrictOrNull()
                    ?: error("IQ_TEST_ENABLED 必须是 true 或 false"),
                fingerprintEnabled = value("FINGERPRINT_ENABLED", "true").toBooleanStrictOrNull()
                    ?: error("FINGERPRINT_ENABLED 必须是 true 或 false"),
                manxueEnabled = value("MANXUE_ENABLED", "true").toBooleanStrictOrNull()
                    ?: error("MANXUE_ENABLED 必须是 true 或 false"),
                manxueApiBaseUrl = manxueApiBaseUrl,
                manxueTimeoutMs = manxueTimeoutMs,
                iqDefaultJudge = iqDefaultJudge,
                iqJudgeTimeoutMs = iqJudgeTimeoutMs,
                iqJudgePluginDir = Path.of(value("IQ_JUDGE_PLUGIN_DIR", "plugins/iq-judges")),
                iqTestTimeoutMs = iqTestTimeoutMs,
                trustedProxyNetworks = runCatching { TrustedProxyNetwork.parseList(value("TRUSTED_PROXY_CIDRS", "")) }
                    .getOrElse { cause -> error("TRUSTED_PROXY_CIDRS 配置无效: ${cause.message}") },
                webSearch = WebSearchConfig(
                    enabled = webSearchEnabled,
                    provider = webSearchProvider,
                    apiKey = webSearchApiKey,
                    baseUrl = webSearchBaseUrl,
                    maxResults = webSearchMaxResults,
                    timeoutMs = webSearchTimeoutMs,
                    maxRounds = webSearchMaxRounds,
                    maxPageChars = webSearchMaxPageChars,
                ),
            )
        }
    }
}
