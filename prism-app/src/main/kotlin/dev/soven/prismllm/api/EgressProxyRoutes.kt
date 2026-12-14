package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelEgressProxy
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import io.ktor.client.plugins.timeout
import io.ktor.client.request.head
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal fun Route.egressProxyRoutes(app: GatewayApplication) {
    val pool = app.egressProxyPool
    suspend fun saved(id: String): ChannelEgressProxy = pool.find(id) ?: throw notFound("egress_proxy_not_found", "出口代理不存在")

    get("/egress-proxies") {
        call.requireAdmin(app)
        call.response.headers.append("Cache-Control", "no-store")
        val bindings = if (call.request.queryParameters["bindings"] == "true") pool.bindings() else emptyMap()
        call.respond(pool.list().map { proxy ->
            proxy.toResponse().copy(bindings = bindings[proxy.id].orEmpty().map {
                EgressProxyBindingResponse(it.channelId, it.channelName, it.keyId, it.keyName, it.state)
            })
        })
    }

    post("/egress-proxies") {
        call.requireAdmin(app)
        val request = call.receive<ChannelEgressProxyRequest>().copy(id = UUID.randomUUID().toString())
        val proxy = normalizeChannelProxies(app, listOf(request)).single()
        parseChannelProxy(app, proxy.url)
        if (!pool.create(proxy)) throw conflict("egress_proxy_conflict", "代理已存在，请刷新后重试")
        call.respond(HttpStatusCode.Created, proxy.toResponse())
    }

    put("/egress-proxies/{id}") {
        call.requireAdmin(app)
        val current = saved(call.requiredParam("id"))
        val request = call.receive<ChannelEgressProxyRequest>()
        if (request.id.isNotEmpty() && request.id != current.id) throw badRequest("invalid_channel_proxy", "出口代理 ID 不一致")
        val proxy = normalizeChannelProxies(app, listOf(request.copy(id = current.id)), listOf(current)).single()
        parseChannelProxy(app, proxy.url)
        if (request.expectedRevision != current.revision || !pool.update(proxy)) {
            throw conflict("egress_proxy_conflict", "出口代理已变更，请刷新后再编辑")
        }
        call.respond(proxy.copy(revision = current.revision + 1).toResponse())
    }

    delete("/egress-proxies/{id}") {
        call.requireAdmin(app)
        if (!pool.delete(call.requiredParam("id"))) throw notFound("egress_proxy_not_found", "出口代理不存在")
        call.respond(HttpStatusCode.NoContent)
    }

    post("/egress-proxies/{id}/test") {
        call.requireAdmin(app)
        val proxy = parseChannelProxy(app, saved(call.requiredParam("id")))
        val connected = withTimeoutOrNull(10_000) {
            try {
                withUpstreamClient(app, proxy) { client ->
                    client.head("https://example.com/") { timeout { requestTimeoutMillis = 9_000 } }.status.value in 200..399
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Exception) {
                false
            }
        }
        if (connected != true) throw GatewayError(HttpStatusCode.BadGateway, "proxy_test_failed", "代理未能访问 example.com，请检查网络与认证设置")
        call.respond(HttpStatusCode.NoContent)
    }
}
