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

private data class StatsKey(val channelId: String, val keyId: String, val upstreamModel: String)

private data class HistoricalStats(
    val samples: Long,
    val successRate: Double?,
    val p95FirstTokenMs: Double?,
    val totalP95Ms: Double?,
)

private data class LiveStats(
    var samples: Long = 0,
    var successRate: Double = 0.5,
    var firstTokenMs: Double? = null,
    var totalMs: Double? = null,
)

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
        val from = nowMs() - 24 * 60 * 60 * 1000L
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
        val current = live.computeIfAbsent(key) { LiveStats() }
        synchronized(current) {
            val alpha = 0.2
            current.successRate = current.successRate * (1 - alpha) + if (outcome == AttemptOutcome.SUCCESS) alpha else 0.0
            if (outcome == AttemptOutcome.SUCCESS) {
                attempt.firstTokenMs?.takeIf { stream && it > 0 }?.let { value ->
                    current.firstTokenMs = current.firstTokenMs?.let { it * (1 - alpha) + value * alpha } ?: value.toDouble()
                }
                if (!stream) {
                    current.totalMs = current.totalMs?.let { it * (1 - alpha) + attempt.elapsedMs * alpha } ?: attempt.elapsedMs.toDouble()
                }
            }
            current.samples += 1
        }
    }

    override fun stats(candidate: RouteCandidate): RouteCandidateStats {
        val exact = StatsKey(candidate.channel.id, candidate.credential.id, candidate.upstreamModel)
        val aggregate = StatsKey(candidate.channel.id, candidate.credential.id, "")
        val history = historical[exact] ?: historical[aggregate]
        val liveStats = live[exact] ?: live[aggregate]
        val base = RouteCandidateStats(
            samples = history?.samples ?: 0,
            successRate = history?.successRate,
            p95FirstTokenMs = history?.p95FirstTokenMs,
            totalP95Ms = history?.totalP95Ms,
        )
        return if (liveStats == null) base else synchronized(liveStats) {
            base.copy(
                liveSamples = liveStats.samples,
                liveSuccessRate = liveStats.successRate,
                liveFirstTokenMs = liveStats.firstTokenMs,
                liveTotalMs = liveStats.totalMs,
            )
        }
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
