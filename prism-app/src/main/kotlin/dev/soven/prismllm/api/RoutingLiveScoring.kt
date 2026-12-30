package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.proxy.routing.RoutingLiveScore
import dev.soven.prismllm.proxy.routing.RoutingLiveScorePhase
import dev.soven.prismllm.proxy.routing.RoutingLiveSnapshot
import dev.soven.prismllm.proxy.routing.preferredRank
import dev.soven.prismllm.routing.domain.scheduling.CandidateLoadKey
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationReader
import dev.soven.prismllm.routing.readmodel.UpstreamModelCatalog
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class RoutingLiveScoreKey(val modelId: String, val channelId: String, val credentialId: String, val upstreamModel: String)

internal data class RoutingLiveScoringConfiguration(
    val catalog: UpstreamModelCatalog,
    val channels: List<ChannelRecord> = emptyList(),
)

internal class RoutingLiveScoringConfigurationCache(
    private val ttlMs: Long = 1_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val mutex = Mutex()
    private var cached: Entry? = null

    suspend fun read(
        revision: () -> Long,
        load: suspend () -> RoutingLiveScoringConfiguration?,
    ): RoutingLiveScoringConfiguration? = mutex.withLock {
        val currentRevision = revision()
        val now = clock()
        cached?.takeIf { it.revision == currentRevision && now - it.loadedAt in 0 until ttlMs }
            ?.let { return@withLock it.configuration }
        val configuration = try {
            load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (revision() != currentRevision) return@withLock null
        cached = Entry(currentRevision, clock(), configuration)
        configuration
    }

    private data class Entry(
        val revision: Long,
        val loadedAt: Long,
        val configuration: RoutingLiveScoringConfiguration?,
    )
}

internal suspend fun GatewayApplication.routingLiveConfiguration(): RoutingLiveScoringConfiguration? =
    routingLiveScoringConfiguration.read({ adminEvents.providers }) {
        val routes = routingConfiguration.read(null)
        RoutingLiveScoringConfiguration(UpstreamModelCatalog(RoutingConfigurationReader { routes }), routes.channels)
    }

internal suspend fun GatewayApplication.routingLiveScores(
    snapshot: RoutingLiveSnapshot,
    sampledAt: Long,
    configuration: RoutingLiveScoringConfiguration?,
): Map<RoutingLiveScoreKey, RoutingLiveScore> {
    if (snapshot.routes.isEmpty()) return emptyMap()
    val contexts = snapshot.traces.filter { it.candidates.isNotEmpty() || it.fallbackCandidates.isNotEmpty() }
        .groupBy { it.modelId }.mapValues { (_, traces) -> traces.maxBy { it.startedSeq } }
    if (contexts.isEmpty()) return emptyMap()
    return try {
        val current = configuration ?: return emptyMap()
        val occupancy = upstreamOccupancy.snapshot().entries.groupBy { CandidateLoadKey(it.key.channelId, it.key.keyId) }
            .mapValues { (_, items) -> items.sumOf { it.value } }
        buildMap {
            for (route in snapshot.routes) {
                val context = contexts[route.modelId] ?: continue
                val protocol = GatewayProtocol.fromValue(context.protocol) ?: continue
                val available = current.catalog.resolve(route.modelId, protocol, sampledAt)
                val regular = available.candidates.filterNot {
                    candidateCooldown.isBlocked(it.channel.id, it.credential.id, it.upstreamModel)
                }
                val regularScores = candidateScheduler.scores(regular, routeCandidateStats, occupancy, context.stream)
                val fullScores = if (regular.size != available.candidates.size) {
                    candidateScheduler.scores(available.candidates, routeCandidateStats, occupancy, context.stream)
                } else {
                    emptyMap()
                }
                for (candidate in available.candidates) {
                    val key = candidate.key
                    val regularScore = regularScores[key]
                    val score = regularScore ?: fullScores.getValue(key)
                    val phase = if (regularScore != null) RoutingLiveScorePhase.REGULAR else RoutingLiveScorePhase.COOLDOWN_FALLBACK
                    put(
                        RoutingLiveScoreKey(route.modelId, key.channelId, key.credentialId, key.upstreamModel),
                        RoutingLiveScore(
                            score, sampledAt, context.stream, protocol.value, phase,
                            preferredRank = available.preferredChannelIds.preferredRank(key.channelId),
                        ),
                    )
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyMap()
    }
}

internal fun RoutingLiveScore.toResponse() = RoutingLiveScoreResponse(
    total = value.total,
    quality = value.quality,
    routeWeight = value.routeWeight,
    preferredRank = preferredRank,
    affinityPromoted = affinityPromoted,
    success = value.success,
    latency = value.latency,
    load = value.load,
    samples = value.samples,
    liveSamples = value.liveSamples,
    successSource = value.successSource,
    latencySource = value.latencySource,
    groupSize = value.groupSize,
    applied = value.applied,
    reason = value.reason,
    sampledAt = sampledAt,
    stream = stream,
    protocol = protocol,
    phase = phase.value,
)
