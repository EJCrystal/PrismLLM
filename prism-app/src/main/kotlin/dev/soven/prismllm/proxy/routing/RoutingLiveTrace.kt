package dev.soven.prismllm.proxy.routing

import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.scheduling.CandidateScore
import dev.soven.prismllm.shared.domain.Usage
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID

private const val MAX_LIVE_MODEL_ID_LENGTH = 512

/** Internal live snapshot consumed by the admin API; never persisted and never contains secrets or bodies. */
internal data class RoutingLiveSnapshot(
    val routes: List<RoutingLiveRoute>,
    val traces: List<RoutingLiveTrace>,
)

internal data class RoutingLiveRoute(
    val modelId: String,
    val mode: String?,
    val routeFingerprint: Long?,
    val strategy: String?,
    val priorityMode: String?,
    val schedulerEnabled: Boolean?,
    val activeRequests: Int,
    val lastUsedAt: Long?,
    val candidates: List<RoutingLiveRouteCandidate>,
)

internal data class RoutingLiveRouteCandidate(
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val protocols: List<String>,
    val position: Int,
    val order: Int,
    val state: String,
    val activeRequests: Int,
    val attempts: Int,
    val lastStatusCode: Int?,
    val lastErrorCode: String?,
    val lastElapsedMs: Long?,
    val lastFirstTokenMs: Long?,
    val lastUsedAt: Long?,
    val tokensPerSecond: Double?,
    val skipReason: String?,
)

internal data class RoutingLiveTrace(
    val seq: Long,
    val startedSeq: Long = seq,
    val traceKey: String,
    val requestId: String,
    val startedAt: Long,
    val updatedAt: Long,
    val finishedAt: Long?,
    val clientKeyId: String?,
    val clientKeyName: String?,
    val modelId: String,
    val protocol: String,
    val stream: Boolean,
    val state: String,
    val statusCode: Int?,
    val errorCode: String?,
    val failureStage: String?,
    val routeMode: String?,
    val routeFingerprint: Long?,
    val routeMetadataCaptured: Boolean = false,
    val strategy: String?,
    val priorityMode: String?,
    val schedulerEnabled: Boolean?,
    val elapsedMs: Long,
    val firstTokenMs: Long?,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val totalTokens: Long?,
    val bytesOut: Long,
    val tokensPerSecond: Double?,
    val candidates: List<RoutingLiveTraceCandidate>,
    val attempts: List<RoutingLiveTraceAttempt>,
    val skipped: List<RoutingLiveTraceSkip>,
)

internal data class RoutingLiveTraceCandidate(
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val protocols: List<String>,
    val position: Int,
    val order: Int,
    val score: RoutingLiveScore? = null,
)

internal data class RoutingLiveScore(
    val value: CandidateScore,
    val sampledAt: Long,
    val stream: Boolean,
    val protocol: String,
    val strategy: String,
    val priorityMode: String,
)

internal data class RoutingLiveTraceAttempt(
    val index: Int,
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val upstreamProtocol: String?,
    val state: String,
    val statusCode: Int?,
    val errorCode: String?,
    val failoverFromIndex: Int?,
    val failoverReason: String?,
    val elapsedMs: Long?,
    val firstTokenMs: Long?,
    val outputTokens: Long?,
    val tokensPerSecond: Double?,
    val startedAt: Long,
    val finishedAt: Long?,
    val eventSeq: Long,
)

internal data class RoutingLiveTraceSkip(
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val reason: String,
    val at: Long,
    val eventSeq: Long,
)

/**
 * Process-local ring of the last few routing traces.
 *
 * The data plane only writes compact routing metadata; snapshot building and admin serialization
 * happen outside the request lock. Nothing here is persisted or shared between instances.
 */
