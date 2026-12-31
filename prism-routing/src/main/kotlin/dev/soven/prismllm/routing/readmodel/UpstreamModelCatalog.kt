package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.routing.domain.candidate.CandidateSet
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.routing.domain.candidate.RouteCandidateKey
import dev.soven.prismllm.routing.domain.candidate.RoutingAccessScope
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamCredential

/**
 * 一个允许直连的渠道模型，以及它对外使用的规范 ID。
 */
data class DirectModel(
    val publicId: String,
    val upstreamModel: String,
    val canonicalModelId: String?,
    val channel: ChannelRecord,
)

/** 配置快照里的一条模型映射，授权与可用性分别判断。 */
private data class ConfiguredModel(val channel: ChannelRecord, val mapping: ChannelModelRecord)

/** 一条被模型路由明确选中的凭据与其公开模型映射。 */
private data class ConfiguredRouteCredential(
    val position: Int,
    val channel: ChannelRecord,
    val credential: UpstreamCredential,
    val mapping: ChannelModelRecord,
    val protocols: List<GatewayProtocol>,
    val routeWeight: Int = 100,
    val routeDisabled: Boolean = false,
    val preferredRank: Int?,
) {
    fun toCandidate() = RouteCandidate(
        channel = channel.copy(protocols = protocols),
        credential = credential,
        upstreamModel = mapping.upstreamModel,
        position = position,
        routeWeight = routeWeight,
        preferredRank = preferredRank,
    )
}

/**
 * 从渠道模型映射及密钥授权解析自动池和可直连模型。
 *
 * @author 文杰
 * @since 2026-10-22
 */
