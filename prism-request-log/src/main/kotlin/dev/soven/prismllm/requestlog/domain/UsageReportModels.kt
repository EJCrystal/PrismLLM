package dev.soven.prismllm.requestlog.domain

import java.math.BigDecimal

data class UsageReportQuery(
    val from: Long,
    val to: Long,
    val clientKeyId: String? = null,
    val channelId: String? = null,
    val model: String? = null,
    val protocol: String? = null,
    val timezoneOffsetMinutes: Int = 0,
)

data class UsageTotal(
    val requests: Long = 0,
    val errors: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cachedTokens: Long = 0,
    val cachedWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val totalTokens: Long = 0,
    val activeClientKeys: Long = 0,
    val failovers: Long = 0,
    val avgFirstTokenMs: Long? = null,
    val avgTotalMs: Long? = null,
    /** 区间内费用合计（USD）；没有任何可计费请求时为 null。 */
    val costUsd: BigDecimal? = null,
    val pricedRequests: Long = 0,
    val unpricedRequests: Long = 0,
    val unknownUsageRequests: Long = 0,
    val successfulLatencySamples: Long = 0,
    val p50TotalMs: Double? = null,
    val p90TotalMs: Double? = null,
    val p99TotalMs: Double? = null,
)

data class UsageGroup(
    val id: String,
    val name: String? = null,
    val requests: Long,
    val errors: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cachedTokens: Long = 0,
    val cachedWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val totalTokens: Long,
    val failovers: Long = 0,
    val avgFirstTokenMs: Long? = null,
    val avgTotalMs: Long? = null,
    val costUsd: BigDecimal?,
    /** 仅当组内每条记录都有费用及总 Token 时，允许按百万 Token 比较。 */
    val costCoverageComplete: Boolean = false,
)

data class UsageTrendPoint(
    val bucketStart: Long,
    val requests: Long,
    val errors: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cachedTokens: Long,
    val cachedWriteTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val costUsd: BigDecimal?,
    val missingCosts: Long = 0,
    val costCoverageComplete: Boolean = false,
)

data class UsageReport(
    val from: Long,
    val to: Long,
    val granularity: String,
    val total: UsageTotal,
    val trend: List<UsageTrendPoint>,
    val byClientKey: List<UsageGroup>,
    val byChannel: List<UsageGroup>,
    val byModel: List<UsageGroup>,
    val byChannelKey: List<UsageGroup>,
    val byProtocol: List<UsageGroup>,
    val byErrorCode: List<UsageGroup>,
)