internal class RoutingLiveTraceStore(
    private val maxCompleted: Int = 60,
    private val onChange: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val traces = LinkedHashMap<String, MutableTrace>()
    private var sequence = 0L
    private var eventSequence = 0L

    fun start(
        requestId: String,
        clientKeyId: String?,
        clientKeyName: String?,
        modelId: String,
        protocol: String,
        stream: Boolean,
    ): RoutingLiveTraceHandle {
        val now = clock()
        val traceKey = UUID.randomUUID().toString()
        synchronized(lock) {
            sequence += 1
            traces[traceKey] = MutableTrace(
                traceKey = traceKey,
                seq = sequence,
                requestId = requestId,
                startedAt = now,
                updatedAt = now,
                clientKeyId = clientKeyId,
                clientKeyName = clientKeyName,
                modelId = modelId.take(MAX_LIVE_MODEL_ID_LENGTH),
                protocol = protocol,
                stream = stream,
            )
            trimLocked()
        }
        onChange()
        return RoutingLiveTraceHandle(this, traceKey)
    }

    private fun update(traceKey: String, change: (MutableTrace) -> Boolean) {
        var changed = false
        synchronized(lock) {
            val trace = traces[traceKey] ?: return
            if (trace.finishedAt != null) return
            changed = change(trace)
            if (changed) {
                touchLocked(trace)
            }
        }
        if (changed) onChange()
    }

    internal fun addStreamBytes(traceKey: String, bytes: Long, markStreaming: Boolean = true) {
        if (bytes <= 0) return
        var changed = false
        synchronized(lock) {
            val trace = traces[traceKey] ?: return
            if (trace.finishedAt != null) return
            trace.bytesOut += bytes
            if (markStreaming && trace.state == "attempting") trace.state = "streaming"
            touchLocked(trace)
            changed = true
        }
        if (changed) onChange()
    }

    internal fun finish(
        traceKey: String,
        statusCode: Int,
        errorCode: String?,
        failureStage: String?,
        totalMs: Long,
        usage: Usage?,
        stream: Boolean,
        pendingBytes: Long,
    ) {
        var changed = false
        synchronized(lock) {
            val trace = traces[traceKey] ?: return
            if (trace.finishedAt != null) return
            val now = clock()
            trace.finishedAt = now
            sequence += 1
            trace.seq = sequence
            trace.updatedAt = now
            trace.totalMs = maxOf(totalMs, now - trace.startedAt)
            trace.statusCode = statusCode
            trace.errorCode = errorCode
            trace.failureStage = failureStage
            trace.bytesOut += maxOf(0, pendingBytes)
            applyUsage(trace, usage)
            trace.state = when {
                errorCode == "client_disconnect" || errorCode == "client_cancelled" || statusCode == 499 -> "cancelled"
                errorCode == null && statusCode in 200..299 -> "succeeded"
                else -> "failed"
            }
            val terminal = if (trace.state == "succeeded") "success" else "failed"
            for (attempt in trace.attempts) {
                if (attempt.state != "active") continue
                attempt.state = terminal
                attempt.finishedAt = now
                attempt.elapsedMs = maxOf(attempt.elapsedMs ?: 0L, (now - attempt.startedAt).coerceAtLeast(0L))
                if (attempt.errorCode == null && errorCode != null) attempt.errorCode = errorCode
            }
            trimLocked()
            changed = true
        }
        if (changed) onChange()
    }

    fun snapshot(): RoutingLiveSnapshot {
        val now = clock()
        val orderedTraces = synchronized(lock) {
            traces.values.sortedWith(
                compareBy<MutableTrace> { it.finishedAt != null }
                    .thenByDescending { it.startedAt },
            ).map { it.toSnapshot(now) }
        }
        return RoutingLiveSnapshot(
            routes = buildRoutes(orderedTraces).map { it.toSnapshot(now) },
            traces = orderedTraces,
        )
    }

    private fun buildRoutes(orderedTraces: List<RoutingLiveTrace>): List<RouteBuilder> {
        val builders = LinkedHashMap<String, RouteBuilder>()
        val tracesByModel = LinkedHashMap<String, MutableList<RoutingLiveTrace>>()
        for (trace in orderedTraces) {
            tracesByModel.getOrPut(trace.modelId) { mutableListOf() }.add(trace)
        }
        for ((modelId, modelTraces) in tracesByModel) {
            val builder = RouteBuilder(modelId)
            for (trace in modelTraces) {
                builder.mergeMetadata(trace)
                if (trace.candidates.isNotEmpty() && builder.candidates.isEmpty()) {
                    trace.candidates.forEachIndexed { index, candidate ->
                        val definition = LiveCandidateDefinition(
                            channelId = candidate.channelId,
                            channelName = candidate.channelName,
                            credentialId = candidate.credentialId,
                            credentialName = candidate.credentialName,
                            upstreamModel = candidate.upstreamModel,
                            protocols = candidate.protocols,
                            position = candidate.position,
                        )
                        builder.candidates[definition.key] = RouteCandidateBuilder(
                            definition = definition,
                            order = index,
                        )
                    }
                }
                builder.lastUsedAt = maxOf(builder.lastUsedAt ?: 0L, trace.startedAt).takeIf { it > 0 }
                if (trace.finishedAt == null) builder.activeRequests += 1
            }
            builders[modelId] = builder
            for (trace in modelTraces) {
                if (builder.candidates.isEmpty() && trace.attempts.isNotEmpty()) {
                    trace.attempts.forEachIndexed { index, attempt ->
                        val definition = LiveCandidateDefinition(
                            channelId = attempt.channelId,
                            channelName = attempt.channelName,
                            credentialId = attempt.credentialId,
                            credentialName = attempt.credentialName,
                            upstreamModel = attempt.upstreamModel,
                            protocols = emptyList(),
                            position = index,
                        )
                        builder.candidates[definition.key] = RouteCandidateBuilder(definition, index)
                    }
                }
                for (attempt in trace.attempts) {
                    val key = candidateKey(attempt.channelId, attempt.credentialId, attempt.upstreamModel)
                    val candidate = builder.candidates.getOrPut(key) {
                        RouteCandidateBuilder(
                            definition = LiveCandidateDefinition(
                                channelId = attempt.channelId,
                                channelName = attempt.channelName,
                                credentialId = attempt.credentialId,
                                credentialName = attempt.credentialName,
                                upstreamModel = attempt.upstreamModel,
                                protocols = emptyList(),
                                position = builder.candidates.size,
                            ),
                            order = builder.candidates.size,
                        )
                    }
                    candidate.attempts += 1
                    val eventAt = attempt.finishedAt ?: attempt.startedAt
                    if (trace.finishedAt == null && attempt.state == "active") {
                        candidate.activeRequests += 1
                        val active = candidate.activeAttempt
                        if (active == null || attempt.startedAt >= active.startedAt) {
                            candidate.activeAttempt = attempt
                        }
                    }
                    if (eventAt > candidate.latestEventAt || (eventAt == candidate.latestEventAt && attempt.eventSeq >= candidate.latestEventSeq)) {
                        candidate.latestEventAt = eventAt
                        candidate.latestEventSeq = attempt.eventSeq
                        candidate.latestAttempt = attempt
                        candidate.latestSkipAt = null
                        candidate.latestSkipReason = null
                    }
                }
                for (skip in trace.skipped) {
                    val key = candidateKey(skip.channelId, skip.credentialId, skip.upstreamModel)
                    val candidate = builder.candidates.getOrPut(key) {
                        RouteCandidateBuilder(
                            definition = LiveCandidateDefinition(
                                channelId = skip.channelId,
                                channelName = skip.channelName,
                                credentialId = skip.credentialId,
                                credentialName = skip.credentialName,
                                upstreamModel = skip.upstreamModel,
                                protocols = emptyList(),
                                position = builder.candidates.size,
                            ),
                            order = builder.candidates.size,
                        )
                    }
                    if (skip.at > candidate.latestEventAt || (skip.at == candidate.latestEventAt && skip.eventSeq >= candidate.latestEventSeq)) {
                        candidate.latestEventAt = skip.at
                        candidate.latestEventSeq = skip.eventSeq
                        candidate.latestSkipAt = skip.at
                        candidate.latestSkipReason = skip.reason
                    }
                }
            }
        }
        return builders.values.sortedWith(
            compareByDescending<RouteBuilder> { it.activeRequests }
                .thenByDescending { it.lastUsedAt ?: 0L }
                .thenBy { it.modelId },
        )
    }

    private fun trimLocked() {
        if (traces.size <= maxCompleted) return
        val completed = traces.values.filter { it.finishedAt != null }
        if (completed.size <= maxCompleted) return
        val overflow = completed.size - maxCompleted
        completed.sortedWith(
            compareBy<MutableTrace> { it.finishedAt ?: Long.MAX_VALUE }
                .thenBy { it.seq },
        ).take(overflow).forEach { traces.remove(it.traceKey) }
    }

    private fun touchLocked(trace: MutableTrace) {
        sequence += 1
        trace.seq = sequence
        trace.updatedAt = clock()
    }

    private fun applyUsage(trace: MutableTrace, usage: Usage?) {
        if (usage == null) return
        usage.input?.let { trace.inputTokens = it }
        usage.output?.let { trace.outputTokens = it }
        usage.total?.let { trace.reportedTotalTokens = it }
        trace.totalTokens = trace.reportedTotalTokens ?: if (trace.inputTokens != null || trace.outputTokens != null) {
            (trace.inputTokens ?: 0L) + (trace.outputTokens ?: 0L)
        } else {
            null
        }
    }

    private data class LiveCandidateDefinition(
        val channelId: String,
        val channelName: String,
        val credentialId: String,
        val credentialName: String,
        val upstreamModel: String,
        val protocols: List<String>,
        val position: Int,
        val score: RoutingLiveScore? = null,
    ) {
        val key: String get() = candidateKey(channelId, credentialId, upstreamModel)
    }

    private class RouteCandidateBuilder(
        val definition: LiveCandidateDefinition,
        val order: Int,
    ) {
        var attempts: Int = 0
        var activeRequests: Int = 0
        var latestEventAt: Long = Long.MIN_VALUE
        var latestEventSeq: Long = Long.MIN_VALUE
        var latestAttempt: RoutingLiveTraceAttempt? = null
        var activeAttempt: RoutingLiveTraceAttempt? = null
        var latestSkipAt: Long? = null
        var latestSkipReason: String? = null

        fun toSnapshot(now: Long): RoutingLiveRouteCandidate {
            val active = activeRequests > 0
            val latest = latestAttempt
            val skipAt = latestSkipAt
            val state = when {
                active -> "active"
                skipAt != null && skipAt >= (latest?.finishedAt ?: latest?.startedAt ?: Long.MIN_VALUE) -> "skipped"
                latest?.state == "success" -> "success"
                latest?.state == "failed" -> "failed"
                else -> "idle"
            }
            val latestOutput = latest?.outputTokens
            val liveSpeed = when {
                active -> {
                    val current = activeAttempt
                    val currentOutput = current?.outputTokens
                    if (current != null && currentOutput != null) {
                        val elapsed = maxOf(1L, now - current.startedAt - (current.firstTokenMs ?: 0L))
                        currentOutput * 1000.0 / elapsed
                    } else {
                        null
                    }
                }
                latest != null -> latest.elapsedMs?.let { elapsed ->
                    tokensPerSecond(latestOutput, elapsed, latest.firstTokenMs)
                }
                else -> null
            }
            return RoutingLiveRouteCandidate(
                channelId = definition.channelId,
                channelName = definition.channelName,
                credentialId = definition.credentialId,
                credentialName = definition.credentialName,
                upstreamModel = definition.upstreamModel,
                protocols = definition.protocols,
                position = definition.position,
                order = order,
                state = state,
                activeRequests = activeRequests,
                attempts = attempts,
                lastStatusCode = latest?.statusCode,
                lastErrorCode = latest?.errorCode,
                lastElapsedMs = latest?.elapsedMs ?: latest?.let { maxOf(0L, now - it.startedAt) },
                lastFirstTokenMs = latest?.firstTokenMs,
                lastUsedAt = maxOf(latest?.finishedAt ?: latest?.startedAt ?: 0L, latestSkipAt ?: 0L).takeIf { it > 0 },
                tokensPerSecond = liveSpeed,
                skipReason = if (state == "skipped") latestSkipReason else null,
            )
        }
    }

    private class RouteBuilder(val modelId: String) {
        var mode: String? = null
        var routeFingerprint: Long? = null
        var strategy: String? = null
        var priorityMode: String? = null
        var schedulerEnabled: Boolean? = null
        var activeRequests: Int = 0
        var lastUsedAt: Long? = null
        val candidates = LinkedHashMap<String, RouteCandidateBuilder>()
        var routingMetadataStartedSeq: Long? = null

        fun mergeMetadata(trace: RoutingLiveTrace) {
            val latestMetadataStartedSeq = routingMetadataStartedSeq
            if (trace.routeMetadataCaptured &&
                (latestMetadataStartedSeq == null || trace.startedSeq > latestMetadataStartedSeq)
            ) {
                mode = trace.routeMode
                routeFingerprint = trace.routeFingerprint
                routingMetadataStartedSeq = trace.startedSeq
            }
            strategy = strategy ?: trace.strategy
            priorityMode = priorityMode ?: trace.priorityMode
            schedulerEnabled = schedulerEnabled ?: trace.schedulerEnabled
        }

        fun toSnapshot(now: Long): RoutingLiveRoute = RoutingLiveRoute(
            modelId = modelId,
            mode = mode,
            routeFingerprint = routeFingerprint,
            strategy = strategy,
            priorityMode = priorityMode,
            schedulerEnabled = schedulerEnabled,
            activeRequests = activeRequests,
            lastUsedAt = lastUsedAt,
            candidates = candidates.values.map { it.toSnapshot(now) },
        )
    }

    private class MutableTrace(
        val traceKey: String,
        var seq: Long,
        val startedSeq: Long = seq,
        val requestId: String,
        val startedAt: Long,
        var updatedAt: Long,
        var finishedAt: Long? = null,
        val clientKeyId: String?,
        val clientKeyName: String?,
        val modelId: String,
        val protocol: String,
        val stream: Boolean,
        var state: String = "routing",
        var statusCode: Int? = null,
        var errorCode: String? = null,
        var failureStage: String? = null,
        var routeMode: String? = null,
        var routeFingerprint: Long? = null,
        var routeMetadataCaptured: Boolean = false,
        var strategy: String? = null,
        var priorityMode: String? = null,
        var schedulerEnabled: Boolean? = null,
        var totalMs: Long? = null,
        var firstTokenMs: Long? = null,
        var inputTokens: Long? = null,
        var outputTokens: Long? = null,
        var reportedTotalTokens: Long? = null,
        var totalTokens: Long? = null,
        var bytesOut: Long = 0,
        var candidates: List<LiveCandidateDefinition> = emptyList(),
        val attempts: MutableList<MutableAttempt> = mutableListOf(),
        val skipped: MutableList<LiveSkipEvent> = mutableListOf(),
    ) {
        fun toSnapshot(now: Long): RoutingLiveTrace {
            val elapsed = finishedAt?.let { totalMs ?: (it - startedAt) } ?: maxOf(0L, now - startedAt)
            return RoutingLiveTrace(
                seq = seq,
                startedSeq = startedSeq,
                traceKey = traceKey,
                requestId = requestId,
                startedAt = startedAt,
                updatedAt = updatedAt,
                finishedAt = finishedAt,
                clientKeyId = clientKeyId,
                clientKeyName = clientKeyName,
                modelId = modelId,
                protocol = protocol,
                stream = stream,
                state = state,
                statusCode = statusCode,
                errorCode = errorCode,
                failureStage = failureStage,
                routeMode = routeMode,
                routeFingerprint = routeFingerprint,
                routeMetadataCaptured = routeMetadataCaptured,
                strategy = strategy,
                priorityMode = priorityMode,
                schedulerEnabled = schedulerEnabled,
                elapsedMs = maxOf(0L, elapsed),
                firstTokenMs = firstTokenMs,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                totalTokens = totalTokens ?: if (inputTokens != null || outputTokens != null) {
                    (inputTokens ?: 0L) + (outputTokens ?: 0L)
                } else {
                    null
                },
                bytesOut = bytesOut,
                tokensPerSecond = tokensPerSecond(outputTokens, elapsed, firstTokenMs),
                candidates = candidates.mapIndexed { index, candidate ->
                    RoutingLiveTraceCandidate(
                        channelId = candidate.channelId,
                        channelName = candidate.channelName,
                        credentialId = candidate.credentialId,
                        credentialName = candidate.credentialName,
                        upstreamModel = candidate.upstreamModel,
                        protocols = candidate.protocols,
                        position = candidate.position,
                        order = index,
                        score = candidate.score,
                    )
                },
                attempts = attempts.map { it.toSnapshot(now) },
                skipped = skipped.map { it.toSnapshot() },
            )
        }
    }

    private class MutableAttempt(
        val index: Int,
        val channelId: String,
        val channelName: String,
        val credentialId: String,
        val credentialName: String,
        val upstreamModel: String,
        val upstreamProtocol: String?,
        val startedAt: Long,
        val baseOutputTokens: Long,
        var state: String = "active",
        var statusCode: Int? = null,
        var errorCode: String? = null,
        var failoverFromIndex: Int? = null,
        var failoverReason: String? = null,
        var elapsedMs: Long? = null,
        var firstTokenMs: Long? = null,
        var outputTokens: Long? = null,
        var finishedAt: Long? = null,
        var eventSeq: Long = 0,
    ) {
        fun toSnapshot(now: Long): RoutingLiveTraceAttempt {
            val elapsed = elapsedMs ?: maxOf(0L, now - startedAt)
            return RoutingLiveTraceAttempt(
                index = index,
                channelId = channelId,
                channelName = channelName,
                credentialId = credentialId,
                credentialName = credentialName,
                upstreamModel = upstreamModel,
                upstreamProtocol = upstreamProtocol,
                state = state,
                statusCode = statusCode,
                errorCode = errorCode,
                failoverFromIndex = failoverFromIndex,
                failoverReason = failoverReason,
                elapsedMs = elapsed,
                firstTokenMs = firstTokenMs,
                outputTokens = outputTokens,
                tokensPerSecond = tokensPerSecond(outputTokens, elapsed, firstTokenMs),
                startedAt = startedAt,
                finishedAt = finishedAt,
                eventSeq = eventSeq,
            )
        }
    }

    private data class LiveSkipEvent(
        val channelId: String,
        val channelName: String,
        val credentialId: String,
        val credentialName: String,
        val upstreamModel: String,
        val reason: String,
        val at: Long,
        val eventSeq: Long,
    ) {
        fun toSnapshot() = RoutingLiveTraceSkip(
            channelId = channelId,
            channelName = channelName,
            credentialId = credentialId,
            credentialName = credentialName,
            upstreamModel = upstreamModel,
            reason = reason,
            at = at,
            eventSeq = eventSeq,
        )
    }

    internal fun configureCandidates(
        traceKey: String,
        strategy: String,
        priorityMode: String,
        schedulerEnabled: Boolean,
        candidates: List<RouteCandidate>,
        scores: Map<RouteCandidate, CandidateScore>,
    ) {
        val sampledAt = clock()
        update(traceKey) { trace ->
            trace.strategy = strategy
            trace.priorityMode = priorityMode
            trace.schedulerEnabled = schedulerEnabled
            trace.candidates = candidates.map { candidate ->
                LiveCandidateDefinition(
                    channelId = candidate.channel.id,
                    channelName = candidate.channel.name,
                    credentialId = candidate.credential.id,
                    credentialName = candidate.credential.name,
                    upstreamModel = candidate.upstreamModel,
                    protocols = candidate.channel.protocols.map { it.value },
                    position = candidate.position,
                    score = scores[candidate]?.let {
                        RoutingLiveScore(it, sampledAt, trace.stream, trace.protocol, strategy, priorityMode)
                    },
                )
            }
            true
        }
    }

    internal fun route(traceKey: String, mode: String?, fingerprint: Long?) {
        update(traceKey) { trace ->
            if (trace.routeMetadataCaptured && trace.routeMode == mode && trace.routeFingerprint == fingerprint) {
                return@update false
            }
            trace.routeMode = mode
            trace.routeFingerprint = fingerprint
            trace.routeMetadataCaptured = true
            true
        }
    }

    internal fun skip(traceKey: String, candidate: RouteCandidate, reason: String) {
        update(traceKey) { trace ->
            if (trace.skipped.any {
                    it.channelId == candidate.channel.id &&
                        it.credentialId == candidate.credential.id &&
                        it.upstreamModel == candidate.upstreamModel &&
                        it.reason == reason
                }
            ) return@update false
            trace.skipped += LiveSkipEvent(
                channelId = candidate.channel.id,
                channelName = candidate.channel.name,
                credentialId = candidate.credential.id,
                credentialName = candidate.credential.name,
                upstreamModel = candidate.upstreamModel,
                reason = reason,
                at = clock(),
                eventSeq = ++eventSequence,
            )
            true
        }
    }

    internal fun attemptStarted(
        traceKey: String,
        candidate: RouteCandidate,
        upstreamProtocol: String?,
        usage: Usage?,
    ) {
        update(traceKey) { trace ->
            val active = trace.attempts.lastOrNull()
            if (active != null && active.state == "active" &&
                active.channelId == candidate.channel.id &&
                active.credentialId == candidate.credential.id &&
                active.upstreamModel == candidate.upstreamModel
            ) return@update false
            trace.attempts += MutableAttempt(
                index = trace.attempts.size + 1,
                channelId = candidate.channel.id,
                channelName = candidate.channel.name,
                credentialId = candidate.credential.id,
                credentialName = candidate.credential.name,
                upstreamModel = candidate.upstreamModel,
                upstreamProtocol = upstreamProtocol,
                startedAt = clock(),
                baseOutputTokens = usage?.output ?: 0L,
                eventSeq = ++eventSequence,
            )
            trace.state = "attempting"
            true
        }
    }

    internal fun attemptFinished(traceKey: String, record: UpstreamAttemptRecord, usage: Usage?) {
        update(traceKey) { trace ->
            val attempt = trace.attempts.firstOrNull { it.index == record.index }
                ?: trace.attempts.lastOrNull {
                    it.state == "active" &&
                        it.channelId == record.channelId &&
                        it.credentialId == record.channelKeyId &&
                        it.upstreamModel == record.upstreamModel
                }
                ?: return@update false
            val now = clock()
            attempt.finishedAt = now
            attempt.eventSeq = ++eventSequence
            attempt.elapsedMs = record.elapsedMs
            attempt.firstTokenMs = record.firstTokenMs
            attempt.statusCode = record.statusCode
            attempt.errorCode = record.errorCode
            attempt.failoverFromIndex = record.failoverFromIndex
            attempt.failoverReason = record.failoverReason
            attempt.state = if (record.errorCode == null && (record.statusCode ?: 200) < 400) "success" else "failed"
            val output = usage?.output ?: 0L
            val delta = (output - attempt.baseOutputTokens).coerceAtLeast(0L)
            if (delta > 0) attempt.outputTokens = delta
            applyUsage(trace, usage)
            true
        }
    }

    internal fun firstToken(traceKey: String, firstTokenMs: Long, attemptFirstTokenMs: Long? = null) {
        update(traceKey) { trace ->
            var changed = false
            if (trace.firstTokenMs == null) {
                trace.firstTokenMs = firstTokenMs
                changed = true
            }
            val active = trace.attempts.lastOrNull { it.state == "active" }
            if (active != null && active.firstTokenMs == null) {
                active.firstTokenMs = attemptFirstTokenMs ?: firstTokenMs
                changed = true
            }
            changed
        }
    }

    internal fun updateUsage(traceKey: String, usage: Usage?) {
        if (usage == null) return
        update(traceKey) { trace ->
            val beforeInput = trace.inputTokens
            val beforeOutput = trace.outputTokens
            val beforeTotal = trace.totalTokens
            applyUsage(trace, usage)
            val changed = beforeInput != trace.inputTokens || beforeOutput != trace.outputTokens || beforeTotal != trace.totalTokens
            val active = trace.attempts.lastOrNull { it.state == "active" }
            val usageOutput = usage.output
            if (active != null && usageOutput != null) {
                val delta = (usageOutput - active.baseOutputTokens).coerceAtLeast(0L)
                if (delta > 0 && active.outputTokens != delta) {
                    active.outputTokens = delta
                    return@update true
                }
            }
            changed
        }
    }
}

