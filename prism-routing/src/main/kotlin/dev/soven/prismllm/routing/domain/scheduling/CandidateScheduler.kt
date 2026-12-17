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

    private val scoring = CandidateScoring()

    fun scores(
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        respectPriority: Boolean = true,
    ): Map<RouteCandidate, CandidateScore> =
        scoring.scores(candidates, policy, stats, occupancy, stream, respectPriority)

    fun order(
        model: String,
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        seed: Long = System.nanoTime(),
        respectPriority: Boolean = true,
    ): List<RouteCandidate> = schedule(model, candidates, policy, stats, occupancy, stream, seed, respectPriority).candidates

    fun schedule(
        model: String,
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        seed: Long = System.nanoTime(),
        respectPriority: Boolean = true,
    ): CandidateSchedule {
        val scores = scores(candidates, policy, stats, occupancy, stream, respectPriority)
        if (candidates.size < 2 || policy.strategy == RoutingStrategy.ORDERED ||
            scores.values.firstOrNull()?.reason == "cold_start"
        ) {
            return CandidateSchedule(candidates.sortedBy { it.position }, scores)
        }
        val soft = respectPriority && policy.priorityMode == RoutingPriorityMode.SOFT &&
            (policy.strategy == RoutingStrategy.WEIGHTED || policy.strategy == RoutingStrategy.ADAPTIVE)
        val ordered = if (soft) {
            scoredOrder(candidates, policy, seed, scores)
        } else {
            orderHard(model, candidates, policy, scores, occupancy, seed, respectPriority)
        }
        return CandidateSchedule(ordered, scores)
    }

    private fun orderHard(
        model: String,
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        scores: Map<RouteCandidate, CandidateScore>,
        occupancy: Map<CandidateLoadKey, Int>,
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
                RoutingStrategy.ADAPTIVE -> scoredOrder(items, policy, seed, scores)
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
        scores: Map<RouteCandidate, CandidateScore>,
    ): List<RouteCandidate> {
        val groups = credentialGroups(candidates)
            .map { group -> ScoredGroup(group, scores.getValue(group.first()).total) }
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
