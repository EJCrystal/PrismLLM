package dev.soven.prismllm.config

/**
 * 缓存亲和路由配置。
 *
 * 同一稳定缓存键或会话在空闲 TTL 内优先复用上次成功的上游凭据；只有该凭据不再可用
 * 或上游失败时才按保存顺序回退。亲和只改变已解析候选的相对顺序，不扩大候选集合。
 */
data class RoutingAffinityConfig(
    val enabled: Boolean = true,
    /** 亲和键的空闲过期时间；持续使用的会话会刷新，避免活跃对话被周期性重排。 */
    val ttlMs: Long = 900_000,
    /** 单实例最多保留的缓存键数量；超过后按大小淘汰。 */
    val maxEntries: Int = 20_000,
) {
    init {
        require(ttlMs in MIN_TTL_MS..MAX_TTL_MS) {
            "ROUTING_AFFINITY_TTL_MS 必须在 $MIN_TTL_MS..$MAX_TTL_MS 之间"
        }
        require(maxEntries in MIN_ENTRIES..MAX_ENTRIES) {
            "ROUTING_AFFINITY_MAX_ENTRIES 必须在 $MIN_ENTRIES..$MAX_ENTRIES 之间"
        }
    }

    companion object {
        const val MIN_TTL_MS = 10_000L
        const val MAX_TTL_MS = 86_400_000L
        const val MIN_ENTRIES = 100
        const val MAX_ENTRIES = 1_000_000

        fun fromEnv(env: Map<String, String>): RoutingAffinityConfig {
            fun value(name: String, default: String): String =
                env[name]?.takeIf { it.isNotBlank() } ?: default

            fun longValue(name: String, default: Long): Long =
                value(name, default.toString()).toLongOrNull()
                    ?: error("环境变量 $name 必须是整数")

            val ttlMs = longValue("ROUTING_AFFINITY_TTL_MS", 900_000)
            val maxEntries = longValue("ROUTING_AFFINITY_MAX_ENTRIES", 20_000)
            require(ttlMs in MIN_TTL_MS..MAX_TTL_MS) {
                "ROUTING_AFFINITY_TTL_MS 必须在 $MIN_TTL_MS..$MAX_TTL_MS 之间"
            }
            require(maxEntries in MIN_ENTRIES.toLong()..MAX_ENTRIES.toLong()) {
                "ROUTING_AFFINITY_MAX_ENTRIES 必须在 $MIN_ENTRIES..$MAX_ENTRIES 之间"
            }
            return RoutingAffinityConfig(
                enabled = value("ROUTING_AFFINITY_ENABLED", "true").toBooleanStrictOrNull()
                    ?: error("ROUTING_AFFINITY_ENABLED 必须是 true 或 false"),
                ttlMs = ttlMs,
                maxEntries = maxEntries.toInt(),
            )
        }
    }
}
