package dev.soven.prismllm.api

import dev.soven.prismllm.repo.ModelRouteCredentialMetadata
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode
import dev.soven.prismllm.routing.readmodel.ModelRouteMatchType
import dev.soven.prismllm.routing.readmodel.ModelRouteDecisionRecord
import dev.soven.prismllm.routing.readmodel.ModelRouteDecisionRule
import dev.soven.prismllm.routing.readmodel.ModelRouteDecisionSelector
import dev.soven.prismllm.routing.readmodel.ModelRouteProfile
import dev.soven.prismllm.routing.readmodel.ModelRouteRule
import dev.soven.prismllm.routing.readmodel.ModelRouteSelector
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import dev.soven.prismllm.shared.error.badRequest
import kotlinx.serialization.Serializable

@Serializable
data class ModelCredentialRouteIdentityDto(
    val channelId: String,
    val credentialType: String,
    val credentialId: String,
)

/** A full replacement; expectedRevision is required, including for first-time configuration. */
@Serializable
data class SaveModelCredentialRouteRequest(
    val modelId: String,
    val expectedRevision: Long,
    val entries: List<ModelCredentialRouteIdentityDto>,
    val mode: String = ModelRouteMode.MANUAL.value,
)

@Serializable
data class ModelCredentialRouteCredentialResponse(
    val channelId: String,
    val credentialType: String,
    val credentialId: String,
    val channelName: String,
    val credentialName: String,
    val upstreamModels: List<String>,
    val protocols: List<String>,
    val selectable: Boolean,
    val reason: String? = null,
    val origin: String = "manual",
)

@Serializable
data class ModelCredentialRouteDetailResponse(
    val modelId: String,
    val revision: Long,
    val effectiveRevision: Long = 0,
    val configured: Boolean,
    val mode: String,
    val source: String,
    val entries: List<ModelCredentialRouteCredentialResponse>,
    val manualEntries: List<ModelCredentialRouteCredentialResponse>,
    val availableCredentials: List<ModelCredentialRouteCredentialResponse>,
    val matchingRules: List<ModelRouteRuleResponse> = emptyList(),
    val policy: ModelRoutingPolicyResponse? = null,
    val decision: ModelRouteDecisionResponse? = null,
)

@Serializable
data class ModelCredentialRouteListItem(
    val modelId: String,
    val configured: Boolean,
    val mode: String,
    val source: String,
    val status: String,
    val entryCount: Int,
    val availableCount: Int,
    val revision: Long,
)

@Serializable
data class ModelCredentialRouteListResponse(
    val items: List<ModelCredentialRouteListItem>,
    val total: Int,
    val offset: Int,
    val limit: Int,
)

/** 调用方访问范围模型选项：只暴露路由身份与可选择性，不包含凭据名称或明文。 */
@Serializable
data class ModelRouteAccessEntryResponse(
    val channelId: String,
    val credentialType: String,
    val credentialId: String,
    val selectable: Boolean,
    val reason: String? = null,
)

@Serializable
data class ModelRouteAccessOptionResponse(
    val modelId: String,
    val revision: Long,
    val entries: List<ModelRouteAccessEntryResponse>,
)

@Serializable
data class ModelRouteAccessOptionsResponse(val models: List<ModelRouteAccessOptionResponse>)

@Serializable
data class ModelRoutingSettingsResponse(
    val autoRouteEnabled: Boolean,
    val schedulerEnabled: Boolean,
    val defaultStrategy: String,
    val defaultPriorityMode: String,
    val updatedAt: Long,
)

@Serializable
data class UpdateModelRoutingSettingsRequest(
    val autoRouteEnabled: Boolean? = null,
    val schedulerEnabled: Boolean? = null,
    val defaultStrategy: String? = null,
    val defaultPriorityMode: String? = null,
)

@Serializable
data class ModelRoutingPolicyResponse(
    val modelId: String,
    val strategy: String,
    val priorityMode: String,
    val topK: Int,
    val revision: Long,
)

@Serializable
data class SaveModelRoutingPolicyRequest(
    val strategy: String,
    val priorityMode: String,
    val topK: Int = 0,
    val expectedRevision: Long = 0,
)

@Serializable
data class SimulateModelRouteRequest(
    val modelId: String,
    val strategy: String? = null,
    val priorityMode: String? = null,
    val topK: Int? = null,
    val stream: Boolean = false,
)

@Serializable
data class SimulatedRouteEntryResponse(
    val channelId: String,
    val channelName: String,
    val credentialId: String,
    val credentialName: String,
    val upstreamModel: String,
    val position: Int,
    val historicalSamples: Long,
    val liveSamples: Long,
)

@Serializable
data class SimulateModelRouteResponse(
    val modelId: String,
    val strategy: String,
    val priorityMode: String,
    val topK: Int,
    val schedulerEnabled: Boolean,
    val respectPriority: Boolean,
    val entries: List<SimulatedRouteEntryResponse>,
    val decision: ModelRouteDecisionResponse? = null,
)

@Serializable
data class ModelRouteDecisionSelectorResponse(
    val type: String,
    val channelId: String? = null,
    val keyId: String? = null,
    val tag: String? = null,
    val expandedEntries: Int,
)

