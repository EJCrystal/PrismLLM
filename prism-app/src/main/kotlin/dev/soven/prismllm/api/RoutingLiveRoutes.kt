package dev.soven.prismllm.api

import dev.soven.prismllm.proxy.routing.ROUTING_LIVE_ACTIVITY_WINDOW_MS
import dev.soven.prismllm.proxy.routing.RoutingLiveScore
import dev.soven.prismllm.proxy.routing.RoutingLiveSnapshot
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.util.UUID

private val routingLiveInstanceId = UUID.randomUUID().toString()

internal fun Route.routingLiveRoutes(app: GatewayApplication) {
    get("/routing/live") {
        call.requireAdmin(app)
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respond(app.routingLiveSnapshot())
    }
}

private suspend fun GatewayApplication.routingLiveSnapshot(): RoutingLiveSnapshotResponse {
    val snapshot = routingLiveTraces.snapshot()
    val sampledAt = System.currentTimeMillis()
    val configuration = if (snapshot.routes.isEmpty()) null else routingLiveConfiguration()
    val scores = routingLiveScores(snapshot, sampledAt, configuration)
    val routes = snapshot.routes.map { route ->
        val attempted = route.candidates.map { candidate ->
            val activeRequests = candidate.activeRequests
            val cooldown = candidateCooldown.cooldownState(
                candidate.channelId, candidate.credentialId, candidate.upstreamModel,
            )
            RoutingLiveCandidateResponse(
                channelId = candidate.channelId,
                channelName = candidate.channelName,
                credentialId = candidate.credentialId,
                credentialName = candidate.credentialName,
                upstreamModel = candidate.upstreamModel,
                protocols = candidate.protocols,
                position = candidate.position,
                order = candidate.order,
                state = if (activeRequests > 0) "active" else candidate.state,
                activeRequests = activeRequests,
                attempts = candidate.attempts,
                lastStatusCode = candidate.lastStatusCode,
                lastErrorCode = candidate.lastErrorCode,
                lastElapsedMs = candidate.lastElapsedMs,
                lastFirstTokenMs = candidate.lastFirstTokenMs,
                lastUsedAt = candidate.lastUsedAt,
                tokensPerSecond = candidate.tokensPerSecond,
                skipReason = candidate.skipReason,
                cooldownUntil = cooldown?.until,
                cooldownReason = cooldown?.reason,
                cooldownScope = cooldown?.scope,
                score = scores[RoutingLiveScoreKey(route.modelId, candidate.channelId, candidate.credentialId, candidate.upstreamModel)]?.toResponse(),
            )
        }
        val candidates = availableLiveCandidates(route.modelId, attempted, snapshot, configuration, scores, sampledAt)
        RoutingLiveRouteResponse(
            modelId = route.modelId,
            mode = route.mode,
            routeFingerprint = route.routeFingerprint?.toRouteFingerprint(),
            strategy = route.strategy,
            priorityMode = route.priorityMode,
            schedulerEnabled = route.schedulerEnabled,
            activeRequests = maxOf(route.activeRequests, candidates.sumOf { it.activeRequests }),
            lastUsedAt = route.lastUsedAt,
            candidates = candidates,
        )
    }
    return RoutingLiveSnapshotResponse(
        instanceId = routingLiveInstanceId,
        sampledAt = sampledAt,
        activityWindowMs = ROUTING_LIVE_ACTIVITY_WINDOW_MS,
        routes = routes,
        traces = snapshot.traces.map { trace ->
            RoutingLiveTraceResponse(
                seq = trace.seq,
                traceKey = trace.traceKey,
                requestId = trace.requestId,
                startedAt = trace.startedAt,
                updatedAt = trace.updatedAt,
                finishedAt = trace.finishedAt,
                clientKeyId = trace.clientKeyId,
                clientKeyName = trace.clientKeyName,
                modelId = trace.modelId,
                protocol = trace.protocol,
                stream = trace.stream,
                state = trace.state,
                statusCode = trace.statusCode,
                errorCode = trace.errorCode,
                failureStage = trace.failureStage,
                routeMode = trace.routeMode,
                routeFingerprint = trace.routeFingerprint?.toRouteFingerprint(),
                strategy = trace.strategy,
                priorityMode = trace.priorityMode,
                schedulerEnabled = trace.schedulerEnabled,
                elapsedMs = trace.elapsedMs,
                firstTokenMs = trace.firstTokenMs,
                inputTokens = trace.inputTokens,
                outputTokens = trace.outputTokens,
                totalTokens = trace.totalTokens,
                bytesOut = trace.bytesOut,
                tokensPerSecond = trace.tokensPerSecond,
                candidates = trace.candidates.mapIndexed { index, candidate ->
                    RoutingLiveTraceCandidateResponse(
                        channelId = candidate.channelId,
                        channelName = candidate.channelName,
                        credentialId = candidate.credentialId,
                        credentialName = candidate.credentialName,
                        upstreamModel = candidate.upstreamModel,
                        position = candidate.position,
                        order = index,
                        score = candidate.score?.toResponse(),
                    )
                },
                attempts = trace.attempts.map { attempt ->
                    RoutingLiveAttemptResponse(
                        index = attempt.index,
                        channelId = attempt.channelId,
                        channelName = attempt.channelName,
                        credentialId = attempt.credentialId,
                        credentialName = attempt.credentialName,
                        upstreamModel = attempt.upstreamModel,
                        upstreamProtocol = attempt.upstreamProtocol,
                        state = attempt.state,
                        statusCode = attempt.statusCode,
                        errorCode = attempt.errorCode,
                        failoverFromIndex = attempt.failoverFromIndex,
                        failoverReason = attempt.failoverReason,
                        elapsedMs = attempt.elapsedMs,
                        firstTokenMs = attempt.firstTokenMs,
                        outputTokens = attempt.outputTokens,
                        tokensPerSecond = attempt.tokensPerSecond,
                        startedAt = attempt.startedAt,
                        finishedAt = attempt.finishedAt,
                    )
                },
                skipped = trace.skipped.map { skip ->
                    RoutingLiveSkipResponse(
                        channelId = skip.channelId,
                        channelName = skip.channelName,
                        credentialId = skip.credentialId,
                        credentialName = skip.credentialName,
                        upstreamModel = skip.upstreamModel,
                        reason = skip.reason,
                        at = skip.at,
                    )
                },
            )
        },
    )
}

