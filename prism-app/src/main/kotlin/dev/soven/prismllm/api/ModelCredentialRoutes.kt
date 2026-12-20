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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelSuspendTransaction
import java.sql.Connection

/** Mounted inside /admin/api; model IDs remain query/body values because canonical IDs may contain '/'. */
internal fun Route.modelCredentialRoutes(app: GatewayApplication) {
    val database = app.databaseFactory.database
    val directory = ModelCredentialRouteDirectory(database)
    val pinRepository = app.modelRoutePinRepository

    get("/model-routes") {
        call.requireAdmin(app)
        val offset = call.queryInt("offset", default = 0, min = 0)
        val limit = call.queryInt("limit", default = 100, min = 1, max = 500)
        val query = call.request.queryParameters["q"]?.trim().orEmpty()
        if (query.length > 200 || query.any(Char::isISOControl)) {
            throw badRequest("invalid_model_route_query", "模型路由搜索条件无效")
        }
        val page = inTopLevelSuspendTransaction(database, Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
            val current = directory.loadInTransaction()
            val pins = pinRepository.listInTransaction().associateBy { it.modelId }
            val modelIds = (current.modelIds + pins.values.filter { it.pinnedChannelId != null }.map { it.modelId })
                .filter { it.contains(query, ignoreCase = true) }
                .sorted()
            val items = modelIds.drop(offset).take(limit).map { modelId ->
                val credentials = current.available(modelId)
                ModelRouteListItem(
                    modelId = modelId,
                    pinnedChannelId = pins[modelId]?.pinnedChannelId,
                    availableCount = credentials.count { it.selectable },
                    totalCount = credentials.size,
                    revision = pins[modelId]?.revision ?: 0,
                )
            }
            ModelRouteListResponse(items, modelIds.size, offset, limit)
        }
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(page)
    }

    /** Dynamic pool identities for caller-key access scopes; no credential material is returned. */
    get("/model-routes/options") {
        call.requireAdmin(app)
        val models = inTopLevelSuspendTransaction(database, Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
            val current = directory.loadInTransaction()
            val pins = pinRepository.listInTransaction().associateBy { it.modelId }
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
        val detail = inTopLevelSuspendTransaction(database, Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
            val pin = pinRepository.findInTransaction(modelId)
            val current = directory.loadInTransaction()
            if (modelId !in current.modelIds && pin?.pinnedChannelId == null) {
                throw notFound("model_route_not_found", "对外模型不存在")
            }
            val resolved = app.modelRouteResolver.resolve(modelId, app.channelRepository.listInTransaction(), pin)
            modelRouteDetail(modelId, pin, resolved, current)
        }
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(detail)
    }

    put("/model-routes") {
        call.requireAdmin(app)
        val request = decodeModelRoutePinRequest(call.receive<JsonObject>())
        val modelId = validateModelRouteModelId(request.modelId)
        val pinnedChannelId = request.pinnedChannelId?.trim()
        if (request.expectedRevision < 0) throw badRequest("invalid_model_route_revision", "路由版本无效")
        if (pinnedChannelId != null && (pinnedChannelId.length !in 1..36 || pinnedChannelId.any(Char::isISOControl))) {
            throw badRequest("invalid_model_route_pin", "首选渠道 ID 无效")
        }
        val detail = try {
            inTopLevelSuspendTransaction(database, Connection.TRANSACTION_REPEATABLE_READ) {
                val current = directory.loadInTransaction()
                val saved = pinRepository.saveInTransaction(modelId, pinnedChannelId, request.expectedRevision) { existing ->
                    if (modelId !in current.modelIds && existing.pinnedChannelId == null) {
                        throw notFound("model_route_not_found", "对外模型不存在")
                    }
                    if (pinnedChannelId != null && current.available(modelId).none {
                            it.selectable && it.identity.channelId == pinnedChannelId
                        }) {
                        throw badRequest("invalid_model_route_pin", "所选渠道没有当前可用的模型密钥")
                    }
                }
                val resolved = app.modelRouteResolver.resolve(modelId, app.channelRepository.listInTransaction(), saved)
                modelRouteDetail(modelId, saved, resolved, current)
            }
        } catch (cause: ModelRoutePinRevisionChangedException) {
            throw GatewayError(
                HttpStatusCode.Conflict,
                "model_route_pin_revision_changed",
                cause.message ?: "渠道 pin 已变化，请刷新后再保存",
                "invalid_request_error",
            )
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("modelId", detail.modelId)
            put("revision", detail.revision)
            put("pinnedChannelId", detail.pinnedChannelId)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(detail)
    }
}

internal fun decodeModelRoutePinRequest(body: JsonObject): SaveModelRoutePinRequest = try {
    Json.decodeFromJsonElement<SaveModelRoutePinRequest>(body)
} catch (_: SerializationException) {
    throw badRequest("invalid_model_route_pin", "请明确指定首选渠道，清除时提交 null")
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
