package dev.soven.prismllm.proxy

import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.pricing.domain.BILLING_CURRENCY
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.pricing.domain.ResolvedModelPrice
import dev.soven.prismllm.pricing.persistence.PricingTierCodec
import dev.soven.prismllm.quota.domain.quotaTokensFromUsage
import dev.soven.prismllm.quota.infra.RequestLimitLease
import dev.soven.prismllm.requestlog.domain.BillingCalculator
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.math.BigDecimal

internal data class ChannelQuotaCharge(
    val lease: ChannelKeyDailyLease,
    val tokens: Long,
    val cost: BigDecimal,
)

/** 未计价的请求结束记录只计算一次 USD 费用；结算故障不改变响应，也不阻止日志与指标收尾。 */
internal class RequestFinalizer(
    private val resolvePrice: suspend (RequestLogRecord) -> ResolvedModelPrice?,
    private val settleUsage: suspend (RequestLimitLease, Long, BigDecimal) -> Unit,
    private val settleChannelUsage: (suspend (ChannelKeyDailyLease, Long, BigDecimal) -> Unit)? = null,
    private val recordMetrics: (RequestLogRecord) -> Unit,
    private val submitRecord: (RequestLogRecord) -> Unit,
    private val onFailure: (RequestLogRecord, String, Exception) -> Unit,
    private val persistRequest: (suspend (RequestLogRecord, RequestLimitLease?, List<ChannelQuotaCharge>, Long, BigDecimal) -> Unit)? = null,
) {
    suspend fun finish(
        record: RequestLogRecord,
        lease: RequestLimitLease?,
        channelQuotaLease: ChannelKeyDailyLease? = null,
        channelQuotaCharges: List<ChannelQuotaCharge> = emptyList(),
        elapsedMs: () -> Long = { record.totalMs },
        priceSnapshot: ResolvedModelPrice? = null,
        priceSnapshotCaptured: Boolean = false,
    ) = withContext(NonCancellable) {
        val priced = try {
            if (priceSnapshotCaptured) withCost(record, priceSnapshot, true) else withCost(record)
        } catch (cause: Exception) {
            reportFailure(record, "pricing", cause)
            record
        }
        val tokens = quotaTokensFromUsage(priced.totalTokens, priced.inputTokens, priced.outputTokens)
        val cost = priced.costAmount ?: BigDecimal.ZERO
        val completed = priced.copy(totalMs = elapsedMs())
        val effectiveChannelCharges = if (channelQuotaCharges.isNotEmpty()) {
            channelQuotaCharges.filter { it.tokens > 0 || it.cost.signum() > 0 }
        } else {
            listOfNotNull(channelQuotaLease?.let { ChannelQuotaCharge(it, tokens, cost) })
                .filter { it.tokens > 0 || it.cost.signum() > 0 }
        }
        val persistentWriter = persistRequest
        if (persistentWriter != null) {
            try {
                persistentWriter(completed, lease, effectiveChannelCharges, tokens, cost)
            } catch (cause: Exception) {
                // 可重试的磁盘/数据库故障由持久写入器保留在补偿队列中继续重放，不会抛到这里；
                // 走到这里的失败表示事件未被接受，回退到原有同步结算与日志提交，避免用量丢失。
                reportFailure(completed, "durable_write", cause)
                if (lease != null) {
                    try {
                        settleUsage(lease, tokens, cost)
                    } catch (fallback: Exception) {
                        reportFailure(priced, "quota", fallback)
                    }
                }
                settleChannelQuota(priced, effectiveChannelCharges)
                try {
                    submitRecord(completed)
                } catch (fallback: Exception) {
                    reportFailure(completed, "request_log", fallback)
                }
            }
        } else {
            if (lease != null) {
                try {
                    // settleUsage 的 finally 负责唯一一次并发释放；失败时不能重复 release。
                    settleUsage(lease, tokens, cost)
                } catch (cause: Exception) {
                    reportFailure(priced, "quota", cause)
                }
            }
            settleChannelQuota(priced, effectiveChannelCharges)
        }
        try {
            recordMetrics(completed)
        } catch (cause: Exception) {
            reportFailure(completed, "metrics", cause)
        }
        if (persistentWriter == null) {
            try {
                submitRecord(completed)
            } catch (cause: Exception) {
                reportFailure(completed, "request_log", cause)
            }
        }
    }

    private fun reportFailure(record: RequestLogRecord, stage: String, cause: Exception) {
        runCatching { onFailure(record, stage, cause) }
    }

    private suspend fun settleChannelQuota(
        record: RequestLogRecord,
        charges: List<ChannelQuotaCharge>,
    ) {
        val settle = settleChannelUsage ?: return
        for (charge in charges) {
            try {
                settle(charge.lease, charge.tokens, charge.cost)
            } catch (cause: Exception) {
                reportFailure(record, "channel_quota", cause)
            }
        }
    }

    private suspend fun withCost(
        record: RequestLogRecord,
        snapshot: ResolvedModelPrice? = null,
        snapshotCaptured: Boolean = false,
    ): RequestLogRecord {
        // 不同尝试可能使用不同渠道价格、阶梯和缓存折扣，不能按末次价格重算总用量。
        val bills = record.attempts.filterNot { it.skipped }.mapNotNull { it.billing }
        if (bills.isNotEmpty()) {
            val amount = bills.mapNotNull { it.costUsd?.toBigDecimal() }.reduceOrNull(BigDecimal::add)
            val total = record.copy(costAmount = amount, costCurrency = amount?.let { BILLING_CURRENCY })
            // 单次也以尝试快照为准，保留已知零费用及其单价。多次尝试没有统一单价。
            val bill = bills.singleOrNull() ?: return total
            if (amount == null) return total
            val mode = PricingMode.fromValue(bill.pricingMode)
            if (mode == PricingMode.PER_REQUEST) {
                return total.copy(pricingMode = mode, perRequestPrice = bill.perRequestPrice?.toBigDecimal())
            }
            val input = bill.inputRate?.toBigDecimal()
            return total.copy(
                pricingMode = mode,
                inputPricePerMillion = input,
                outputPricePerMillion = bill.outputRate?.toBigDecimal(),
                cachedInputPricePerMillion = if (mode == PricingMode.TOKEN) bill.cachedRate?.toBigDecimal() ?: input else null,
                cachedInputWritePricePerMillion = if (mode == PricingMode.TOKEN) bill.writeRate?.toBigDecimal() ?: input else null,
                priceTiers = bill.tiersJson?.let(PricingTierCodec::decode).orEmpty(),
            )
        }
        val price = if (snapshotCaptured) snapshot else resolvePrice(record)
        price ?: return record
        // BillingCalculator 的统一计价入口拒绝非 USD 价格；新请求保持费用未知，不把原币金额当美元结算。
        val cost = BillingCalculator.calculate(record, price) ?: return record
        return record.copy(
            costAmount = cost.amount,
            costCurrency = cost.currency,
            inputPricePerMillion = cost.inputPricePerMillion,
            outputPricePerMillion = cost.outputPricePerMillion,
            cachedInputPricePerMillion = cost.cachedInputPricePerMillion,
            cachedInputWritePricePerMillion = cost.cachedInputWritePricePerMillion,
            pricingMode = cost.pricingMode,
            perRequestPrice = cost.perRequestPrice,
            priceTiers = cost.priceTiers,
        )
    }
}
