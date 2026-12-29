package dev.soven.prismllm.proxy.routing

import dev.soven.prismllm.requestlog.domain.AttemptOutcome
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.requestlog.domain.attemptOutcome
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.scheduling.RouteCandidateStats
import dev.soven.prismllm.routing.domain.scheduling.RouteCandidateStatsProvider
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val STATS_WINDOW_MS = 24 * 60 * 60 * 1000L
private const val EWMA_ALPHA = 0.2

private data class StatsKey(val channelId: String, val keyId: String, val upstreamModel: String)

private data class HistoricalStats(
    val samples: Long,
    val successRate: Double?,
    val p95FirstTokenMs: Double?,
    val totalP95Ms: Double?,
)

private data class LiveStats(
    val lastSampleAt: Long,
    val samples: Long,
    val successRate: Double,
    val firstTokenMs: Double?,
    val totalMs: Double?,
)

private fun ewma(previous: Double?, sample: Double): Double =
    if (previous == null) sample else previous * (1 - EWMA_ALPHA) + sample * EWMA_ALPHA

/**
 * Historical metrics are refreshed from request_attempts; live metrics are EWMA updates from
 * completed attempts. Missing metrics stay neutral so a cold start preserves the route order.
 */
class RouteCandidateStatsCache(
    private val database: Database,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : RouteCandidateStatsProvider {
    @Volatile
    private var historical: Map<StatsKey, HistoricalStats> = emptyMap()
    private val live = ConcurrentHashMap<StatsKey, LiveStats>()

    suspend fun refresh() {
        val from = nowMs() - STATS_WINDOW_MS
        // 过期快照只在仍是当前值时删除，避免清理期间丢失同一候选新完成的尝试。
        live.forEach { (key, snapshot) ->
            if (snapshot.lastSampleAt < from) live.remove(key, snapshot)
        }
        val loaded = suspendTransaction(database) {
            exec(
                """
                select channel_id, channel_key_id, upstream_model,
                  count(*) filter (where outcome <> 'EXCLUDED') as samples,
                  count(*) filter (where outcome = 'SUCCESS') as successes,
                  percentile_cont(0.95) within group (order by first_token_ms)
                    filter (where outcome = 'SUCCESS' and stream) as p95_ttft,
                  percentile_cont(0.95) within group (order by elapsed_ms)
                    filter (where outcome = 'SUCCESS' and stream = false) as p95_total
                from request_attempts
                where created_at >= ? and outcome <> 'EXCLUDED' and channel_key_id is not null
                group by channel_id, channel_key_id, upstream_model
                """.trimIndent(),
                args(from),
            ) { rs ->
                buildMap {
                    while (rs.next()) {
                        val key = StatsKey(rs.getString("channel_id"), rs.getString("channel_key_id"), rs.getString("upstream_model") ?: "")
                        val samples = rs.getLong("samples")
                        val successes = rs.getLong("successes")
                        put(
                            key,
                            HistoricalStats(
                                samples = samples,
                                successRate = if (samples > 0) successes.toDouble() / samples else null,
                                p95FirstTokenMs = rs.getObject("p95_ttft")?.let { (it as Number).toDouble() },
                                totalP95Ms = rs.getObject("p95_total")?.let { (it as Number).toDouble() },
                            ),
                        )
                    }
                }
            }
        }
        historical = loaded.orEmpty()
    }

    fun record(attempt: UpstreamAttemptRecord, stream: Boolean = false) {
        val channelId = attempt.channelId ?: return
        val keyId = attempt.channelKeyId ?: return
        val key = StatsKey(channelId, keyId, attempt.upstreamModel.orEmpty())
        val outcome = attemptOutcome(attempt)
        if (outcome == AttemptOutcome.EXCLUDED) return
        val success = outcome == AttemptOutcome.SUCCESS
        live.compute(key) { _, existing ->
            val now = nowMs()
            val previous = existing?.takeIf { it.lastSampleAt >= now - STATS_WINDOW_MS }
            val firstToken = attempt.firstTokenMs?.takeIf { success && stream && it > 0 }
            LiveStats(
                lastSampleAt = now,
                samples = (previous?.samples ?: 0L) + 1,
                successRate = ewma(previous?.successRate ?: 0.5, if (success) 1.0 else 0.0),
                firstTokenMs = firstToken?.let { ewma(previous?.firstTokenMs, it.toDouble()) } ?: previous?.firstTokenMs,
                totalMs = if (success && !stream) ewma(previous?.totalMs, attempt.elapsedMs.toDouble()) else previous?.totalMs,
            )
        }
    }

    override fun stats(candidate: RouteCandidate): RouteCandidateStats {
        val exact = StatsKey(candidate.channel.id, candidate.credential.id, candidate.upstreamModel)
        val aggregate = StatsKey(candidate.channel.id, candidate.credential.id, "")
        val history = historical[exact] ?: historical[aggregate]
        val from = nowMs() - STATS_WINDOW_MS
        val liveStats = live[exact]?.takeIf { it.lastSampleAt >= from }
            ?: live[aggregate]?.takeIf { it.lastSampleAt >= from }
        return RouteCandidateStats(
            samples = history?.samples ?: 0,
            successRate = history?.successRate,
            p95FirstTokenMs = history?.p95FirstTokenMs,
            totalP95Ms = history?.totalP95Ms,
            liveSamples = liveStats?.samples ?: 0L,
            liveSuccessRate = liveStats?.successRate,
            liveFirstTokenMs = liveStats?.firstTokenMs,
            liveTotalMs = liveStats?.totalMs,
        )
    }

    private fun args(vararg values: Long) = values.map { LongColumnType() to it }
}

fun startRouteCandidateStatsRefresh(cache: RouteCandidateStatsCache, scope: CoroutineScope): Job = scope.launch {
    while (isActive) {
        delay(30_000)
        try {
            cache.refresh()
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            // Keep the previous snapshot; the next tick retries.
        }
    }
}
