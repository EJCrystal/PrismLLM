package dev.soven.prismllm.api

import dev.soven.prismllm.repo.ModelRouteCredentialMetadata
import dev.soven.prismllm.repo.ModelRoutePreferredChannelMetadata
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import kotlinx.serialization.Serializable

@Serializable
data class SaveModelRoutePinRequest(
    val modelId: String,
    val pinnedChannelId: String? = null,
    val expectedRevision: Long,
    val preferredChannelIds: List<String>? = null,
    val preferredTargets: List<ModelRouteTargetDto>? = null,
)

/** A missing credentialId means all remaining eligible keys of this channel. */
@Serializable
data class ModelRouteTargetDto(val channelId: String, val credentialId: String? = null)

@Serializable
data class ModelRouteCredentialPolicyRequest(
    val modelId: String,
    val channelId: String,
    val credentialType: String = "static",
    val credentialId: String,
    val weight: Int = 100,
    val disabled: Boolean = false,
    val expectedRevision: Long,
)

@Serializable
data class ModelRouteCredentialResponse(
    val channelId: String,
    val credentialType: String,
    val credentialId: String,
    val channelName: String,
    val credentialName: String,
    val upstreamModels: List<String>,
    val protocols: List<String>,
    val selectable: Boolean,
    val reason: String? = null,
    val routeWeight: Int = 100,
    val routeDisabled: Boolean = false,
    val credentialState: String? = null,
)

@Serializable
data class ModelRoutePreferredChannelResponse(
    val channelId: String,
    val channelName: String,
    val enabled: Boolean,
    val totalKeys: Int,
    val reason: String? = null,
)

@Serializable
data class ModelRouteDetailResponse(
    val modelId: String,
    val revision: Long,
    val effectiveRevision: Long?,
    val pinnedChannelId: String? = null,
    val preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    val availableCredentials: List<ModelRouteCredentialResponse>,
    val preferredChannels: List<ModelRoutePreferredChannelResponse> = emptyList(),
    val preferredTargets: List<ModelRouteTargetDto> = emptyList(),
)

@Serializable
data class ModelRouteListItem(
    val modelId: String,
    val pinnedChannelId: String? = null,
    val preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    val availableCount: Int,
    val totalCount: Int,
    val revision: Long,
    val preferredTargets: List<ModelRouteTargetDto> = emptyList(),
)

@Serializable
data class ModelRouteListResponse(
    val items: List<ModelRouteListItem>,
    val total: Int,
    val offset: Int,
    val limit: Int,
)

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

internal fun ModelRouteCredentialMetadata.toResponse() = ModelRouteCredentialResponse(
    channelId = identity.channelId,
    credentialType = identity.credentialType.value,
    credentialId = identity.credentialId,
    channelName = channelName,
    credentialName = credentialName,
    upstreamModels = upstreamModels,
    protocols = protocols,
    selectable = selectable,
    reason = reason,
    routeWeight = routeWeight,
    routeDisabled = routeDisabled,
    credentialState = credentialState,
)

internal fun ModelRoutePreferredChannelMetadata.toResponse() = ModelRoutePreferredChannelResponse(
    channelId = channelId,
    channelName = channelName,
    enabled = enabled,
    totalKeys = totalKeys,
    reason = reason,
)

internal fun ModelRouteCredentialMetadata.toAccessResponse() = ModelRouteAccessEntryResponse(
    channelId = identity.channelId,
    credentialType = identity.credentialType.value,
    credentialId = identity.credentialId,
    selectable = selectable,
    reason = reason,
)

internal fun CredentialRouteIdentity.accessResponse(selectable: Boolean, reason: String?) = ModelRouteAccessEntryResponse(
    channelId = channelId,
    credentialType = credentialType.value,
    credentialId = credentialId,
    selectable = selectable,
    reason = reason,
)
