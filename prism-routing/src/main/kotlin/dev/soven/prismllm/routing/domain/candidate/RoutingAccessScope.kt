package dev.soven.prismllm.routing.domain.candidate

import dev.soven.prismllm.shared.domain.UpstreamCredential

/** 访问名单中的渠道凭据；身份由渠道、类型与凭据 ID 共同确定。 */
data class RoutingAllowedChannelKey(
    val channelId: String,
    val keyId: String,
)

data class RoutingAccessScope(
    val allowedChannelIds: Set<String>? = null,
    val allowedChannelKeys: Set<RoutingAllowedChannelKey>? = null,
    val allowedModelIds: Set<String>? = null,
    val deniedChannelIds: Set<String>? = null,
    val deniedChannelKeys: Set<RoutingAllowedChannelKey>? = null,
    val deniedModelIds: Set<String>? = null,
    val strictPassthrough: Boolean = false,
) {
    /** 实际不增加授权限制时为真，包括空黑名单。 */
    val isUnrestricted: Boolean
        get() = !strictPassthrough && allowedChannelIds == null && allowedChannelKeys == null && allowedModelIds == null &&
            deniedChannelIds.isNullOrEmpty() && deniedChannelKeys.isNullOrEmpty() && deniedModelIds.isNullOrEmpty()

    /** 判断对外模型 ID 是否获准，不改写大小写或匹配通配符。 */
    fun allowsModel(publicModelId: String): Boolean =
        (allowedModelIds?.contains(publicModelId) ?: true) && publicModelId !in deniedModelIds.orEmpty()

    /** 判断渠道是否在当前访问范围内。 */
    fun allowsChannel(channelId: String): Boolean =
        (allowedChannelIds?.contains(channelId) ?: true) && channelId !in deniedChannelIds.orEmpty()

    fun allowsCredential(channelId: String, credential: UpstreamCredential): Boolean =
        allowsCredential(channelId, credential.id)

    /** 身份授权不依赖凭据是否仍存在或启用，供访问范围预览与候选资格诊断使用。 */
    fun allowsCredential(channelId: String, credentialId: String): Boolean {
        val identity = RoutingAllowedChannelKey(channelId, credentialId)
        return allowsChannel(channelId) && (allowedChannelKeys?.let { identity in it } ?: true) &&
            identity !in deniedChannelKeys.orEmpty()
    }
}
