package dev.soven.prismllm.routing.domain.scheduling

import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.candidate.RouteCandidateKey

data class CandidateLoadKey(val channelId: String, val keyId: String)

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

/** Scores every eligible key and tries preferred channels in their configured order. */
class CandidateScheduler {
    private val scoring = CandidateScoring()

    fun scores(
        candidates: List<RouteCandidate>,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
    ): Map<RouteCandidateKey, CandidateScore> = scoring.scores(candidates, stats, occupancy, stream)

    fun schedule(
        candidates: List<RouteCandidate>,
        pinnedChannelId: String?,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    ): CandidateSchedule {
        val scores = scores(candidates, stats, occupancy, stream)
        val groups = candidates.sortedBy { it.position }.groupBy { it.channel.id to it.credential.id }.values
        val preferredRank = preferredChannelIds.withIndex().associate { it.value to it.index }
        val orderedGroups = groups.sortedWith(
            compareBy<List<RouteCandidate>> { preferredRank[it.first().channel.id] ?: Int.MAX_VALUE }
                .thenByDescending { scores.getValue(it.first().key).total }
                .thenByDescending { scores.getValue(it.first().key).load }
                .thenBy { it.first().position },
        )
        return CandidateSchedule(orderedGroups.flatten(), scores)
    }
}
