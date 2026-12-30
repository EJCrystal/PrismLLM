package dev.soven.prismllm.routing.domain.scheduling

import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.candidate.RouteCandidateKey
import java.math.BigDecimal
import java.math.RoundingMode

private const val QUALITY_SCORE_SCALE = 12

data class CandidateScore(
    val total: Double,
    val success: Double,
    val latency: Double,
    val load: Double,
    val samples: Long,
    val liveSamples: Long,
    val successSource: String,
    val latencySource: String,
    val groupSize: Int,
    val applied: Boolean,
    val reason: String?,
    /** 评分时的原始质量分与生效权重，保留在当次决策快照中。 */
    val quality: Double = total,
    val routeWeight: Int = 100,
)

data class CandidateSchedule(
    val candidates: List<RouteCandidate>,
    val scores: Map<RouteCandidateKey, CandidateScore>,
)

internal class CandidateScoring {
    fun scores(
        candidates: List<RouteCandidate>,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
    ): Map<RouteCandidateKey, CandidateScore> {
        if (candidates.isEmpty()) return emptyMap()
        val values = candidates.associate { it.key to stats.stats(it) }
        val groups = candidates.sortedBy { it.position }.groupBy { it.channel.id to it.credential.id }.values
        val maxLoad = groups.maxOf {
            occupancy[CandidateLoadKey(it.first().channel.id, it.first().credential.id)] ?: 0
        }.coerceAtLeast(1)
        val coldStart = candidates.size > 1 && candidates.all { candidate ->
            val value = values.getValue(candidate.key)
            value.samples < 20 && value.liveSamples < 5
        }

        return buildMap {
            groups.forEach { group ->
                val routeWeight = group.first().routeWeight.coerceIn(1, 100)
                val weightFactor = routeWeight / 100.0
                val components = group.map { candidate ->
                    val value = values.getValue(candidate.key)
                    val successSource = when {
                        value.liveSamples >= 5 -> if (value.liveSuccessRate == null) "neutral" else "live"
                        value.samples >= 20 -> if (value.successRate == null) "neutral" else "historical"
                        else -> "neutral"
                    }
                    val successValue = when (successSource) {
                        "live" -> value.liveSuccessRate ?: 0.5
                        "historical" -> value.successRate ?: 0.5
                        else -> 0.5
                    }.coerceIn(0.0, 1.0)
                    val liveLatency = if (stream) value.liveFirstTokenMs else value.liveTotalMs
                    val historyLatency = if (stream) value.p95FirstTokenMs else value.totalP95Ms
                    val latencyMs = liveLatency?.takeIf { value.liveSamples >= 5 && it > 0 }
                        ?: historyLatency?.takeIf { value.samples >= 20 && it > 0 }
                    val latencySource = when {
                        latencyMs == null -> "neutral"
                        value.liveSamples >= 5 && liveLatency != null && liveLatency > 0 -> "live"
                        else -> "historical"
                    }
                    val latencyValue = if (latencyMs == null) 0.5 else {
                        1.0 - (latencyMs / if (stream) 30_000.0 else 60_000.0).coerceIn(0.0, 1.0)
                    }
                    val active = occupancy[CandidateLoadKey(candidate.channel.id, candidate.credential.id)] ?: 0
                    val success = successValue * (4.0 / 7.0) * weightFactor
                    val latency = latencyValue * (3.0 / 7.0) * weightFactor
                    val load = (1.0 - active.toDouble() / maxLoad).coerceIn(0.0, 1.0)
                    val quality = weightedQuality(successValue, latencyValue)
                    CandidateScore(
                        total = quality * weightFactor,
                        quality = quality,
                        routeWeight = routeWeight,
                        success = success,
                        latency = latency,
                        load = load,
                        samples = value.samples,
                        liveSamples = value.liveSamples,
                        successSource = successSource,
                        latencySource = latencySource,
                        groupSize = group.size,
                        applied = groups.size > 1,
                        reason = if (coldStart) "cold_start" else null,
                    )
                }
                fun source(select: (CandidateScore) -> String): String =
                    components.map(select).distinct().singleOrNull() ?: "mixed"
                val groupScore = components.first().copy(
                    total = averageQuality(components),
                    quality = components.sumOf { it.quality } / components.size,
                    success = components.map { it.success }.average(),
                    latency = components.map { it.latency }.average(),
                    load = components.map { it.load }.average(),
                    samples = components.minOf { it.samples },
                    liveSamples = components.minOf { it.liveSamples },
                    successSource = source { it.successSource },
                    latencySource = source { it.latencySource },
                    groupSize = group.size,
                )
                group.forEach { put(it.key, groupScore) }
            }
        }
    }

    private fun weightedQuality(success: Double, latency: Double): Double =
        BigDecimal.valueOf(success).multiply(BigDecimal.valueOf(4))
            .add(BigDecimal.valueOf(latency).multiply(BigDecimal.valueOf(3)))
            .divide(BigDecimal.valueOf(7), QUALITY_SCORE_SCALE, RoundingMode.HALF_EVEN)
            .toDouble()

    private fun averageQuality(scores: List<CandidateScore>): Double =
        scores.map { BigDecimal.valueOf(it.total) }
            .reduce { total, score -> total.add(score) }
            .divide(BigDecimal.valueOf(scores.size.toLong()), QUALITY_SCORE_SCALE, RoundingMode.HALF_EVEN)
            .toDouble()
}
