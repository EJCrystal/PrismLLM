package dev.soven.prismllm.api

import kotlinx.serialization.Serializable

/** 管理面实时路由快照；只包含路由元数据，不包含提示词、请求/响应正文或凭据密文。 */
@Serializable
data class RoutingLiveSnapshotResponse(
    val instanceId: String,
    val sampledAt: Long,
    val activityWindowMs: Long,
    val routes: List<RoutingLiveRouteResponse> = emptyList(),
    val traces: List<RoutingLiveTraceResponse> = emptyList(),
)

@Serializable
data class RoutingLiveRouteResponse(
    val modelId: String,
    val mode: String? = null,
    val routeFingerprint: String? = null,
    val strategy: String? = null,
    val priorityMode: String? = null,
    val schedulerEnabled: Boolean? = null,
    val activeRequests: Int = 0,
    val lastUsedAt: Long? = null,
    val candidates: List<RoutingLiveCandidateResponse> = emptyList(),
)

@Serializable
data class RoutingLiveCandidateResponse(
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val protocols: List<String> = emptyList(),
    val position: Int = 0,
    val order: Int = 0,
    val state: String = "idle",
    val activeRequests: Int = 0,
    val attempts: Int = 0,
    val lastStatusCode: Int? = null,
    val lastErrorCode: String? = null,
    val lastElapsedMs: Long? = null,
    val lastFirstTokenMs: Long? = null,
    val lastUsedAt: Long? = null,
    val tokensPerSecond: Double? = null,
    val skipReason: String? = null,
    val cooldownUntil: Long? = null,
    val cooldownReason: String? = null,
    val cooldownScope: String? = null,
    val score: RoutingLiveScoreResponse? = null,
)

@Serializable
data class RoutingLiveTraceResponse(
    val seq: Long,
    val traceKey: String,
    val requestId: String,
    val startedAt: Long,
    val updatedAt: Long,
    val finishedAt: Long? = null,
    val clientKeyId: String? = null,
    val clientKeyName: String? = null,
    val modelId: String,
    val protocol: String,
    val stream: Boolean = false,
    val state: String,
    val statusCode: Int? = null,
    val errorCode: String? = null,
    val failureStage: String? = null,
    val routeMode: String? = null,
    val routeFingerprint: String? = null,
    val strategy: String? = null,
    val priorityMode: String? = null,
    val schedulerEnabled: Boolean? = null,
    val elapsedMs: Long = 0,
    val firstTokenMs: Long? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val totalTokens: Long? = null,
    val bytesOut: Long = 0,
    val tokensPerSecond: Double? = null,
    val candidates: List<RoutingLiveTraceCandidateResponse> = emptyList(),
    val attempts: List<RoutingLiveAttemptResponse> = emptyList(),
    val skipped: List<RoutingLiveSkipResponse> = emptyList(),
)

@Serializable
data class RoutingLiveTraceCandidateResponse(
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val position: Int = 0,
    val order: Int = 0,
    val score: RoutingLiveScoreResponse? = null,
)

@Serializable
data class RoutingLiveAttemptResponse(
    val index: Int,
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val upstreamProtocol: String? = null,
    val state: String,
    val statusCode: Int? = null,
    val errorCode: String? = null,
    val failoverFromIndex: Int? = null,
    val failoverReason: String? = null,
    val elapsedMs: Long? = null,
    val firstTokenMs: Long? = null,
    val outputTokens: Long? = null,
    val tokensPerSecond: Double? = null,
    val startedAt: Long,
    val finishedAt: Long? = null,
)

@Serializable
data class RoutingLiveSkipResponse(
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val reason: String,
    val at: Long,
)

@Serializable
data class RoutingLiveScoreResponse(
    val total: Double,
    val success: Double,
    val latency: Double,
    val load: Double,
    val weight: Double,
    val priority: Double? = null,
    val samples: Long,
    val liveSamples: Long,
    val successSource: String,
    val latencySource: String,
    val groupSize: Int,
    val applied: Boolean,
    val reason: String? = null,
    val sampledAt: Long,
    val stream: Boolean,
    val protocol: String,
    val strategy: String,
    val priorityMode: String,
)
