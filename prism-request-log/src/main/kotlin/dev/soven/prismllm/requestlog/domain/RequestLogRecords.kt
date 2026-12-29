package dev.soven.prismllm.requestlog.domain

import dev.soven.prismllm.pricing.domain.ModelPriceTier
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.shared.domain.FailureStage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import java.math.BigDecimal
import kotlinx.serialization.Serializable

/**
 * 请求日志记录。请求正文仅在显式启用时单独保存，响应正文不保存。
 *
 * @author 文杰
 * @since 2026-10-21
 */
data class RequestLogRecord(
    val requestId: String,
    val traceId: String? = null,
    val clientKeyId: String?,
    val clientKeyName: String?,
    /** 调用方 IP；取不到时为 null。 */
    val clientIp: String? = null,
    /** 调用方 User-Agent，截断保存；缺失时为 null。 */
    val clientUserAgent: String? = null,
    val alias: String,
    val channelId: String?,
    val channelName: String?,
    val channelKeyId: String? = null,
    val channelKeyName: String? = null,
    val upstreamModel: String?,
    val protocol: GatewayProtocol,
    val upstreamProtocol: GatewayProtocol? = null,
    val stream: Boolean? = null,
    val statusCode: Int,
    val firstTokenMs: Long?,
    val totalMs: Long,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cachedTokens: Long?,
    val cachedWriteTokens: Long? = null,
    val reasoningTokens: Long?,
    val reasoningEffort: String?,
    val totalTokens: Long?,
    val usageKnown: Boolean,
    val costAmount: BigDecimal?,
    val costCurrency: String?,
    val inputPricePerMillion: BigDecimal?,
    val outputPricePerMillion: BigDecimal?,
    val cachedInputPricePerMillion: BigDecimal?,
    val cachedInputWritePricePerMillion: BigDecimal? = null,
    val pricingMode: PricingMode = PricingMode.TOKEN,
    val perRequestPrice: BigDecimal? = null,
    val priceTiers: List<ModelPriceTier> = emptyList(),
    val errorCode: String?,
    val failureStage: FailureStage?,
    val errorMessage: String?,
    val upstreamErrorCode: String?,
    val upstreamErrorBody: String? = null,
    val createdAt: Long,
    val upstreamAttempts: Int? = null,
    /** 每次上游尝试或路由跳过的明细，按发生顺序排列。 */
    val attempts: List<UpstreamAttemptRecord> = emptyList(),
    val pricingModelId: String? = null,
    val id: Long = 0,
    val requestBody: String? = null,
    val requestBodySizeBytes: Long? = null,
    val requestBodySizeExact: Boolean = true,
    val requestBodyCaptured: Boolean = requestBody != null,
    val requestBodyTruncated: Boolean = false,
    /** 调用方请求的运行模式。历史记录及请求体解析失败时为 null。 */
    val reasoningMode: String? = null,
)

/**
 * 单次上游尝试或路由跳过的日志明细。只记录路由与结果元数据，不保存 prompt 或响应正文。
 *
 * @author 文杰
 * @since 2026-10-30
 */
data class UpstreamAttemptRecord(
    /** 实际上游尝试序号；路由跳过记录为 0。 */
    val index: Int,
    val channelId: String? = null,
    val channelName: String? = null,
    val channelKeyId: String? = null,
    val channelKeyName: String? = null,
    val upstreamModel: String? = null,
    /** 上游响应自报的模型标识；历史记录或上游未提供时为 null。 */
    val upstreamReportedModel: String? = null,
    val upstreamProtocol: GatewayProtocol? = null,
    /** 未拿到上游 HTTP 响应时为 null。 */
    val statusCode: Int? = null,
    val upstreamErrorStatusCode: Int? = null,
    /** 本次尝试的网关错误码；成功为 null。 */
    val errorCode: String? = null,
    /** 上游返回的错误码；成功或非上游错误为 null。 */
    val upstreamErrorCode: String? = null,
    val errorMessage: String? = null,
    val elapsedMs: Long,
    val firstTokenMs: Long? = null,
    /** 本次尝试已向客户端提交响应。 */
    val committed: Boolean = false,
    val retryable: Boolean = false,
    /** 该条记录是路由阶段被跳过的候选，没有发起上游请求。 */
    val skipped: Boolean = false,

    val skipReason: String? = null,
    /** 触发本次故障切换的前一条实际上游尝试序号；无换候选时为 null。 */
    val failoverFromIndex: Int? = null,
    /** 触发故障切换的网关错误码；只记录内部错误码，不保存上游响应正文。 */
    val failoverReason: String? = null,
    val forwardingMode: String? = null,
    val modelRewritten: Boolean? = null,
    val billing: AttemptBilling? = null,
    val forwarding: ForwardingDetails? = null,
    /** 仅保留已确认的输出上限标记，供历史回放分类。 */
    val outputLimitReached: Boolean = false,
)

/** 只保存计价所需的数量与十进制快照，缺少报价、缺少用量和已知零价可区分。 */
@Serializable
data class AttemptBilling(
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cachedTokens: Long?,
    val cachedWriteTokens: Long?,
    val totalTokens: Long?,
    val costUsd: String?,
    val pricingMode: String?,
    val inputRate: String?,
    val outputRate: String?,
    val cachedRate: String?,
    val writeRate: String?,
    val perRequestPrice: String?,
    val tiersJson: String? = null,
    val source: String? = null,
)

val RequestLogRecord.partialCost: Boolean
    get() = costAmount != null && attempts.any { !it.skipped && it.billing != null && it.billing.costUsd == null }

/** 脱敏的出站处理结果。字段数按不区分大小写的名称计，不保留名称或值。 */
@Serializable
data class ForwardingDetails(
    val transport: String,
    val queryHandling: String,
    val bodyHandling: String,
    val forwardedHeaders: Int? = null,
    val filteredHeaders: Int? = null,
    val systemPromptApplied: Boolean? = null,
    val overridesConfigured: Boolean? = null,
)
