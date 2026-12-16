package dev.soven.prismllm.api

import dev.soven.prismllm.repo.ModelCredentialRouteDirectory
import dev.soven.prismllm.repo.ModelCredentialRouteDirectorySnapshot
import dev.soven.prismllm.repo.ModelCredentialRouteRevisionChangedException
import dev.soven.prismllm.repo.ModelRouteProfileInUseException
import dev.soven.prismllm.repo.ModelRouteProfileRevisionChangedException
import dev.soven.prismllm.repo.ModelRouteRuleRevisionChangedException
import dev.soven.prismllm.repo.ModelRoutingPolicyRevisionChangedException
import dev.soven.prismllm.routing.readmodel.ModelCredentialRouteSnapshot
import dev.soven.prismllm.routing.readmodel.ModelRouteMatchType
import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode
import dev.soven.prismllm.routing.readmodel.ModelRouteSource
import dev.soven.prismllm.routing.readmodel.ModelRouteRule
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import dev.soven.prismllm.routing.domain.scheduling.CandidateScheduler
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import com.google.re2j.Pattern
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
        val statusFilter = call.request.queryParameters["status"]?.takeUnless { it == "all" }
        if (statusFilter != null && statusFilter !in setOf("active", "no_credentials", "pending", "model_removed", "disabled")) {
            throw badRequest("invalid_model_route_status", "模型路由状态无效")
        }
        val current = directory.load()
        val channels = app.channelRepository.list()
        val saved = app.modelCredentialRouteRepository.list().associateBy { it.modelId }
        val settings = app.modelRoutingSettingsRepository.load()
        val ruleList = app.modelRouteRuleRepository.listRules()
        val profiles = app.modelRouteRuleRepository.listProfiles().associateBy { it.id }
        val visibleSaved = saved.filter { (modelId, route) ->
            modelId in current.modelIds || route.entries.isEmpty() || route.entries.any { !current.isExcludedChannel(it.channelId) }
        }
        val modelIds = (current.modelIds + visibleSaved.keys)
            .filter { it.contains(query, ignoreCase = true) }
            .sorted()
        val filtered = modelIds.mapNotNull { modelId ->
            val available = current.available(modelId)
            if (modelId in current.modelIds && available.isEmpty()) return@mapNotNull null
            val manual = visibleSaved[modelId]
            val effective = app.modelRouteResolver.resolve(modelId, channels, manual, settings, ruleList, profiles)
            val status = routeStatus(modelId, manual, effective, current)
            ModelCredentialRouteListItem(
                modelId = modelId,
                configured = effective?.configured == true || manual?.configured == true,
                mode = (manual?.mode ?: effective?.mode ?: ModelRouteMode.MANUAL).value,
                source = (effective?.source ?: ModelRouteSource.MANUAL).value,
                status = status,
                entryCount = effective?.entries?.size ?: 0,
                availableCount = available.count { it.selectable },
                revision = manual?.revision ?: 0,
            )
        }
        call.response.headers.append("Cache-Control", "no-store")
        val matching = if (statusFilter == null) filtered else filtered.filter { it.status == statusFilter }
        call.respond(ModelCredentialRouteListResponse(matching.drop(offset).take(limit), matching.size, offset, limit))
    }

    /** Compact route identities for the caller-access editor; never returns credential material. */
    get("/model-routes/options") {
        call.requireAdmin(app)
        val models = suspendTransaction(app.databaseFactory.database) {
            val current = directory.loadInTransaction()
            val channels = app.channelRepository.listInTransaction()
            val manual = app.modelCredentialRouteRepository.listInTransaction().associateBy { it.modelId }
            val settings = app.modelRoutingSettingsRepository.loadInTransaction()
            val ruleList = app.modelRouteRuleRepository.listRulesInTransaction()
            val profiles = app.modelRouteRuleRepository.listProfilesInTransaction().associateBy { it.id }
            current.modelIds.sorted().mapNotNull { modelId ->
                if (current.available(modelId).isEmpty()) return@mapNotNull null
                val effective = app.modelRouteResolver.resolve(modelId, channels, manual[modelId], settings, ruleList, profiles) ?: return@mapNotNull null
                if (effective.mode == ModelRouteMode.DISABLED) return@mapNotNull null
                ModelRouteAccessOptionResponse(
                    modelId = modelId,
                    revision = effective.revision,
                    entries = effective.entries.map { identity ->
                        val metadata = current.metadata(modelId, identity)
                        ModelRouteAccessEntryResponse(
                            channelId = identity.channelId,
                            credentialType = identity.credentialType.value,
                            credentialId = identity.credentialId,
                            selectable = metadata.selectable,
                            reason = metadata.reason,
                        )
                    },
                )
            }
        }
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(ModelRouteAccessOptionsResponse(models))
    }

    get("/model-routes/detail") {
        call.requireAdmin(app)
        val modelId = validateModelRouteModelId(call.requiredQuery("modelId", "缺少对外模型 ID"))
        val route = app.modelCredentialRouteRepository.find(modelId)
        val current = directory.load()
        val channels = app.channelRepository.list()
        val settings = app.modelRoutingSettingsRepository.load()
        val ruleList = app.modelRouteRuleRepository.listRules()
        val profiles = app.modelRouteRuleRepository.listProfiles().associateBy { it.id }
        val detailed = app.modelRouteResolver.resolveDetailed(modelId, channels, route, settings, ruleList, profiles)
        val policy = app.modelRoutingPolicyRepository.find(modelId)
            ?: ModelRoutingPolicy(modelId, settings.defaultStrategy, settings.defaultPriorityMode, 0, 0)
        if (route == null && detailed == null && modelId !in current.modelIds) throw notFound("model_route_not_found", "对外模型不存在")
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(modelRouteDetail(modelId, route, detailed, current, ruleList.filter { it.id in detailed?.matchedRuleIds.orEmpty() }, policy))
    }

    put("/model-routes") {
        call.requireAdmin(app)
        val request = call.receive<SaveModelCredentialRouteRequest>()
        val mode = request.routeMode()
        // 模式切换保留手动基线；只有请求显式提交空列表时才清空已保存条目。
        val entries = request.identities()
        val saved = try {
            app.modelCredentialRouteRepository.save(
                modelId = request.modelId,
                expectedRevision = request.expectedRevision,
                entries = entries,
                validate = { existing ->
                    val current = directory.loadInTransaction(entries)
                    if (request.modelId !in current.modelIds && !existing.configured) {
                        throw notFound("model_route_not_found", "对外模型不存在")
                    }
                    val previouslySelected = existing.entries.toSet()
                    entries.filter { it !in previouslySelected }.forEach { identity ->
                        val metadata = current.metadata(request.modelId, identity)
                        if (!metadata.selectable) {
                            throw badRequest("invalid_model_route_credential", "新增凭据不可选择：${metadata.reason}")
                        }
                    }
                },
                mode = mode,
            )
        } catch (cause: ModelCredentialRouteRevisionChangedException) {
            throw GatewayError(
                HttpStatusCode.Conflict,
                "model_route_revision_changed",
                cause.message ?: "模型凭据顺序已变化，请刷新后再保存",
                "invalid_request_error",
            )
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("modelId", saved.modelId)
            put("revision", saved.revision)
            put("mode", saved.mode.value)
            put("entryCount", saved.entries.size)
        })
        call.response.headers.append("Cache-Control", "no-store")
        val current = directory.load()
        val channels = app.channelRepository.list()
        val settings = app.modelRoutingSettingsRepository.load()
        val ruleList = app.modelRouteRuleRepository.listRules()
        val profiles = app.modelRouteRuleRepository.listProfiles().associateBy { it.id }
        val detailed = app.modelRouteResolver.resolveDetailed(saved.modelId, channels, saved, settings, ruleList, profiles)
        val policy = app.modelRoutingPolicyRepository.find(saved.modelId)
            ?: ModelRoutingPolicy(saved.modelId, settings.defaultStrategy, settings.defaultPriorityMode, 0, 0)
        call.respond(modelRouteDetail(saved.modelId, saved, detailed, current, ruleList.filter { it.id in detailed?.matchedRuleIds.orEmpty() }, policy))
    }

    get("/model-route-profiles") {
        call.requireAdmin(app)
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(ModelRouteProfileListResponse(app.modelRouteRuleRepository.listProfiles().map { it.toResponse() }))
    }

    post("/model-route-profiles") {
        call.requireAdmin(app)
        val request = call.receive<SaveModelRouteProfileRequest>()
        val saved = app.modelRouteRuleRepository.saveProfile(
            id = null,
            name = validateRouteRuleName(request.name),
            selectors = request.selectors.map { it.toDomain() },
            expectedRevision = 0,
        )
        call.markAdminAuditDetails(buildJsonObject {
            put("profileId", saved.id)
            put("revision", saved.revision)
            put("selectorCount", saved.selectors.size)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(saved.toResponse())
    }

    put("/model-route-profiles/{id}") {
        call.requireAdmin(app)
        val id = call.requiredParam("id")
        val request = call.receive<SaveModelRouteProfileRequest>()
        val saved = try {
            app.modelRouteRuleRepository.saveProfile(
                id = id,
                name = validateRouteRuleName(request.name),
                selectors = request.selectors.map { it.toDomain() },
                expectedRevision = request.expectedRevision,
            )
        } catch (cause: ModelRouteProfileRevisionChangedException) {
            throw GatewayError(HttpStatusCode.Conflict, "model_route_profile_revision_changed", cause.message ?: "路由模板已变化", "invalid_request_error")
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("profileId", saved.id)
            put("revision", saved.revision)
            put("selectorCount", saved.selectors.size)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(saved.toResponse())
    }

    delete("/model-route-profiles/{id}") {
        call.requireAdmin(app)
        val id = call.requiredParam("id")
        val expectedRevision = call.request.queryParameters["expectedRevision"]?.toLongOrNull()
            ?: throw badRequest("invalid_model_route_revision", "缺少有效的 expectedRevision")
        try {
            app.modelRouteRuleRepository.deleteProfile(id, expectedRevision)
        } catch (cause: ModelRouteProfileInUseException) {
            throw GatewayError(HttpStatusCode.Conflict, "model_route_profile_in_use", cause.message ?: "路由模板仍被规则引用", "invalid_request_error")
        } catch (cause: ModelRouteProfileRevisionChangedException) {
            throw GatewayError(HttpStatusCode.Conflict, "model_route_profile_revision_changed", cause.message ?: "路由模板已变化", "invalid_request_error")
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("profileId", id)
            put("revision", expectedRevision)
        })
        call.respond(HttpStatusCode.NoContent)
    }

    get("/model-route-rules") {
        call.requireAdmin(app)
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(ModelRouteRuleListResponse(app.modelRouteRuleRepository.listRules().map { it.toResponse() }))
    }

    post("/model-route-rules") {
        call.requireAdmin(app)
        val request = call.receive<SaveModelRouteRuleRequest>()
        val saved = app.modelRouteRuleRepository.saveRule(
            id = null,
            name = validateRouteRuleName(request.name),
            enabled = request.enabled,
            priority = request.priority,
            matchType = validateRouteRuleMatch(request.matchType, request.modelPattern),
            modelPattern = validateRouteRulePattern(request.modelPattern),
            profileId = validateRouteRuleId(request.profileId, "路由模板 ID"),
            stop = request.stop,
            expectedRevision = 0,
        )
        call.markAdminAuditDetails(buildJsonObject {
            put("ruleId", saved.id)
            put("revision", saved.revision)
            put("profileId", saved.profileId)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(saved.toResponse())
    }

    put("/model-route-rules/{id}") {
        call.requireAdmin(app)
        val id = call.requiredParam("id")
        val request = call.receive<SaveModelRouteRuleRequest>()
        val saved = try {
            app.modelRouteRuleRepository.saveRule(
                id = id,
                name = validateRouteRuleName(request.name),
                enabled = request.enabled,
                priority = request.priority,
                matchType = validateRouteRuleMatch(request.matchType, request.modelPattern),
                modelPattern = validateRouteRulePattern(request.modelPattern),
                profileId = validateRouteRuleId(request.profileId, "路由模板 ID"),
                stop = request.stop,
                expectedRevision = request.expectedRevision,
            )
        } catch (cause: ModelRouteRuleRevisionChangedException) {
            throw GatewayError(HttpStatusCode.Conflict, "model_route_rule_revision_changed", cause.message ?: "路由规则已变化", "invalid_request_error")
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("ruleId", saved.id)
            put("revision", saved.revision)
            put("profileId", saved.profileId)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(saved.toResponse())
    }

    delete("/model-route-rules/{id}") {
        call.requireAdmin(app)
        val id = call.requiredParam("id")
        val expectedRevision = call.request.queryParameters["expectedRevision"]?.toLongOrNull()
            ?: throw badRequest("invalid_model_route_revision", "缺少有效的 expectedRevision")
        try {
            app.modelRouteRuleRepository.deleteRule(id, expectedRevision)
        } catch (cause: ModelRouteRuleRevisionChangedException) {
            throw GatewayError(HttpStatusCode.Conflict, "model_route_rule_revision_changed", cause.message ?: "路由规则已变化", "invalid_request_error")
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("ruleId", id)
            put("revision", expectedRevision)
        })
        call.respond(HttpStatusCode.NoContent)
    }

    post("/model-route-rules/preview") {
        call.requireAdmin(app)
        val request = call.receive<ModelRouteRulePreviewRequest>()
        val modelId = validateModelRouteModelId(request.modelId)
        val current = directory.load()
        val channels = app.channelRepository.list()
        val ruleList = app.modelRouteRuleRepository.listRules()
        val profiles = app.modelRouteRuleRepository.listProfiles().associateBy { it.id }
        val settings = app.modelRoutingSettingsRepository.load()
        val ruleOnly = ModelCredentialRouteSnapshot(modelId, 0, emptyList(), mode = ModelRouteMode.RULES)
        val detailed = app.modelRouteResolver.resolveDetailed(modelId, channels, ruleOnly, settings, ruleList, profiles)
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(
            ModelRouteRulePreviewResponse(
                modelId = modelId,
                matchedRules = ruleList.filter { it.id in detailed?.matchedRuleIds.orEmpty() }.map { it.toResponse() },
                entries = detailed?.entries.orEmpty().map { entry ->
                    current.metadata(modelId, entry.identity).toResponse().copy(origin = entry.origin.value)
                },
            ),
        )
    }

    get("/model-routing-policies/{modelId}") {
        call.requireAdmin(app)
        val modelId = validateModelRouteModelId(call.requiredParam("modelId"))
        val settings = app.modelRoutingSettingsRepository.load()
        val policy = app.modelRoutingPolicyRepository.find(modelId)
            ?: dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy(
                modelId, settings.defaultStrategy, settings.defaultPriorityMode, 0, 0,
            )
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(policy.toResponse())
    }

    put("/model-routing-policies/{modelId}") {
        call.requireAdmin(app)
        val modelId = validateModelRouteModelId(call.requiredParam("modelId"))
        val request = call.receive<SaveModelRoutingPolicyRequest>()
        val strategy = request.strategyValue()
        val priorityMode = request.priorityModeValue()
        validateRoutingPolicy(strategy, priorityMode, request.topK)
        val saved = try {
            app.modelRoutingPolicyRepository.save(modelId, strategy, priorityMode, request.topK, request.expectedRevision)
        } catch (cause: ModelRoutingPolicyRevisionChangedException) {
            throw GatewayError(HttpStatusCode.Conflict, "model_routing_policy_revision_changed", cause.message ?: "调度策略已变化", "invalid_request_error")
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("modelId", saved.modelId)
            put("strategy", saved.strategy.value)
            put("priorityMode", saved.priorityMode.value)
            put("topK", saved.topK)
            put("revision", saved.revision)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(saved.toResponse())
    }

    post("/model-routes/simulate") {
        call.requireAdmin(app)
        val request = call.receive<SimulateModelRouteRequest>()
        val modelId = validateModelRouteModelId(request.modelId)
        val settings = app.modelRoutingSettingsRepository.load()
        val base = app.modelRoutingPolicyRepository.find(modelId)
            ?: dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy(
                modelId, settings.defaultStrategy, settings.defaultPriorityMode, 0, 0,
            )
        val policy = base.copy(
            strategy = request.strategy?.let {
                dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy.fromValue(it)
                    ?: throw badRequest("invalid_model_routing_policy", "调度策略无效")
            } ?: base.strategy,
            priorityMode = request.priorityMode?.let {
                dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode.fromValue(it)
                    ?: throw badRequest("invalid_model_routing_policy", "优先级模式无效")
            } ?: base.priorityMode,
            topK = request.topK ?: base.topK,
        )
        validateRoutingPolicy(policy.strategy, policy.priorityMode, policy.topK)
        val effectivePolicy = if (settings.schedulerEnabled) policy else policy.copy(strategy = RoutingStrategy.ORDERED)
        val route = app.modelCredentialRouteRepository.find(modelId)
        val routeMode = route?.mode
        val detailed = app.modelRouteResolver.resolveDetailed(
            modelId,
            app.channelRepository.list(),
            route,
            settings,
            app.modelRouteRuleRepository.listRules(),
            app.modelRouteRuleRepository.listProfiles().associateBy { it.id },
        )
        val candidates = app.modelCatalog.findCandidates(modelId, null)
        val occupancy = app.upstreamOccupancy.snapshot().entries
            .groupBy { it.key.channelId to it.key.keyId }
            .mapValues { (_, entries) -> entries.sumOf { it.value } }
            .entries.associate { (key, value) -> dev.soven.prismllm.routing.domain.scheduling.CandidateLoadKey(key.first, key.second) to value }
        val respectPriority = routeMode != ModelRouteMode.MANUAL && routeMode != ModelRouteMode.AUGMENT
        val ordered = CandidateScheduler().order(
            modelId,
            candidates,
            effectivePolicy,
            app.routeCandidateStats,
            occupancy,
            request.stream,
            respectPriority = respectPriority,
        )
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(
            SimulateModelRouteResponse(
                modelId = modelId,
                strategy = effectivePolicy.strategy.value,
                priorityMode = effectivePolicy.priorityMode.value,
                topK = effectivePolicy.topK,
                schedulerEnabled = settings.schedulerEnabled,
                respectPriority = respectPriority,
                entries = ordered.map { candidate ->
                    val stats = app.routeCandidateStats.stats(candidate)
                    SimulatedRouteEntryResponse(
                        channelId = candidate.channel.id,
                        channelName = candidate.channel.name,
                        credentialId = candidate.credential.id,
                        credentialName = candidate.credential.name,
                        upstreamModel = candidate.upstreamModel,
                        position = candidate.position,
                        historicalSamples = stats.samples,
                        liveSamples = stats.liveSamples,
                    )
                },
                decision = detailed?.decision?.toResponse(),
            ),
        )
    }

    get("/model-routing-settings") {
        call.requireAdmin(app)
        val settings = app.modelRoutingSettingsRepository.load()
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(
            ModelRoutingSettingsResponse(
                settings.autoRouteEnabled,
                settings.schedulerEnabled,
                settings.defaultStrategy.value,
                settings.defaultPriorityMode.value,
                settings.updatedAt,
            ),
        )
    }

    put("/model-routing-settings") {
        call.requireAdmin(app)
        val request = call.receive<UpdateModelRoutingSettingsRequest>()
        val requestedStrategy = request.defaultStrategy?.let {
            RoutingStrategy.fromValue(it) ?: throw badRequest("invalid_model_routing_settings", "默认调度策略无效")
        }
        val requestedPriorityMode = request.defaultPriorityMode?.let {
            RoutingPriorityMode.fromValue(it) ?: throw badRequest("invalid_model_routing_settings", "默认优先级模式无效")
        }
        // 单例行锁内合并，避免并发提交不同字段时后一次保存覆盖前一次修改。
        val saved = app.modelRoutingSettingsRepository.update { current ->
            val updated = current.copy(
                autoRouteEnabled = request.autoRouteEnabled ?: current.autoRouteEnabled,
                schedulerEnabled = request.schedulerEnabled ?: current.schedulerEnabled,
                defaultStrategy = requestedStrategy ?: current.defaultStrategy,
                defaultPriorityMode = requestedPriorityMode ?: current.defaultPriorityMode,
            )
            validateRoutingPolicy(updated.defaultStrategy, updated.defaultPriorityMode, 0)
            updated
        }
        call.markAdminAuditDetails(buildJsonObject {
            put("autoRouteEnabled", saved.autoRouteEnabled)
            put("schedulerEnabled", saved.schedulerEnabled)
            put("defaultStrategy", saved.defaultStrategy.value)
            put("defaultPriorityMode", saved.defaultPriorityMode.value)
        })
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(
            ModelRoutingSettingsResponse(
                saved.autoRouteEnabled,
                saved.schedulerEnabled,
                saved.defaultStrategy.value,
                saved.defaultPriorityMode.value,
                saved.updatedAt,
            ),
        )
    }
}

private fun routeStatus(
    modelId: String,
    manual: ModelCredentialRouteSnapshot?,
    effective: ModelCredentialRouteSnapshot?,
    current: ModelCredentialRouteDirectorySnapshot,
): String = when {
    manual?.mode == ModelRouteMode.DISABLED -> "disabled"
    modelId !in current.modelIds -> "model_removed"
    effective == null -> "pending"
    effective.entries.none { current.metadata(modelId, it).selectable } -> "no_credentials"
    else -> "active"
}

private fun modelRouteDetail(
    modelId: String,
    route: ModelCredentialRouteSnapshot?,
    detailed: dev.soven.prismllm.routing.readmodel.ResolvedModelRoute?,
    current: dev.soven.prismllm.repo.ModelCredentialRouteDirectorySnapshot,
    matchingRules: List<ModelRouteRule> = emptyList(),
    policy: ModelRoutingPolicy? = null,
) = ModelCredentialRouteDetailResponse(
    modelId = modelId,
    revision = route?.revision ?: 0,
    effectiveRevision = detailed?.revision ?: 0,
    configured = detailed?.configured == true || route?.configured == true,
    mode = (route?.mode ?: detailed?.mode ?: ModelRouteMode.MANUAL).value,
    source = (detailed?.source ?: ModelRouteSource.MANUAL).value,
    entries = detailed?.entries.orEmpty().map { entry ->
        current.metadata(modelId, entry.identity).toResponse().copy(origin = entry.origin.value)
    },
    manualEntries = route?.entries.orEmpty().map { current.metadata(modelId, it).toResponse().copy(origin = ModelRouteSource.MANUAL.value) },
    availableCredentials = current.available(modelId).map { it.toResponse() },
    matchingRules = matchingRules.map { it.toResponse() },
    policy = policy?.toResponse(),
    decision = detailed?.decision?.toResponse(),
)

private fun validateRouteRuleName(value: String): String {
    val trimmed = value.trim()
    if (trimmed.length !in 1..100 || trimmed.any(Char::isISOControl)) {
        throw badRequest("invalid_model_route_rule", "名称必须为 1..100 个字符且不能包含控制字符")
    }
    return trimmed
}

private fun validateRouteRuleId(value: String, field: String): String {
    val trimmed = value.trim()
    if (trimmed.length !in 1..36 || trimmed.any(Char::isISOControl)) {
        throw badRequest("invalid_model_route_rule", "$field 无效")
    }
    return trimmed
}

private fun validateRouteRulePattern(value: String): String {
    val trimmed = value.trim()
    if (trimmed.length !in 1..200 || trimmed.any(Char::isISOControl)) {
        throw badRequest("invalid_model_route_rule", "模型匹配表达式必须为 1..200 个字符")
    }
    return trimmed
}

private fun validateRouteRuleMatch(type: String, pattern: String): ModelRouteMatchType {
    val matchType = ModelRouteMatchType.fromValue(type)
        ?: throw badRequest("invalid_model_route_rule", "匹配方式无效")
    if (matchType == ModelRouteMatchType.REGEX) {
        runCatching { Pattern.compile(pattern) }
            .getOrElse { throw badRequest("invalid_model_route_rule", "正则表达式无效") }
    }
    return matchType
}

private fun validateRoutingPolicy(strategy: RoutingStrategy, priorityMode: RoutingPriorityMode, topK: Int) {
    if (topK !in 0..100) throw badRequest("invalid_model_routing_policy", "topK 必须在 0..100 之间")
    if (priorityMode == RoutingPriorityMode.SOFT && strategy !in setOf(RoutingStrategy.WEIGHTED, RoutingStrategy.ADAPTIVE)) {
        throw badRequest("invalid_model_routing_policy", "soft 优先级只支持 weighted 或 adaptive")
    }
}