class UpstreamModelCatalog(
    private val configuration: RoutingConfigurationReader,
) {
    /** 仅曝光已配置路由中仍可用、获准且支持该映射的凭据。 */
    suspend fun listDirectModels(scope: RoutingAccessScope = RoutingAccessScope()): List<DirectModel> {
        val snapshot = configuration.read(null)
        val channels = snapshot.channels.filter { it.enabled && (!scope.strictPassthrough || it.requestPassthrough) && scope.allowsChannel(it.id) && it.protocols.isNotEmpty() }
        val routes = snapshot.routes.filter { it.configured }.associateBy { it.modelId }
        val credentials = credentialIndex(snapshot.channels)
        val now = System.currentTimeMillis()
        return channels.flatMap { channel ->
            channel.modelMappings.mapNotNull { mapping ->
                if (!mapping.catalogActive || !channel.canForwardModel(mapping) ||
                    !scope.allowsModel(mapping.publicModelId)
                ) return@mapNotNull null
                val effectiveProtocols = channel.protocolsFor(mapping)
                if (effectiveProtocols.isEmpty()) return@mapNotNull null
                val route = routes[mapping.publicModelId]
                val hasRoutableCredential = route?.entries.orEmpty().asSequence()
                    .filter { it.channelId == channel.id }
                    .mapNotNull { credentials[it] }
                    .any { it.isRoutable(now) && it.supports(mapping.upstreamModel) && scope.allowsCredential(channel.id, it) &&
                        route?.credentialOverrides?.get(CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, it.id))?.disabled != true }
                if (!hasRoutableCredential) return@mapNotNull null
                DirectModel(
                    publicId = mapping.publicModelId,
                    upstreamModel = mapping.upstreamModel,
                    canonicalModelId = mapping.canonicalModelId,
                    channel = channel.copy(protocols = effectiveProtocols),
                )
            }
        }
    }

    suspend fun listEnabledModels(): List<String> = listDirectModels()
        .map { it.publicId }
        .distinct()
        .sorted()

    suspend fun findCandidates(model: String, protocol: GatewayProtocol?): List<RouteCandidate> {
        val snapshot = configuration.read(model)
        val route = snapshot.routes.firstOrNull { it.modelId == model && it.configured } ?: return emptyList()
        return routeCandidates(
            model = model,
            routeCredentials = configuredRouteCredentials(model, route, snapshot),
            protocol = protocol,
            now = System.currentTimeMillis(),
            scope = RoutingAccessScope(),
        )
    }

    suspend fun findConfiguredRouteCandidates(model: String): List<RouteCandidate>? {
        val snapshot = configuration.read(model)
        val route = snapshot.routes.firstOrNull { it.modelId == model && it.configured } ?: return null
        return configuredRouteCredentials(model, route, snapshot).filterNot { it.routeDisabled }.map { it.toCandidate() }
    }

    /**
     * 解析模型在当前协议下的授权与可用性；候选来自匹配模型映射的全部密钥。
     */
    suspend fun resolve(
        model: String,
        protocol: GatewayProtocol,
        now: Long = System.currentTimeMillis(),
        scope: RoutingAccessScope = RoutingAccessScope(),
        onExcluded: ((String, String, String, String) -> Unit)? = null,
    ): CandidateSet {
        val snapshot = configuration.read(model)
        val route = snapshot.routes.firstOrNull { it.modelId == model && it.configured }
        val configuredModels = configuredModels(model, snapshot.channels)
        val modelsWithGrants = configuredModels.filter { (channel, mapping) ->
            (channel.enabled || scope.allowsChannel(channel.id)) && channel.keys.any { it.supports(mapping.upstreamModel) }
        }
        val authorizedModels = when {
            modelsWithGrants.isNotEmpty() -> modelsWithGrants.filter { (channel, mapping) ->
                channel.keys.any { it.supports(mapping.upstreamModel) && scope.allowsCredential(channel.id, it) }
            }
            scope.allowedChannelKeys == null -> configuredModels.filter { scope.allowsChannel(it.channel.id) }
            else -> emptyList()
        }
        val diagnosticModels = authorizedModels.filter { !scope.strictPassthrough || it.channel.requestPassthrough }
        val modelAccessDenied = configuredModels.isNotEmpty() && !scope.allowsModel(model)
        val accessDenied = modelAccessDenied || (configuredModels.isNotEmpty() && diagnosticModels.isEmpty())
        val compatibleModels = diagnosticModels.filter { it.channel.canForwardModel(it.mapping) }
        val protocolReachable = !accessDenied && compatibleModels.any {
            it.channel.supportsProtocol(protocol, it.channel.protocolsFor(it.mapping))
        }
        val routeCredentials = route?.let { configuredRouteCredentials(model, it, snapshot) }.orEmpty()
            .filter { !scope.strictPassthrough || it.channel.requestPassthrough }
        val candidates = if (route == null || accessDenied) emptyList() else routeCandidates(
            model = model,
            routeCredentials = routeCredentials,
            protocol = protocol,
            now = now,
            scope = scope,
        )

        // 仅管理员请求排除详情，复用本次路由的目录快照，不对数据面增加查询。
        if (onExcluded != null) {
            val selected = candidates.mapTo(HashSet()) { it.key }
            for ((channel, mapping) in configuredModels) {
                for (key in channel.keys.filter { it.supports(mapping.upstreamModel) }) {
                    val reason = when {
                        !scope.allowsModel(model) || !scope.allowsCredential(channel.id, key) -> "不在授权范围"
                        !channel.enabled -> "渠道停用"
                        scope.strictPassthrough && !channel.requestPassthrough -> "严格透传要求开启渠道透传"
                        !channel.canForwardModel(mapping) -> "透传要求模型同名"
                        !channel.supportsProtocol(protocol, channel.protocolsFor(mapping)) -> "协议不兼容"
                        !key.isRoutable(now) -> "上游密钥不可用"
                        RouteCandidateKey(channel.id, key.id, mapping.upstreamModel) !in selected -> "模型路由未启用"
                        else -> continue
                    }
                    onExcluded(channel.name, key.name, mapping.upstreamModel, reason)
                }
            }
        }

        // 只用本模型列表中的静态密钥计算自动恢复提示。
        val retryAt = routeCredentials.asSequence()
            .filter { !accessDenied && !it.routeDisabled && it.channel.enabled }
            .filter { it.channel.supportsProtocol(protocol, it.protocols) }
            .filter { scope.allowsCredential(it.channel.id, it.credential) }
            .mapNotNull { it.credential as? ChannelKeyRecord }
            .filter { it.state == ChannelKeyState.AUTO_TEMPORARY }
            .mapNotNull { it.recoveryAt(now) }
            .minOrNull()

        // 旧调度参数只能表达整渠道。把密钥目标投影为渠道会让同渠道未命中的密钥获得额外顺位。
        val wholeChannels = route?.preferredTargets.orEmpty().filter { it.credentialId == null }.map { it.channelId }
        return CandidateSet(
            candidates = candidates,
            configured = diagnosticModels.isNotEmpty() && !accessDenied,
            protocolReachable = protocolReachable,
            retryAt = retryAt,
            accessDenied = accessDenied,
            modelAccessDenied = modelAccessDenied,
            routeFingerprint = route?.routeFingerprint,
            pinnedChannelId = wholeChannels.firstOrNull(),
            preferredChannelIds = wholeChannels,
            passthroughModelMismatch = !accessDenied && diagnosticModels.isNotEmpty() && compatibleModels.isEmpty(),
        )
    }

    private fun routeCandidates(
        model: String,
        routeCredentials: List<ConfiguredRouteCredential>,
        protocol: GatewayProtocol?,
        now: Long,
        scope: RoutingAccessScope,
    ): List<RouteCandidate> = routeCredentials.mapNotNull { entry ->
        if (entry.routeDisabled || !entry.channel.enabled || entry.protocols.isEmpty() || !entry.credential.isRoutable(now) ||
            !scope.allowsModel(model) || !scope.allowsCredential(entry.channel.id, entry.credential)
        ) return@mapNotNull null
        if (protocol != null && !entry.channel.supportsProtocol(protocol, entry.protocols)) return@mapNotNull null
        entry.toCandidate()
    }

    /** 列表身份为外层顺序；该身份支持的上游别名按名称稳定展开且保持相邻。 */
    private fun configuredRouteCredentials(
        model: String,
        route: ResolvedModelRouteSnapshot,
        snapshot: RoutingConfigurationSnapshot,
    ): List<ConfiguredRouteCredential> {
        val channelsById = snapshot.channels.associateBy { it.id }
        val credentials = credentialIndex(snapshot.channels)
        return route.entries.flatMapIndexed { position, identity ->
            val channel = channelsById[identity.channelId] ?: return@flatMapIndexed emptyList()
            val credential = credentials[identity] ?: return@flatMapIndexed emptyList()
            val override = route.credentialOverrides[identity]
            val preferredRank = route.preferredTargets.preferredRank(identity)
            channel.modelMappings.asSequence()
                .filter { it.catalogActive && it.publicModelId == model && credential.supports(it.upstreamModel) }
                .filter(channel::canForwardModel)
                .sortedBy { it.upstreamModel }
                .map { mapping ->
                    ConfiguredRouteCredential(
                        position, channel, credential, mapping, channel.protocolsFor(mapping),
                        routeWeight = override?.weight ?: 100,
                        routeDisabled = override?.disabled == true,
                        preferredRank = preferredRank,
                    )
                }
                .toList()
        }
    }

    private fun ChannelRecord.supportsProtocol(requested: GatewayProtocol, available: List<GatewayProtocol>): Boolean =
        requested in available || (!requestPassthrough && available.any { ProtocolConversion.supports(requested, it) })

    private fun credentialIndex(channels: List<ChannelRecord>): Map<CredentialRouteIdentity, UpstreamCredential> {
        val index = HashMap<CredentialRouteIdentity, UpstreamCredential>()
        channels.forEach { channel ->
            channel.keys.forEach { index[CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, it.id)] = it }
        }
        return index
    }

    /** 对外模型 ID 精确匹配规范 ID；只有 active 映射参与路由。 */
    private fun configuredModels(model: String, channels: List<ChannelRecord>): List<ConfiguredModel> =
        channels.flatMap { channel ->
            channel.modelMappings
                .filter { it.catalogActive && it.publicModelId == model }
                .map { mapping -> ConfiguredModel(channel, mapping) }
        }
}
