package dev.soven.prismllm.routing.domain.scheduling

import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import java.util.Random

data class CandidateLoadKey(val channelId: String, val keyId: String)

/** Metrics used by the adaptive strategy. Missing values are neutral. */
data class RouteCandidateStats(
    val samples: Long = 0,
    val successRate: Double? = null,
    val p95FirstTokenMs: Double? = null,
    val totalP95Ms: Double? = null,
    val liveSamples: Long = 0,
    val liveSuccessRate: Double? = null,
    val liveFirstTokenMs: Double? = null,
    val liveTotalMs: Double? = null,
)

fun interface RouteCandidateStatsProvider {
    fun stats(candidate: RouteCandidate): RouteCandidateStats
}

/**
 * Orders already-authorized candidates according to a per-model policy.
 * The scheduler never adds or removes candidates; it only changes their order.
 */
class CandidateScheduler {
    private val lock = Any()
    private val weightedState = HashMap<String, HashMap<String, Long>>()
    private val roundRobinState = HashMap<String, Int>()

    fun order(
        model: String,
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        seed: Long = System.nanoTime(),
        respectPriority: Boolean = true,
    ): List<RouteCandidate> {
        if (candidates.size < 2 || policy.strategy == RoutingStrategy.ORDERED) {
            return candidates.sortedBy { it.position }
        }
        if (policy.strategy == RoutingStrategy.ADAPTIVE && candidates.all { candidate ->
                val value = stats.stats(candidate)
                value.samples < 20 && value.liveSamples < 5 &&
                    (occupancy[CandidateLoadKey(candidate.channel.id, candidate.credential.id)] ?: 0) == 0
            }
        ) {
            return candidates.sortedBy { it.position }
        }
        val soft = respectPriority && policy.priorityMode == RoutingPriorityMode.SOFT &&
            (policy.strategy == RoutingStrategy.WEIGHTED || policy.strategy == RoutingStrategy.ADAPTIVE)
        return if (soft) {
            scoredOrder(candidates, policy, seed) { softScore(it, candidates, stats, occupancy, stream) }
        } else {
            orderHard(model, candidates, policy, stats, occupancy, stream, seed, respectPriority)
        }
    }

    private fun orderHard(
        model: String,
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        seed: Long,
        respectPriority: Boolean,
    ): List<RouteCandidate> {
        val buckets = if (respectPriority) {
            candidates.groupBy { it.channel.priority to it.credential.priority }
                .toSortedMap(compareBy({ it.first }, { it.second }))
        } else {
            mapOf((0 to 0) to candidates)
        }
        val ordered = mutableListOf<RouteCandidate>()
        for ((bucket, items) in buckets) {
            val stateKey = if (respectPriority) "$model|$bucket" else "$model|all"
            ordered += when (policy.strategy) {
                RoutingStrategy.ORDERED -> items.sortedBy { it.position }
                RoutingStrategy.WEIGHTED -> weightedOrder(stateKey, items)
                RoutingStrategy.ADAPTIVE -> scoredOrder(items, policy, seed) { hardScore(it, items, stats, occupancy, stream) }
                RoutingStrategy.ROUND_ROBIN -> roundRobinOrder(stateKey, items)
                RoutingStrategy.LEAST_BUSY -> items.sortedWith(
                    compareBy({ occupancy[CandidateLoadKey(it.channel.id, it.credential.id)] ?: 0 }, { it.position }),
                )
            }
        }
        return ordered
    }

    private fun credentialGroups(candidates: List<RouteCandidate>) = candidates.sortedBy { it.position }
        .groupBy { it.channel.id to it.credential.id }.values.toList()

    private data class ScoredGroup(val candidates: List<RouteCandidate>, val score: Double)

    private fun scoredOrder(
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        seed: Long,
        score: (RouteCandidate) -> Double,
    ): List<RouteCandidate> {
        val groups = credentialGroups(candidates)
            .map { group -> ScoredGroup(group, group.map(score).average()) }
            .sortedByDescending { it.score }
        val draws = if (policy.topK <= 0) groups.size else policy.topK.coerceAtMost(groups.size)
        val poolSize = if (policy.strategy == RoutingStrategy.ADAPTIVE) draws else groups.size
        val ordered = weightedRandom(groups.take(poolSize), draws, seed) + groups.drop(poolSize)
        return ordered.flatMap { it.candidates }
    }

    private fun weightedOrder(key: String, candidates: List<RouteCandidate>): List<RouteCandidate> {
        // 同一凭据的多个上游别名按凭据组成一组参与平滑加权轮询，避免别名数量放大凭据权重。
        val groups = credentialGroups(candidates)
            .map { group ->
                WeightedGroup(
                    id = "${group.first().channel.id}|${group.first().credential.id}",
                    candidates = group,
                    weight = group.first().credential.weight.coerceAtLeast(1).toLong(),
                )
            }
        synchronized(lock) {
            val current = weightedState.getOrPut(key) { HashMap() }
            val total = groups.sumOf { it.weight }.coerceAtLeast(1)
            groups.forEach { group -> current[group.id] = (current[group.id] ?: 0L) + group.weight }
            val selected = groups.maxWithOrNull(
                compareBy<WeightedGroup> { current[it.id] ?: 0L }.thenBy { -it.candidates.first().position },
            ) ?: return candidates
            current[selected.id] = (current[selected.id] ?: 0L) - total
            return selected.candidates + groups.filter { it.id != selected.id }.flatMap { it.candidates }
        }
    }