private suspend fun GatewayApplication.availableLiveCandidates(
    modelId: String,
    attempted: List<RoutingLiveCandidateResponse>,
    snapshot: RoutingLiveSnapshot,
    configuration: RoutingLiveScoringConfiguration?,
    scores: Map<RoutingLiveScoreKey, RoutingLiveScore>,
    sampledAt: Long,
): List<RoutingLiveCandidateResponse> {
    if (configuration == null) return attempted
    fun key(channelId: String, credentialId: String, upstreamModel: String) =
        RoutingLiveScoreKey(modelId, channelId, credentialId, upstreamModel)
    val configuredRoute = configuration.catalog.findConfiguredRouteCandidates(modelId)
    val routed = configuredRoute.orEmpty()
        .map { key(it.channel.id, it.credential.id, it.upstreamModel) }.toSet()
    val candidates = attempted.associateBy { key(it.channelId, it.credentialId, it.upstreamModel) }
        .mapValues { (identity, candidate) ->
            if (configuredRoute != null && identity !in routed && candidate.activeRequests == 0) {
                candidate.copy(state = "unrouted")
            } else {
                candidate
            }
        }.toMutableMap()
    val traces = snapshot.traces.filter { it.modelId == modelId }
    val definitions = traces.filter { it.candidates.isNotEmpty() }.maxByOrNull { it.startedSeq }?.candidates.orEmpty()
        .associateBy { key(it.channelId, it.credentialId, it.upstreamModel) }
    val skipped = traces.flatMap { it.skipped }.filter { it.at >= sampledAt - ROUTING_LIVE_ACTIVITY_WINDOW_MS }
        .groupBy { key(it.channelId, it.credentialId, it.upstreamModel) }
        .mapValues { (_, events) -> events.maxWith(compareBy({ it.at }, { it.eventSeq })) }
    var nextOrder = maxOf(attempted.maxOfOrNull { it.order } ?: -1, definitions.values.maxOfOrNull { it.order } ?: -1) + 1
    for (channel in configuration.channels.sortedWith(compareBy({ it.priority }, { it.name }, { it.id }))) {
        if (!channel.enabled || channel.protocols.isEmpty()) continue
        val mappings = channel.modelMappings.filter { it.catalogActive && it.publicModelId == modelId }.sortedBy { it.upstreamModel }
        for (mapping in mappings) {
            for (credential in channel.keysFor(mapping.upstreamModel, sampledAt)) {
                val identity = key(channel.id, credential.id, mapping.upstreamModel)
                if (identity in candidates) continue
                val definition = definitions[identity]
                val order = definition?.order ?: nextOrder++
                val skip = skipped[identity]
                val cooldown = candidateCooldown.cooldownState(channel.id, credential.id, mapping.upstreamModel)
                candidates[identity] = RoutingLiveCandidateResponse(
                    channelId = channel.id,
                    channelName = channel.name,
                    credentialId = credential.id,
                    credentialName = credential.name,
                    upstreamModel = mapping.upstreamModel,
                    protocols = channel.protocols.map { it.value },
                    position = definition?.position ?: order,
                    order = order,
                    state = when {
                        identity !in routed -> "unrouted"
                        skip != null -> "skipped"
                        else -> "idle"
                    },
                    skipReason = skip?.reason,
                    cooldownUntil = cooldown?.until,
                    cooldownReason = cooldown?.reason,
                    cooldownScope = cooldown?.scope,
                    score = scores[identity]?.toResponse(),
                )
            }
        }
    }
    return candidates.values.sortedBy { it.order }
}

private fun Long.toRouteFingerprint(): String = toULong().toString(16).padStart(16, '0')
