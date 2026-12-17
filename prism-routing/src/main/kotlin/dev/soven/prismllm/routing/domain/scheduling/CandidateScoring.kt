package dev.soven.prismllm.routing.domain.scheduling

import dev.soven.prismllm.routing.domain.candidate.RouteCandidate

data class CandidateScore(
    val total: Double,
    val success: Double,
    val latency: Double,
    val load: Double,
    val weight: Double,
    val priority: Double?,
    val samples: Long,
    val liveSamples: Long,
    val successSource: String,
    val latencySource: String,
    val groupSize: Int,
    val applied: Boolean,
    val reason: String?,
)

data class CandidateSchedule(
    val candidates: List<RouteCandidate>,
    val scores: Map<RouteCandidate, CandidateScore>,
)

internal class CandidateScoring {
    fun scores(
        candidates: List<RouteCandidate>,
        policy: ModelRoutingPolicy,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        respectPriority: Boolean,
    ): Map<RouteCandidate, CandidateScore> {
        val soft = respectPriority && policy.priorityMode == RoutingPriorityMode.SOFT &&
            policy.strategy in listOf(RoutingStrategy.WEIGHTED, RoutingStrategy.ADAPTIVE)
        if (policy.strategy != RoutingStrategy.ADAPTIVE && !soft) return emptyMap()
        val values = candidates.associateWith { stats.stats(it) }
        val cold = policy.strategy == RoutingStrategy.ADAPTIVE && candidates.all {
            val value = values.getValue(it)
            value.samples < 20 && value.liveSamples < 5 &&
                (occupancy[CandidateLoadKey(it.channel.id, it.credential.id)] ?: 0) == 0
        }
        val reason = when {
            candidates.size < 2 -> "single_candidate"
            cold -> "cold_start"
            else -> null
        }
        val buckets = if (respectPriority && !soft) {
            candidates.groupBy { it.channel.priority to it.credential.priority }.values
        } else listOf(candidates)
        return buildMap {
            for (bucket in buckets) {
                val maxWeight = bucket.maxOfOrNull { it.credential.weight.coerceAtLeast(1) } ?: continue
                val maxLoad = bucket.maxOf { occupancy[CandidateLoadKey(it.channel.id, it.credential.id)] ?: 0 }.coerceAtLeast(1)
                val minPriority = bucket.minOf { it.channel.priority.toLong() + it.credential.priority }
                val maxPriority = bucket.maxOf { it.channel.priority.toLong() + it.credential.priority }
                val groups = bucket.sortedBy { it.position }.groupBy { it.channel.id to it.credential.id }.values
                val bucketReason = reason ?: if (groups.size < 2) "single_group" else null
                for (group in groups) {
                    val components = group.map { candidate ->
                        val value = values.getValue(candidate)
                        val successSource = when {
                            value.liveSamples >= 5 -> if (value.liveSuccessRate == null) "neutral" else "live"
                            value.samples >= 20 -> if (value.successRate == null) "neutral" else "historical"
                            else -> "neutral"
                        }
                        val success = when (successSource) {
                            "live" -> value.liveSuccessRate ?: 0.5
                            "historical" -> value.successRate ?: 0.5
                            else -> 0.5
                        }.coerceIn(0.0, 1.0)
                        val liveLatency = if (stream) value.liveFirstTokenMs else value.liveTotalMs
                        val historyLatency = if (stream) value.p95FirstTokenMs else value.totalP95Ms
                        val latencyMs = liveLatency?.takeIf { value.liveSamples >= 5 && it > 0 }
                            ?: historyLatency?.takeIf { value.samples >= 20 }
                        val latencySource = when {
                            latencyMs == null || latencyMs <= 0 -> "neutral"
                            value.liveSamples >= 5 && liveLatency != null && liveLatency > 0 -> "live"
                            else -> "historical"
                        }
                        val latency = if (latencySource == "neutral") 0.5 else {
                            1.0 - (checkNotNull(latencyMs) / if (stream) 30_000.0 else 60_000.0).coerceIn(0.0, 1.0)
                        }
                        val load = occupancy[CandidateLoadKey(candidate.channel.id, candidate.credential.id)] ?: 0
                        val priority = if (!soft) null else if (minPriority == maxPriority) 1.0 else {
                            1.0 - ((candidate.channel.priority.toLong() + candidate.credential.priority - minPriority).toDouble() /
                                (maxPriority - minPriority))
                        }
                        val successPart = success * if (soft) 0.30 else 0.40
                        val latencyPart = latency * if (soft) 0.20 else 0.30
                        val loadPart = (1.0 - (load.toDouble() / maxLoad).coerceIn(0.0, 1.0)) * if (soft) 0.10 else 0.20
                        val weightPart = (candidate.credential.weight.coerceAtLeast(1).toDouble() / maxWeight) * if (soft) 0.15 else 0.10
                        val priorityPart = priority?.times(0.25)
                        CandidateScore(
                            total = successPart + latencyPart + loadPart + weightPart + (priorityPart ?: 0.0),
                            success = successPart,
                            latency = latencyPart,
                            load = loadPart,
                            weight = weightPart,
                            priority = priorityPart,
                            samples = value.samples,
                            liveSamples = value.liveSamples,
                            successSource = successSource,
                            latencySource = latencySource,
                            groupSize = group.size,
                            applied = bucketReason == null,
                            reason = bucketReason,
                        )
                    }
                    fun source(select: (CandidateScore) -> String): String =
                        components.map(select).distinct().singleOrNull() ?: "mixed"
                    val score = components.first().copy(
                        total = components.map { it.total }.average(),
                        success = components.map { it.success }.average(),
                        latency = components.map { it.latency }.average(),
                        load = components.map { it.load }.average(),
                        weight = components.map { it.weight }.average(),
                        priority = if (soft) components.map { checkNotNull(it.priority) }.average() else null,
                        samples = components.minOf { it.samples },
                        liveSamples = components.minOf { it.liveSamples },
                        successSource = source { it.successSource },
                        latencySource = source { it.latencySource },
                    )
                    group.forEach { put(it, score) }
                }
            }
        }
    }
}
