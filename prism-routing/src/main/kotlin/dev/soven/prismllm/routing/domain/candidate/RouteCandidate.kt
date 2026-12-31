package dev.soven.prismllm.routing.domain.candidate

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.shared.domain.UpstreamCredential

data class RouteCandidateKey(
    val channelId: String,
    val credentialId: String,
    val upstreamModel: String,
)

data class RouteCandidate(
    val channel: ChannelRecord,
    val credential: UpstreamCredential,
    val upstreamModel: String,
    /** 在该模型持久化凭据列表中的位置；同一凭据的上游别名共享位置。 */
    val position: Int,
    val routeWeight: Int = 100,
    /** 首个匹配此密钥的首选顺位，从 1 开始。同一密钥的全部别名共享该顺位。 */
    val preferredRank: Int? = null,
) {
    val key = RouteCandidateKey(channel.id, credential.id, upstreamModel)

    /** 旧调用方可直接指定渠道顺序。模型池已将密钥和渠道偏好解析为候选顺位。 */
    fun preferenceOrder(legacyChannelIds: List<String>): Int = preferredRank
        ?: legacyChannelIds.indexOf(channel.id).takeIf { it >= 0 }?.plus(1)
        ?: Int.MAX_VALUE

    /** 计费使用的模型 ID：优先渠道配置的规范 ID，未配置时回退上游模型。 */
    val pricingModelId: String
        get() = channel.modelMappings
            .firstOrNull { it.upstreamModel.trim() == upstreamModel.trim() }
            ?.canonicalModelId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: upstreamModel.trim()
}
