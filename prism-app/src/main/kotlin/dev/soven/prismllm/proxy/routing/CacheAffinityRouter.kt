package dev.soven.prismllm.proxy.routing

import com.google.common.base.Ticker
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import dev.soven.prismllm.config.RoutingAffinityConfig
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 进程内缓存亲和表。
 *
 * 亲和键来自 `prompt_cache_key`、显式会话头，或网关按首条用户消息派生的调用方会话；
 * 没有稳定键的请求继续严格按模型路由顺序尝试，避免一次性请求被随机分到不同上游。亲和只决定"先试谁"，
 * 失败后仍按已解析候选顺序回退，且不扩大候选集合。
 */
class CacheAffinityRouter(
    private val policy: RoutingAffinityConfig,
    ticker: Ticker = Ticker.systemTicker(),
) {
    private data class CredentialKey(
        val channelId: String,
        val credentialId: String,
    )

    private val homes: Cache<String, CredentialKey> = CacheBuilder.newBuilder()
        .maximumSize(policy.maxEntries.toLong())
        .expireAfterAccess(policy.ttlMs, TimeUnit.MILLISECONDS)
        .ticker(ticker)
        .build()

    val enabled: Boolean get() = policy.enabled

    /**
     * 生成稳定的亲和键：调用方 + 对外模型 + 路由 revision + 显式缓存键/会话。
     * 路由 revision 变化时键随之变化，管理员保存的新顺序立即生效。
     */
    fun affinityKey(
        clientKeyId: String,
        model: String,
        routeRevision: Long,
        promptCacheKey: String?,
        sessionId: String?,
    ): String? {
        if (!policy.enabled) return null
        val source = promptCacheKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: sessionId?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        digest.updatePart("cache-affinity-v1")
        digest.updatePart(clientKeyId)
        digest.updatePart(model)
        digest.updatePart(routeRevision.toString())
        digest.updatePart(source)
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /**
     * 把亲和 home 提前到候选首位，其余候选保持传入顺序。
     *
     * 没有 home 时选择当前负载最低的候选；负载相同时保留模型路由顺序，让低并发流量
     * 集中在一个账号复用缓存，负载上升后再自然分流。
     */
    fun order(
        affinityKey: String?,
        candidates: List<RouteCandidate>,
        loadScore: (RouteCandidate) -> Long,
    ): List<RouteCandidate> {
        if (!policy.enabled || affinityKey == null || candidates.size < 2) return candidates
        val cached = homes.getIfPresent(affinityKey)
        val home = cached?.let { key -> candidates.firstOrNull { it.credentialKey() == key } }
        if (home != null) return listOf(home) + candidates.filter { it !== home }
        // home 只是暂时不可用（冷却/窗口/额度）时保留原亲和，不把临时回退固化成新 home。
        if (cached != null) return candidates

        val scores = candidates.map { it to loadScore(it) }
        val minimum = scores.minOfOrNull { it.second } ?: return candidates
        val chosen = scores.firstOrNull { it.second == minimum }?.first ?: return candidates
        homes.put(affinityKey, chosen.credentialKey())
        return listOf(chosen) + candidates.filter { it !== chosen }
    }

    /** 同一 home 成功时只保留原 TTL；fallback 成功后立即把 fallback 记为新的 home。 */
    fun recordSuccess(affinityKey: String?, candidate: RouteCandidate) {
        if (!policy.enabled || affinityKey == null) return
        val key = candidate.credentialKey()
        if (homes.getIfPresent(affinityKey) != key) homes.put(affinityKey, key)
    }

    /** 当前 home 失败时立即失效，下一次请求重新选择；其他候选失败不影响 home。 */
    fun recordFailure(affinityKey: String?, candidate: RouteCandidate) {
        if (!policy.enabled || affinityKey == null) return
        if (homes.getIfPresent(affinityKey) == candidate.credentialKey()) homes.invalidate(affinityKey)
    }

    private fun MessageDigest.updatePart(value: String) {
        update(value.toByteArray(Charsets.UTF_8))
        update(0.toByte())
    }

    private fun RouteCandidate.credentialKey() = CredentialKey(channel.id, credential.id)
}
