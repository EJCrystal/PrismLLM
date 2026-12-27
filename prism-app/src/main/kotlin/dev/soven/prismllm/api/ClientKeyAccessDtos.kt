package dev.soven.prismllm.api

import dev.soven.prismllm.quota.domain.ClientKeyAccessPolicy
import kotlinx.serialization.Serializable

/** 调用方访问范围的完整管理接口表示，三个维度必须显式提供。 */
@Serializable
data class ClientKeyAccessPolicyDto(
    val channels: ClientKeyIdScopeDto,
    val channelKeys: ClientKeyChannelKeysScopeDto,
    val models: ClientKeyIdScopeDto,
    val strictPassthrough: Boolean? = null,
)

/** 渠道或模型的三模式授权维度；不限制模式必须提供空 ID 数组。 */
@Serializable
data class ClientKeyIdScopeDto(val mode: String, val ids: List<String>)

/** 静态渠道密钥的三模式授权维度；不限制模式必须提供空密钥数组。 */
@Serializable
data class ClientKeyChannelKeysScopeDto(val mode: String, val keys: List<ClientKeyAllowedChannelKeyDto>)

/** 管理接口中的渠道凭据身份，不包含凭据明文；旧客户端省略类型时按静态密钥处理。 */
@Serializable
data class ClientKeyAllowedChannelKeyDto(
    val channelId: String,
    val keyId: String,
    val credentialType: String = "static",
)

/** 将领域策略转换为完整、排序稳定的管理响应。 */
fun ClientKeyAccessPolicy.toDto(): ClientKeyAccessPolicyDto = ClientKeyAccessPolicyDto(
    strictPassthrough = strictPassthrough.takeIf { it },
    channels = ClientKeyIdScopeDto(accessMode(allowedChannelIds, deniedChannelIds), (allowedChannelIds ?: deniedChannelIds).orEmpty().sorted()),
    channelKeys = ClientKeyChannelKeysScopeDto(
        accessMode(allowedChannelKeys, deniedChannelKeys),
        (allowedChannelKeys ?: deniedChannelKeys).orEmpty().sortedWith(compareBy({ it.channelId }, { it.credentialType.value }, { it.keyId }))
            .map { ClientKeyAllowedChannelKeyDto(it.channelId, it.keyId, it.credentialType.value) },
    ),
    models = ClientKeyIdScopeDto(accessMode(allowedModelIds, deniedModelIds), (allowedModelIds ?: deniedModelIds).orEmpty().sorted()),
)

/** 从互斥的集合标记还原模式，保留非 null 空黑名单。 */
private fun accessMode(allowed: Set<*>?, denied: Set<*>?): String = when {
    allowed != null -> "allowlist"
    denied != null -> "denylist"
    else -> "unrestricted"
}
