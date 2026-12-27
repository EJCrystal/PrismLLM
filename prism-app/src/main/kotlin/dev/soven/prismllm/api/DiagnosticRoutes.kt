package dev.soven.prismllm.api

import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable

@Serializable
private data class RoutePreview(val model: String, val candidates: List<String>, val reason: String?)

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
        val route = app.modelCatalog.resolve(model, protocol, scope = key.accessPolicy.toRoutingAccessScope())
        val reason = when {
            !key.enabled || key.revokedAt != null || (key.expiresAt ?: Long.MAX_VALUE) <= System.currentTimeMillis() -> "密钥已停用、撤销或过期"
            route.accessDenied -> "访问范围或严格透传策略不允许"
            route.passthroughModelMismatch -> "透传要求模型同名"
            !route.configured -> "模型未配置"
            !route.protocolReachable -> "协议不兼容"
            route.candidates.isEmpty() -> "无可用的上游密钥"
            else -> null
        }
        val candidates = if (reason != null) emptyList() else route.candidates.map { candidate ->
            val mode = when {
                candidate.channel.requestPassthrough -> "原生透传"
                protocol in candidate.channel.protocols -> "标准请求"
                else -> "协议转换"
            }
            listOf(candidate.channel.name, candidate.credential.name, candidate.upstreamModel, mode).joinToString(" · ")
        }
        call.respond(RoutePreview(model, candidates, reason))
    }
}
