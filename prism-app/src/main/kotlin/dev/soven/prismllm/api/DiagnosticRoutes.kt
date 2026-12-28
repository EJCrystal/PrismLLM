package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.domain.channelKey
import dev.soven.prismllm.quota.domain.checkClientKeyQuota
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitReason
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable

@Serializable
private data class RoutePreview(val model: String, val candidates: List<String>, val reason: String?, val excluded: List<String>)

internal fun Route.diagnosticRoutes(app: GatewayApplication) {
    get("/responses-connections") {
        call.requireAdmin(app)
        call.respond(app.responsesWebSocketLimits.snapshot())
    }
    delete("/responses-connections/{id}") {
        call.requireAdmin(app)
        if (!app.responsesWebSocketLimits.disconnect(call.requiredParam("id"))) {
            throw notFound("connection_not_found", "连接已结束")
        }
        call.respond(HttpStatusCode.NoContent)
    }
    get("/client-keys/{id}/route-preview") {
        call.requireAdmin(app)
        val key = app.clientKeyRepository.find(call.requiredParam("id")) ?: throw notFound("client_key_not_found", "密钥不存在")
        val model = call.request.queryParameters["model"]?.trim()?.takeIf { it.length in 1..200 }
            ?: throw badRequest("invalid_model", "请输入模型 ID")
        val protocol = GatewayProtocol.fromValue(call.request.queryParameters["protocol"].orEmpty())
            ?: throw badRequest("invalid_protocol", "请选择入站协议")
        val transport = call.request.queryParameters["transport"] ?: "http"
        if (transport !in setOf("http", "sse", "websocket") ||
            (transport != "http" && protocol != GatewayProtocol.RESPONSES)) {
            throw badRequest("invalid_transport", "该协议不支持此传输方式")
        }
        val socket = transport == "websocket"
        val excluded = mutableListOf<String>()
        val route = app.modelCatalog.resolve(model, protocol, scope = key.accessPolicy.toRoutingAccessScope()) { channel, name, mapped, why ->
            excluded += "$channel · $name · $mapped · $why"
        }
        val limits = key.quotas
        val now = System.currentTimeMillis()
        // 在读取账本之前检查待结算窗口，预览不主动补写，避免双计已提交但尚未确认的事件。
        val pendingClient = (limits.dailyTokens != null || limits.dailyUsdLimit != null) &&
            app.durableWriteOutbox.hasPendingQuota(key.id, limits.resetRevision, dailyQuotaPeriod(now, limits.resetSchedule))
        val usage = app.requestLimitService.clientKeyUsage(key.id, limits.resetSchedule, limits.resetRevision)
        val sockets = if (socket) app.responsesWebSocketLimits.snapshot() else null
        val reason = when {
            !key.enabled || key.revokedAt != null || (key.expiresAt ?: Long.MAX_VALUE) <= System.currentTimeMillis() -> "密钥已停用、撤销或过期"
            route.accessDenied -> "访问范围或严格透传策略不允许"
            route.passthroughModelMismatch -> "透传要求模型同名"
            !route.configured -> "模型未配置"
            !route.protocolReachable -> "协议不兼容"
            route.candidates.isEmpty() -> "无可用的上游密钥"
            pendingClient -> "调用方用量待结算，额度暂未确认"
            limits.requestsPerMinute?.let { usage.currentMinuteRequests >= it } == true -> "调用方每分钟请求数已满"
            sockets != null && sockets.sessions.size >= sockets.limit -> "实例 WebSocket 连接已满"
            sockets != null && sockets.sessions.count { it.clientKeyId == key.id } >=
                minOf(sockets.perKeyLimit, limits.maxConcurrentRequests ?: sockets.perKeyLimit) -> "调用方 WebSocket 连接已满"
            else -> checkClientKeyQuota(limits, usage).message.takeIf { it.isNotEmpty() }
        }
        val keys = route.candidates.mapNotNull { it.channelKey }.distinctBy { it.id }
        val admissionBlocks = app.keyAdmissionBlocks(keys, now)
        val candidates = if (reason != null) emptyList() else route.candidates.mapNotNull { candidate ->
            val channel = candidate.channel
            val credential = candidate.credential
            val label = listOf(channel.name, credential.name, candidate.upstreamModel).joinToString(" · ")
            val blocked = if (socket && !candidate.supportsResponsesSocket()) {
                "未启用原生 Responses WebSocket"
            } else candidate.channelKey?.let { admissionBlocks[it.id] }
            if (blocked != null) {
                excluded += "$label · $blocked"
                return@mapNotNull null
            }
            val mode = when {
                candidate.channel.requestPassthrough -> "原生透传"
                protocol in candidate.channel.protocols -> "标准请求"
                else -> "协议转换"
            }
            val cooling = app.candidateCooldown.isBlocked(channel.id, credential.id, candidate.upstreamModel)
            "$label · $mode · " + transport.uppercase() + if (cooling) " · 冷却中，仅可能回退使用" else ""
        }
        call.respond(RoutePreview(model, candidates, reason ?: "当前没有可用候选".takeIf { candidates.isEmpty() }, excluded))
    }
}

/** 先捕获待结算项，再批量查询用量。预览与健康详情共享只读准入检查。 */
internal suspend fun GatewayApplication.keyAdmissionBlocks(keys: List<ChannelKeyRecord>, now: Long): Map<String, String> {
    val pendingKeys = keys.filter { candidate ->
        val policy = candidate.rateLimit
        policy.configured && (policy.dailyTokenLimit != null || policy.dailyUsdLimit != null) &&
            durableWriteOutbox.pendingChannelQuotaEvents(
                candidate.id, policy.resetRevision, dailyQuotaPeriod(now, policy.resetSchedule),
            ).isNotEmpty()
    }.mapTo(mutableSetOf()) { it.id }
    val daily = channelKeyDailyQuotaService.currentUsages(keys)
    return buildMap {
        for (key in keys) {
            val policy = key.rateLimit.takeIf { it.configured }
            val used = daily[key.id]
            val blocked = when {
                durableWriteOutbox.hasPendingOutcome(key.id) -> "密钥结果待确认"
                key.id in pendingKeys -> "渠道用量待结算，额度暂未确认"
                used != null && policy?.dailyRequestLimit?.let { used.requests >= it } == true -> "今日请求数已满"
                used != null && policy?.dailyTokenLimit?.let { used.tokens >= it } == true -> "今日 token 已用完"
                used != null && policy?.dailyUsdLimit?.let { used.usdCost >= it } == true -> "今日 USD 已用完"
                else -> when (channelKeyRateLimiter.preview(key)) {
                    ChannelKeyRateLimitReason.CONCURRENCY -> "并发已满"
                    ChannelKeyRateLimitReason.REQUESTS_PER_MINUTE -> "每分钟请求数已满"
                    else -> null
                }
            }
            if (blocked != null) put(key.id, blocked)
        }
    }
}
