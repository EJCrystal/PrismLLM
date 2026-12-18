package dev.soven.prismllm.api

import dev.soven.prismllm.repo.ModelRouteCredentialMetadata
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import kotlinx.serialization.Serializable

@Serializable
data class SaveModelRoutePinRequest(
    val modelId: String,
    val pinnedChannelId: String? = null,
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
)

@Serializable
data class ModelRouteDetailResponse(
    val modelId: String,
    val revision: Long,
    val effectiveRevision: Long?,
    val pinnedChannelId: String? = null,
    val availableCredentials: List<ModelRouteCredentialResponse>,
)

@Serializable
data class ModelRouteListItem(
    val modelId: String,
    val pinnedChannelId: String? = null,
    val availableCount: Int,
    val totalCount: Int,
    val revision: Long,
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
