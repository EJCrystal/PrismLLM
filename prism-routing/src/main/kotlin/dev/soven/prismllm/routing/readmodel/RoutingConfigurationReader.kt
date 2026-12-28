package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.channel.domain.ChannelRecord

/** 渠道映射与密钥授权在同一快照中解析为自动候选池；保留停用对象供资格诊断。 */
data class RoutingConfigurationSnapshot(
    val channels: List<ChannelRecord>,
    val routes: List<ResolvedModelRouteSnapshot>,
)

/** 数据面只通过此端口读取渠道配置与自动候选池，避免拼接不同时点的数据。 */
fun interface RoutingConfigurationReader {
    /** modelId 为 null 时读取全部自动候选池；否则返回匹配该模型和首选项的完整渠道配置。 */
    suspend fun read(modelId: String?): RoutingConfigurationSnapshot
}
