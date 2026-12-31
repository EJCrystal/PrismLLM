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

/** Scores every eligible key and tries preferred keys and channels in their configured order. */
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
        pinnedChannelId: String? = null,
        stats: RouteCandidateStatsProvider,
        occupancy: Map<CandidateLoadKey, Int>,
        stream: Boolean,
        preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    ): CandidateSchedule {
        val scores = scores(candidates, stats, occupancy, stream)
        val groups = candidates.sortedBy { it.position }.groupBy { it.channel.id to it.credential.id }.values
        val orderedGroups = groups.sortedWith(
            compareBy<List<RouteCandidate>> { it.first().preferenceOrder(preferredChannelIds) }
                .thenByDescending { scores.getValue(it.first().key).total }
                .thenByDescending { scores.getValue(it.first().key).load }
                .thenBy { it.first().position },
        )
        return CandidateSchedule(orderedGroups.flatten(), scores)
    }
}