@Serializable
data class ModelRouteDecisionRuleResponse(
    val id: String,
    val name: String,
    val priority: Int,
    val matchType: String,
    val modelPattern: String,
    val stop: Boolean,
    val stopped: Boolean,
    val profileId: String,
    val profileName: String? = null,
    val selectors: List<ModelRouteDecisionSelectorResponse> = emptyList(),
    val expandedEntries: Int,
)

@Serializable
data class ModelRouteDecisionEntryResponse(
    val channelId: String,
    val credentialType: String,
    val credentialId: String,
    val origin: String,
    val ruleId: String? = null,
    val ruleName: String? = null,
    val profileId: String? = null,
    val profileName: String? = null,
    val selectorType: String? = null,
    val selectorChannelId: String? = null,
    val selectorKeyId: String? = null,
    val selectorTag: String? = null,
)

/** Admin-only, non-sensitive route decision metadata. */
@Serializable
data class ModelRouteDecisionResponse(
    val modelId: String,
    val mode: String,
    val source: String,
    val configured: Boolean,
    val explicitMode: Boolean,
    val modeSource: String,
    val routeRevision: Long,
    val effectiveRevision: Long,
    val autoRouteEnabled: Boolean,
    val manualApplied: Boolean,
    val rulesApplied: Boolean,
    val autoApplied: Boolean,
    val manualEntryCount: Int,
    val ruleEntryCount: Int,
    val autoEntryCount: Int,
    val finalEntryCount: Int,
    val deduplicatedCount: Int,
    val matchedRules: List<ModelRouteDecisionRuleResponse> = emptyList(),
    val entries: List<ModelRouteDecisionEntryResponse> = emptyList(),
)

@Serializable
data class ModelRouteSelectorDto(
    val type: String,
    val channelId: String? = null,
    val keyId: String? = null,
    val tag: String? = null,
)

@Serializable
data class SaveModelRouteProfileRequest(
    val name: String,
    val selectors: List<ModelRouteSelectorDto>,
    val expectedRevision: Long = 0,
)

@Serializable
data class ModelRouteProfileResponse(
    val id: String,
    val name: String,
    val revision: Long,
    val selectors: List<ModelRouteSelectorDto>,
)

@Serializable
data class ModelRouteProfileListResponse(val items: List<ModelRouteProfileResponse>)

@Serializable
data class SaveModelRouteRuleRequest(
    val name: String,
    val enabled: Boolean = true,
    val priority: Int = 0,
    val matchType: String,
    val modelPattern: String,
    val profileId: String,
    val stop: Boolean = false,
    val expectedRevision: Long = 0,
)

@Serializable
data class ModelRouteRuleResponse(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val priority: Int,
    val matchType: String,
    val modelPattern: String,
    val profileId: String,
    val stop: Boolean,
    val revision: Long,
)

@Serializable
data class ModelRouteRuleListResponse(val items: List<ModelRouteRuleResponse>)

@Serializable
data class ModelRouteRulePreviewRequest(val modelId: String)

@Serializable
data class ModelRouteRulePreviewResponse(
    val modelId: String,
    val matchedRules: List<ModelRouteRuleResponse>,
    val entries: List<ModelCredentialRouteCredentialResponse>,
)

internal fun ModelRouteCredentialMetadata.toResponse() = ModelCredentialRouteCredentialResponse(
    channelId = identity.channelId,
    credentialType = identity.credentialType.value,
    credentialId = identity.credentialId,
    channelName = channelName,
    credentialName = credentialName,
    upstreamModels = upstreamModels,
    protocols = protocols,
    selectable = selectable,
    reason = reason,
)

internal fun ModelRouteMode.toDto(): String = value

internal fun SaveModelCredentialRouteRequest.routeMode(): ModelRouteMode =
    ModelRouteMode.fromValue(mode) ?: throw badRequest("invalid_model_route", "路由模式无效")

internal fun ModelRouteProfile.toResponse() = ModelRouteProfileResponse(
    id = id,
    name = name,
    revision = revision,
    selectors = selectors.map { selector ->
        when (selector) {
            is ModelRouteSelector.Channel -> ModelRouteSelectorDto("channel", channelId = selector.channelId)
            is ModelRouteSelector.ChannelKey -> ModelRouteSelectorDto("channel_key", channelId = selector.channelId, keyId = selector.keyId)
            is ModelRouteSelector.ChannelTag -> ModelRouteSelectorDto("channel_tag", tag = selector.tag)
        }
    },
)

internal fun ModelRouteRule.toResponse() = ModelRouteRuleResponse(
    id = id,
    name = name,
    enabled = enabled,
    priority = priority,
    matchType = matchType.value,
    modelPattern = modelPattern,
    profileId = profileId,
    stop = stop,
    revision = revision,
)

