package dev.soven.prismllm.proxy.routing

import com.google.common.base.Ticker
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import dev.soven.prismllm.config.RoutingAffinityConfig
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.candidate.RouteCandidateKey
import dev.soven.prismllm.routing.domain.scheduling.CandidateScore
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
    /** home 及其写入版本；回写时据此识别"请求开始后 home 已被别人替换"，避免迟到结果覆盖新 home。 */
    private data class Home(
        val credential: CredentialKey,
        val version: Long,
    )

    private data class CredentialKey(val channelId: String, val credentialId: String)

    /**
     * 一次排序的结果：调整后的候选，以及当时 home 的版本。
     * 成功回写必须带上该版本；没有稳定键或候选不足两个时版本为 null，表示本次没有做亲和决策。
     */
    data class Order(
        val candidates: List<RouteCandidate>,
        val version: Long?,
    )

    private val homes: Cache<String, Home> = CacheBuilder.newBuilder()
        .maximumSize(policy.maxEntries.toLong())
        .expireAfterAccess(policy.ttlMs, TimeUnit.MILLISECONDS)
        .ticker(ticker)
        .build()
    private val versions = AtomicLong()

    val enabled: Boolean get() = policy.enabled

    /**
     * 生成稳定的亲和键：调用方 + 对外模型 + 路由指纹 + 显式缓存键/会话。
     * 路由指纹变化时键随之变化，管理员保存的新顺序立即生效。
     */
    fun affinityKey(
        clientKeyId: String,
        model: String,
        routeFingerprint: Long,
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
        digest.updatePart(routeFingerprint.toString())
        digest.updatePart(source)
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /**
     * 同分候选中把亲和 home 提前；不同评分时始终保留评分顺序。
     *
     * 没有 home 时选择评分最高的候选，让同分的低并发请求集中在一个账号复用缓存。
     * 同一凭据的多个上游模型别名整体提前并保持相邻，不与其它凭据交错。
     */
    fun order(
        affinityKey: String?,
        candidates: List<RouteCandidate>,
        pinnedChannelId: String? = null,
        chooseHome: Boolean = true,
        scores: Map<RouteCandidateKey, CandidateScore> = emptyMap(),
        preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    ): Order {
        if (!policy.enabled || affinityKey == null) return Order(candidates, null)
        val preferredIds = preferredChannelIds.distinct()
        val preferredSet = preferredIds.toSet()
        val preferredGroups = preferredIds.map { channelId -> candidates.filter { it.channel.id == channelId } }.filter { it.isNotEmpty() }
        val base = if (preferredGroups.isEmpty()) candidates else preferredGroups.flatten() + candidates.filter { it.channel.id !in preferredSet }
        val existing = homes.getIfPresent(affinityKey)
        // 单候选也要带上观察到的 home 版本：调用方仍会回写成功，不能绕过迟到结果保护。
        if (base.size < 2) return Order(base, existing?.version)
        val home = existing ?: run {
            if (!chooseHome) return Order(base, null)
            val proposed = Home(base.first().credentialKey(), versions.incrementAndGet())
            homes.asMap().putIfAbsent(affinityKey, proposed) ?: proposed
        }
        val firstPreferredGroup = preferredGroups.firstOrNull()
        val preferred = firstPreferredGroup ?: base
        val highestScore = preferred.maxOf { scores[it.key]?.total ?: 0.0 }
        val highestQuality = preferred.filter { (scores[it.key]?.total ?: 0.0) == highestScore }
        val highestLoad = highestQuality.maxOf { scores[it.key]?.load ?: 0.0 }
        if (highestQuality.any {
                (scores[it.key]?.load ?: 0.0) == highestLoad && it.credentialKey() == home.credential
            }
        ) {
            val preferredOrder = promote(home.credential, preferred)
            return Order(if (firstPreferredGroup != null) preferredOrder + base.filterNot { it in preferred } else preferredOrder, home.version)
        }
        // Home 不再可用或评分更低时不改变当前评分顺序。
        return Order(base, home.version)
    }

    /**
     * 同一 home 成功时只保留原 TTL；fallback 成功后把 fallback 记为新的 home。
     *
     * 只有本次排序观察到的 home 版本仍是最新时才能替换：并发请求中较早开始、较晚结束的尝试
     * 不能把 home 改回刚失败的凭据。home 为空（刚失效）时首个成功者成为新 home；
     * 没有观察版本时只能建立 home，不能覆盖已存在的不同 home。
     */
    fun recordSuccess(affinityKey: String?, version: Long?, candidate: RouteCandidate) {
        if (!policy.enabled || affinityKey == null) return
        val key = candidate.credentialKey()
        homes.asMap().compute(affinityKey) { _, current ->
            when {
                current?.credential == key -> current
                current != null && (version == null || version != current.version) -> current
                else -> Home(key, versions.incrementAndGet())
            }
        }
    }

    /** 当前 home 失败时立即失效；其他候选失败不影响 home。比较与删除原子完成，不误删并发写入的新 home。 */
    fun recordFailure(affinityKey: String?, candidate: RouteCandidate) {
        if (!policy.enabled || affinityKey == null) return
        val current = homes.getIfPresent(affinityKey) ?: return
        if (current.credential != candidate.credentialKey()) return
        homes.asMap().remove(affinityKey, current)
    }

    private fun promote(credential: CredentialKey, candidates: List<RouteCandidate>): List<RouteCandidate> {
        val (aliases, others) = candidates.partition { it.credentialKey() == credential }
        return aliases + others
    }

    private fun MessageDigest.updatePart(value: String) {
        update(value.toByteArray(Charsets.UTF_8))
        update(0.toByte())
    }

    private fun RouteCandidate.credentialKey() = CredentialKey(channel.id, credential.id)
}
