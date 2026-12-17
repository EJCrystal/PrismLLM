package dev.soven.prismllm.api

import dev.soven.prismllm.proxy.routing.RoutingLiveScore
import dev.soven.prismllm.proxy.routing.RoutingLiveSnapshot
import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode
import dev.soven.prismllm.routing.domain.scheduling.CandidateLoadKey
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationReader
import dev.soven.prismllm.routing.readmodel.UpstreamModelCatalog
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.coroutines.CancellationException

internal data class RoutingLiveScoreKey(val modelId: String, val channelId: String, val credentialId: String, val upstreamModel: String)

internal suspend fun GatewayApplication.routingLiveScores(
    snapshot: RoutingLiveSnapshot,
    sampledAt: Long,
): Map<RoutingLiveScoreKey, RoutingLiveScore> {
    if (snapshot.routes.isEmpty()) return emptyMap()
    return try {
        val settings = modelRoutingSettingsRepository.load()
        if (!settings.schedulerEnabled) return emptyMap()
        val policies = modelRoutingPolicyRepository.list().associateBy { it.modelId }
        val configuration = routingConfiguration.read(null)
        val catalog = UpstreamModelCatalog(RoutingConfigurationReader { configuration })
        val occupancy = upstreamOccupancy.snapshot().entries.groupBy { CandidateLoadKey(it.key.channelId, it.key.keyId) }
            .mapValues { (_, items) -> items.sumOf { it.value } }
        val contexts = snapshot.traces.groupBy { it.modelId }.mapValues { (_, traces) -> traces.maxBy { it.seq } }
        buildMap {
            for (route in snapshot.routes) {
                val context = contexts[route.modelId] ?: continue
                val protocol = GatewayProtocol.fromValue(context.protocol) ?: continue
                val available = catalog.resolve(route.modelId, protocol, sampledAt)
                val candidates = available.candidates.filter {
                    candidateCooldown.cooldownState(it.channel.id, it.credential.id, it.upstreamModel) == null
                }
                val policy = policies[route.modelId] ?: ModelRoutingPolicy(
                    route.modelId, settings.defaultStrategy, settings.defaultPriorityMode, 0, 0,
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
