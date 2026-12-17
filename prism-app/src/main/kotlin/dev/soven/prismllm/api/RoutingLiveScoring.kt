package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.proxy.routing.RoutingLiveScore
import dev.soven.prismllm.proxy.routing.RoutingLiveSnapshot
import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode
import dev.soven.prismllm.routing.domain.scheduling.CandidateLoadKey
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationReader
import dev.soven.prismllm.routing.readmodel.UpstreamModelCatalog
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class RoutingLiveScoreKey(val modelId: String, val channelId: String, val credentialId: String, val upstreamModel: String)

internal data class RoutingLiveScoringConfiguration(
    val settings: ModelRoutingSettings,
    val policies: Map<String, ModelRoutingPolicy>,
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
        val settings = modelRoutingSettingsRepository.load()
        val policies = modelRoutingPolicyRepository.list().associateBy { it.modelId }
        val routes = routingConfiguration.read(null)
        RoutingLiveScoringConfiguration(settings, policies, UpstreamModelCatalog(RoutingConfigurationReader { routes }), routes.channels)
    }

internal suspend fun GatewayApplication.routingLiveScores(
    snapshot: RoutingLiveSnapshot,
    sampledAt: Long,
    configuration: RoutingLiveScoringConfiguration?,
): Map<RoutingLiveScoreKey, RoutingLiveScore> {
    if (snapshot.routes.isEmpty()) return emptyMap()
    val contexts = snapshot.traces.filter { it.candidates.isNotEmpty() }
        .groupBy { it.modelId }.mapValues { (_, traces) -> traces.maxBy { it.startedSeq } }
    if (contexts.isEmpty()) return emptyMap()
    return try {
        val current = configuration ?: return emptyMap()
        if (!current.settings.schedulerEnabled) return emptyMap()
        val occupancy = upstreamOccupancy.snapshot().entries.groupBy { CandidateLoadKey(it.key.channelId, it.key.keyId) }
            .mapValues { (_, items) -> items.sumOf { it.value } }
        buildMap {
            for (route in snapshot.routes) {
                val context = contexts[route.modelId] ?: continue
                val protocol = GatewayProtocol.fromValue(context.protocol) ?: continue
                val available = current.catalog.resolve(route.modelId, protocol, sampledAt)
                val candidates = available.candidates.filter {
                    !candidateCooldown.isBlocked(it.channel.id, it.credential.id, it.upstreamModel)
                }
                val policy = current.policies[route.modelId] ?: ModelRoutingPolicy(
                    route.modelId, current.settings.defaultStrategy, current.settings.defaultPriorityMode, 0, 0,
                )
                val scores = candidateScheduler.scores(
                    candidates, policy, routeCandidateStats, occupancy, context.stream,
                    respectPriority = available.routeMode != ModelRouteMode.MANUAL && available.routeMode != ModelRouteMode.AUGMENT,
                )
                for ((candidate, score) in scores) {
                    put(
                        RoutingLiveScoreKey(route.modelId, candidate.channel.id, candidate.credential.id, candidate.upstreamModel),
                        RoutingLiveScore(score, sampledAt, context.stream, protocol.value, policy.strategy.value, policy.priorityMode.value),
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
    success = value.success,
    latency = value.latency,
    load = value.load,
    weight = value.weight,
    priority = value.priority,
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
    strategy = strategy,
    priorityMode = priorityMode,
)
