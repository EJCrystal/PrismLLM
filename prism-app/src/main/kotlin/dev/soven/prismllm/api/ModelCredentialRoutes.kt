package dev.soven.prismllm.api

import dev.soven.prismllm.repo.ModelCredentialRouteDirectory
import dev.soven.prismllm.repo.ModelCredentialRouteDirectorySnapshot
import dev.soven.prismllm.repo.ModelRoutePinRevisionChangedException
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import dev.soven.prismllm.routing.readmodel.MAX_MODEL_ROUTE_PREFERRED_CHANNELS
import dev.soven.prismllm.routing.readmodel.ModelRoutePinSnapshot
import dev.soven.prismllm.routing.readmodel.ModelRouteTarget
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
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
            val modelIds = (current.modelIds + pins.values
                .filter { it.normalizedPreferredTargets(current.channelIds).isNotEmpty() }
                .map { it.modelId })
                .filter { it.contains(query, ignoreCase = true) }
                .sorted()
            val items = modelIds.drop(offset).take(limit).map { modelId ->
                val pin = pins[modelId]
                val targets = pin?.normalizedPreferredTargets(current.channelIds).orEmpty()
                val preferred = targets.map { it.channelId }.distinct()
                val credentials = current.available(modelId, pin?.credentialOverrides.orEmpty())
                ModelRouteListItem(
                    modelId = modelId,
                    pinnedChannelId = preferred.firstOrNull(),
                    preferredChannelIds = preferred,
                    preferredTargets = targets.map { it.toDto() },
                    availableCount = credentials.count { it.selectable },
                    totalCount = credentials.size,
                    revision = pin?.revision ?: 0,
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
                val pin = pins[modelId]
                ModelRouteAccessOptionResponse(
                    modelId = modelId,
                    revision = pin?.revision ?: 0,
                    entries = current.available(modelId, pin?.credentialOverrides.orEmpty()).map { it.toAccessResponse() },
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
            if (modelId !in current.modelIds && pin?.normalizedPreferredTargets(current.channelIds).isNullOrEmpty()) {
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
        if (request.expectedRevision < 0) throw badRequest("invalid_model_route_revision", "路由版本无效")
        val targets = request.validatedTargets()
        val detail = try {
            inTopLevelSuspendTransaction(database, Connection.TRANSACTION_REPEATABLE_READ) {
                val current = directory.loadInTransaction()
                val saved = pinRepository.saveTargetsInTransaction(
                    modelId = modelId,
                    preferredTargets = targets,
                    expectedRevision = request.expectedRevision,
                    validate = { existing ->
                        if (modelId !in current.modelIds && existing.preferredTargets.isEmpty()) {
                            throw notFound("model_route_not_found", "对外模型不存在")
                        }
                        if (request.preferredTargets == null && existing.preferredTargets.any { it.credentialId != null }) {
                            throw GatewayError(
                                HttpStatusCode.Conflict,
                                "model_route_targets_required",
                                "该模型已指定首选密钥，请使用 preferredTargets 更新顺序",
                                "invalid_request_error",
                            )
                        }
                        val pool = current.available(modelId, existing.credentialOverrides)
                        for (target in targets) {
                            if (pool.none { it.selectable && target.matches(it.identity.channelId, it.identity.credentialId) }) {
                                throw badRequest("invalid_model_route_pin", "所选渠道或密钥当前无法参与该模型的路由")
                            }
                        }
                    },
                )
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
            put("preferredChannelIds", JsonArray(detail.preferredChannelIds.map(::JsonPrimitive)))
            put("preferredTargets", Json.encodeToJsonElement(detail.preferredTargets))
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(detail)
    }

    put("/model-routes/credential-policy") {
        call.requireAdmin(app)
        val request = decodeModelRouteCredentialPolicyRequest(call.receive<JsonObject>())
        val modelId = validateModelRouteModelId(request.modelId)
        val channelId = request.channelId.trim()
        val credentialId = request.credentialId.trim()
        if (request.expectedRevision < 0) throw badRequest("invalid_model_route_revision", "路由版本无效")
        if (request.weight !in 1..100) throw badRequest("invalid_model_route_policy", "权重须为 1–100 的整数")
        if (request.credentialType != CredentialRouteType.STATIC.value) {
            throw badRequest("invalid_model_route_policy", "不支持的密钥类型")
        }
        if (channelId.length !in 1..36 || channelId.any(Char::isISOControl) ||
            credentialId.length !in 1..36 || credentialId.any(Char::isISOControl)
        ) {
            throw badRequest("invalid_model_route_policy", "模型密钥策略无效")
        }
        val identity = CredentialRouteIdentity(channelId, CredentialRouteType.STATIC, credentialId)
        val detail = try {
            inTopLevelSuspendTransaction(database, Connection.TRANSACTION_REPEATABLE_READ) {
                val current = directory.loadInTransaction()
                if (current.available(modelId).none { it.identity == identity }) {
                    throw badRequest("invalid_model_route_policy", "此密钥不属于模型候选池")
                }
                val saved = pinRepository.saveCredentialPolicyInTransaction(
                    modelId = modelId,
                    identity = identity,
                    weight = request.weight,
                    disabled = request.disabled,
                    expectedRevision = request.expectedRevision,
                )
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
            put("modelId", modelId)
            put("revision", detail.revision)
            put("channelId", channelId)
            put("credentialType", request.credentialType)
            put("credentialId", credentialId)
            put("weight", request.weight)
            put("disabled", request.disabled)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(detail)
    }
}

internal fun decodeModelRoutePinRequest(body: JsonObject): SaveModelRoutePinRequest = try {
    val legacy = "pinnedChannelId" in body || "preferredChannelIds" in body
    if (legacy == ("preferredTargets" in body) || body["preferredTargets"] == JsonNull) {
        throw SerializationException("missing or ambiguous route preference")
    }
    Json.decodeFromJsonElement<SaveModelRoutePinRequest>(body)
} catch (_: SerializationException) {
    throw badRequest("invalid_model_route_pin", "请单独提交首选顺序 preferredTargets，清除时提交空列表")
}

internal fun decodeModelRouteCredentialPolicyRequest(body: JsonObject): ModelRouteCredentialPolicyRequest = try {
    Json.decodeFromJsonElement<ModelRouteCredentialPolicyRequest>(body)
} catch (_: SerializationException) {
    throw badRequest("invalid_model_route_policy", "模型密钥策略无效")
}

private fun SaveModelRoutePinRequest.validatedTargets(): List<ModelRouteTarget> {
    val targets = preferredTargets?.map { ModelRouteTarget(it.channelId.trim(), it.credentialId?.trim()) }
        ?: (preferredChannelIds ?: listOfNotNull(pinnedChannelId)).map { ModelRouteTarget(it.trim()) }
    if (targets.size > MAX_MODEL_ROUTE_PREFERRED_CHANNELS) {
        throw badRequest("invalid_model_route_pin", "最多设置 3 个首选顺位")
    }
    fun validId(id: String) = id.length in 1..36 && id.none(Char::isISOControl)
    targets.forEachIndexed { index, target ->
        if (!validId(target.channelId) || target.credentialId?.let { !validId(it) } == true) {
            throw badRequest("invalid_model_route_pin", "渠道或密钥 ID 无效")
        }
        if (targets.take(index).any { it == target || it == ModelRouteTarget(target.channelId) }) {
            throw badRequest("invalid_model_route_pin", "首选目标重复或已被前面的整组渠道覆盖")
        }
    }
    return targets
}

private fun ModelRouteTarget.toDto() = ModelRouteTargetDto(channelId, credentialId)

private fun modelRouteDetail(
    modelId: String,
    pin: ModelRoutePinSnapshot?,
    resolved: ResolvedModelRouteSnapshot?,
    directory: ModelCredentialRouteDirectorySnapshot,
) = run {
    val targets = pin?.normalizedPreferredTargets(directory.channelIds).orEmpty()
    val preferredChannelIds = targets.map { it.channelId }.distinct()
    val candidates = directory.available(modelId, pin?.credentialOverrides.orEmpty())
    ModelRouteDetailResponse(
        modelId = modelId,
        revision = pin?.revision ?: 0,
        effectiveRevision = resolved?.routeFingerprint,
        pinnedChannelId = preferredChannelIds.firstOrNull(),
        preferredChannelIds = preferredChannelIds,
        preferredTargets = targets.map { it.toDto() },
        availableCredentials = candidates.map { it.toResponse() },
        preferredChannels = directory.preferredChannels(modelId, preferredChannelIds, candidates).map { it.toResponse() },
    )
}

private fun validateModelRouteModelId(value: String): String {
    val modelId = value.trim()
    if (modelId.isEmpty() || modelId.length > 200 || modelId.any(Char::isISOControl)) {
        throw badRequest("invalid_model_route_model", "对外模型 ID 无效")
    }
    return modelId
}
