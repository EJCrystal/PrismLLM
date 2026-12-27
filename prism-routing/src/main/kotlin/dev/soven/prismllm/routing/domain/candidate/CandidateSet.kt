package dev.soven.prismllm.routing.domain.candidate


/**
 * 一次目录快照下解析模型的可用性。路由与「为什么不可用」的诊断判定都基于同一份快照，
 * 避免候选查询与诊断查询之间凭据恢复（临时停用到期、人工启用）导致自相矛盾的结论。
 *
 * @param candidates        当前协议下可用的路由候选（含协议转换）。
 * @param configured        授权范围内是否存在模型映射，与路由是否已保存或凭据是否可路由无关。
 * @param protocolReachable 所选路由是否支持当前协议；未配置或空列表仅用模型映射分类协议错误。
 * @param retryAt           凭据全部不可路由时的最早自动恢复时间；没有临时停用密钥时为 null。
 * @param accessDenied      已配置模型或其渠道/凭据不属于本次访问范围；不存在模型不会被标为拒绝。
 * @param modelAccessDenied 已配置模型的对外 ID 不在模型名单内，用于区分模型与路由授权拒绝。
 * @param routeFingerprint  有效路由指纹的原始 64 位值；缓存亲和用它识别管理员重排。
 * @author 文杰
 * @since 2026-11-09
 */
data class CandidateSet(
    val candidates: List<RouteCandidate>,
    val configured: Boolean,
    val protocolReachable: Boolean,
    val retryAt: Long?,
    val accessDenied: Boolean = false,
    val modelAccessDenied: Boolean = false,
    val routeFingerprint: Long? = null,
    val pinnedChannelId: String? = null,
    val preferredChannelIds: List<String> = listOfNotNull(pinnedChannelId),
    val passthroughModelMismatch: Boolean = false,
)
