package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.pricing.domain.BILLING_CURRENCY
import dev.soven.prismllm.pricing.domain.ModelPriceTier
import dev.soven.prismllm.pricing.domain.PricingMode
import java.math.BigDecimal
import java.math.RoundingMode

internal data class ValidatedPriceValues(
    val currency: String,
    val input: BigDecimal,
    val output: BigDecimal,
    val cached: BigDecimal?,
    val cachedWrite: BigDecimal?,
    val pricingMode: PricingMode,
    val perRequest: BigDecimal?,
    val priceTiers: List<ModelPriceTier>,
)

internal data class ValidatedModelPrice(
    val channelId: String,
    val upstreamModel: String,
    val values: ValidatedPriceValues,
)

internal data class ValidatedDefaultModelPrice(
    val modelId: String,
    val values: ValidatedPriceValues,
)

internal data class ValidatedModelPriceBatch(
    val channelId: String,
    val upstreamModels: List<String>,
    val values: ValidatedPriceValues,
)

internal fun validateDefaultModelPrice(request: ModelDefaultPriceRequest): ValidatedDefaultModelPrice {
    val modelId = request.modelId.trim()
    if (modelId.isEmpty() || modelId.length > 200) {
        throw badRequest("invalid_model_default_price", "模型 ID 长度必须在 1..200 之间")
    }
    return ValidatedDefaultModelPrice(
        modelId = modelId,
        values = validatePriceValues(
            request.currency,
            request.inputPricePerMillion,
            request.outputPricePerMillion,
            request.cachedInputPricePerMillion,
            request.cachedInputWritePricePerMillion,
            request.pricingMode,
            request.perRequestPrice,
            request.priceTiers,
        ),
    )
}

internal suspend fun validateModelPriceBatch(
    app: GatewayApplication,
    request: ModelPriceBatchRequest,
): ValidatedModelPriceBatch {
    val channelId = request.channelId.trim()
    if (channelId.isEmpty()) throw badRequest("invalid_model_price", "渠道不能为空")
    if (app.channelRepository.find(channelId) == null) {
        throw badRequest("invalid_model_price", "渠道不存在")
    }
    if (request.upstreamModels.size > 200) {
        throw badRequest("invalid_model_price", "一次最多套用 200 个上游模型")
    }
    val upstreamModels = request.upstreamModels
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    if (upstreamModels.isEmpty()) {
        throw badRequest("invalid_model_price", "至少选择一个上游模型")
    }
    if (upstreamModels.any { it.length > 200 }) {
        throw badRequest("invalid_model_price", "上游模型名长度必须在 1..200 之间")
    }
    return ValidatedModelPriceBatch(
        channelId = channelId,
        upstreamModels = upstreamModels,
        values = validatePriceValues(
            request.currency,
            request.inputPricePerMillion,
            request.outputPricePerMillion,
            request.cachedInputPricePerMillion,
            request.cachedInputWritePricePerMillion,
            request.pricingMode,
            request.perRequestPrice,
            request.priceTiers,
        ),
    )
}

internal suspend fun validateModelPrice(
    app: GatewayApplication,
    request: ModelPriceRequest,
): ValidatedModelPrice {
    val channelId = request.channelId.trim()
    if (channelId.isEmpty()) throw badRequest("invalid_model_price", "渠道不能为空")
    if (app.channelRepository.find(channelId) == null) {
        throw badRequest("invalid_model_price", "渠道不存在")
    }
    val upstreamModel = request.upstreamModel.trim()
    if (upstreamModel.isEmpty() || upstreamModel.length > 200) {
        throw badRequest("invalid_model_price", "上游模型名长度必须在 1..200 之间")
    }
    return ValidatedModelPrice(
        channelId = channelId,
        upstreamModel = upstreamModel,
        values = validatePriceValues(
            request.currency,
            request.inputPricePerMillion,
            request.outputPricePerMillion,
            request.cachedInputPricePerMillion,
            request.cachedInputWritePricePerMillion,
            request.pricingMode,
            request.perRequestPrice,
            request.priceTiers,
        ),
    )
}