internal fun ModelRouteDecisionRecord.toResponse() = ModelRouteDecisionResponse(
    modelId = modelId,
    mode = mode.value,
    source = source.value,
    configured = configured,
    explicitMode = explicitMode,
    modeSource = modeSource.value,
    routeRevision = routeRevision,
    effectiveRevision = effectiveRevision,
    autoRouteEnabled = autoRouteEnabled,
    manualApplied = manualApplied,
    rulesApplied = rulesApplied,
    autoApplied = autoApplied,
    manualEntryCount = manualEntryCount,
    ruleEntryCount = ruleEntryCount,
    autoEntryCount = autoEntryCount,
    finalEntryCount = finalEntryCount,
    deduplicatedCount = deduplicatedCount,
    matchedRules = matchedRules.map { it.toResponse() },
    entries = entries.map { entry ->
        ModelRouteDecisionEntryResponse(
            channelId = entry.identity.channelId,
            credentialType = entry.identity.credentialType.value,
            credentialId = entry.identity.credentialId,
            origin = entry.origin.value,
            ruleId = entry.ruleId,
            ruleName = entry.ruleName,
            profileId = entry.profileId,
            profileName = entry.profileName,
            selectorType = entry.selectorType?.value,
            selectorChannelId = entry.selectorChannelId,
            selectorKeyId = entry.selectorKeyId,
            selectorTag = entry.selectorTag,
        )
    },
)

internal fun ModelRouteDecisionRule.toResponse() = ModelRouteDecisionRuleResponse(
    id = id,
    name = name,
    priority = priority,
    matchType = matchType.value,
    modelPattern = modelPattern,
    stop = stop,
    stopped = stopped,
    profileId = profileId,
    profileName = profileName,
    selectors = selectors.map { it.toResponse() },
    expandedEntries = expandedEntries,
)

internal fun ModelRouteDecisionSelector.toResponse() = ModelRouteDecisionSelectorResponse(
    type = type.value,
    channelId = channelId,
    keyId = keyId,
    tag = tag,
    expandedEntries = expandedEntries,
)

internal fun ModelRouteSelectorDto.toDomain(): ModelRouteSelector {
    fun id(value: String?, field: String): String {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.length !in 1..36 || trimmed.any(Char::isISOControl)) {
            throw badRequest("invalid_model_route_selector", "$field 无效")
        }
        return trimmed
    }
    return when (type) {
        "channel" -> ModelRouteSelector.Channel(id(channelId, "渠道 ID"))
        "channel_key" -> ModelRouteSelector.ChannelKey(id(channelId, "渠道 ID"), id(keyId, "密钥 ID"))
        "channel_tag" -> {
            val value = tag?.trim().orEmpty()
            if (value.length !in 1..64 || value.any(Char::isISOControl)) {
                throw badRequest("invalid_model_route_selector", "标签无效")
            }
            ModelRouteSelector.ChannelTag(value)
        }
        else -> throw badRequest("invalid_model_route_selector", "选择器类型无效")
    }
}

internal fun SaveModelRouteRuleRequest.matchTypeValue(): ModelRouteMatchType =
    ModelRouteMatchType.fromValue(matchType) ?: throw badRequest("invalid_model_route_rule", "匹配方式无效")

internal fun ModelRoutingPolicy.toResponse() = ModelRoutingPolicyResponse(
    modelId = modelId,
    strategy = strategy.value,
    priorityMode = priorityMode.value,
    topK = topK,
    revision = revision,
)

internal fun SaveModelRoutingPolicyRequest.strategyValue(): RoutingStrategy =
    RoutingStrategy.fromValue(strategy) ?: throw badRequest("invalid_model_routing_policy", "调度策略无效")

internal fun SaveModelRoutingPolicyRequest.priorityModeValue(): RoutingPriorityMode =
    RoutingPriorityMode.fromValue(priorityMode) ?: throw badRequest("invalid_model_routing_policy", "优先级模式无效")

internal fun validateModelRouteModelId(modelId: String): String {
    if (modelId.length !in 1..200 || modelId.isBlank() || modelId != modelId.trim() || modelId.any(Char::isISOControl)) {
        throw badRequest("invalid_model_route", "对外模型 ID 必须为 1..200 个字符，且不能包含首尾空白或控制字符")
    }
    return modelId
}

internal fun SaveModelCredentialRouteRequest.identities(): List<CredentialRouteIdentity> {
    validateModelRouteModelId(modelId)
    if (expectedRevision < 0 || expectedRevision == Long.MAX_VALUE) {
        throw badRequest("invalid_model_route", "模型路由保存版本无效")
    }
    if (entries.size > 10_000) throw badRequest("invalid_model_route", "模型凭据条目不能超过 10000 条")
    val identities = entries.map { entry ->
        if (listOf(entry.channelId, entry.credentialId).any {
                it.length !in 1..36 || it.isBlank() || it != it.trim() || it.any(Char::isISOControl)
            }) {
            throw badRequest("invalid_model_route", "渠道与凭据 ID 无效")
        }
        val type = CredentialRouteType.fromValue(entry.credentialType)
            ?: throw badRequest("invalid_model_route", "凭据类型必须为 static")
        CredentialRouteIdentity(entry.channelId, type, entry.credentialId)
    }
    if (identities.distinct().size != identities.size) {
        throw badRequest("invalid_model_route", "不能重复选择同一渠道中的同类凭据")
    }
    return identities
}