    private data class WeightedGroup(
        val id: String,
        val candidates: List<RouteCandidate>,
        val weight: Long,
    )

    private fun roundRobinOrder(key: String, candidates: List<RouteCandidate>): List<RouteCandidate> {
        // 同一凭据的多个上游别名保持相邻；只轮换凭据组，避免把别名拆散到不同候选之间。
        val groups = credentialGroups(candidates)
        synchronized(lock) {
            val index = (roundRobinState[key] ?: 0) % groups.size
            roundRobinState[key] = (index + 1) % groups.size
            return groups.drop(index).flatten() + groups.take(index).flatten()
        }
    }

    private fun hardScore(
        candidate: RouteCandidate,
        candidates: List<RouteCandidate>,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
    ): Double {
        val metrics = metrics(candidate, stats, stream)
        val maxWeight = candidates.maxOf { it.credential.weight.coerceAtLeast(1) }.coerceAtLeast(1)
        val maxLoad = candidates.maxOf { occupancy[CandidateLoadKey(it.channel.id, it.credential.id)] ?: 0 }.coerceAtLeast(1)
        val load = occupancy[CandidateLoadKey(candidate.channel.id, candidate.credential.id)] ?: 0
        val loadScore = 1.0 - (load.toDouble() / maxLoad).coerceIn(0.0, 1.0)
        val weightScore = candidate.credential.weight.coerceAtLeast(1).toDouble() / maxWeight
        return 0.40 * metrics.success + 0.30 * metrics.latency + 0.20 * loadScore + 0.10 * weightScore
    }

    private fun softScore(
        candidate: RouteCandidate,
        candidates: List<RouteCandidate>,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
    ): Double {
        val metrics = metrics(candidate, stats, stream)
        val maxWeight = candidates.maxOf { it.credential.weight.coerceAtLeast(1) }.coerceAtLeast(1)
        val maxLoad = candidates.maxOf { occupancy[CandidateLoadKey(it.channel.id, it.credential.id)] ?: 0 }.coerceAtLeast(1)
        val load = occupancy[CandidateLoadKey(candidate.channel.id, candidate.credential.id)] ?: 0
        val loadScore = 1.0 - (load.toDouble() / maxLoad).coerceIn(0.0, 1.0)
        val weightScore = candidate.credential.weight.coerceAtLeast(1).toDouble() / maxWeight
        val priorities = candidates.map { it.channel.priority.toLong() + it.credential.priority.toLong() }
        val minPriority = priorities.minOrNull() ?: 0L
        val maxPriority = priorities.maxOrNull() ?: 0L
        val priorityScore = if (maxPriority == minPriority) 1.0 else {
            val priority = candidate.channel.priority.toLong() + candidate.credential.priority.toLong()
            1.0 - ((priority - minPriority).toDouble() / (maxPriority - minPriority))
        }
        return 0.25 * priorityScore + 0.15 * weightScore + 0.30 * metrics.success + 0.20 * metrics.latency + 0.10 * loadScore
    }

    private data class Metrics(val success: Double, val latency: Double)

    private fun metrics(candidate: RouteCandidate, stats: RouteCandidateStatsProvider, stream: Boolean): Metrics {
        val value = stats.stats(candidate)
        val success = when {
            value.liveSamples >= 5 -> value.liveSuccessRate ?: 0.5
            value.samples >= 20 -> value.successRate ?: 0.5
            else -> 0.5
        }
        val liveLatency = if (stream) value.liveFirstTokenMs else value.liveTotalMs
        val historicalLatency = if (stream) value.p95FirstTokenMs else value.totalP95Ms
        val latencyMs = liveLatency?.takeIf { value.liveSamples >= 5 && it > 0 }
            ?: historicalLatency?.takeIf { value.samples >= 20 }
        val threshold = if (stream) 30_000.0 else 60_000.0
        val latency = if (latencyMs == null || latencyMs <= 0) 0.5 else 1.0 - (latencyMs / threshold).coerceIn(0.0, 1.0)
        return Metrics(success.coerceIn(0.0, 1.0), latency)
    }

    private fun weightedRandom(
        groups: List<ScoredGroup>,
        draws: Int,
        seed: Long,
    ): List<ScoredGroup> {
        val pool = groups.toMutableList()
        val random = Random(seed)
        val ordered = mutableListOf<ScoredGroup>()
        repeat(draws) {
            val min = pool.minOf { it.score }
            val weights = pool.map { it.score - min + 1.0 }
            val total = weights.sum()
            var pick = random.nextDouble() * total
            var index = 0
            for (i in pool.indices) {
                pick -= weights[i]
                if (pick <= 0.0) {
                    index = i
                    break
                }
            }
            ordered += pool.removeAt(index)
        }
        return ordered + pool
    }

}