private fun validatePriceValues(
    currencyValue: String,
    inputValue: String?,
    outputValue: String?,
    cachedValue: String?,
    cachedWriteValue: String?,
    modeValue: String,
    perRequestValue: String?,
    tierValues: List<ModelPriceTierRequest>,
): ValidatedPriceValues {
    val mode = PricingMode.entries.firstOrNull { it.value == modeValue }
        ?: throw badRequest("invalid_model_price", "计费方式无效")
    val input = if (mode == PricingMode.TOKEN) {
        parsePrice(inputValue.orEmpty(), "输入单价")
    } else {
        parseOptionalPrice(inputValue, "输入单价") ?: BigDecimal.ZERO
    }
    val output = if (mode == PricingMode.TOKEN) {
        parsePrice(outputValue.orEmpty(), "输出单价")
    } else {
        parseOptionalPrice(outputValue, "输出单价") ?: BigDecimal.ZERO
    }
    val cached = parseOptionalPrice(cachedValue, "缓存读取单价")
    val cachedWrite = parseOptionalPrice(cachedWriteValue, "缓存写入单价")
    val perRequest = parseOptionalPrice(perRequestValue, "按次费用")
    if (mode == PricingMode.PER_REQUEST && perRequest == null) {
        throw badRequest("invalid_model_price", "按次费用必须是非负数字")
    }
    val tiers = if (mode == PricingMode.TIERED || mode == PricingMode.VOLUME) {
        if (tierValues.isEmpty() || tierValues.size > 20) {
            throw badRequest("invalid_model_price", "阶梯计费需要 1..20 个价格档位")
        }
        var previous = 0L
        val parsed = tierValues.mapIndexed { index, tier ->
            val isLast = index == tierValues.lastIndex
            val limit = tier.upToTokens
            if (isLast && limit != null) {
                throw badRequest("invalid_model_price", "最后一个价格档位必须不设上限")
            }
            val maxLimit = 100_000_000_000L
            if (!isLast && (limit == null || limit <= previous || limit > maxLimit)) {
                throw badRequest("invalid_model_price", "阶梯上限必须为正整数并严格递增（最大不超过 1000 亿），最后一档不设上限")
            }
            if (limit != null) previous = limit
            ModelPriceTier(
                upToTokens = limit,
                inputPricePerMillion = parsePrice(tier.inputPricePerMillion, "阶梯输入单价"),
                outputPricePerMillion = parsePrice(tier.outputPricePerMillion, "阶梯输出单价"),
                cachedInputPricePerMillion = parseOptionalPrice(tier.cachedInputPricePerMillion, "阶梯缓存读取单价"),
                cachedInputWritePricePerMillion = parseOptionalPrice(tier.cachedInputWritePricePerMillion, "阶梯缓存写入单价"),
            )
        }
        parsed
    } else {
        emptyList()
    }
    return ValidatedPriceValues(
        currency = parseCurrency(currencyValue),
        input = input,
        output = output,
        cached = cached,
        cachedWrite = cachedWrite,
        pricingMode = mode,
        perRequest = perRequest,
        priceTiers = tiers,
    )
}

private fun parseOptionalPrice(value: String?, label: String): BigDecimal? =
    value?.trim()?.takeIf { it.isNotEmpty() }?.let { parsePrice(it, label) }

private fun parseCurrency(value: String): String {
    val currency = value.trim().uppercase()
    // 多币种移除后计费统一 USD；非 USD 价格会让未换算金额混入 USD 账本与报表（issue #222）。
    if (currency != BILLING_CURRENCY) {
        throw badRequest("invalid_model_price", "计费币种仅支持 USD")
    }
    return currency
}

private fun parsePrice(value: String, label: String): BigDecimal {
    val parsed = value.trim().toBigDecimalOrNull()
        ?: throw badRequest("invalid_model_price", "$label 必须是数字")
    if (parsed < BigDecimal.ZERO) throw badRequest("invalid_model_price", "$label 不能为负数")
    return parsed.setScale(8, RoundingMode.HALF_UP)
}
