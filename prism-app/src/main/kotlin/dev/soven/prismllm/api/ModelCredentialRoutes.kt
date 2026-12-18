package dev.soven.prismllm.api

import dev.soven.prismllm.repo.ModelCredentialRouteDirectory
import dev.soven.prismllm.repo.ModelCredentialRouteDirectorySnapshot
import dev.soven.prismllm.repo.ModelRoutePinRevisionChangedException
import dev.soven.prismllm.routing.readmodel.ModelRoutePinSnapshot
import dev.soven.prismllm.routing.readmodel.ResolvedModelRouteSnapshot
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction

/** Mounted inside /admin/api; model IDs remain query/body values because canonical IDs may contain '/'. */
internal fun Route.modelCredentialRoutes(app: GatewayApplication) {
    val directory = ModelCredentialRouteDirectory(app.databaseFactory.database)

    get("/model-routes") {
        call.requireAdmin(app)
        val offset = call.queryInt("offset", default = 0, min = 0)
        val limit = call.queryInt("limit", default = 100, min = 1, max = 500)
        val query = call.request.queryParameters["q"]?.trim().orEmpty()
        if (query.length > 200 || query.any(Char::isISOControl)) {
            throw badRequest("invalid_model_route_query", "模型路由搜索条件无效")
        }
        val current = directory.load()
        val pins = app.modelRoutePinRepository.list().associateBy { it.modelId }
        val items = (current.modelIds + pins.values.filter { it.pinnedChannelId != null }.map { it.modelId }).asSequence()
            .filter { it.contains(query, ignoreCase = true) }
            .sorted()
            .map { modelId ->
                val credentials = current.available(modelId)
                ModelRouteListItem(
                    modelId = modelId,
                    pinnedChannelId = pins[modelId]?.pinnedChannelId,
                    availableCount = credentials.count { it.selectable },
                    totalCount = credentials.size,
                    revision = pins[modelId]?.revision ?: 0,
                )
            }.toList()
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(ModelRouteListResponse(items.drop(offset).take(limit), items.size, offset, limit))
    }

    /** Dynamic pool identities for caller-key access scopes; no credential material is returned. */
    get("/model-routes/options") {
        call.requireAdmin(app)
        val models = suspendTransaction(app.databaseFactory.database) {
            val current = directory.loadInTransaction()
            val pins = app.modelRoutePinRepository.listInTransaction().associateBy { it.modelId }
            current.modelIds.sorted().map { modelId ->
                ModelRouteAccessOptionResponse(
                    modelId = modelId,
                    revision = pins[modelId]?.revision ?: 0,
                    entries = current.available(modelId).map { it.toAccessResponse() },
                )
            }
        }
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(ModelRouteAccessOptionsResponse(models))
    }

    get("/model-routes/detail") {
        call.requireAdmin(app)
        val modelId = validateModelRouteModelId(call.requiredQuery("modelId", "缺少对外模型 ID"))
        val channels = app.channelRepository.list()
        val pin = app.modelRoutePinRepository.find(modelId)
        val current = directory.load()
        val resolved = app.modelRouteResolver.resolve(modelId, channels, pin)
        if (modelId !in current.modelIds && pin?.pinnedChannelId == null) {
            throw notFound("model_route_not_found", "对外模型不存在")
        }
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(modelRouteDetail(modelId, pin, resolved, current))
    }

    put("/model-routes") {
        call.requireAdmin(app)
        val request = call.receive<SaveModelRoutePinRequest>()
        val modelId = validateModelRouteModelId(request.modelId)
        val pinnedChannelId = request.pinnedChannelId?.trim()?.takeIf { it.isNotEmpty() }
        if (request.expectedRevision < 0) throw badRequest("invalid_model_route_revision", "路由版本无效")
        if (pinnedChannelId != null && (pinnedChannelId.length > 36 || pinnedChannelId.any(Char::isISOControl))) {
            throw badRequest("invalid_model_route_pin", "首选渠道 ID 无效")
        }
        val saved = try {
            app.modelRoutePinRepository.save(
                modelId = modelId,
                pinnedChannelId = pinnedChannelId,
                expectedRevision = request.expectedRevision,
                validate = { existing ->
                    val current = directory.loadInTransaction()
                    if (modelId !in current.modelIds && existing.pinnedChannelId == null) {
                        throw notFound("model_route_not_found", "对外模型不存在")
                    }
                    if (pinnedChannelId != null && current.available(modelId).none {
                            it.selectable && it.identity.channelId == pinnedChannelId
                        }) {
                        throw badRequest("invalid_model_route_pin", "所选渠道没有当前可用的模型密钥")
                    }
                },
            )
        } catch (cause: ModelRoutePinRevisionChangedException) {
            throw GatewayError(
                HttpStatusCode.Conflict,
                "model_route_pin_revision_changed",
                cause.message ?: "渠道 pin 已变化，请刷新后再保存",
                "invalid_request_error",
            )
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("modelId", saved.modelId)
            put("revision", saved.revision)
            put("pinnedChannelId", saved.pinnedChannelId)
        })
        val channels = app.channelRepository.list()
        val current = directory.load()
        val resolved = app.modelRouteResolver.resolve(modelId, channels, saved)
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(modelRouteDetail(modelId, saved, resolved, current))
    }
}

private fun modelRouteDetail(
    modelId: String,
    pin: ModelRoutePinSnapshot?,
    resolved: ResolvedModelRouteSnapshot?,
    directory: ModelCredentialRouteDirectorySnapshot,
) = ModelRouteDetailResponse(
    modelId = modelId,
    revision = pin?.revision ?: 0,
    effectiveRevision = resolved?.routeFingerprint,
    pinnedChannelId = pin?.pinnedChannelId,
    availableCredentials = directory.available(modelId).map { it.toResponse() },
)

private fun validateModelRouteModelId(value: String): String {
    val modelId = value.trim()
    if (modelId.isEmpty() || modelId.length > 200 || modelId.any(Char::isISOControl)) {
        throw badRequest("invalid_model_route_model", "对外模型 ID 无效")
    }
    return modelId
}
