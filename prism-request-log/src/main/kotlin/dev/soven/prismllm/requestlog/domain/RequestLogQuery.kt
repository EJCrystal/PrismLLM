package dev.soven.prismllm.requestlog.domain

import kotlinx.serialization.Serializable

data class RequestLogQuery(
    val from: Long? = null,
    val to: Long? = null,
    val keyword: String? = null,
    val channelId: String? = null,
    val model: String? = null,
    val httpStatus: String? = null,
    val outcome: String? = null,
    val requestId: String? = null,
    val traceId: String? = null,
    val logId: Long? = null,
    val failedAttemptChannel: String? = null,
    val attemptError: String? = null,
    val attemptModel: String? = null,
    val attemptKeyId: String? = null,
    val clientKeyId: String? = null,
    val upstreamModel: String? = null,
    val protocol: String? = null,
    val errorCode: String? = null,
)

@Serializable
data class RequestLogFilterOption(val value: String, val label: String)

@Serializable
data class RequestLogFilterOptions(
    val channels: List<RequestLogFilterOption>,
    val models: List<RequestLogFilterOption>,
    val statuses: List<RequestLogFilterOption>,
)

internal val requestCancellationCodes = setOf("client_disconnect", "client_cancelled", "responses_cancelled")

fun isRequestCancellation(statusCode: Int?, errorCode: String?): Boolean =
    statusCode == 499 || errorCode in requestCancellationCodes

fun RequestLogRecord.requestOutcome(): String = when {
    isRequestCancellation(statusCode, errorCode) -> "cancelled"
    statusCode >= 400 || !errorCode.isNullOrEmpty() || !upstreamErrorCode.isNullOrEmpty() -> "failed"
    statusCode !in 200..299 -> "other"
    (upstreamAttempts ?: 0) > 1 || attempts.count { !it.skipped } > 1 || attempts.any {
        !it.skipped && (!it.errorCode.isNullOrEmpty() || (it.statusCode ?: 0) >= 400 || (it.upstreamErrorStatusCode ?: 0) >= 400)
    } -> "recovered"
    else -> "success"
}