internal class RoutingLiveTraceHandle internal constructor(
    private val store: RoutingLiveTraceStore,
    val traceKey: String,
) {
    private val pendingBytes = AtomicLong()
    @Volatile
    private var lastProgressAt = 0L

    fun route(mode: String?, fingerprint: Long?) = store.route(traceKey, mode, fingerprint)

    fun configureCandidates(
        strategy: String,
        priorityMode: String,
        schedulerEnabled: Boolean,
        candidates: List<RouteCandidate>,
        scores: Map<RouteCandidate, CandidateScore> = emptyMap(),
    ) = store.configureCandidates(traceKey, strategy, priorityMode, schedulerEnabled, candidates, scores)

    fun skip(candidate: RouteCandidate, reason: String) = store.skip(traceKey, candidate, reason)

    fun attemptStarted(candidate: RouteCandidate, upstreamProtocol: String?, usage: Usage?) =
        store.attemptStarted(traceKey, candidate, upstreamProtocol, usage)

    fun attemptFinished(record: UpstreamAttemptRecord, usage: Usage?) =
        store.attemptFinished(traceKey, record, usage)

    fun firstToken(firstTokenMs: Long, attemptFirstTokenMs: Long? = null) =
        store.firstToken(traceKey, firstTokenMs, attemptFirstTokenMs)

    fun updateUsage(usage: Usage?) = store.updateUsage(traceKey, usage)

    fun streamProgress(bytes: Long, markStreaming: Boolean = true) {
        if (bytes <= 0) return
        pendingBytes.addAndGet(bytes)
        val now = System.currentTimeMillis()
        if (now - lastProgressAt < 500) return
        lastProgressAt = now
        val delta = pendingBytes.getAndSet(0)
        if (delta > 0) store.addStreamBytes(traceKey, delta, markStreaming)
    }

    fun finish(
        statusCode: Int,
        errorCode: String?,
        failureStage: String?,
        totalMs: Long,
        usage: Usage?,
        stream: Boolean,
    ) = store.finish(
        traceKey = traceKey,
        statusCode = statusCode,
        errorCode = errorCode,
        failureStage = failureStage,
        totalMs = totalMs,
        usage = usage,
        stream = stream,
        pendingBytes = pendingBytes.getAndSet(0),
    )
}

private fun candidateKey(channelId: String, credentialId: String, upstreamModel: String): String =
    "$channelId\u0000$credentialId\u0000$upstreamModel"

private fun tokensPerSecond(outputTokens: Long?, elapsedMs: Long, firstTokenMs: Long?): Double? {
    if (outputTokens == null || outputTokens <= 0 || elapsedMs <= 0) return null
    val generationMs = (elapsedMs - (firstTokenMs ?: 0L)).coerceAtLeast(1L)
    return outputTokens * 1000.0 / generationMs
}
