package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ProviderEndpoints

import dev.soven.prismllm.oauth.domain.OAuthAccountAuthMethod
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import dev.soven.prismllm.shared.error.serviceUnavailable

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.admin.domain.NewIqTestRun
import dev.soven.prismllm.admin.domain.IqQuestion
import dev.soven.prismllm.admin.persistence.NewIqTestJob
import dev.soven.prismllm.admin.domain.NewFingerprintTestRun
import dev.soven.prismllm.channel.domain.ChannelQuotaSettings
import dev.soven.prismllm.spi.quota.ChannelQuotaProvider
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.shared.domain.UpstreamCredential
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelProxyHosts
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.SUPPORTED_UPSTREAM_AUTH_TYPES
import dev.soven.prismllm.shared.domain.effectiveAuthType
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.admin.domain.WebSearchSettingsRecord
import dev.soven.prismllm.admin.domain.SystemPromptSettingsRecord
import dev.soven.prismllm.admin.domain.systemPromptSettingsError
import dev.soven.prismllm.domain.effective
import dev.soven.prismllm.proxy.validateUpstreamRequestOverrides
import dev.soven.prismllm.proxy.UpstreamOccupancy
import dev.soven.prismllm.pricing.domain.BILLING_CURRENCY
import dev.soven.prismllm.pricing.domain.ModelPriceTier
import dev.soven.prismllm.oauth.domain.OAuthAccountModelCatalogEntry
import dev.soven.prismllm.oauth.domain.OAuthAccountPolicy
import dev.soven.prismllm.shared.domain.OAuthProvider
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.channel.domain.UpstreamEnvelope
import dev.soven.prismllm.channel.domain.upstreamEnvelope
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.oauth.OAuthLoginResult
import dev.soven.prismllm.oauth.ProviderModelMappingChange
import dev.soven.prismllm.oauth.ModelMappingRevisionChangedException
import dev.soven.prismllm.oauth.OAuthLoginStartResult
import dev.soven.prismllm.oauth.OAuthQuotaResult
import dev.soven.prismllm.oauth.infra.OAuthRefreshException
import dev.soven.prismllm.oauth.OAuthRefreshResult
import dev.soven.prismllm.oauth.OAuthUnavailableReason
import dev.soven.prismllm.oauth.infra.proxyAddress
import dev.soven.prismllm.proxy.CatalogModel
import dev.soven.prismllm.config.GatewayConfig
import dev.soven.prismllm.proxy.IqBenchmark
import dev.soven.prismllm.proxy.iqQuestionPrompt
import dev.soven.prismllm.proxy.selectIqQuestion
import dev.soven.prismllm.proxy.IqVerdict
import dev.soven.prismllm.proxy.analyzePelicanStructure
import dev.soven.prismllm.proxy.evaluateIqTest
import dev.soven.prismllm.proxy.extractHtmlDocument
import dev.soven.prismllm.spi.iq.IqJudgeRequest
import dev.soven.prismllm.spi.iq.IqJudgeResult
import dev.soven.prismllm.spi.iq.IqJudgeVerdict
import dev.soven.prismllm.spi.iq.IqJudge
import dev.soven.prismllm.proxy.fetchUpstreamModels
import dev.soven.prismllm.proxy.fingerprint.FingerprintChallengeGenerator
import dev.soven.prismllm.proxy.fingerprint.FingerprintOutput
import dev.soven.prismllm.proxy.fingerprint.FingerprintSamplePayload
import dev.soven.prismllm.proxy.modelListProtocol
import dev.soven.prismllm.proxy.probeUpstreamProtocols
import dev.soven.prismllm.proxy.resolveSavedCredential
import dev.soven.prismllm.proxy.ModelConnectivityTestResult
import dev.soven.prismllm.proxy.resolveTimeoutMs
import dev.soven.prismllm.proxy.testChannelModelConnectivity
import dev.soven.prismllm.proxy.testOAuthAccountModelConnectivity
import dev.soven.prismllm.channel.persistence.ChannelKeyUpdate
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.channel.persistence.KeyAutoDisableSettingsAuditContext
import dev.soven.prismllm.channel.domain.key.ChannelKeyDisableMode
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.domain.key.KeyDisablePolicy
import dev.soven.prismllm.channel.domain.key.requireSavable
import dev.soven.prismllm.channel.domain.key.toKeyDisablePolicy
import dev.soven.prismllm.channel.domain.key.KeyAutoDisablePolicy
import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.quota.domain.ClientKeyAccessPolicy
import dev.soven.prismllm.quota.domain.ClientKeyIpPolicy
import dev.soven.prismllm.quota.domain.parseDailyCostLimit
import dev.soven.prismllm.requestlog.domain.ChannelCooldownSummary
import dev.soven.prismllm.requestlog.domain.healthWindows
import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.resilience.CandidateCooldown
import dev.soven.prismllm.security.AdminSessions
import dev.soven.prismllm.security.credentialFingerprint
import dev.soven.prismllm.shared.crypto.ClientKeyHasher
import dev.soven.prismllm.shared.crypto.PasswordHasher
import dev.soven.prismllm.shared.crypto.credentialFingerprint
import io.ktor.http.Cookie
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * 管理面 API。所有写操作要求会话 Cookie 与 CSRF Token 同时有效。
 *
 * @author 文杰
 * @since 2026-10-21
 */
fun Route.adminRoutes(app: GatewayApplication) {
    val channelUpdateMutex = Mutex()
    route("/admin/api") {
        adminEventRoutes(app)
        antigravityAgyAdminRoutes(app)
        modelCredentialRoutes(app)
        notificationRoutes(app)
        post("/login") {
            val request = call.receive<LoginRequest>()
            val (user, issued) = app.sessions.withUsernameLock(request.username) {
                val user = app.adminUserRepository.findByUsername(request.username)
                if (user == null || !PasswordHasher.verify(request.password, user.passwordHash)) {
                    throw GatewayError(
                        HttpStatusCode.Unauthorized,
                        "invalid_credentials",
                        "用户名或密码错误",
                        "authentication_error",
                    )
                }
                user to app.sessions.create(user.username)
            }
            val maxAge = 12 * 60 * 60
            call.response.cookies.append(
                Cookie(
                    name = "gw_session",
                    value = issued.token,
                    maxAge = maxAge,
                    path = "/",
                    httpOnly = true,
                    secure = app.config.cookieSecure,
                    extensions = mapOf("SameSite" to "Strict"),
                ),
            )
            call.response.cookies.append(
                Cookie(
                    name = "gw_csrf",
                    value = issued.session.csrf,
                    maxAge = maxAge,
                    path = "/",
                    httpOnly = false,
                    secure = app.config.cookieSecure,
                    extensions = mapOf("SameSite" to "Strict"),
                ),
            )
            call.markAdminAuditActor(user.username)
            call.respond(MeResponse(user.username, user.avatarDataUrl))
        }

        post("/logout") {
            call.requireAdmin(app)
            app.sessions.remove(call.request.cookies["gw_session"])
            call.clearAdminCookies(app)
            call.respond(HttpStatusCode.NoContent)
        }

        get("/me") {
            val session = call.requireAdmin(app)
            val user = app.adminUserRepository.findByUsername(session.username)
                ?: throw adminUnauthorized("管理员账号不存在")
            call.respond(MeResponse(user.username, user.avatarDataUrl))
        }

        get("/audit-logs") {
            call.requireAdmin(app)
            val limit = call.queryInt("limit", default = 100, min = 1, max = 500)
            val beforeId = call.queryLongOrNull("beforeId")
            val rawFrom = call.request.queryParameters["from"]
            val rawTo = call.request.queryParameters["to"]
            val from = rawFrom?.trim()?.toLongOrNull()
            val to = rawTo?.trim()?.toLongOrNull()
            if ((rawFrom != null && from == null) || (rawTo != null && to == null)) {
                throw badRequest("invalid_audit_time_range", "审计时间范围无效")
            }
            if (from != null && to != null && from >= to) {
                throw badRequest("invalid_audit_time_range", "审计时间范围无效")
            }
            val actor = call.request.queryParameters["actor"]?.trim()?.takeIf(String::isNotEmpty)
            val action = call.request.queryParameters["action"]?.trim()?.takeIf(String::isNotEmpty)
            val result = call.request.queryParameters["result"]?.trim()?.takeIf(String::isNotEmpty)
            if (result != null && result !in setOf("success", "failure")) {
                throw badRequest("invalid_audit_result", "审计结果筛选值无效")
            }
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.adminAuditRepository.list(limit, beforeId, from, to, actor, action, result).map { it.toResponse() })
        }

        put("/account/avatar") {
            val session = call.requireAdmin(app)
            val request = call.receive<AvatarRequest>()
            val avatarDataUrl = validateAvatarDataUrl(request.avatarDataUrl)
            val user = app.adminUserRepository.updateAvatar(session.username, avatarDataUrl)
                ?: throw notFound("admin_not_found", "管理员账号不存在")
            call.respond(MeResponse(user.username, user.avatarDataUrl))
        }

        put("/account/password") {
            val session = call.requireAdmin(app)
            val request = call.receive<ChangePasswordRequest>()
            app.sessions.withUsernameLock(session.username) {
                call.requireAdmin(app)
                val user = app.adminUserRepository.findByUsername(session.username)
                    ?: throw notFound("admin_not_found", "管理员账号不存在")
                if (!PasswordHasher.verify(request.currentPassword, user.passwordHash)) {
                    throw badRequest("invalid_current_password", "当前密码不正确")
                }
                if (request.newPassword.length !in 8..128) {
                    throw badRequest("invalid_password", "新密码长度必须在 8 到 128 个字符之间")
                }
                if (request.newPassword == request.currentPassword) {
                    throw badRequest("password_unchanged", "新密码不能与当前密码相同")
                }
                if (!app.adminUserRepository.updatePassword(session.username, PasswordHasher.hash(request.newPassword))) {
                    throw notFound("admin_not_found", "管理员账号不存在")
                }
                app.sessions.removeAllForUsername(session.username)
            }
            call.clearAdminCookies(app)
            call.respond(HttpStatusCode.NoContent)
        }

        get("/web-search-settings") {
            call.requireAdmin(app)
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(webSearchSettingsResponse(app.webSearchSettingsRepository.load(), app.config.webSearch))
        }

        put("/web-search-settings") {
            call.requireAdmin(app)
            val request = call.receive<WebSearchSettingsRequest>()
            val stored = app.webSearchSettingsRepository.load()
            val provider = request.provider.trim().lowercase()
            // 切换后端时不能沿用旧后端的密钥，否则会把旧密钥发给新供应商。
            val sameProvider = stored != null && stored.provider.equals(provider, ignoreCase = true)
            val record = WebSearchSettingsRecord(
                enabled = request.enabled,
                provider = provider,
                apiKey = when {
                    request.clearApiKey -> null
                    !request.apiKey.isNullOrBlank() -> request.apiKey.trim()
                    sameProvider -> stored?.apiKey
                    else -> null
                },
                baseUrl = request.baseUrl?.trim()?.takeIf { it.isNotEmpty() },
                maxResults = request.maxResults,
                timeoutMs = request.timeoutMs,
                maxRounds = request.maxRounds,
                maxPageChars = request.maxPageChars,
                updatedAt = 0,
            )
            webSearchSettingsError(record.effective(app.config.webSearch))?.let {
                throw badRequest("invalid_web_search_settings", it)
            }
            // 留空且未勾选清除时保留原密文：无法解密的密钥也要等管理员明确替换或清除才丢弃。
            val preserveApiKey = !request.clearApiKey &&
                request.apiKey.isNullOrBlank() &&
                sameProvider &&
                stored?.apiKeyUnreadable == true
            app.webSearchSettingsRepository.save(record, preserveApiKey)
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(webSearchSettingsResponse(app.webSearchSettingsRepository.load(), app.config.webSearch))
        }

        get("/channel-egress-settings") {
            call.requireAdmin(app)
            app.channelProxyHostAllowlist.refresh()
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.channelProxyHostAllowlist.toResponse())
        }

        put("/channel-egress-settings") {
            call.requireAdmin(app)
            val request = call.receive<ChannelEgressSettingsRequest>()
            val hosts = try {
                ChannelProxyHosts.parse(request.hosts, "渠道出口代理白名单")
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_channel_egress_settings", cause.message ?: "渠道出口代理白名单无效")
            }
            try {
                app.channelProxyHostAllowlist.replace(hosts, request.expectedRevision)
            } catch (cause: ChannelEgressSettingsConflictException) {
                throw conflict(
                    "channel_egress_settings_conflict",
                    cause.message ?: "出口代理白名单已被其他管理员修改，请重新读取后再保存",
                )
            }
            call.markAdminAuditDetails(buildJsonObject { put("hosts", hosts.size) })
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.channelProxyHostAllowlist.toResponse())
        }

        post("/model-suggestions") {
            call.requireAdmin(app)
            val request = call.receive<ModelSuggestionRequest>()
            val models = request.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (models.size > MAX_MODEL_SUGGESTIONS) {
                throw badRequest("too_many_models", "一次最多匹配 $MAX_MODEL_SUGGESTIONS 个模型")
            }
            val snapshot = app.modelPriceReferenceService.catalogSnapshot()
            if (!snapshot.loaded) {
                call.respond(
                    ModelSuggestionsResponse(
                        loaded = false,
                        error = snapshot.error,
                        data = emptyList(),
                    ),
                )
            } else {
                call.respond(
                    ModelSuggestionsResponse(
                        loaded = true,
                        data = models.map { model ->
                            ModelSuggestionItem(
                                model = model,
                                candidates = app.modelPriceReferenceService.findCatalogMatches(model).map { it.toResponse() },
                            )
                        },
                    ),
                )
            }
        }

        get("/model-test-settings") {
            call.requireAdmin(app)
            call.respond(app.modelTestSettingsRepository.load().toResponse())
        }

        put("/model-test-settings") {
            call.requireAdmin(app)
            val request = call.receive<ModelTestSettingsRequest>()
            val prompt = request.defaultPrompt.trim()
            if (prompt.isEmpty() || prompt.length > MODEL_TEST_PROMPT_MAX) {
                throw badRequest("invalid_model_test_settings", "默认提示词长度必须在 1..$MODEL_TEST_PROMPT_MAX 之间")
            }
            app.modelTestSettingsRepository.save(prompt)
            call.respond(app.modelTestSettingsRepository.load().toResponse())
        }

        get("/channels") {
            call.requireAdmin(app)
            val oauthByChannel = app.oauthAccountDirectory.listByChannel()
            call.respond(app.channelRepository.list().map { channel ->
                channel.toResponse(oauthByChannel[channel.id].orEmpty())
            })
        }

        get("/quota-providers") {
            call.requireAdmin(app)
            call.respond(app.channelQuotaProviderRegistry.providerInfos.map {
                QuotaProviderResponse(it.id, it.displayName, it.apiVersion)
            })
        }

        post("/channels/{id}/quota") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            val channel = app.channelRepository.find(id) ?: throw notFound("channel_not_found", "渠道不存在")
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.channelQuotaService.query(channel))
        }

        post("/channels/{id}/keys/{keyId}/quota") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            val keyId = call.requiredParam("keyId", "缺少密钥 id")
            val channel = app.channelRepository.find(id) ?: throw notFound("channel_not_found", "渠道不存在")
            if (channel.keys.none { it.id == keyId }) throw notFound("channel_key_not_found", "该渠道下的密钥不存在")
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.channelQuotaService.query(channel, keyId))
        }

        put("/channels/{id}/keys/{keyId}/quota-settings") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            val keyId = call.requiredParam("keyId", "缺少密钥 id")
            val settings = call.receive<ChannelQuotaSettingsRequest>()
            validateQuotaSettings(settings)
            val credential = settings.credential?.trim()?.takeIf { it.isNotEmpty() }?.let(app.credentialCipher::encrypt)
            val updated = app.channelRepository.updateKeyQuota(id, keyId, settings.toSettings(), credential, settings.clearCredential)
                ?: throw notFound("channel_key_not_found", "渠道或该渠道下的密钥不存在")
            call.respond(updated.toResponse())
        }

        put("/channels/{id}/quota-settings") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            val settings = call.receive<ChannelQuotaSettingsRequest>()
            validateQuotaSettings(settings)
            val credential = settings.credential?.trim()?.takeIf { it.isNotEmpty() }?.let(app.credentialCipher::encrypt)
            val updated = app.channelRepository.updateQuota(id, settings.toSettings(), credential, settings.clearCredential)
                ?: throw notFound("channel_not_found", "渠道不存在")
            call.respond(updated.toResponse())
        }

        get("/system-prompt-settings") {
            call.requireAdmin(app)
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.systemPromptSettingsRepository.load())
        }

        put("/system-prompt-settings") {
            call.requireAdmin(app)
            val request = call.receive<SystemPromptSettingsRecord>()
            systemPromptSettingsError(request)?.let { throw badRequest("invalid_system_prompt_settings", it) }
            val channelIds = app.channelRepository.listNames().keys
            if (request.rules.any { rule -> rule.channelIds.any { it !in channelIds } }) {
                throw badRequest("invalid_system_prompt_settings", "规则包含已删除或不存在的渠道，请重新选择")
            }
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.systemPromptSettingsRepository.save(request))
        }

        get("/upstream-request-settings") {
            call.requireAdmin(app)
            call.respond(
                app.upstreamRequestSettingsRepository.load().toResponse(app.upstreamHeaderCatalogService.snapshot()),
            )
        }

        put("/upstream-request-settings") {
            call.requireAdmin(app)
            val request = call.receive<UpstreamRequestSettingsRequest>()
            validateUpstreamRequestOverrides(request.overrides)
            call.respond(
                app.upstreamRequestSettingsRepository.save(request.overrides)
                    .toResponse(app.upstreamHeaderCatalogService.snapshot()),
            )
        }

        post("/upstream-request-settings/header-catalog/refresh") {
            call.requireAdmin(app)
            val catalog = app.upstreamHeaderCatalogService.refreshNow()
            call.respond(app.upstreamRequestSettingsRepository.load().toResponse(catalog))
        }

        put("/upstream-request-settings/header-profiles/{profileId}/pin") {
            call.requireAdmin(app)
            val profileId = call.requiredParam("profileId", "缺少请求头预设 id")
            val request = call.receive<HeaderProfilePinRequest>()
            val version = request.version.trim()
            if (version.isEmpty()) throw badRequest("invalid_header_profile", "预设版本不能为空")
            val catalog = try {
                app.upstreamHeaderCatalogService.pin(profileId, version)
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_header_profile", cause.message ?: "请求头预设版本无效")
            }
            call.respond(app.upstreamRequestSettingsRepository.load().toResponse(catalog))
        }

        delete("/upstream-request-settings/header-profiles/{profileId}/pin") {
            call.requireAdmin(app)
            val profileId = call.requiredParam("profileId", "缺少请求头预设 id")
            val catalog = try {
                app.upstreamHeaderCatalogService.unpin(profileId)
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_header_profile", cause.message ?: "请求头预设无效")
            }
            call.respond(app.upstreamRequestSettingsRepository.load().toResponse(catalog))
        }

        get("/key-auto-disable-settings") {
            call.requireAdmin(app)
            call.respond(app.keyAutoDisableRepository.loadSettings().toResponse())
        }

        put("/key-auto-disable-settings") {
            call.requireAdmin(app)
            val request = call.receive<KeyAutoDisableSettingsRequest>()
            val policy = try {
                when {
                    // 构造允许合并上限，单份策略上限在保存前显式校验，超限回到 400 而不是 500。
                    request.rules != null -> KeyDisablePolicy(request.enabled, request.rules).requireSavable()
                    request.authFailureThreshold != null && request.failureThreshold != null &&
                        request.failureWindowMinutes != null -> KeyAutoDisablePolicy(
                        request.enabled, request.authFailureThreshold, request.failureThreshold, request.failureWindowMinutes,
                    ).toKeyDisablePolicy().requireSavable()
                    else -> throw IllegalArgumentException("必须提供 rules 或完整的旧版阈值")
                }
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_key_auto_disable_settings", cause.message ?: "自动禁用规则无效")
            }
            val requestId = call.response.headers["X-Request-Id"]
            val change = app.keyAutoDisableRepository.saveSettings(
                policy,
                KeyAutoDisableSettingsAuditContext(
                    actor = call.adminAuditActor()?.take(100),
                    requestId = requestId ?: call.request.headers["X-Request-Id"].orEmpty(),
                    sourceIp = call.request.origin.remoteAddress.take(100),
                ),
            )
            call.markAdminAuditHandled()
            call.respond(change.after.toResponse())
        }

        get("/channels/{id}/key-disable-policy") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            if (app.channelRepository.find(id) == null) throw notFound("channel_not_found", "渠道不存在")
            val override = app.keyAutoDisableRepository.loadChannelOverride(id)
            val effective = app.keyAutoDisableRepository.resolvePolicy(id)
            call.respond(
                ChannelKeyDisablePolicyResponse(
                    channelId = id,
                    mode = ChannelKeyDisableMode.of(override).value,
                    override = override,
                    globalPolicy = app.keyAutoDisableRepository.loadSettings().policy,
                    effective = effective.policy,
                ),
            )
        }

        put("/channels/{id}/key-disable-policy") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            if (app.channelRepository.find(id) == null) throw notFound("channel_not_found", "渠道不存在")
            val request = call.receive<ChannelKeyDisablePolicyRequest>()
            val change = try {
                app.keyAutoDisableRepository.saveChannelPolicy(
                    id,
                    request.override,
                    KeyAutoDisableSettingsAuditContext(
                        actor = call.adminAuditActor()?.take(100),
                        requestId = call.response.headers["X-Request-Id"]
                            ?: call.request.headers["X-Request-Id"].orEmpty(),
                        sourceIp = call.request.origin.remoteAddress.take(100),
                    ),
                )
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_key_disable_policy", cause.message ?: "渠道自动禁用规则无效")
            }
            call.markAdminAuditHandled()
            call.respond(
                ChannelKeyDisablePolicyResponse(
                    channelId = id,
                    mode = ChannelKeyDisableMode.of(change.override).value,
                    override = change.override,
                    globalPolicy = app.keyAutoDisableRepository.loadSettings().policy,
                    effective = change.after.policy,
                ),
            )
        }

        get("/channels/{id}/models") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            val channel = app.channelRepository.find(id)?.let { channelWithCredentials(app, it) }
                ?: throw notFound("channel_not_found", "渠道不存在")
            val credential = resolveChannelCredential(channel, call.request.queryParameters["keyId"])
            val mappingByUpstream = channel.modelMappings.associateBy { it.upstreamModel }
            val models = withUpstreamClient(app, channelEgressProxy(app, channel, credential)) { egressClient ->
                fetchUpstreamModels(
                    channel, credential, app.oauthTokenService, egressClient, authorizedOnly = false,
                    globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                    headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                )
            }
                .map {
                    val mapping = mappingByUpstream[it.id]
                    ChannelModelResponse(
                        id = it.id,
                        name = it.name,
                        ownedBy = it.ownedBy,
                        authorized = credential.supports(it.id),
                        canonicalModelId = mapping?.canonicalModelId,
                        mappingSource = mapping?.mappingSource,
                    )
                }
            call.respond(ChannelModelsResponse(data = models))
        }

        post("/channels/model-discovery") {
            call.requireAdmin(app)
            val request = call.receive<ChannelModelDiscoveryRequest>()
            if (!request.keyId.isNullOrBlank() && !request.credential.isNullOrBlank()) {
                throw badRequest("invalid_channel", "keyId 与 credential 不能同时提交")
            }
            val baseUrl = request.baseUrl.trim()
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                throw badRequest("invalid_channel", "渠道地址必须以 http:// 或 https:// 开头")
            }
            val saved = request.channelId
                ?.takeIf { it.isNotBlank() }
                ?.let { channelId ->
                    app.channelRepository.find(channelId)?.let { channelWithCredentials(app, it) }
                        ?: throw notFound("channel_not_found", "渠道不存在")
                }
            val savedCredential = saved?.let { channel ->
                request.keyId?.takeIf { it.isNotBlank() }?.let { keyId ->
                    (channel.keys + channel.oauthAccounts).firstOrNull { it.id == keyId }?.also { credential ->
                        if (!credential.isRoutable()) throw credentialUnavailable(credential)
                    }
                        ?: throw notFound("channel_key_not_found", "渠道密钥或订阅账号不存在")
                } ?: (channel.keys + channel.oauthAccounts).filter { it.isRoutable() }
                    .minWithOrNull(compareBy({ it.priority }, { it.name }, { it.id }))
            }
            val authType = request.authType ?: saved?.authType ?: "bearer"
            if (authType !in SUPPORTED_UPSTREAM_AUTH_TYPES) {
                throw badRequest("invalid_channel", "上游鉴权方式必须是 bearer、anthropic 或 google")
            }
            validateProtocolAuthTypes(request.protocolAuthTypes)
            request.requestOverrides?.let(::validateUpstreamRequestOverrides)
            val credential = request.credential
                ?.takeIf { it.isNotBlank() }
                ?: saved?.let { channel ->
                    if (baseUrl.trimEnd('/') != channel.baseUrl.trimEnd('/')) {
                        throw badRequest("invalid_channel", "基础地址已变更，请重新输入上游凭据")
                    }
                    val target = savedCredential ?: throw badRequest("invalid_channel", "渠道没有可用上游凭据")
                    resolveSavedCredential(app.oauthTokenService, target)
                }
                ?: throw badRequest("invalid_channel", "发现上游模型需要提供凭据")
            val authorizationCredential = savedCredential.takeIf { request.credential.isNullOrBlank() }
            val authorized = authorizationCredential?.models?.toSet().orEmpty()
            val mappingByUpstream = saved?.modelMappings?.associateBy { it.upstreamModel }.orEmpty()
            val discoveryProtocols = request.protocols?.takeIf { it.isNotEmpty() }?.let(::parseProtocols)
                ?: saved?.protocols.orEmpty()
            val protocolAuthTypes = request.protocolAuthTypes ?: saved?.protocolAuthTypes.orEmpty()
            val discoveryProtocol = modelListProtocol(discoveryProtocols, authType, protocolAuthTypes)
            val discoveryAuthType = effectiveAuthType(authType, protocolAuthTypes, discoveryProtocol)
            if (request.clearEgressProxy && request.egressProxy != null) {
                throw badRequest("invalid_channel_proxy", "不能同时指定和清除出口代理")
            }
            val egressProxy = request.egressProxy?.let {
                val proxy = normalizeChannelProxies(app, listOf(it), saved?.egressProxies.orEmpty()).single()
                parseChannelProxy(app, proxy)
            } ?: if (!request.clearEgressProxy && saved != null && savedCredential != null) {
                channelEgressProxy(app, saved, savedCredential)
            } else null
            val models = withUpstreamClient(app, egressProxy) { egressClient ->
                fetchUpstreamModels(
                    baseUrl, credential, egressClient, discoveryAuthType,
                    protocol = discoveryProtocol,
                    globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                    channelOverrides = request.requestOverrides ?: saved?.requestOverrides ?: UpstreamRequestOverrides(),
                    headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                )
            }
                .map {
                    val mapping = mappingByUpstream[it.id]
                    ChannelModelResponse(
                        id = it.id,
                        name = it.name,
                        ownedBy = it.ownedBy,
                        authorized = (authorizationCredential?.isOAuth == true && authorizationCredential.models.isEmpty()) || it.id in authorized,
                        canonicalModelId = mapping?.canonicalModelId,
                        mappingSource = mapping?.mappingSource,
                    )
                }
            call.respond(ChannelModelsResponse(data = models))
        }

        post("/channels/{id}/probe-protocols") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            val channel = app.channelRepository.find(id)?.let { channelWithCredentials(app, it) }
                ?: throw notFound("channel_not_found", "渠道不存在")
            val request = call.receive<ProtocolProbeRequest>()
            val credential = resolveChannelCredential(channel, request.keyId)
            val globalOverrides = app.upstreamRequestSettingsRepository.load().overrides
            val headerProfiles = app.upstreamHeaderCatalogService.profiles()
            val model = request.model?.takeIf { it.isNotBlank() }?.trim() ?: if (channel.isProviderChannel) {
                channel.models.firstOrNull { credential.supports(it) }
                    ?: throw badRequest("model_not_authorized", "系统端点渠道或账号没有可探测的 active 模型")
            } else run {
                val models = withUpstreamClient(app, channelEgressProxy(app, channel, credential)) { egressClient ->
                    fetchUpstreamModels(
                        channel, credential, app.oauthTokenService, egressClient,
                        globalOverrides = globalOverrides,
                        headerProfiles = headerProfiles,
                    )
                }
                models.firstOrNull { !channel.isProviderChannel || (it.id in channel.models && credential.supports(it.id)) }?.id ?: throw GatewayError(
                    HttpStatusCode.BadGateway,
                    "no_upstream_models",
                    "上游没有返回模型，无法探测协议",
                    "api_error",
                )
            }
            if (channel.isProviderChannel && (model !in channel.models || !credential.supports(model))) {
                throw badRequest("model_not_authorized", "系统端点渠道或账号未授权该 active 模型")
            }
            val results = withUpstreamClient(app, channelEgressProxy(app, channel, credential)) { egressClient ->
                probeUpstreamProtocols(
                    channel, credential, model, app.oauthTokenService, egressClient,
                    globalOverrides = globalOverrides,
                    headerProfiles = headerProfiles,
                )
            }
            call.respond(
                ProtocolProbeResponse(
                    model = model,
                    keyId = credential.id,
                    keyName = credential.name,
                    results = results.map {
                        ProtocolProbeResultResponse(
                            protocol = it.protocol.value,
                            supported = it.supported,
                            statusCode = it.statusCode,
                            message = it.message,
                        )
                    },
                ),
            )
        }

        post("/channels/{id}/model-test") {
            call.requireAdmin(app)
            val channelId = call.requiredParam("id", "缺少渠道 id")
            val channel = app.channelRepository.find(channelId)?.let { channelWithCredentials(app, it) }
                ?: throw notFound("channel_not_found", "渠道不存在")
            val request = call.receive<ChannelModelTestRequest>()
            val model = request.model.trim()
            if (model.isEmpty() || model.length > 200) {
                throw badRequest("invalid_model_test", "模型名长度必须在 1..200 之间")
            }
            if (model !in channel.models) {
                throw badRequest("model_not_authorized", "渠道「${channel.name}」尚未授权模型「$model」")
            }
            val credential = resolveChannelCredentialForModel(channel, model, request.keyId)
            val protocol = GatewayProtocol.fromValue(request.protocol.trim())
                ?: throw badRequest("invalid_model_test_protocol", "测试协议无效")
            if (protocol !in channel.protocols) {
                throw badRequest("model_test_protocol_unsupported", "渠道未启用协议 ${protocol.value}")
            }
            val settings = app.modelTestSettingsRepository.load()
            val prompt = request.prompt?.trim()?.takeIf { it.isNotEmpty() } ?: settings.defaultPrompt
            if (prompt.length > MODEL_TEST_PROMPT_MAX) {
                throw badRequest("invalid_model_test_prompt", "测试提示词不能超过 $MODEL_TEST_PROMPT_MAX 个字符")
            }
            val result = withUpstreamClient(app, channelEgressProxy(app, channel, credential)) { egressClient ->
                testChannelModelConnectivity(
                    channel = channel,
                    credentialRef = credential,
                    model = model,
                    protocol = protocol,
                    prompt = prompt,
                    credentials = app.oauthTokenService,
                    httpClient = egressClient,
                    globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                    headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                    systemPrompt = app.systemPromptSettingsRepository.load().replacementFor(channel.id, protocol),
                )
            }
            call.respond(result.toResponse(model, protocol, credential.id, credential.name, prompt))
        }

        get("/iq-tests/benchmarks") {
            call.requireAdmin(app)
            call.respond(IqBenchmark.entries.map { it.toDefinitionResponse(app.config.iqTestTimeoutMs) })
        }

        get("/iq-tests/judges") {
            call.requireAdmin(app)
            call.respond(
                IqJudgesResponse(
                    judges = app.iqJudgeRegistry.judgeInfos.map { it.toResponse() },
                    failures = app.iqJudgeRegistry.loadFailures.map { it.toResponse() },
                    defaultJudgeId = app.effectiveIqDefaultJudge(),
                ),
            )
        }

        get("/iq-tests/questions") {
            call.requireAdmin(app)
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 200
            val offset = call.request.queryParameters["offset"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.iqQuestionRepository.list(limit, offset).map { it.toResponse() })
        }

        post("/iq-tests/questions") {
            call.requireAdmin(app)
            val question = app.iqQuestionRepository.create(call.receive<IqQuestionRequest>().validated())
            call.markAdminAuditDetails(buildJsonObject { put("questionId", question.id); put("title", question.title) })
            call.respond(HttpStatusCode.Created, question.toResponse())
        }

        put("/iq-tests/questions/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少题目 id").toLongOrNull()
                ?: throw badRequest("invalid_iq_question", "题目 id 无效")
            val question = app.iqQuestionRepository.update(id, call.receive<IqQuestionRequest>().validated())
                ?: throw notFound("iq_question_not_found", "题目不存在")
            call.markAdminAuditDetails(buildJsonObject { put("questionId", id); put("title", question.title) })
            call.respond(question.toResponse())
        }

        delete("/iq-tests/questions/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少题目 id").toLongOrNull()
                ?: throw badRequest("invalid_iq_question", "题目 id 无效")
            if (!app.iqQuestionRepository.delete(id)) throw notFound("iq_question_not_found", "题目不存在")
            call.markAdminAuditDetails(buildJsonObject { put("questionId", id) })
            call.respond(HttpStatusCode.NoContent)
        }

        get("/iq-tests/targets") {
            call.requireAdmin(app)
            call.respond(app.modelTestTargets())
        }

        get("/model-tests/targets") {
            call.requireAdmin(app)
            call.respond(app.modelTestTargets())
        }

        get("/model-tests/fingerprint") {
            call.requireAdmin(app)
            val limit = call.queryInt("limit", default = 20, min = 1, max = 100)
            call.respond(
                app.fingerprintTestRunRepository.list(limit)
                    .map { it.toResponse(includeDetail = false) },
            )
        }

        get("/model-tests/fingerprint/info") {
            call.requireAdmin(app)
            val detector = app.fingerprintDetector
                ?: throw serviceUnavailable(
                    "fingerprint_detector_unavailable",
                    "指纹检测参考库未加载，请检查服务启动日志",
                )
            call.respond(
                FingerprintDetectorInfoResponse(
                    modelCount = detector.modelCount,
                    bankBuiltAt = detector.bankBuiltAt,
                    detectorSha256 = detector.detectorSha256,
                ),
            )
        }

        get("/model-tests/fingerprint/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少检测记录 id").toLongOrNull()
                ?: throw badRequest("invalid_fingerprint_test", "检测记录 id 无效")
            val record = app.fingerprintTestRunRepository.find(id)
                ?: throw notFound("fingerprint_test_not_found", "检测记录不存在")
            call.respond(record.toResponse(includeDetail = true))
        }

        get("/model-tests/fingerprint/jobs/{jobId}") {
            call.requireAdmin(app)
            val job = app.fingerprintTestJobRepository.find(call.requiredParam("jobId", "缺少检测任务 id"))
                ?: throw notFound("fingerprint_test_job_not_found", "指纹检测任务不存在")
            call.respond(job.toResponse())
        }

        post("/model-tests/fingerprint") {
            call.requireAdmin(app)
            val request = call.receive<FingerprintRunRequest>().let {
                it.copy(
                    channelId = it.channelId.trim(),
                    model = it.model.trim(),
                    keyId = it.keyId?.trim()?.takeIf(String::isNotEmpty),
                    protocol = it.protocol?.trim()?.takeIf(String::isNotEmpty),
                    jobId = it.jobId?.trim(),
                )
            }
            val jobId = request.jobId ?: java.util.UUID.randomUUID().toString()
            if (!jobId.matches(Regex("[A-Za-z0-9_-]{16,64}"))) {
                throw badRequest("invalid_fingerprint_job_id", "检测任务 id 必须为 16..64 位字母、数字、下划线或连字符")
            }
            val requestJson = GatewayApplication.gatewayJson.encodeToString(request.copy(jobId = null))
            app.fingerprintTestJobRepository.find(jobId)?.let { existing ->
                if (existing.requestJson != requestJson) {
                    throw conflict("fingerprint_job_conflict", "该任务 id 已用于其他检测请求")
                }
                call.respond(HttpStatusCode.Accepted, existing.toResponse())
                return@post
            }
            if (app.fingerprintDetector == null) {
                throw serviceUnavailable("fingerprint_detector_unavailable", "指纹检测参考库未加载，请检查服务启动日志")
            }
            val channelId = request.channelId.trim()
            if (channelId.isEmpty()) throw badRequest("invalid_fingerprint_test", "缺少渠道 id")
            val channel = app.channelRepository.find(channelId)?.let { channelWithCredentials(app, it) }
                ?: throw notFound("channel_not_found", "渠道不存在")
            val model = request.model.trim()
            if (model.isEmpty() || model.length > 200) {
                throw badRequest("invalid_fingerprint_test", "模型名长度必须在 1..200 之间")
            }
            if (model !in channel.models) {
                throw badRequest("model_not_authorized", "渠道「${channel.name}」尚未授权模型「$model」")
            }
            val credential = resolveChannelCredentialForModel(channel, model, request.keyId)
            val protocol = request.protocol?.trim()?.takeIf { it.isNotEmpty() }?.let {
                GatewayProtocol.fromValue(it) ?: throw badRequest("invalid_fingerprint_test_protocol", "检测协议无效")
            } ?: preferredProbeProtocol(channel)
            if (protocol !in channel.protocols) {
                throw badRequest("fingerprint_test_protocol_unsupported", "渠道未启用协议 ${protocol.value}")
            }
            withContext(NonCancellable) {
                if (app.fingerprintTestJobRepository.create(jobId, requestJson)) {
                    app.launchBackground { executeFingerprintTestJob(app, jobId, channel, credential, model, protocol) }
                }
            }
            val job = app.fingerprintTestJobRepository.find(jobId) ?: error("指纹检测任务写入后无法读取")
            if (job.requestJson != requestJson) {
                throw conflict("fingerprint_job_conflict", "该任务 id 已用于其他检测请求")
            }
            call.markAdminAuditDetails(
                buildJsonObject {
                    put("jobId", jobId)
                    put("channelId", channel.id)
                    put("model", model)
                    put("keyId", credential.id)
                    put("protocol", protocol.value)
                },
            )
            call.respond(HttpStatusCode.Accepted, job.toResponse())
        }

        get("/iq-tests") {
            call.requireAdmin(app)
            val limit = call.queryInt("limit", default = 50, min = 1, max = 200)
            call.respond(
                app.iqTestRunRepository.list(limit)
                    .map { it.toResponse(includeDetail = false) },
            )
        }

        get("/iq-tests/jobs/{jobId}") {
            call.requireAdmin(app)
            val jobId = call.requiredParam("jobId", "缺少检测任务 id")
            val job = app.iqTestJobs.find(jobId)
                ?: throw notFound("iq_test_job_not_found", "检测任务不存在或已过期")
            call.respond(job.toResponse())
        }

        get("/iq-tests/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少检测记录 id").toLongOrNull()
                ?: throw badRequest("invalid_iq_test", "检测记录 id 无效")
            val record = app.iqTestRunRepository.find(id)
                ?: throw notFound("iq_test_not_found", "检测记录不存在")
            call.respond(record.toResponse(includeDetail = true))
        }

        post("/iq-tests") {
            call.requireAdmin(app)
            val request = call.receive<IqTestRunRequest>()
            val spec = iqTestJobSpec(app, request, persisted = null)
            val jobId = app.iqTestJobs.newJobId()
            app.iqTestJobs.create(persistedIqTestJob(jobId, spec))
            call.markAdminAuditDetails(
                buildJsonObject {
                    put("channelId", spec.channel.id)
                    put("model", spec.model)
                    put("benchmark", spec.benchmark.value)
                    put("keyId", spec.credential.id)
                    put("protocol", spec.protocol.value)
                    put("judgeId", spec.judge?.id ?: "none")
                    put("jobId", jobId)
                },
            )
            // 长检测放到后台任务，管理台请求立即返回，避免边缘代理在 100 秒处截断。
            call.respond(HttpStatusCode.Accepted, IqTestJobResponse(jobId, IqTestJobStatus.RUNNING.value))
            app.launchBackground { executeIqTestJob(app, jobId, spec) }
        }

        put("/iq-tests/{id}/manual-verdict") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少检测记录 id").toLongOrNull()
                ?: throw badRequest("invalid_iq_test", "检测记录 id 无效")
            val request = call.receive<IqTestManualVerdictRequest>()
            val verdict = request.verdict.trim().lowercase()
            if (verdict != IqVerdict.PASSED.value && verdict != IqVerdict.INCORRECT.value) {
                throw badRequest("invalid_iq_manual_verdict", "人工判定必须是 passed 或 incorrect")
            }
            val score = request.score
            if (score != null && score !in 1..5) {
                throw badRequest("invalid_iq_manual_score", "人工评分必须在 1..5 之间")
            }
            val note = request.note?.trim()?.takeIf { it.isNotEmpty() }
            if (note != null && note.length > 500) {
                throw badRequest("invalid_iq_manual_note", "人工备注不能超过 500 个字符")
            }
            val existing = app.iqTestRunRepository.find(id)
                ?: throw notFound("iq_test_not_found", "检测记录不存在")
            if (existing.benchmark != IqBenchmark.PELICAN.value) {
                throw badRequest("iq_manual_verdict_unsupported", "只有鹈鹕骑行支持人工判定")
            }
            if (extractHtmlDocument(existing.responseText) == null) {
                throw badRequest("iq_manual_verdict_no_html", "该记录没有可人工判定的 HTML 作品")
            }
            val updated = app.iqTestRunRepository.updateManualVerdict(id, verdict, score, note)
                ?: throw notFound("iq_test_not_found", "检测记录不存在")
            call.markAdminAuditDetails(
                buildJsonObject {
                    put("id", id)
                    put("verdict", verdict)
                    score?.let { put("score", it) }
                },
            )
            call.respond(updated.toResponse(includeDetail = true))
        }

        post("/channels") {
            call.requireAdmin(app)
            val request = call.receive<ChannelRequest>()
            validateChannel(request, credentialRequired = false)
            validateChannelProxyHosts(app, request)
            val protocols = parseProtocols(request.protocols ?: GatewayProtocol.default.map { it.value })
            if (app.channelRepository.findByName(request.name) != null) {
                throw conflict("channel_name_exists", "渠道名称已存在")
            }
            val modelMappings = normalizeModelMappings(request).orEmpty()
            val keys = normalizeNewKeys(app, request, modelMappings)
            val record = app.channelRepository.create(
                name = request.name,
                baseUrl = request.baseUrl,
                keys = keys,
                authType = request.authType ?: "bearer",
                protocols = protocols,
                protocolAuthTypes = request.protocolAuthTypes ?: emptyMap(),
                enabled = request.enabled,
                modelMappings = modelMappings,
                priority = request.priority ?: 1,
                requestOverrides = request.requestOverrides ?: UpstreamRequestOverrides(),
                quota = request.quota?.toSettings() ?: ChannelQuotaSettings(),
                quotaCredential = request.quota?.credential?.trim()?.takeIf { it.isNotEmpty() }?.let(app.credentialCipher::encrypt),
                egressProxies = normalizeChannelProxies(app, request.egressProxies.orEmpty()),
            )
            call.respond(HttpStatusCode.Created, record.toResponse())
        }

        put("/channels/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            val request = call.receive<ChannelRequest>()
            validateChannel(request, credentialRequired = false)
            validateChannelProxyHosts(app, request)
            val protocols = request.protocols?.let(::parseProtocols)
            val updated = channelUpdateMutex.withLock {
                val existing = app.channelRepository.find(id)
                    ?: throw notFound("channel_not_found", "渠道不存在")
                if (existing.isProviderChannel) {
                    throw badRequest("provider_channel_readonly", "系统置备的订阅端点渠道不可编辑")
                }
                val sameName = app.channelRepository.findByName(request.name)
                if (sameName != null && sameName.id != id) throw conflict("channel_name_exists", "渠道名称已存在")
                val encrypted = request.credential?.takeIf { it.isNotBlank() }?.let(app.credentialCipher::encrypt)
                val requestedMappings = normalizeModelMappings(request)
                val modelMappings =
                    if (request.modelMappings == null && request.models != null && requestedMappings != null) {
                        val existingByUpstream = existing.modelMappings.associateBy { it.upstreamModel }
                        requestedMappings.map { existingByUpstream[it.upstreamModel] ?: it }
                    } else {
                        requestedMappings
                    }
                val keys = normalizeUpdatedKeys(app, existing, request, modelMappings, encrypted)
                withContext(NonCancellable) {
                    val updated = app.channelRepository.update(
                        id = existing.id,
                        name = request.name,
                        baseUrl = request.baseUrl,
                        keys = keys,
                        authType = request.authType,
                        protocols = protocols,
                        protocolAuthTypes = request.protocolAuthTypes,
                        enabled = request.enabled,
                        modelMappings = modelMappings,
                        priority = request.priority,
                        requestOverrides = request.requestOverrides,
                        quota = request.quota?.toSettings(),
                        quotaCredential = request.quota?.credential?.trim()?.takeIf { it.isNotEmpty() }?.let(app.credentialCipher::encrypt),
                        clearQuotaCredential = request.quota?.clearCredential == true,
                        egressProxies = request.egressProxies?.let { normalizeChannelProxies(app, it, existing.egressProxies) },
                    ) ?: throw notFound("channel_not_found", "渠道不存在")
                    updated.keys.filter { key ->
                        existing.keys.firstOrNull { it.id == key.id }?.stateVersion != key.stateVersion
                    }.forEach { app.candidateCooldown.clearKey(updated.id, it.id) }
                    val previousById = existing.keys.associateBy { it.id }
                    updated.keys.forEach { key ->
                        if (previousById[key.id]?.rateLimit != key.rateLimit) {
                            app.channelKeyRateLimiter.updatePolicy(updated.id, key.id, key.rateLimit)
                        }
                    }
                    (existing.keys.map { it.id }.toSet() - updated.keys.map { it.id }.toSet()).forEach { keyId ->
                        app.channelKeyRateLimiter.clearKey(updated.id, keyId)
                    }
                    updated
                }
            }
            call.respond(updated.toResponse())
        }

        post("/channels/{id}/cooldown/clear") {
            call.requireAdmin(app)
            val channel = app.channelRepository.find(call.requiredParam("id", "缺少渠道 id"))
                ?: throw notFound("channel_not_found", "渠道不存在")
            val request = call.receive<ClearCooldownRequest>()
            val baselineSeq = app.cooldownStateWriter.currentSeq()
            val cleared = when (request.scope) {
                "channel" -> app.candidateCooldown.clearChannel(channel.id)
                "key" -> {
                    val keyId = request.keyId?.trim().orEmpty()
                    if (keyId.isEmpty()) throw badRequest("missing_key_id", "解除密钥冷却需要 keyId")
                    if (channel.keys.none { it.id == keyId }) throw notFound("channel_key_not_found", "渠道密钥不存在")
                    app.candidateCooldown.clearKey(channel.id, keyId)
                }
                "candidate" -> {
                    val keyId = request.keyId?.trim().orEmpty()
                    val upstreamModel = request.upstreamModel?.trim().orEmpty()
                    if (keyId.isEmpty() || upstreamModel.isEmpty()) {
                        throw badRequest("missing_cooldown_target", "解除候选冷却需要 keyId 和 upstreamModel")
                    }
                    if (channel.keys.none { it.id == keyId }) throw notFound("channel_key_not_found", "渠道密钥不存在")
                    app.candidateCooldown.clearCandidate(channel.id, keyId, upstreamModel)
                }
                else -> throw badRequest("invalid_cooldown_scope", "scope 仅支持 channel、key、candidate")
            }
            if (!app.cooldownStateWriter.deleteNow(cleared.toSet(), baselineSeq, 5_000)) {
                throw GatewayError(
                    HttpStatusCode.ServiceUnavailable,
                    "cooldown_persist_failed",
                    "冷却状态持久化失败，请重试",
                    "api_error",
                )
            }
            app.candidateCooldown.confirmDeletions(cleared)
            call.markAdminAuditDetails(buildJsonObject {
                put("channelId", channel.id)
                put("scope", request.scope)
                request.keyId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("keyId", it) }
                request.upstreamModel?.trim()?.takeIf { it.isNotEmpty() }?.let { put("upstreamModel", it) }
            })
            call.respond(HttpStatusCode.NoContent)
        }

        delete("/channels/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少渠道 id")
            channelUpdateMutex.withLock {
                val channel = app.channelRepository.find(id) ?: throw notFound("channel_not_found", "渠道不存在")
                if (channel.isProviderChannel) {
                    throw badRequest("provider_channel_readonly", "系统置备的订阅端点渠道不可删除")
                }
                withContext(NonCancellable) {
                    if (!app.channelRepository.delete(id)) throw notFound("channel_not_found", "渠道不存在")
                    channel.keys.forEach { app.channelKeyRateLimiter.clearKey(channel.id, it.id) }
                }
            }
            call.respond(HttpStatusCode.NoContent)
        }

        get("/oauth-providers") {
            call.requireAdmin(app)
            val configured = app.oauthTokenProviders.available()
            val providerChannels = app.channelRepository.list()
                .filter { it.isProviderChannel && it.provider != null }
                .associateBy { it.provider!! }
            call.respond(
                OAuthProvider.entries.map { provider ->
                    val endpoint = ProviderEndpoints.of(provider)
                    OAuthProviderResponse(
                        id = provider.value,
                        label = OAUTH_PROVIDER_LABELS[provider] ?: provider.value,
                        configured = if (provider == OAuthProvider.ANTIGRAVITY) app.antigravityAgyLogin != null else provider in configured,
                        managedChannel = endpoint.servable,
                        channelId = providerChannels[provider]?.id,
                        baseUrl = endpoint.baseUrl,
                        protocols = endpoint.protocols.map { it.value },
                    )
                },
            )
        }

        put("/oauth-providers/{provider}/enabled") {
            call.requireAdmin(app)
            val provider = OAuthProvider.fromValue(call.requiredParam("provider", "缺少 provider").trim().lowercase())
                ?: throw badRequest("invalid_oauth_provider", "provider 仅支持 chatgpt 或 antigravity")
            val request = call.receive<OAuthProviderEnabledRequest>()
            val updated = app.providerChannelProvisioner.setProviderEnabled(provider, request.enabled)
                ?: throw notFound("oauth_provider_not_provisioned", "该提供方尚未置备系统端点渠道")
            val oauthByChannel = app.oauthAccountDirectory.listByChannel()
            call.markAdminAuditDetails(buildJsonObject {
                put("provider", provider.value)
                put("channelId", updated.id)
                put("enabled", updated.enabled)
            })
            call.respond(updated.toResponse(oauthByChannel[updated.id].orEmpty()))
        }

        get("/oauth-providers/{provider}/model-mappings") {
            call.requireAdmin(app)
            val provider = OAuthProvider.fromValue(call.requiredParam("provider", "缺少 provider").trim().lowercase())
                ?: throw badRequest("invalid_oauth_provider", "provider 仅支持 chatgpt 或 antigravity")
            val shared = app.providerChannelProvisioner.modelMappings(provider)
            call.response.headers.append("Cache-Control", "no-store")
            // 网关全局省略 null；共享资源的三个 nullable 字段却是合同中的必有键。
            call.respond(encodeOAuthProviderModelMappings(shared))
        }

        put("/oauth-providers/{provider}/model-mappings") {
            call.requireAdmin(app)
            val provider = OAuthProvider.fromValue(call.requiredParam("provider", "缺少 provider").trim().lowercase())
                ?: throw badRequest("invalid_oauth_provider", "provider 仅支持 chatgpt 或 antigravity")
            val payload = call.receive<JsonObject>()
            val request = try {
                GatewayApplication.gatewayJson.decodeFromJsonElement<OAuthProviderModelMappingsUpdateRequest>(payload)
            } catch (cause: kotlinx.serialization.SerializationException) {
                throw badRequest("invalid_oauth_model_mapping", "共享模型映射请求格式无效")
            }
            payload["changes"]?.takeIf { it != JsonNull }?.jsonArray?.forEach { value ->
                val change = value.jsonObject
                val mode = change["mode"]?.jsonPrimitive?.content
                if (mode in setOf("auto", "upstream") && "canonicalModelId" in change) {
                    throw badRequest("invalid_oauth_model_mapping", "auto/upstream 模式不能指定 canonicalModelId")
                }
            }
            val updated = try {
                app.providerChannelProvisioner.updateModelMappings(
                    provider = provider,
                    changes = request.changes.map {
                        ProviderModelMappingChange(it.upstreamModel, it.mode, it.canonicalModelId)
                    },
                    expectedRevision = request.expectedRevision,
                )
            } catch (cause: ModelMappingRevisionChangedException) {
                throw conflict("model_mapping_revision_changed", cause.message ?: "共享模型映射已变化")
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_oauth_model_mapping", cause.message ?: "共享模型映射无效")
            }
            call.markAdminAuditDetails(buildJsonObject {
                put("provider", provider.value)
                put("changeCount", request.changes.size)
                put("revision", updated.revision)
            })
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(encodeOAuthProviderModelMappings(updated))
        }

        put("/oauth-providers/{provider}/models") {
            call.requireAdmin(app)
            val provider = OAuthProvider.fromValue(
                call.requiredParam("provider", "缺少 provider").trim().lowercase(),
            ) ?: throw badRequest("invalid_oauth_provider", "provider 仅支持 chatgpt 或 antigravity")
            val request = call.receive<OAuthProviderModelsRequest>()
            val models = request.models.map(String::trim).filter(String::isNotEmpty).distinct()
            val stored = try {
                app.providerChannelProvisioner.setProviderModels(provider, models)
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_oauth_models", cause.message ?: "模型目录无效")
            }
            if (!stored) throw badRequest("oauth_provider_not_servable", "该提供方的上游协议尚未实现: " + provider.value)
            call.markAdminAuditDetails(buildJsonObject {
                put("provider", provider.value)
                put("modelCount", models.size)
            })
            call.respond(HttpStatusCode.NoContent)
        }

        post("/oauth-accounts/{id}/models/refresh") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            // 必须加载账号自身的授权与目录：目录按账号隔离，不能用别的账号或共享渠道代替。
            val account = app.oauthAccountRepository.findDetailed(accountId)
                ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            val channelId = app.providerChannelProvisioner.ensure(account.provider)
                ?: throw badRequest(
                    "oauth_provider_not_servable",
                    "该提供方的上游协议尚未实现: " + account.provider.value,
                )
            val token = try {
                app.oauthTokenService.accessToken(account.id)
            } catch (cause: CancellationException) {
                // 请求被取消时不能伪装成凭据错误：取消要原样传播到调用链上。
                throw cause
            } catch (cause: Throwable) {
                throw GatewayError(
                    HttpStatusCode.BadGateway,
                    "oauth_credential_unavailable",
                    "读取账号凭据失败: " + (cause.message ?: cause::class.simpleName),
                    "upstream_error",
                    retryable = true,
                )
            } ?: throw badRequest("oauth_credential_unavailable", "账号还没有可用的 access token")
            val proxy = try {
                proxyAddress(account.proxyUrl, app.config.oauth.proxyAllowedHosts)
            } catch (cause: OAuthRefreshException) {
                throw badRequest("invalid_oauth_proxy", cause.message ?: "账号代理地址无效")
            }
            val client = upstreamClient(app, proxy)
            val entries = mutableListOf<OAuthAccountModelCatalogEntry>()
            when (account.provider) {
                OAuthProvider.CHATGPT -> {
                    val channel = app.channelRepository.find(channelId)
                        ?: throw notFound("channel_not_found", "系统端点渠道不存在")
                    val catalog = withTimeoutOrNull(MODEL_REFRESH_TIMEOUT_MS) {
                        fetchUpstreamModels(
                            channel.baseUrl, token.accessToken, client, channel.authTypeFor(GatewayProtocol.RESPONSES),
                            protocol = GatewayProtocol.RESPONSES,
                            globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                            channelOverrides = channel.requestOverrides,
                            headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                        )
                    } ?: throw GatewayError(
                        HttpStatusCode.GatewayTimeout,
                        "model_catalog_timeout",
                        "读取上游模型目录超时",
                        "timeout_error",
                        retryable = true,
                    )
                                        // ChatGPT 目录没有家族结构：name 保留上游 display_name，供目录响应展示。
                    entries.addAll(
                        catalog.map {
                            OAuthAccountModelCatalogEntry(
                                upstreamModel = it.id,
                                displayName = it.name,
                            )
                        },
                    )
                }
                else -> {
                    // probe 可能包含一次开通轮询，整体限时，避免上游迟缓时管理请求一直挂着。
                    val catalog = withTimeoutOrNull(MODEL_REFRESH_TIMEOUT_MS) {
                        val probe = app.codeAssistProjectResolver.probe(account, token.accessToken, proxy)
                        app.codeAssistModelCatalog.fetchFor(
                            token.accessToken,
                            probe.project.orEmpty(),
                            probe.tiers(),
                            proxy,
                        )
                    } ?: throw GatewayError(
                        HttpStatusCode.GatewayTimeout,
                        "model_catalog_timeout",
                        "读取上游模型目录超时",
                        "timeout_error",
                        retryable = true,
                    )
                    val models = catalog.models
                    if (models.isEmpty()) {
                        throw GatewayError(
                            HttpStatusCode.BadGateway,
                            "model_catalog_unavailable",
                            "上游没有返回可用模型",
                            "upstream_error",
                            retryable = true,
                        )
                    }
                    // 目录按账号保存：不同开通方式（Pixel/Jio 优惠与正价）拿到的模型集合不同。
                    // 渠道登记家族对应的默认变体并保留 canonical 映射，对外仍暴露家族 id。
                    entries.addAll(
                        models.map { model ->
                            val upstream = catalog.upstreamId(model)
                            OAuthAccountModelCatalogEntry(
                                upstreamModel = upstream,
                                canonicalModelId = model.id.takeIf { it != upstream },
                            )
                        },
                    )
                }
            }
            if (entries.isEmpty()) {
                throw GatewayError(
                    HttpStatusCode.BadGateway,
                    "model_catalog_unavailable",
                    "上游没有返回可用模型",
                    "upstream_error",
                    retryable = true,
                )
            }
            if (!app.providerChannelProvisioner.syncModelCatalog(account.id, entries)) {
                throw notFound("oauth_account_not_found", "订阅账号不存在")
            }
            call.markAdminAuditDetails(buildJsonObject {
                put("accountId", account.id)
                put("provider", account.provider.value)
                put("models", entries.joinToString(",") { it.upstreamModel })
            })
            call.respond(
                OAuthProviderModelsResponse(
                                        models = entries.map { entry ->
                        // name 返回目录的展示语义：优先上游 display_name，其次 canonical 家族 id；
                        // 与 upstreamModel 相同时置空，避免 UI 出现重复标签。
                        val name = (entry.displayName ?: entry.canonicalModelId)
                            ?.takeIf { it != entry.upstreamModel }
                        OAuthProviderModelResponse(entry.upstreamModel, name)
                    },
                ),
            )
        }

        get("/oauth-accounts") {
            call.requireAdmin(app)
            call.response.headers.append("Cache-Control", "no-store")
            val channelsById = app.channelRepository.list().associateBy { it.id }
            val accounts = app.oauthAccountRepository.listAll().map { account ->
                account.toResponse(
                    channels = account.channelIds.sorted().mapNotNull { channelId ->
                        channelsById[channelId]?.let { channel -> OAuthAccountChannelResponse(channel.id, channel.name) }
                    },
                    policy = account.policy,
                    runtime = app.oauthAccountScheduler.runtimeState(account.id, account.policy),
                )
            }
            call.respond(accounts)
        }

        delete("/oauth-accounts/{id}") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            val existing = app.oauthAccountRepository.findDetailed(accountId)
                ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            if (!app.providerChannelProvisioner.deleteAccount(accountId)) {
                throw notFound("oauth_account_not_found", "订阅账号不存在")
            }
            clearOAuthAccountCooldown(app, existing)
            call.markAdminAuditDetails(buildJsonObject { put("accountId", accountId) })
            call.respond(HttpStatusCode.NoContent)
        }

        put("/oauth-accounts/{id}/settings") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            // 保留字段是否实际出现：auto/upstream 连显式 null canonical 字段也不接受。
            val payload = call.receive<JsonObject>()
            val request = try {
                GatewayApplication.gatewayJson.decodeFromJsonElement<OAuthAccountSettingsRequest>(payload)
            } catch (cause: kotlinx.serialization.SerializationException) {
                throw badRequest("invalid_oauth_settings", "账号设置请求格式无效")
            }
            payload["modelMappingChanges"]?.takeIf { it != JsonNull }?.jsonArray?.forEach { value ->
                val change = value.jsonObject
                val mode = change["mode"]?.jsonPrimitive?.content
                if (mode in setOf("auto", "upstream") && "canonicalModelId" in change) {
                    throw badRequest("invalid_oauth_model_mapping", "auto/upstream 模式不能指定 canonicalModelId")
                }
            }
            if (request.priority != null && request.priority !in 1..1000) {
                throw badRequest("invalid_oauth_priority", "账号优先级必须在 1..1000 之间")
            }
            val proxyUrl = request.proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
            if (proxyUrl != null && proxyUrl.length > MAX_OAUTH_PROXY_CHARS) {
                throw badRequest("invalid_oauth_proxy", "账号代理地址长度超出限制")
            }
            if (request.clearProxy && proxyUrl != null) {
                throw badRequest("invalid_oauth_proxy", "不能同时更换和清除账号代理")
            }
            validateOAuthProxyUrl(app, proxyUrl)
            val account = try {
                app.providerChannelProvisioner.updateSettings(
                    accountId = accountId,
                    name = request.name?.trim()?.takeIf { it.isNotEmpty() },
                    priority = request.priority,
                    enabled = request.enabled,
                    proxyUrl = proxyUrl,
                    clearProxy = request.clearProxy,
                    models = request.models,
                    modelMappingChanges = request.modelMappingChanges?.map {
                        ProviderModelMappingChange(it.upstreamModel, it.mode, it.canonicalModelId)
                    },
                    expectedModelMappingRevision = request.expectedModelMappingRevision,
                )
            } catch (cause: ModelMappingRevisionChangedException) {
                throw conflict("model_mapping_revision_changed", cause.message ?: "共享模型映射已变化")
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_oauth_settings", cause.message ?: "账号设置无效")
            } ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            call.markAdminAuditDetails(buildJsonObject {
                put("accountId", accountId)
                request.name?.let { put("name", it) }
                request.priority?.let { put("priority", it) }
                request.enabled?.let { put("enabled", it) }
                request.models?.let { put("modelCount", it.size) }
                request.modelMappingChanges?.let { put("modelMappingChangeCount", it.size) }
            })
            call.respond(oauthAccountResponse(app, account))
        }

        put("/oauth-accounts/{id}/channels") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            val request = call.receive<OAuthAccountChannelsRequest>()
            val existingAccount = app.oauthAccountRepository.find(accountId)
                ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            if (app.providerChannelProvisioner.ensure(existingAccount.provider) != null) {
                throw badRequest(
                    "oauth_account_channel_managed",
                    "订阅账号的端点渠道由系统维护，不能再手工关联渠道",
                )
            }
            val channels = app.channelRepository.list()
            val channelsById = channels.associateBy { it.id }
            val channelIds = request.channelIds.map(String::trim).filter(String::isNotEmpty).distinct()
            channelIds.firstOrNull { it !in channelsById }?.let { missing ->
                throw badRequest("invalid_oauth_channels", "渠道不存在: $missing")
            }
            val account = app.oauthAccountRepository.setChannels(accountId, channelIds)
                ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            call.markAdminAuditDetails(buildJsonObject {
                put("accountId", accountId)
                put("channels", channelIds.joinToString(","))
            })
            call.respond(
                account.toResponse(
                    channels = account.channelIds.sorted().mapNotNull { id ->
                        channelsById[id]?.let { channel -> OAuthAccountChannelResponse(channel.id, channel.name) }
                    },
                    policy = account.policy,
                    runtime = app.oauthAccountScheduler.runtimeState(account.id, account.policy),
                ),
            )
        }

        put("/oauth-accounts/{id}/models") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            val request = call.receive<OAuthAccountModelsRequest>()
            val models = request.models.map(String::trim).filter(String::isNotEmpty).distinct()
            val account = try {
                app.providerChannelProvisioner.updateSettings(accountId, models = models)
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_oauth_models", cause.message ?: "模型授权无效")
            } ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            call.markAdminAuditDetails(buildJsonObject {
                put("accountId", accountId)
                put("modelCount", models.size)
            })
            call.respond(oauthAccountResponse(app, account))
        }

        get("/oauth-accounts/{id}/model-tests/{jobId}") {
            val session = call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            val jobId = call.requiredParam("jobId", "缺少测试 id")
            val job = app.oauthModelTestJobs.find(session.username, accountId, jobId)
                ?: throw notFound("model_test_not_found", "测试结果不存在、已过期或服务已重启；执行结果未确认，请勿自动重试")
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(job)
        }

        post("/oauth-accounts/{id}/model-test") {
            val session = call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            // 必须加载模型授权：find() 的空模型列表表示“全部模型”，会绕开账号级限制。
            val account = app.oauthAccountRepository.findDetailed(accountId)
                ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            val request = call.receive<ChannelModelTestRequest>()
            val model = request.model.trim()
            if (model.isEmpty() || model.length > 200) {
                throw badRequest("invalid_model_test", "模型名长度必须在 1..200 之间")
            }
            val modelAuthorized = account.supports(model) && (!account.isAgy || account.modelCatalog != null)
            if (!modelAuthorized) {
                throw badRequest("model_not_authorized", "账号「${account.name}」未授权模型「$model」")
            }
            val protocol = GatewayProtocol.fromValue(request.protocol.trim())
                ?: throw badRequest("invalid_model_test_protocol", "测试协议无效")
            val endpoint = ProviderEndpoints.of(account.provider)
            if (protocol !in endpoint.protocols) {
                throw badRequest("model_test_protocol_unsupported", "订阅账号不支持协议 ${protocol.value}")
            }
            // 端点渠道由系统置备，承载官方地址与请求覆盖；测试必须使用与数据面完全相同的配置。
            val channelId = app.providerChannelProvisioner.ensure(account.provider)
                ?: throw badRequest("oauth_provider_not_servable", "该提供方的上游协议尚未实现: " + account.provider.value)
            val channel = app.channelRepository.find(channelId)
                ?: throw notFound("channel_not_found", "系统端点渠道不存在")
            if (model !in channel.models) {
                throw badRequest("model_not_authorized", "系统端点渠道尚未配置模型「$model」")
            }
            val settings = app.modelTestSettingsRepository.load()
            val prompt = request.prompt?.trim()?.takeIf { it.isNotEmpty() } ?: settings.defaultPrompt
            if (prompt.length > MODEL_TEST_PROMPT_MAX) {
                throw badRequest("invalid_model_test_prompt", "测试提示词不能超过 $MODEL_TEST_PROMPT_MAX 个字符")
            }
            // AGY 账号没有 OAuth token，测试必须走与数据面完全相同的官方 ACP 通道。
            if (account.authMethod == OAuthAccountAuthMethod.AGY) {
                val gateway = app.antigravityAgy
                    ?: throw serviceUnavailable(
                        "antigravity_agy_disabled",
                        "官方 agy 已关闭或环境未就绪，不能测试；请先在 Antigravity 官方 agy 授权中开启并完成登录",
                    )
                val execute: suspend () -> ChannelModelTestResponse = {
                    val startedAt = System.currentTimeMillis()
                    val streamed = StringBuilder()
                    val result = try {
                        val completed = withTimeoutOrNull(45_000) {
                            gateway.prompt(account, model, prompt) { chunk ->
                                if (streamed.length < 16_000) streamed.append(chunk.take(16_000 - streamed.length))
                            }
                            true
                        } == true
                        ModelConnectivityTestResult(
                            success = completed,
                            statusCode = null,
                            latencyMs = System.currentTimeMillis() - startedAt,
                            responseText = streamed.toString().trim().ifBlank { null },
                            errorMessage = if (completed) null else "测试超时（45 秒），已停止本次请求，未重试或回退",
                            usage = null,
                        )
                    } catch (failure: GatewayError) {
                        ModelConnectivityTestResult(
                            success = false,
                            statusCode = failure.status.value,
                            latencyMs = System.currentTimeMillis() - startedAt,
                            responseText = streamed.toString().trim().ifBlank { null },
                            errorMessage = failure.message,
                            usage = null,
                        )
                    }
                    result.toResponse(model, protocol, account.id, account.name, prompt)
                }
                if (call.request.headers["Prefer"]?.split(',')?.any { it.trim().equals("respond-async", true) } == true) {
                    val jobId = call.request.headers["X-Model-Test-Id"].orEmpty()
                    if (!runCatching { java.util.UUID.fromString(jobId).toString() == jobId }.getOrDefault(false)) {
                        throw badRequest("invalid_model_test_id", "异步测试必须提供有效的 X-Model-Test-Id UUID")
                    }
                    val job = app.oauthModelTestJobs.start(
                        session.username, accountId, jobId, ChannelModelTestRequest(model, protocol.value, prompt = prompt), execute,
                    )
                    call.markAdminAuditDetails(buildJsonObject {
                        put("accountId", accountId)
                        put("model", model)
                        put("protocol", protocol.value)
                        put("jobId", jobId)
                        put("status", job.status)
                    })
                    call.response.headers.append("Cache-Control", "no-store")
                    call.response.headers.append("Preference-Applied", "respond-async")
                    call.respond(HttpStatusCode.Accepted, job)
                    return@post
                }
                val result = execute()
                call.markAdminAuditDetails(buildJsonObject {
                    put("accountId", accountId)
                    put("model", model)
                    put("protocol", protocol.value)
                    put("success", result.success)
                })
                call.respond(result)
                return@post
            }
            val proxy = try {
                account.proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { proxyAddress(it, app.config.oauth.proxyAllowedHosts) }
            } catch (cause: OAuthRefreshException) {
                throw badRequest("invalid_oauth_proxy", cause.message ?: "账号代理地址无效")
            }
            val token = try {
                app.oauthTokenService.accessToken(account.id)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                throw GatewayError(
                    HttpStatusCode.BadGateway,
                    "oauth_credential_unavailable",
                    "读取账号凭据失败: " + (cause.message ?: cause::class.simpleName),
                    "upstream_error",
                    retryable = true,
                )
            } ?: throw badRequest("oauth_credential_unavailable", "账号还没有可用的 access token")
            val project = if (channel.upstreamEnvelope == UpstreamEnvelope.CODE_ASSIST) {
                withTimeoutOrNull(MODEL_TEST_PREPARE_TIMEOUT_MS) {
                    app.codeAssistProjectResolver.context(account, token.accessToken, proxy)
                }?.project
            } else {
                null
            }
            val result = testOAuthAccountModelConnectivity(
                channel = channel,
                accessToken = token.accessToken,
                project = project,
                model = model,
                protocol = protocol,
                prompt = prompt,
                httpClient = upstreamClient(app, proxy),
                codeAssistUserAgent = app.currentAntigravityUserAgent(),
                globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                systemPrompt = app.systemPromptSettingsRepository.load().replacementFor(channel.id, protocol),
            )
            call.markAdminAuditDetails(buildJsonObject {
                put("accountId", accountId)
                put("model", model)
                put("protocol", protocol.value)
                put("success", result.success)
            })
            call.respond(result.toResponse(model, protocol, account.id, account.name, prompt))
        }

        post("/oauth-login/start") {
            call.requireAdmin(app)
            val request = call.receive<OAuthLoginStartRequest>()
            val provider = OAuthProvider.fromValue(request.provider.trim().lowercase())
                ?: throw badRequest("invalid_oauth_provider", "provider 仅支持 chatgpt 或 antigravity")
            if (provider == OAuthProvider.ANTIGRAVITY) {
                throw badRequest("antigravity_agy_required", "Antigravity 必须通过官方 agy 登录，不再提供网关自建 OAuth 授权")
            }
            if (app.oauthTokenProviders.find(provider) == null) {
                throw badRequest("oauth_provider_not_configured", "OAuth 提供方 ${provider.value} 未在网关内启用")
            }
            val target = request.accountId?.trim()?.takeIf { it.isNotEmpty() }?.let { accountId ->
                app.oauthAccountRepository.findDetailed(accountId)
                    ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            }
            if (target != null && target.provider != provider) {
                throw badRequest("invalid_oauth_provider", "重新授权不能修改账号的提供方")
            }
            // 新建表单不再填代理；重新授权时沿用账号已有的代理，避免换 token 后出口被清空。
            val proxyUrl = request.proxyUrl?.trim()?.takeIf { it.isNotEmpty() } ?: target?.proxyUrl
            if (proxyUrl != null && proxyUrl.length > MAX_OAUTH_PROXY_CHARS) {
                throw badRequest("invalid_oauth_proxy", "账号代理地址长度超出限制")
            }
            validateOAuthProxyUrl(app, proxyUrl)
            val existingChannelIds = app.channelRepository.list().map { it.id }.toSet()
            val channelIds = request.channelIds.map(String::trim).filter(String::isNotEmpty).distinct()
                .ifEmpty { target?.channelIds?.toList().orEmpty() }
            channelIds.firstOrNull { it !in existingChannelIds }?.let { missing ->
                throw badRequest("invalid_oauth_channels", "渠道不存在: $missing")
            }
            when (
                val result = app.oauthLoginService.start(
                    provider = provider,
                    accountId = target?.id,
                    name = request.name?.trim()?.takeIf { it.isNotEmpty() },
                    channelIds = channelIds,
                    proxyUrl = proxyUrl,
                    credentialFingerprint = target?.credentialFingerprint(),
                )
            ) {
                OAuthLoginStartResult.UnsupportedProvider -> throw badRequest(
                    "oauth_login_unsupported",
                    "该提供方未配置授权地址与回调地址，请检查该提供方的授权配置",
                )
                is OAuthLoginStartResult.Started -> {
                    call.markAdminAuditDetails(buildJsonObject {
                        target?.let { put("accountId", it.id) }
                        put("provider", provider.value)
                        put("channels", channelIds.joinToString(","))
                        proxyUrl?.let { put("proxyUrl", it) }
                    })
                    call.response.headers.append("Cache-Control", "no-store")
                    call.respond(
                        OAuthLoginStartResponse(
                            loginId = result.loginId,
                            authorizeUrl = result.authorizeUrl,
                            redirectUri = result.redirectUri,
                            expiresAt = result.expiresAt,
                        ),
                    )
                }
            }
        }

        post("/oauth-login/{loginId}/complete") {
            call.requireAdmin(app)
            val loginId = call.requiredParam("loginId", "缺少登录会话 id")
            val request = call.receive<OAuthLoginCompleteRequest>()
            if (request.callbackUrl.length > MAX_OAUTH_CALLBACK_CHARS) {
                throw badRequest("oauth_login_invalid_callback", "回调地址长度超出限制")
            }
            val result = try {
                app.oauthLoginService.complete(loginId, request.callbackUrl)
            } catch (cause: Throwable) {
                if (isUniqueViolation(cause)) {
                    throw conflict(
                        "oauth_account_email_exists",
                        "同一提供方下该邮箱已存在账号，删除原账号后可用同一登录会话重试",
                    )
                }
                throw cause
            }
            when (result) {
                OAuthLoginResult.Expired -> throw badRequest(
                    "oauth_login_expired",
                    "登录会话不存在或已过期，请重新生成登录链接",
                )
                is OAuthLoginResult.InvalidRequest -> throw badRequest("oauth_login_invalid_callback", result.reason)
                OAuthLoginResult.StaleTarget -> {
                    call.markAdminAuditDetails(buildJsonObject { put("result", "stale") })
                    throw conflict("oauth_login_stale", "账号凭据在登录期间已被修改，请重新发起登录")
                }
                OAuthLoginResult.UnsupportedProvider -> throw badRequest(
                    "oauth_login_unsupported",
                    "该提供方未配置授权地址与回调地址，请检查该提供方的授权配置",
                )
                is OAuthLoginResult.Failed -> {
                    call.markAdminAuditDetails(buildJsonObject {
                        put("result", "failed")
                        put("errorCode", result.errorCode)
                    })
                    throw GatewayError(
                        HttpStatusCode.BadGateway,
                        "oauth_login_failed",
                        "登录换取 token 失败（${result.errorCode}），请重新发起登录",
                        "api_error",
                    )
                }
                is OAuthLoginResult.Completed -> {
                    val account = attachProviderChannel(app, result.account)
                    clearOAuthAccountCooldown(app, account)
                    call.markAdminAuditDetails(buildJsonObject {
                        put("accountId", account.id)
                        put("provider", account.provider.value)
                        put("result", "success")
                    })
                    call.response.headers.append("Cache-Control", "no-store")
                    call.respond(oauthAccountResponse(app, account))
                }
            }
        }

        put("/oauth-accounts/{id}/policy") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            if (app.oauthAccountRepository.find(accountId) == null) {
                throw notFound("oauth_account_not_found", "订阅账号不存在")
            }
            val request = call.receive<OAuthAccountPolicyRequest>()
            val policy = try {
                OAuthAccountPolicy(
                    windowLimit = request.windowLimit,
                    windowSeconds = request.windowSeconds,
                    maxConcurrentRequests = request.maxConcurrentRequests,
                )
            } catch (cause: IllegalArgumentException) {
                throw badRequest("invalid_oauth_policy", cause.message ?: "账号调度策略无效")
            }
            if (!app.oauthAccountRepository.updatePolicy(accountId, policy)) {
                throw notFound("oauth_account_not_found", "订阅账号不存在")
            }
            call.markAdminAuditDetails(buildJsonObject {
                put("accountId", accountId)
                request.windowLimit?.let { put("windowLimit", it) }
                put("windowSeconds", request.windowSeconds)
                put("maxConcurrentRequests", request.maxConcurrentRequests)
            })
            val account = app.oauthAccountRepository.findDetailed(accountId)
                ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            call.respond(oauthAccountResponse(app, account))
        }

        post("/oauth-accounts/{id}/refresh") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            when (val result = app.oauthTokenService.refreshNow(accountId)) {
                OAuthRefreshResult.NotOAuthAccount -> throw notFound("oauth_account_not_found", "订阅账号不存在")
                is OAuthRefreshResult.Failed -> {
                    call.markAdminAuditDetails(buildJsonObject {
                        put("accountId", accountId)
                        put("result", "failed")
                        result.errorCode?.let { put("errorCode", it) }
                    })
                    throw GatewayError(
                        HttpStatusCode.BadGateway,
                        "oauth_refresh_failed",
                        when (result.reason) {
                            OAuthUnavailableReason.REAUTH_REQUIRED -> "refresh token 已失效，请重新授权"
                            OAuthUnavailableReason.PROVIDER_NOT_CONFIGURED -> "OAuth 提供方未配置"
                            OAuthUnavailableReason.REFRESH_FAILED -> "刷新失败，请稍后重试"
                        },
                        "api_error",
                    )
                }
                is OAuthRefreshResult.Refreshed -> {
                    call.markAdminAuditDetails(buildJsonObject {
                        put("accountId", accountId)
                        put("result", "success")
                    })
                    call.respond(oauthAccountResponse(app, result.account))
                }
            }
        }

        post("/oauth-accounts/{id}/quota/refresh") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            when (val result = app.oauthQuotaService.refreshNow(accountId)) {
                OAuthQuotaResult.NotFound -> throw notFound("oauth_account_not_found", "订阅账号不存在")
                OAuthQuotaResult.NotSupported -> throw badRequest(
                    "oauth_quota_unsupported",
                    "该账号不支持额度查询，或还没有可用的 access token",
                )
                is OAuthQuotaResult.Failed -> {
                    call.markAdminAuditDetails(buildJsonObject {
                        put("accountId", accountId)
                        put("result", "failed")
                        put("errorCode", result.errorCode)
                    })
                    throw GatewayError(
                        HttpStatusCode.BadGateway,
                        "oauth_quota_failed",
                        "额度读取失败（${result.errorCode}），请检查账号凭据与代理出口",
                        "api_error",
                    )
                }
                is OAuthQuotaResult.Refreshed -> {
                    call.markAdminAuditDetails(buildJsonObject {
                        put("accountId", accountId)
                        put("result", "success")
                    })
                    call.respond(oauthAccountResponse(app, result.account))
                }
            }
        }

        post("/oauth-accounts/{id}/cooldown/clear") {
            call.requireAdmin(app)
            val accountId = call.requiredParam("id", "缺少账号 id")
            val account = app.oauthAccountRepository.findDetailed(accountId)
                ?: throw notFound("oauth_account_not_found", "订阅账号不存在")
            clearOAuthAccountCooldown(app, account)
            call.markAdminAuditDetails(buildJsonObject { put("accountId", accountId) })
            call.respond(HttpStatusCode.NoContent)
        }

        get("/client-keys") {
            call.requireAdmin(app)
            call.response.headers.append("Cache-Control", "no-store")
            val keys = app.clientKeyRepository.list().map { key ->
                key.toResponse(quotaUsageResponse(app.requestLimitService.clientKeyUsage(key.id)))
            }
            call.respond(keys)
        }

        post("/client-keys") {
            call.requireAdmin(app)
            val request = call.receive<ClientKeyRequest>()
            if (request.name.isBlank()) throw badRequest("invalid_client_key", "密钥名称不能为空")
            if (request.expiresAt != null && request.expiresAt <= System.currentTimeMillis()) {
                throw badRequest("invalid_client_key", "过期时间必须晚于当前时间")
            }
            val quotas = validateClientKeyQuotas(request)
            val accessPolicy = request.accessPolicy?.let { validateClientKeyAccessPolicy(it, app) }
                ?: ClientKeyAccessPolicy()
            val generated = ClientKeyHasher.generate()
            val record = app.clientKeyRepository.create(
                name = request.name,
                keyHash = generated.hash,
                keyPrefix = generated.prefix,
                enabled = request.enabled,
                expiresAt = request.expiresAt,
                quotas = quotas,
                accessPolicy = accessPolicy,
                ipPolicy = request.ipPolicy?.toPolicy() ?: ClientKeyIpPolicy(),
            )
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(
                HttpStatusCode.Created,
                record.toCreatedResponse(generated.raw),
            )
        }

        put("/client-keys/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少密钥 id")
            val request = call.receive<ClientKeyRequest>()
            if (request.name.isBlank()) throw badRequest("invalid_client_key", "密钥名称不能为空")
            if (request.expiresAt != null && request.expiresAt <= System.currentTimeMillis()) {
                throw badRequest("invalid_client_key", "过期时间必须晚于当前时间")
            }
            val quotas = validateClientKeyQuotas(request)
            val existing = app.clientKeyRepository.find(id)
                ?: throw notFound("client_key_not_found", "调用方密钥不存在")
            if (existing.revokedAt != null) {
                throw conflict("client_key_revoked", "调用方密钥已撤销，不能重新启用或修改")
            }
            val accessPolicy = request.accessPolicy?.let { validateClientKeyAccessPolicy(it, app, existing.accessPolicy) }
            val record = app.clientKeyRepository.update(
                id = id,
                name = request.name,
                enabled = request.enabled,
                expiresAt = request.expiresAt,
                quotas = quotas,
                accessPolicy = accessPolicy,
                ipPolicy = request.ipPolicy?.toPolicy(),
            ) ?: run {
                val current = app.clientKeyRepository.find(id)
                    ?: throw notFound("client_key_not_found", "调用方密钥不存在")
                if (current.revokedAt != null) {
                    throw conflict("client_key_revoked", "调用方密钥已撤销，不能重新启用或修改")
                }
                throw conflict("client_key_update_conflict", "调用方密钥状态已变化，请刷新后重试")
            }
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(
                record.toResponse(quotaUsageResponse(app.requestLimitService.clientKeyUsage(record.id))),
            )
        }

        post("/client-keys/{id}/rotate") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少密钥 id")
            val generated = ClientKeyHasher.generate()
            val record = app.clientKeyRepository.rotate(id, generated.hash, generated.prefix)
            if (record == null) {
                val existing = app.clientKeyRepository.find(id)
                    ?: throw notFound("client_key_not_found", "调用方密钥不存在")
                if (existing.revokedAt != null) {
                    throw conflict("client_key_revoked", "调用方密钥已撤销，不能轮换")
                }
                throw conflict("client_key_rotation_conflict", "调用方密钥状态已变化，请刷新后重试")
            }
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(record.toCreatedResponse(generated.raw))
        }

        post("/client-keys/{id}/revoke") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少密钥 id")
            val record = app.clientKeyRepository.revoke(id)
                ?: throw notFound("client_key_not_found", "调用方密钥不存在")
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(
                record.toResponse(quotaUsageResponse(app.requestLimitService.clientKeyUsage(record.id))),
            )
        }

        delete("/client-keys/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少密钥 id")
            if (!app.clientKeyRepository.delete(id)) throw notFound("client_key_not_found", "调用方密钥不存在")
            call.respond(HttpStatusCode.NoContent)
        }

        get("/model-prices/reference") {
            call.requireAdmin(app)
            val model = call.requiredQuery("model", "缺少模型名称")
            val reference = app.modelPriceReferenceService.lookup(model)
                ?: throw notFound("reference_price_not_found", "未在参考价库中找到模型「$model」的单价，可直接手动输入")
            call.respond(reference.toResponse())
        }

        get("/model-prices") {
            call.requireAdmin(app)
            val prices = app.modelPriceRepository.list().map { price -> price.toResponse() }
            call.respond(prices)
        }

        get("/model-default-prices") {
            call.requireAdmin(app)
            val prices = app.modelDefaultPriceRepository.list().map { price -> price.toResponse() }
            call.respond(prices)
        }

        post("/model-default-prices") {
            call.requireAdmin(app)
            val request = call.receive<ModelDefaultPriceRequest>()
            val price = validateDefaultModelPrice(request)
            if (app.modelDefaultPriceRepository.find(price.modelId) != null) {
                throw conflict("model_default_price_exists", "该模型的默认单价已存在")
            }
            val record = app.modelDefaultPriceRepository.create(
                modelId = price.modelId,
                currency = price.values.currency,
                inputPricePerMillion = price.values.input,
                outputPricePerMillion = price.values.output,
                cachedInputPricePerMillion = price.values.cached,
                cachedInputWritePricePerMillion = price.values.cachedWrite,
                pricingMode = price.values.pricingMode,
                perRequestPrice = price.values.perRequest,
                priceTiers = price.values.priceTiers,
            ) ?: throw conflict("model_default_price_exists", "该模型的默认单价已存在")
            call.respond(HttpStatusCode.Created, record.toResponse())
        }

        put("/model-default-prices/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少默认价 id")
            val request = call.receive<ModelDefaultPriceRequest>()
            val price = validateDefaultModelPrice(request)
            val existing = app.modelDefaultPriceRepository.findById(id) ?: throw notFound("model_default_price_not_found", "模型默认单价不存在")
            if (existing.modelId != price.modelId) {
                throw badRequest("model_default_price_model_immutable", "已存在的默认单价不可修改模型 ID，请新建或删除后重新配置")
            }
            val updated = try {
                app.modelDefaultPriceRepository.update(
                    id = id,
                    modelId = price.modelId,
                    currency = price.values.currency,
                    inputPricePerMillion = price.values.input,
                    outputPricePerMillion = price.values.output,
                    cachedInputPricePerMillion = price.values.cached,
                    cachedInputWritePricePerMillion = price.values.cachedWrite,
                    pricingMode = price.values.pricingMode,
                    perRequestPrice = price.values.perRequest,
                    priceTiers = price.values.priceTiers,
                )
            } catch (cause: Throwable) {
                if (isUniqueViolation(cause)) {
                    throw conflict("model_default_price_exists", "该模型的默认单价已存在")
                }
                throw cause
            } ?: throw notFound("model_default_price_not_found", "模型默认单价不存在")
            call.respond(updated.toResponse())
        }

        delete("/model-default-prices/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少默认价 id")
            if (!app.modelDefaultPriceRepository.delete(id)) {
                throw notFound("model_default_price_not_found", "模型默认单价不存在")
            }
            call.respond(HttpStatusCode.NoContent)
        }

        post("/model-prices/batch") {
            call.requireAdmin(app)
            val request = call.receive<ModelPriceBatchRequest>()
            val batch = validateModelPriceBatch(app, request)
            val records = app.modelPriceRepository.upsertBatch(
                channelId = batch.channelId,
                upstreamModels = batch.upstreamModels,
                currency = batch.values.currency,
                inputPricePerMillion = batch.values.input,
                outputPricePerMillion = batch.values.output,
                cachedInputPricePerMillion = batch.values.cached,
                cachedInputWritePricePerMillion = batch.values.cachedWrite,
                pricingMode = batch.values.pricingMode,
                perRequestPrice = batch.values.perRequest,
                priceTiers = batch.values.priceTiers,
            )
            call.respond(records.map { it.toResponse() })
        }

        post("/model-prices") {
            call.requireAdmin(app)
            val request = call.receive<ModelPriceRequest>()
            val price = validateModelPrice(app, request)
            if (app.modelPriceRepository.find(price.channelId, price.upstreamModel) != null) {
                throw conflict("model_price_exists", "该渠道和上游模型的计费单价已存在")
            }
            val record = app.modelPriceRepository.create(
                channelId = price.channelId,
                upstreamModel = price.upstreamModel,
                currency = price.values.currency,
                inputPricePerMillion = price.values.input,
                outputPricePerMillion = price.values.output,
                cachedInputPricePerMillion = price.values.cached,
                cachedInputWritePricePerMillion = price.values.cachedWrite,
                pricingMode = price.values.pricingMode,
                perRequestPrice = price.values.perRequest,
                priceTiers = price.values.priceTiers,
            ) ?: throw conflict("model_price_exists", "该渠道和上游模型的计费单价已存在")
            call.respond(HttpStatusCode.Created, record.toResponse())
        }

        put("/model-prices/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少价格 id")
            val request = call.receive<ModelPriceRequest>()
            val price = validateModelPrice(app, request)
            val existing = app.modelPriceRepository.findById(id) ?: throw notFound("model_price_not_found", "计费单价不存在")
            if (existing.channelId != price.channelId || existing.upstreamModel != price.upstreamModel) {
                throw badRequest("model_price_key_immutable", "已存在的单价不可修改渠道或上游模型，请新建或删除后重新配置")
            }
            val updated = app.modelPriceRepository.update(
                id = id,
                channelId = price.channelId,
                upstreamModel = price.upstreamModel,
                currency = price.values.currency,
                inputPricePerMillion = price.values.input,
                outputPricePerMillion = price.values.output,
                cachedInputPricePerMillion = price.values.cached,
                cachedInputWritePricePerMillion = price.values.cachedWrite,
                pricingMode = price.values.pricingMode,
                perRequestPrice = price.values.perRequest,
                priceTiers = price.values.priceTiers,
            ) ?: throw notFound("model_price_not_found", "计费单价不存在")
            call.respond(updated.toResponse())
        }

        delete("/model-prices/{id}") {
            call.requireAdmin(app)
            val id = call.requiredParam("id", "缺少价格 id")
            if (!app.modelPriceRepository.delete(id)) throw notFound("model_price_not_found", "计费单价不存在")
            call.respond(HttpStatusCode.NoContent)
        }

        get("/channel-health") {
            call.requireAdmin(app)
            call.response.headers.append("Cache-Control", "no-store")
            val window = call.request.queryParameters["window"] ?: "24h"
            if (window !in healthWindows) throw badRequest("invalid_health_window", "时间范围仅支持 24h、7d、15d、30d")
            val channels = app.channelHealthRepository.listHealthChannelOverviews()
            val cooldowns = channels.associate { channel ->
                channel.id to app.candidateCooldown.channelCooldownSummary(
                    channel.id,
                    channel.keys.map { it.id to it.models },
                )
            }
            call.respond(
                app.channelHealthRepository.report(
                    window,
                    channels.associate { it.id to it.enabled },
                    app.config.retention.retentionDays,
                    cooldowns = cooldowns,
                    routableCredentials = channels.associate { it.id to it.routableCredentials },
                ),
            )
        }

        get("/channels/{id}/health") {
            call.requireAdmin(app)
            call.response.headers.append("Cache-Control", "no-store")
            val window = call.request.queryParameters["window"] ?: "24h"
            if (window !in healthWindows) throw badRequest("invalid_health_window", "时间范围仅支持 24h、7d、15d、30d")
            val channel = channelWithCredentials(app, app.channelRepository.find(call.requiredParam("id", "缺少渠道 id"))
                ?: throw notFound("channel_not_found", "渠道不存在"))
            val availability = channel.keys.flatMap { key ->
                key.models.distinct().map { model ->
                    val cooldown = app.candidateCooldown.cooldownState(channel.id, key.id, model)
                    val state = when {
                        !channel.enabled -> "CHANNEL_DISABLED"
                        !key.isRoutable() -> key.state.name
                        cooldown != null -> "COOLDOWN"
                        else -> "ACTIVE"
                    }
                    dev.soven.prismllm.requestlog.domain.HealthAvailability(
                        key.id, key.name, model, state,
                        when (state) {
                            "COOLDOWN" -> cooldown?.reason
                            else -> key.autoDisableReason
                        },
                        when (state) {
                            "COOLDOWN" -> cooldown?.until
                            "AUTO_TEMPORARY", "AUTO_PERMANENT" -> key.autoDisableUntil
                            else -> null
                        },
                        cooldownScope = if (state == "COOLDOWN") cooldown?.scope else null,
                    )
                }
            }
            call.respond(
                app.channelHealthRepository.detail(
                    window,
                    dev.soven.prismllm.requestlog.domain.HealthChannelSubject(
                        channel.id, channel.enabled, channel.keys.associate { it.id to it.name },
                    ),
                    app.config.retention.retentionDays, availability,
                    cooldown = app.candidateCooldown.channelCooldownSummary(
                        channel.id,
                        channel.keys.map { it.id to it.models },
                    ),
                    routableCredentials = channel.routableCredentialCount(),
                ),
            )
        }

        get("/occupancy") {
            call.requireAdmin(app)
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(app.occupancySnapshot())
        }

        get("/request-logs") {
            call.requireAdmin(app)
            val limit = call.queryInt("limit", default = 100, min = 1, max = 1000)
            val beforeId = call.queryLongOrNull("beforeId")
            call.respond(app.requestLogRepository.listForDisplay(limit, beforeId, call.requestLogQuery()).map { it.toResponse() })
        }

        get("/request-logs/{id}/body") {
            call.requireAdmin(app)
            val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 }
                ?: throw badRequest("invalid_request_log_id", "请求日志 ID 无效")
            val body = app.requestLogRepository.findRequestBody(id)
                ?: throw notFound("request_body_not_recorded", "该请求没有已保存的请求正文")
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(RequestLogBodyResponse(body))
        }

        get("/request-logs/filter-options") {
            call.requireAdmin(app)
            call.respond(app.requestLogRepository.filterOptions(call.requestLogQuery()))
        }

        get("/usage-report") {
            call.requireAdmin(app)
            val now = System.currentTimeMillis()
            val to = call.queryLongOrNull("to") ?: now
            val from = call.queryLongOrNull("from") ?: (to - 7 * 86_400_000L)
            if (from > to) throw badRequest("invalid_report_range", "报表开始时间不能晚于结束时间")
            if (to - from > 30 * 86_400_000L) throw badRequest("invalid_report_range", "报表时间范围不能超过 30 天")
            val report = app.requestLogRepository.report(
                UsageReportQuery(
                    from = from,
                    to = to,
                    clientKeyId = call.request.queryParameters["clientKeyId"]?.takeIf { it.isNotBlank() },
                    channelId = call.request.queryParameters["channelId"]?.takeIf { it.isNotBlank() },
                    model = call.request.queryParameters["model"]?.takeIf { it.isNotBlank() },
                    protocol = call.request.queryParameters["protocol"]?.takeIf { it.isNotBlank() },
                    timezoneOffsetMinutes = call.queryInt("timezoneOffsetMinutes", default = 0, min = -840, max = 840),
                ),
            )
            call.respond(report.toResponse())
        }

        get("/request-log-retention") {
            call.requireAdmin(app)
            call.respond(
                app.logRetentionService.currentPolicy().toResponse(
                    System.currentTimeMillis(), app.retentionSettingsRepository.isRequestBodyLoggingEnabled(),
                    app.retentionSettingsRepository.requestBodyLogLimitBytes() / 1024,
                ),
            )
        }

        put("/request-log-retention") {
            call.requireAdmin(app)
            val request = call.receive<UpdateRetentionPolicyRequest>()
            request.requestBodyLogLimitKiB?.let {
                if (it !in 64..2_048) throw badRequest("invalid_request_body_log_limit", "请求正文日志上限必须在 64..2048 KiB 之间")
            }
            app.updateLogCleanupEnabled(
                request.cleanupEnabled,
                request.requestBodyLoggingEnabled,
                request.requestBodyLogLimitKiB,
            )
            call.respond(
                app.logRetentionService.currentPolicy().toResponse(
                    System.currentTimeMillis(), app.retentionSettingsRepository.isRequestBodyLoggingEnabled(),
                    app.retentionSettingsRepository.requestBodyLogLimitBytes() / 1024,
                ),
            )
        }

        post("/request-log-retention/cleanup") {
            call.requireAdmin(app)
            val deleted = app.logRetentionService.cleanExpired()
            call.respond(deleted.toResponse())
        }
    }
}

/**
 * 管理界面静态资源。未知路径回退到 index.html，交给前端路由处理。
 *
 * @author 文杰
 * @since 2026-10-21
 */
fun Route.adminUi(app: GatewayApplication) {
    val root = app.config.staticDir.toAbsolutePath().normalize()
    get("/admin") { call.respondAdminFile(root, "") }
    get("/admin/") { call.respondAdminFile(root, "") }
    get("/admin/{path...}") {
        val relative = call.parameters.getAll("path")?.joinToString("/") ?: ""
        if (relative.startsWith("api/")) throw notFound("not_found", "资源不存在")
        call.respondAdminFile(root, relative)
    }
}

private suspend fun ApplicationCall.respondAdminFile(root: Path, relative: String) {
    val resolved = root.resolve(relative).normalize()
    if (!resolved.startsWith(root)) throw notFound("not_found", "资源不存在")
    val file = if (resolved.toFile().isFile) resolved else root.resolve("index.html")
    if (!file.toFile().isFile) throw notFound("ui_not_built", "管理界面尚未构建")
    respondFile(file.toFile())
}

/** 汇总渠道当前冷却：候选总数、冷却数、最早恢复时间和对应原因。 */
private fun CandidateCooldown.channelCooldownSummary(
    channelId: String,
    keys: List<Pair<String, List<String>>>,
): ChannelCooldownSummary {
    var total = 0
    var cooling = 0
    var earliest: Long? = null
    var reason: String? = null
    for ((keyId, models) in keys) {
        for (model in models.distinct()) {
            total += 1
            val state = cooldownState(channelId, keyId, model) ?: continue
            cooling += 1
            val current = earliest
            if (current == null || state.until < current) {
                earliest = state.until
                reason = state.reason
            }
        }
    }
    return ChannelCooldownSummary(earliest, reason, cooling, total)
}

internal fun ApplicationCall.requireAdmin(app: GatewayApplication): AdminSessions.Session {
    val token = request.cookies["gw_session"] ?: run {
        markAdminAuditError("admin_session_missing")
        throw adminUnauthorized("管理面未登录")
    }
    val session = app.sessions.get(token) ?: run {
        markAdminAuditError("admin_session_expired")
        throw adminUnauthorized("管理面会话已过期")
    }
    markAdminAuditActor(session.username)
    if (request.httpMethod != HttpMethod.Get && request.httpMethod != HttpMethod.Head) {
        val csrf = request.headers["X-CSRF-Token"] ?: run {
            markAdminAuditError("csrf_missing")
            throw adminForbidden("csrf_missing", "缺少 CSRF Token")
        }
        if (!MessageDigest.isEqual(csrf.toByteArray(Charsets.UTF_8), session.csrf.toByteArray(Charsets.UTF_8))) {
            markAdminAuditError("csrf_invalid")
            throw adminForbidden("csrf_invalid", "CSRF Token 无效")
        }
    }
    return session
}

private fun ApplicationCall.clearAdminCookies(app: GatewayApplication) {
    response.cookies.append(
        Cookie("gw_session", "", maxAge = 0, path = "/", httpOnly = true, secure = app.config.cookieSecure),
    )
    response.cookies.append(
        Cookie("gw_csrf", "", maxAge = 0, path = "/", secure = app.config.cookieSecure),
    )
}

private fun validateAvatarDataUrl(value: String?): String? {
    if (value.isNullOrBlank()) return null
    if (value.length > MAX_AVATAR_DATA_URL_CHARS) {
        throw badRequest("avatar_too_large", "头像数据不能超过 600KB")
    }
    val prefix = AVATAR_DATA_URL_PREFIXES.firstOrNull(value::startsWith)
        ?: throw badRequest("invalid_avatar", "头像仅支持 PNG、JPEG 或 WebP")
    val bytes = runCatching { Base64.getDecoder().decode(value.removePrefix(prefix)) }
        .getOrElse { throw badRequest("invalid_avatar", "头像数据格式无效") }
    if (bytes.isEmpty() || bytes.size > MAX_AVATAR_BYTES) {
        throw badRequest("avatar_too_large", "头像文件不能超过 400KB")
    }
    val validMagic = when (prefix) {
        "data:image/png;base64," -> bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(PNG_MAGIC)
        "data:image/jpeg;base64," -> bytes.size >= 3 && bytes.copyOfRange(0, 3).contentEquals(JPEG_MAGIC)
        else -> bytes.size >= 12 &&
            bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
            bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"
    }
    if (!validMagic) throw badRequest("invalid_avatar", "头像内容与图片格式不匹配")
    return value
}

private val AVATAR_DATA_URL_PREFIXES = listOf(
    "data:image/png;base64,",
    "data:image/jpeg;base64,",
    "data:image/webp;base64,",
)
private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
private const val MAX_AVATAR_DATA_URL_CHARS = 600_000
private const val MAX_AVATAR_BYTES = 400_000

private fun parseProtocols(values: List<String>): List<GatewayProtocol> {
    if (values.isEmpty()) throw badRequest("invalid_channel", "渠道至少需要支持一个协议")
    return values.map { value ->
        val normalized = value.trim()
        GatewayProtocol.fromValue(normalized)
            ?: throw badRequest("invalid_channel", "不支持的协议: $value")
    }.distinct()
}

/** 停用密钥的错误：临时停用未到期与人工/永久停用使用不同错误码，便于排障。 */
private fun channelKeyUnavailable(key: ChannelKeyRecord): GatewayError =
    if (key.state == ChannelKeyState.AUTO_TEMPORARY) {
        val message = if (key.probeUntil?.let { it > System.currentTimeMillis() } == true) {
            "密钥「${key.name}」正在探测恢复中"
        } else {
            "密钥「${key.name}」临时停用中，尚未到恢复时间"
        }
        badRequest("channel_key_temporarily_disabled", message)
    } else {
        badRequest("channel_key_disabled", "渠道密钥已停用")
    }

/** 静态密钥复用具体的停用错误码；订阅账号统一返回凭据停用。 */
private fun credentialUnavailable(credential: UpstreamCredential): GatewayError =
    when (credential) {
        is ChannelKeyRecord -> channelKeyUnavailable(credential)
        else -> badRequest("channel_key_disabled", "渠道凭据已停用")
    }

/** 可选的模型测试目标：渠道已授权模型及其可用凭据（静态密钥与订阅账号）。 */
private suspend fun GatewayApplication.modelTestTargets(): List<IqTestTargetResponse> {
    val accountsByChannel = oauthAccountRepository.listByChannel()
    return channelRepository.list().flatMap { channel ->
        val hydrated = channel.copy(oauthAccounts = accountsByChannel[channel.id].orEmpty())
        hydrated.models.mapNotNull { model ->
            val credentials = hydrated.credentialsFor(model)
            if (credentials.isEmpty()) {
                null
            } else {
                IqTestTargetResponse(
                    channelId = channel.id,
                    channelName = channel.name,
                    channelEnabled = channel.enabled,
                    model = model,
                    protocols = channel.protocols.map { it.value },
                    credentials = credentials.map {
                        IqTestTargetCredentialResponse(it.id, it.name, it.priority)
                    },
                )
            }
        }
    }
}

/** 三条样本的 token 用量相加；完全没有返回用量时保持未知。 */
private fun aggregateFingerprintUsage(results: List<ModelConnectivityTestResult>): Usage? {
    val usages = results.mapNotNull { it.usage }
    if (usages.isEmpty()) return null
    fun sum(select: (Usage) -> Long?): Long? =
        if (usages.all { select(it) == null }) null else usages.sumOf { select(it) ?: 0L }
    return Usage(
        input = sum { it.input },
        output = sum { it.output },
        cached = sum { it.cached },
        reasoning = sum { it.reasoning },
        total = sum { it.total },
    )
}

/** 管理面渠道操作需要同时看到静态密钥与关联订阅账号。 */
private suspend fun channelWithCredentials(app: GatewayApplication, channel: ChannelRecord): ChannelRecord =
    channel.copy(oauthAccounts = app.oauthAccountRepository.listByChannel()[channel.id].orEmpty())

/** 选择显式指定的上游凭据（密钥或账号）；未指定时取优先级最高的可路由凭据。 */
private fun resolveChannelCredential(channel: ChannelRecord, credentialId: String?): UpstreamCredential {
    val credentials = channel.keys + channel.oauthAccounts
    if (!credentialId.isNullOrBlank()) {
        val credential = credentials.firstOrNull { it.id == credentialId }
            ?: throw notFound("channel_key_not_found", "渠道密钥或订阅账号不存在")
        if (!credential.isRoutable()) throw credentialUnavailable(credential)
        return credential
    }
    return credentials
        .filter { it.isRoutable() }
        .minWithOrNull(compareBy({ it.priority }, { it.name }, { it.id }))
        ?: throw badRequest("channel_key_unavailable", "渠道没有可用的上游凭据")
}

/** 配置的默认判分器不存在时回退到 local，再回退到第一个可用判分器。 */
private fun GatewayApplication.effectiveIqDefaultJudge(): String {
    val configured = config.iqDefaultJudge
    if (iqJudgeRegistry.find(configured) != null) return configured
    if (iqJudgeRegistry.find("local") != null) return "local"
    return iqJudgeRegistry.judgeInfos.firstOrNull()?.id ?: "local"
}

/** 优先用 Responses，其次 Chat Completions；都不可用时回退到渠道的第一个协议。 */
private fun preferredProbeProtocol(channel: ChannelRecord): GatewayProtocol =
    channel.protocols.firstOrNull { it == GatewayProtocol.RESPONSES }
        ?: channel.protocols.firstOrNull { it == GatewayProtocol.CHAT_COMPLETIONS }
        ?: channel.protocols.firstOrNull { it == GatewayProtocol.MESSAGES }
        ?: channel.protocols.first()

/** 为指定模型选择上游凭据；显式 id 必须支持该模型。 */
private fun resolveChannelCredentialForModel(
    channel: ChannelRecord,
    model: String,
    credentialId: String?,
): UpstreamCredential {
    if (!credentialId.isNullOrBlank()) {
        val credential = (channel.keys + channel.oauthAccounts).firstOrNull { it.id == credentialId }
            ?: throw notFound("channel_key_not_found", "渠道密钥或订阅账号不存在")
        if (!credential.isRoutable()) throw credentialUnavailable(credential)
        if (model !in channel.models) {
            throw badRequest("model_not_authorized", "渠道「${channel.name}」尚未授权模型「$model」")
        }
        if (!credential.supports(model)) {
            throw badRequest("model_not_authorized", "凭据「${credential.name}」未授权模型「$model」")
        }
        return credential
    }
    return channel.credentialsFor(model).firstOrNull()
        ?: throw badRequest("channel_key_unavailable", "没有启用凭据支持模型「$model」")
}

private fun validateChannel(request: ChannelRequest, credentialRequired: Boolean) {
    if (request.name.isBlank()) throw badRequest("invalid_channel", "渠道名称不能为空")
    if (!request.baseUrl.startsWith("http://") && !request.baseUrl.startsWith("https://")) {
        throw badRequest("invalid_channel", "渠道地址必须以 http:// 或 https:// 开头")
    }
    if (request.authType != null && request.authType !in SUPPORTED_UPSTREAM_AUTH_TYPES) {
        throw badRequest("invalid_channel", "上游鉴权方式必须是 bearer、anthropic 或 google")
    }
    validateProtocolAuthTypes(request.protocolAuthTypes)
    request.requestOverrides?.let(::validateUpstreamRequestOverrides)
    request.quota?.let(::validateQuotaSettings)
    request.keys?.forEach { it.quota?.let(::validateQuotaSettings) }
    if (request.priority != null && request.priority !in 1..1000) {
        throw badRequest("invalid_channel", "渠道优先级必须在 1..1000 之间")
    }
    if (!request.keys.isNullOrEmpty() && !request.credential.isNullOrBlank()) {
        throw badRequest("invalid_channel", "keys 与 credential 不能同时提交")
    }
    if (credentialRequired && request.credential.isNullOrBlank()) {
        if (request.keys.isNullOrEmpty()) throw badRequest("invalid_channel", "新建渠道必须提供上游凭据")
        if (request.keys.any { it.credential.isNullOrBlank() }) {
            throw badRequest("invalid_channel", "新建渠道的每个密钥都必须提供上游凭据")
        }
    }
}

private fun validateProtocolAuthTypes(protocolAuthTypes: Map<String, String>?) {
    protocolAuthTypes ?: return
    if (protocolAuthTypes.size > GatewayProtocol.entries.size) {
        throw badRequest("invalid_channel", "协议级鉴权配置数量无效")
    }
    protocolAuthTypes.forEach { (protocol, authType) ->
        if (GatewayProtocol.fromValue(protocol) == null) {
            throw badRequest("invalid_channel", "协议级鉴权配置包含未知协议：$protocol")
        }
        if (authType !in SUPPORTED_UPSTREAM_AUTH_TYPES) {
            throw badRequest("invalid_channel", "协议级鉴权方式必须是 bearer、anthropic 或 google")
        }
    }
}

private fun validateQuotaSettings(settings: ChannelQuotaSettingsRequest) {
    if (settings.providerId.isNotEmpty() && !Regex(ChannelQuotaProvider.ID_PATTERN).matches(settings.providerId)) {
        throw badRequest("invalid_quota_settings", "额度插件 ID 格式无效")
    }
    if (settings.config.toString().toByteArray(Charsets.UTF_8).size > 8192) {
        throw badRequest("invalid_quota_settings", "额度插件配置不能超过 8 KB")
    }
    val credential = settings.credential?.trim().orEmpty()
    if (credential.length > 4096 || credential.any { it.isISOControl() }) {
        throw badRequest("invalid_quota_settings", "额度查询凭据不能超过 4096 个字符或包含控制字符")
    }
    if (settings.clearCredential && credential.isNotEmpty()) {
        throw badRequest("invalid_quota_settings", "不能同时更换和清除额度查询凭据")
    }
}

/**
 * 新建渠道时的密钥归一化。未显式提交 keys 时，把旧版单个 credential 视为“默认密钥”。
 */
private fun normalizeNewKeys(
    app: GatewayApplication,
    request: ChannelRequest,
    modelMappings: List<ChannelModelRecord>,
): List<NewChannelKey> {
    val channelModels = modelMappings.map { it.upstreamModel }.toSet()
    if (request.keys.isNullOrEmpty()) {
        val credential = request.credential?.takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(
            NewChannelKey(
                name = DEFAULT_CHANNEL_KEY_NAME,
                credential = app.credentialCipher.encrypt(credential),
                models = channelModels.toList(),
            ),
        )
    }
    return normalizeKeys(request.keys, channelModels, app).map { key ->
        NewChannelKey(
            name = key.name,
            credential = key.credential ?: throw badRequest("invalid_channel", "新建渠道的每个密钥都必须提供上游凭据"),
            state = key.state ?: ChannelKeyState.ACTIVE,
            priority = key.priority,
            models = key.models,
            rateLimit = key.rateLimit ?: ChannelKeyRateLimitPolicy(),
            egressProxyId = key.egressProxyId,
            quota = key.quota,
            quotaCredential = key.quotaCredential,
            clearQuotaCredential = key.clearQuotaCredential,
        )
    }
}

/**
 * 更新渠道时的密钥归一化。
 *
 * 旧版请求只带 credential 时只修改唯一的默认密钥；渠道已有多个密钥时必须显式提交 keys，
 * 防止旧客户端误删密钥池。
 */
private fun normalizeUpdatedKeys(
    app: GatewayApplication,
    existing: ChannelRecord,
    request: ChannelRequest,
    modelMappings: List<ChannelModelRecord>?,
    encryptedCredential: dev.soven.prismllm.shared.crypto.EncryptedCredential?,
): List<ChannelKeyUpdate>? {
    val channelModels = (modelMappings ?: existing.modelMappings).map { it.upstreamModel }.toSet()
    val requested = request.keys
    if (requested != null) {
        val existingIds = existing.keys.map { it.id }.toSet()
        return normalizeKeys(requested, channelModels, app).map { key ->
            if (key.id != null && key.id !in existingIds) {
                throw badRequest("invalid_channel", "密钥不存在: ${key.id}")
            }
            if (key.id == null && key.credential == null) {
                throw badRequest("invalid_channel", "新建密钥「${key.name}」必须提供上游凭据")
            }
            ChannelKeyUpdate(
                id = key.id,
                name = key.name,
                credential = key.credential,
                state = key.state,
                priority = key.priority,
                models = key.models,
                rateLimit = key.rateLimit,
                stateVersion = key.stateVersion,
                egressProxyId = key.egressProxyId,
                clearEgressProxy = key.clearEgressProxy,
                quota = key.quota,
                quotaCredential = key.quotaCredential,
                clearQuotaCredential = key.clearQuotaCredential,
            )
        }
    }
    if (encryptedCredential == null && modelMappings == null) return null
    if (existing.keys.isEmpty()) {
        return if (encryptedCredential == null) {
            emptyList()
        } else {
            listOf(
                ChannelKeyUpdate(
                    name = DEFAULT_CHANNEL_KEY_NAME,
                    credential = encryptedCredential,
                    models = channelModels.toList(),
                ),
            )
        }
    }
    if (existing.keys.size != 1) throw badRequest("invalid_channel", "渠道已配置多个密钥，请显式提交 keys")
    val current = existing.keys.single()
    return listOf(
        ChannelKeyUpdate(
            id = current.id,
            name = current.name,
            credential = encryptedCredential,
            // 旧客户端未提交 state，保持现有状态，避免把自动停用误改成启用。
            state = current.state,
            priority = current.priority,
            models = if (modelMappings != null) channelModels.toList() else current.models,
            rateLimit = null,
            stateVersion = current.stateVersion,
        ),
    )
}

private data class NormalizedKey(
    val id: String?,
    val name: String,
    val credential: dev.soven.prismllm.shared.crypto.EncryptedCredential?,
    val state: ChannelKeyState?,
    val priority: Int,
    val models: List<String>,
    val rateLimit: ChannelKeyRateLimitPolicy?,
    val stateVersion: Long?,
    val egressProxyId: String?,
    val clearEgressProxy: Boolean,
    val quota: ChannelQuotaSettings?,
    val quotaCredential: dev.soven.prismllm.shared.crypto.EncryptedCredential?,
    val clearQuotaCredential: Boolean,
)

private fun normalizeKeys(
    keys: List<ChannelKeyRequest>,
    channelModels: Set<String>,
    app: GatewayApplication,
): List<NormalizedKey> {
    if (keys.isEmpty()) throw badRequest("invalid_channel", "渠道至少需要一个密钥")
    val names = mutableSetOf<String>()
    val ids = mutableSetOf<String>()
    return keys.map { key ->
        if (key.clearEgressProxy && key.egressProxyId != null) {
            throw badRequest("invalid_channel_proxy", "不能同时绑定和清除密钥出口代理")
        }
        val name = key.name.trim()
        if (name.isEmpty() || name.length > 100) {
            throw badRequest("invalid_channel", "密钥名称长度必须在 1..100 之间")
        }
        if (!names.add(name)) throw badRequest("invalid_channel", "密钥名称不能重复: $name")
        val keyId = key.id?.takeIf { it.isNotBlank() }
        if (keyId != null && !ids.add(keyId)) throw badRequest("invalid_channel", "密钥 id 不能重复: $keyId")
        val priority = key.priority ?: 1
        if (priority !in 1..1000) throw badRequest("invalid_channel", "密钥优先级必须在 1..1000 之间")
        if (key.stateVersion != null && key.stateVersion < 0) {
            throw badRequest("invalid_channel", "密钥状态版本不能为负数")
        }
        if (key.state != null && !key.state.manuallyAssignable) {
            throw badRequest(
                "invalid_channel",
                "密钥「$name」的状态只能提交 ACTIVE 或 MANUAL_DISABLED；自动停用状态由系统维护",
            )
        }
        val models = key.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        models.forEach { model ->
            if (model.length > 200) throw badRequest("invalid_channel", "上游模型名长度不能超过 200 个字符")
            if (model !in channelModels) {
                throw badRequest("invalid_channel", "密钥「$name」引用了未授权的模型「$model」")
            }
        }
        if (models.isEmpty()) throw badRequest("invalid_channel", "密钥「$name」至少需要授权一个模型")
        val rateLimit = key.rateLimit?.let { normalizeChannelKeyRateLimit(it, name) }
        NormalizedKey(
            id = keyId,
            name = name,
            credential = key.credential?.takeIf { it.isNotBlank() }?.let(app.credentialCipher::encrypt),
            state = key.state,
            priority = priority,
            models = models,
            rateLimit = rateLimit,
            stateVersion = key.stateVersion,
            egressProxyId = key.egressProxyId,
            clearEgressProxy = key.clearEgressProxy,
            quota = key.quota?.toSettings(),
            quotaCredential = key.quota?.credential?.trim()?.takeIf { it.isNotEmpty() }?.let(app.credentialCipher::encrypt),
            clearQuotaCredential = key.quota?.clearCredential == true,
        )
    }
}

private fun normalizeChannelKeyRateLimit(
    request: ChannelKeyRateLimitRequest,
    keyName: String,
): ChannelKeyRateLimitPolicy {
    val requestsPerMinute = request.requestsPerMinute
    val maxConcurrentRequests = request.maxConcurrentRequests
    when {
        requestsPerMinute != null && requestsPerMinute !in 1..1_000_000 -> throw badRequest(
            "invalid_channel",
            "密钥「$keyName」限流规则无效：每分钟请求数必须在 1..1000000 之间",
        )
        maxConcurrentRequests != null && maxConcurrentRequests !in 1..100_000 -> throw badRequest(
            "invalid_channel",
            "密钥「$keyName」限流规则无效：最大并发请求数必须在 1..100000 之间",
        )
        request.enabled && requestsPerMinute == null && maxConcurrentRequests == null -> throw badRequest(
            "invalid_channel",
            "密钥「$keyName」限流规则无效：启用时至少需要配置每分钟请求数或最大并发请求数",
        )
    }
    return ChannelKeyRateLimitPolicy(
        enabled = request.enabled,
        requestsPerMinute = requestsPerMinute,
        maxConcurrentRequests = maxConcurrentRequests,
    )
}

private const val DEFAULT_CHANNEL_KEY_NAME = "默认密钥"

/** 管理面刷新模型目录的总上限：覆盖 project 探测、开通轮询与目录请求。 */
private const val MODEL_REFRESH_TIMEOUT_MS = 60_000L
/** 订阅账号连通性测试前的 project 发现预算；对话本身另有 45 秒上限。 */
private const val MODEL_TEST_PREPARE_TIMEOUT_MS = 20_000L

private fun normalizeModelMappings(request: ChannelRequest): List<ChannelModelRecord>? {
    val raw = when {
        request.modelMappings != null -> request.modelMappings.map {
            ChannelModelRecord(
                upstreamModel = it.upstreamModel,
                canonicalModelId = it.canonicalModelId,
                mappingSource = it.mappingSource,
            )
        }
        request.models != null -> request.models.map { ChannelModelRecord(upstreamModel = it) }
        else -> return null
    }
    val normalized = raw.map { mapping ->
        val upstreamModel = mapping.upstreamModel.trim()
        if (upstreamModel.isEmpty() || upstreamModel.length > 200) {
            throw badRequest("invalid_channel", "上游模型名长度必须在 1..200 之间")
        }
        val canonicalModelId = mapping.canonicalModelId?.trim()?.takeIf { it.isNotEmpty() }
        if (canonicalModelId != null && canonicalModelId.length > 200) {
            throw badRequest("invalid_channel", "规范 ID 长度不能超过 200 个字符")
        }
        val mappingSource = if (canonicalModelId == null) {
            null
        } else {
            mapping.mappingSource?.trim()?.takeIf { it.isNotEmpty() } ?: MAPPING_SOURCE_MANUAL
        }
        if (mappingSource != null && mappingSource !in MAPPING_SOURCES) {
            throw badRequest("invalid_channel", "未知的映射来源: $mappingSource")
        }
        ChannelModelRecord(upstreamModel, canonicalModelId, mappingSource)
    }.distinctBy { it.upstreamModel }

    return normalized
}

private fun CatalogModel.toResponse() = ModelsDevModelResponse(
    id = id,
    canonicalId = canonicalId,
    provider = provider,
    providerId = providerId,
    developer = developer,
    developerId = developerId,
)

private data class ValidatedPriceValues(
    val currency: String,
    val input: BigDecimal,
    val output: BigDecimal,
    val cached: BigDecimal?,
    val cachedWrite: BigDecimal?,
    val pricingMode: PricingMode,
    val perRequest: BigDecimal?,
    val priceTiers: List<ModelPriceTier>,
)

private data class ValidatedModelPrice(
    val channelId: String,
    val upstreamModel: String,
    val values: ValidatedPriceValues,
)

private data class ValidatedDefaultModelPrice(
    val modelId: String,
    val values: ValidatedPriceValues,
)

private data class ValidatedModelPriceBatch(
    val channelId: String,
    val upstreamModels: List<String>,
    val values: ValidatedPriceValues,
)

private fun validateDefaultModelPrice(request: ModelDefaultPriceRequest): ValidatedDefaultModelPrice {
    val modelId = request.modelId.trim()
    if (modelId.isEmpty() || modelId.length > 200) {
        throw badRequest("invalid_model_default_price", "模型 ID 长度必须在 1..200 之间")
    }
    return ValidatedDefaultModelPrice(
        modelId = modelId,
        values = validatePriceValues(
            request.currency,
            request.inputPricePerMillion,
            request.outputPricePerMillion,
            request.cachedInputPricePerMillion,
            request.cachedInputWritePricePerMillion,
            request.pricingMode,
            request.perRequestPrice,
            request.priceTiers,
        ),
    )
}

private suspend fun validateModelPriceBatch(
    app: GatewayApplication,
    request: ModelPriceBatchRequest,
): ValidatedModelPriceBatch {
    val channelId = request.channelId.trim()
    if (channelId.isEmpty()) throw badRequest("invalid_model_price", "渠道不能为空")
    if (app.channelRepository.find(channelId) == null) {
        throw badRequest("invalid_model_price", "渠道不存在")
    }
    if (request.upstreamModels.size > 200) {
        throw badRequest("invalid_model_price", "一次最多套用 200 个上游模型")
    }
    val upstreamModels = request.upstreamModels
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    if (upstreamModels.isEmpty()) {
        throw badRequest("invalid_model_price", "至少选择一个上游模型")
    }
    if (upstreamModels.any { it.length > 200 }) {
        throw badRequest("invalid_model_price", "上游模型名长度必须在 1..200 之间")
    }
    return ValidatedModelPriceBatch(
        channelId = channelId,
        upstreamModels = upstreamModels,
        values = validatePriceValues(
            request.currency,
            request.inputPricePerMillion,
            request.outputPricePerMillion,
            request.cachedInputPricePerMillion,
            request.cachedInputWritePricePerMillion,
            request.pricingMode,
            request.perRequestPrice,
            request.priceTiers,
        ),
    )
}

private suspend fun validateModelPrice(
    app: GatewayApplication,
    request: ModelPriceRequest,
): ValidatedModelPrice {
    val channelId = request.channelId.trim()
    if (channelId.isEmpty()) throw badRequest("invalid_model_price", "渠道不能为空")
    if (app.channelRepository.find(channelId) == null) {
        throw badRequest("invalid_model_price", "渠道不存在")
    }
    val upstreamModel = request.upstreamModel.trim()
    if (upstreamModel.isEmpty() || upstreamModel.length > 200) {
        throw badRequest("invalid_model_price", "上游模型名长度必须在 1..200 之间")
    }
    return ValidatedModelPrice(
        channelId = channelId,
        upstreamModel = upstreamModel,
        values = validatePriceValues(
            request.currency,
            request.inputPricePerMillion,
            request.outputPricePerMillion,
            request.cachedInputPricePerMillion,
            request.cachedInputWritePricePerMillion,
            request.pricingMode,
            request.perRequestPrice,
            request.priceTiers,
        ),
    )
}

private fun validatePriceValues(
    currencyValue: String,
    inputValue: String?,
    outputValue: String?,
    cachedValue: String?,
    cachedWriteValue: String?,
    modeValue: String,
    perRequestValue: String?,
    tierValues: List<ModelPriceTierRequest>,
): ValidatedPriceValues {
    val mode = PricingMode.entries.firstOrNull { it.value == modeValue }
        ?: throw badRequest("invalid_model_price", "计费方式无效")
    val input = if (mode == PricingMode.TOKEN) {
        parsePrice(inputValue.orEmpty(), "输入单价")
    } else {
        parseOptionalPrice(inputValue, "输入单价") ?: BigDecimal.ZERO
    }
    val output = if (mode == PricingMode.TOKEN) {
        parsePrice(outputValue.orEmpty(), "输出单价")
    } else {
        parseOptionalPrice(outputValue, "输出单价") ?: BigDecimal.ZERO
    }
    val cached = parseOptionalPrice(cachedValue, "缓存读取单价")
    val cachedWrite = parseOptionalPrice(cachedWriteValue, "缓存写入单价")
    val perRequest = parseOptionalPrice(perRequestValue, "按次费用")
    if (mode == PricingMode.PER_REQUEST && perRequest == null) {
        throw badRequest("invalid_model_price", "按次费用必须是非负数字")
    }
    val tiers = if (mode == PricingMode.TIERED || mode == PricingMode.VOLUME) {
        if (tierValues.isEmpty() || tierValues.size > 20) {
            throw badRequest("invalid_model_price", "阶梯计费需要 1..20 个价格档位")
        }
        var previous = 0L
        val parsed = tierValues.mapIndexed { index, tier ->
            val isLast = index == tierValues.lastIndex
            val limit = tier.upToTokens
            if (isLast && limit != null) {
                throw badRequest("invalid_model_price", "最后一个价格档位必须不设上限")
            }
            val maxLimit = 100_000_000_000L
            if (!isLast && (limit == null || limit <= previous || limit > maxLimit)) {
                throw badRequest("invalid_model_price", "阶梯上限必须为正整数并严格递增（最大不超过 1000 亿），最后一档不设上限")
            }
            if (limit != null) previous = limit
            ModelPriceTier(
                upToTokens = limit,
                inputPricePerMillion = parsePrice(tier.inputPricePerMillion, "阶梯输入单价"),
                outputPricePerMillion = parsePrice(tier.outputPricePerMillion, "阶梯输出单价"),
                cachedInputPricePerMillion = parseOptionalPrice(tier.cachedInputPricePerMillion, "阶梯缓存读取单价"),
                cachedInputWritePricePerMillion = parseOptionalPrice(tier.cachedInputWritePricePerMillion, "阶梯缓存写入单价"),
            )
        }
        parsed
    } else {
        emptyList()
    }
    return ValidatedPriceValues(
        currency = parseCurrency(currencyValue),
        input = input,
        output = output,
        cached = cached,
        cachedWrite = cachedWrite,
        pricingMode = mode,
        perRequest = perRequest,
        priceTiers = tiers,
    )
}

private fun parseOptionalPrice(value: String?, label: String): BigDecimal? =
    value?.trim()?.takeIf { it.isNotEmpty() }?.let { parsePrice(it, label) }

private fun parseCurrency(value: String): String {
    val currency = value.trim().uppercase()
    // 多币种移除后计费统一 USD；非 USD 价格会让未换算金额混入 USD 账本与报表（issue #222）。
    if (currency != BILLING_CURRENCY) {
        throw badRequest("invalid_model_price", "计费币种仅支持 USD")
    }
    return currency
}

private fun parsePrice(value: String, label: String): BigDecimal {
    val parsed = value.trim().toBigDecimalOrNull()
        ?: throw badRequest("invalid_model_price", "$label 必须是数字")
    if (parsed < BigDecimal.ZERO) throw badRequest("invalid_model_price", "$label 不能为负数")
    return parsed.setScale(8, RoundingMode.HALF_UP)
}

private fun isUniqueViolation(cause: Throwable): Boolean =
    generateSequence(cause) { it.cause }
        .any { (it as? java.sql.SQLException)?.sqlState == "23505" }

private const val MODEL_TEST_PROMPT_MAX = 4_000
private const val IQ_TEST_MAX_RESPONSE_CHARS = 200_000
private const val IQ_TEST_MAX_PROMPT_CHARS = 20_000

/** 指纹检测单次请求的上限；三条样本并行发出，超时按单条计算。 */
private const val FINGERPRINT_TIMEOUT_MS = 240_000L
private const val FINGERPRINT_MAX_OUTPUT_TOKENS = 8_192
private const val FINGERPRINT_MAX_RESPONSE_CHARS = 50_000
private const val FINGERPRINT_MAX_STORED_SAMPLE_CHARS = 20_000

private fun validateClientKeyQuotas(request: ClientKeyRequest): ClientKeyQuotaLimits {
    if (request.dailyTokenLimit != null && request.dailyTokenLimit < 0) {
        throw badRequest("invalid_client_key", "每日 token 上限必须是非负整数")
    }
    if (request.maxConcurrentRequests != null && request.maxConcurrentRequests <= 0) {
        throw badRequest("invalid_client_key", "最大并发请求数必须是正整数")
    }
    if (request.requestsPerMinute != null && request.requestsPerMinute < 0) {
        throw badRequest("invalid_client_key", "每分钟请求数必须是非负整数")
    }
    val usdLimit = try {
        parseDailyCostLimit(request.dailyUsdLimit)
    } catch (cause: IllegalArgumentException) {
        throw badRequest("invalid_client_key", cause.message ?: "每日费用上限无效")
    }
    return ClientKeyQuotaLimits(
        dailyTokens = request.dailyTokenLimit,
        dailyUsdLimit = usdLimit,
        maxConcurrentRequests = request.maxConcurrentRequests,
        requestsPerMinute = request.requestsPerMinute,
    )
}

private fun conflict(code: String, message: String): GatewayError =
    GatewayError(HttpStatusCode.Conflict, code, message, "invalid_request_error")

private fun adminUnauthorized(message: String): GatewayError =
    GatewayError(HttpStatusCode.Unauthorized, "admin_unauthorized", message, "authentication_error")

private fun adminForbidden(code: String, message: String): GatewayError =
    GatewayError(HttpStatusCode.Forbidden, code, message, "permission_error")

/** 管理面账号响应：把账号关联的渠道 ID 展开成名称，并带上实时调度状态。 */
private suspend fun oauthAccountResponse(
    app: GatewayApplication,
    account: dev.soven.prismllm.oauth.domain.OAuthAccountRecord,
): OAuthAccountResponse {
    val channelsById = app.channelRepository.list().associateBy { it.id }
    return account.toResponse(
        channels = account.channelIds.sorted().mapNotNull { channelId ->
            channelsById[channelId]?.let { channel -> OAuthAccountChannelResponse(channel.id, channel.name) }
        },
        policy = account.policy,
        runtime = app.oauthAccountScheduler.runtimeState(account.id, account.policy),
    )
}

/** 账号重新授权或管理员解除冷却后，同时清理各关联渠道下该账号的候选冷却。 */
/**
 * 订阅账号只服务官方端点：导入后统一挂到系统置备的 provider 渠道。
 * provider 的上游协议尚未实现时保持账号原有的手工关联。
 */
private suspend fun attachProviderChannel(
    app: GatewayApplication,
    account: dev.soven.prismllm.oauth.domain.OAuthAccountRecord,
): dev.soven.prismllm.oauth.domain.OAuthAccountRecord {
    return app.providerChannelProvisioner.attachAccount(account.id) ?: account
}

private suspend fun clearOAuthAccountCooldown(
    app: GatewayApplication,
    account: dev.soven.prismllm.oauth.domain.OAuthAccountRecord,
) {
    app.oauthAccountScheduler.clearCooldown(account.id)
    if (account.channelIds.isEmpty()) return
    val baselineSeq = app.cooldownStateWriter.currentSeq()
    val cleared = account.channelIds.flatMap { channelId ->
        app.candidateCooldown.clearKey(channelId, account.id)
    }
    if (!app.cooldownStateWriter.deleteNow(cleared.toSet(), baselineSeq, 5_000)) {
        throw GatewayError(
            HttpStatusCode.ServiceUnavailable,
            "cooldown_persist_failed",
            "冷却状态持久化失败，请重试",
            "api_error",
        )
    }
    app.candidateCooldown.confirmDeletions(cleared)
}

private fun validateOAuthProxyUrl(app: GatewayApplication, proxyUrl: String?) {
    if (proxyUrl == null) return
    try {
        proxyAddress(proxyUrl, app.config.oauth.proxyAllowedHosts)
    } catch (cause: OAuthRefreshException) {
        throw badRequest("invalid_oauth_proxy", cause.message ?: "账号代理地址无效")
    }
}

private val oauthProviderModelMappingsJson = kotlinx.serialization.json.Json {
    encodeDefaults = true
    explicitNulls = true
}

private fun encodeOAuthProviderModelMappings(
    shared: dev.soven.prismllm.oauth.ProviderModelMappings,
) = oauthProviderModelMappingsJson.encodeToJsonElement(
    OAuthProviderModelMappingsResponse(
        provider = shared.provider.value,
        revision = shared.revision,
        affectedAccountCount = shared.affectedAccountCount,
        mappings = shared.mappings.map { row ->
            OAuthProviderModelMappingResponse(
                upstreamModel = row.mapping.upstreamModel,
                canonicalModelId = row.mapping.canonicalModelId,
                publicModelId = row.mapping.publicModelId,
                automaticCanonicalModelId = row.automaticCanonicalModelId,
                mode = row.mode,
                mappingSource = row.mapping.mappingSource,
                catalogActive = row.mapping.catalogActive,
                enabled = row.enabled,
            )
        },
    ),
)

private val OAUTH_PROVIDER_LABELS = mapOf(
    OAuthProvider.CHATGPT to "ChatGPT",
    OAuthProvider.ANTIGRAVITY to "Antigravity",
)

private const val MAX_OAUTH_PROXY_CHARS = 512
private const val MAX_OAUTH_CALLBACK_CHARS = 4_096

private const val MAX_MODEL_SUGGESTIONS = 500
private const val MAPPING_SOURCE_MANUAL = "manual"
private val MAPPING_SOURCES = setOf(MAPPING_SOURCE_MANUAL, "models_dev")

private val fingerprintTestLogger = LoggerFactory.getLogger("dev.soven.prismllm.api.FingerprintTestJob")

private suspend fun executeFingerprintTestJob(
    app: GatewayApplication,
    jobId: String,
    channel: ChannelRecord,
    credential: UpstreamCredential,
    model: String,
    protocol: GatewayProtocol,
) {
    try {
        val detector = app.fingerprintDetector ?: error("指纹检测参考库未加载")
        val challenges = FingerprintChallengeGenerator.generate()
        val overrides = app.upstreamRequestSettingsRepository.load().overrides
        val headerProfiles = app.upstreamHeaderCatalogService.profiles()
        val startedAt = System.currentTimeMillis()
        // 三个样本同时发出，与 lm-detector 的默认采样方式一致；任一请求失败只影响该样本。
        val results = coroutineScope {
            challenges.map { challenge ->
                async {
                    withUpstreamClient(app, channelEgressProxy(app, channel, credential)) { egressClient ->
                        testChannelModelConnectivity(
                            channel = channel,
                            credentialRef = credential,
                            model = model,
                            protocol = protocol,
                            prompt = challenge.prompt,
                            credentials = app.oauthTokenService,
                            httpClient = egressClient,
                            timeoutMs = FINGERPRINT_TIMEOUT_MS,
                            maxOutputTokens = FINGERPRINT_MAX_OUTPUT_TOKENS,
                            maxResponseChars = FINGERPRINT_MAX_RESPONSE_CHARS,
                            globalOverrides = overrides,
                            headerProfiles = headerProfiles,
                            isolatedIqRequest = true,
                        )
                    }
                }
            }.awaitAll()
        }
        val latencyMs = System.currentTimeMillis() - startedAt
        val outputs = challenges.mapIndexed { index, challenge ->
            FingerprintOutput(
                expectedCount = challenge.expectedCount,
                text = results[index].responseText.orEmpty(),
            )
        }
        val analysis = detector.analyze(outputs)
        val samples = challenges.mapIndexed { index, challenge ->
            val result = results[index]
            val diagnostic = analysis.diagnostics[index]
            FingerprintSamplePayload(
                index = index,
                expectedCount = challenge.expectedCount,
                prompt = challenge.prompt,
                text = result.responseText?.take(FINGERPRINT_MAX_STORED_SAMPLE_CHARS),
                parsedNumbers = diagnostic.parsedNumbers,
                minimumNumbers = diagnostic.minimumNumbers,
                accepted = diagnostic.accepted,
                statusCode = result.statusCode,
                latencyMs = result.latencyMs,
                errorMessage = result.errorMessage,
                reportedModel = result.upstreamReportedModel?.take(200),
            )
        }
        val usage = aggregateFingerprintUsage(results)
        val errorMessage = if (analysis.usedOutputs == 0) {
            results.firstNotNullOfOrNull { it.errorMessage } ?: "三条回答都没有达到有效数字数量"
        } else {
            null
        }
        app.fingerprintTestRunRepository.insert(
            NewFingerprintTestRun(
                channelId = channel.id,
                channelName = channel.name.take(100),
                channelKeyId = credential.id,
                channelKeyName = credential.name.take(100),
                model = model,
                protocol = protocol.value,
                success = analysis.usedOutputs > 0,
                statusCode = results.firstNotNullOfOrNull { it.statusCode },
                latencyMs = latencyMs,
                decision = analysis.decision,
                prediction = analysis.prediction?.take(120),
                predictionName = analysis.predictionName.take(120),
                probability = analysis.probability?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0),
                usedOutputs = analysis.usedOutputs,
                totalOutputs = analysis.totalOutputs,
                analysisJson = FINGERPRINT_JSON.encodeToString(analysis),
                samplesJson = FINGERPRINT_JSON.encodeToString(samples),
                errorMessage = errorMessage,
                usage = usage,
            ),
            jobId = jobId,
        )
    } catch (cause: CancellationException) {
        withContext(NonCancellable) {
            runCatching { app.fingerprintTestJobRepository.fail(jobId, "指纹检测已中断，不会自动重新发起检测") }
                .onFailure { fingerprintTestLogger.error("fingerprint job {} status persistence failed", jobId, it) }
        }
        throw cause
    } catch (cause: Throwable) {
        if (cause is VirtualMachineError) throw cause
        fingerprintTestLogger.warn("fingerprint job {} failed", jobId, cause)
        runCatching { app.fingerprintTestJobRepository.fail(jobId, cause.message ?: "指纹检测任务失败") }
            .onFailure { fingerprintTestLogger.error("fingerprint job {} status persistence failed", jobId, it) }
    }
}

private fun dev.soven.prismllm.admin.persistence.FingerprintTestJobRecord.toResponse() = FingerprintTestJobResponse(
    jobId = jobId,
    status = status,
    runId = runId,
    error = error,
)

private val iqTestLogger = LoggerFactory.getLogger("dev.soven.prismllm.api.IqTestJob")

private data class IqTestJobSpec(
    val request: IqTestRunRequest,
    val benchmark: IqBenchmark,
    val channel: ChannelRecord,
    val credential: UpstreamCredential,
    val model: String,
    val protocol: GatewayProtocol,
    val prompt: String,
    val question: IqQuestion?,
    val judge: IqJudge?,
    val timeoutMs: Long,
)

private suspend fun executeIqTestJob(app: GatewayApplication, jobId: String, spec: IqTestJobSpec) {
    try {
        val record = runIqTest(app, spec)
        app.iqTestJobs.complete(jobId, record.id)
    } catch (cause: CancellationException) {
        iqTestLogger.warn("iq test job {} cancelled", jobId)
        throw cause
    } catch (cause: Throwable) {
        if (cause is VirtualMachineError) throw cause
        iqTestLogger.warn("iq test job {} failed", jobId, cause)
        runCatching { app.iqTestJobs.fail(jobId, cause.message?.take(300) ?: "检测任务失败") }
            .onFailure { iqTestLogger.error("iq test job {} status persistence failed", jobId, it) }
    }
}

internal suspend fun resumeIqTestJob(app: GatewayApplication, job: IqTestJobSnapshot) {
    val request = runCatching {
        GatewayApplication.gatewayJson.decodeFromString(IqTestRunRequest.serializer(), job.requestJson)
    }.getOrElse { cause ->
        iqTestLogger.warn("iq test job {} has invalid request payload", job.jobId, cause)
        app.iqTestJobs.fail(job.jobId, "任务参数无法恢复")
        return
    }
    val spec = runCatching { iqTestJobSpec(app, request, persisted = job) }.getOrElse { cause ->
        if (cause is CancellationException) throw cause
        val reason = (cause as? GatewayError)?.message ?: cause.message ?: "任务目标无法恢复"
        iqTestLogger.warn("iq test job {} cannot be resumed", job.jobId, cause)
        app.iqTestJobs.fail(job.jobId, reason)
        return
    }
    executeIqTestJob(app, job.jobId, spec)
}

private suspend fun iqTestJobSpec(
    app: GatewayApplication,
    request: IqTestRunRequest,
    persisted: IqTestJobSnapshot?,
): IqTestJobSpec {
    val benchmark = IqBenchmark.fromValue(request.benchmark)
        ?: throw badRequest("invalid_iq_benchmark", "智商检测题目无效")
    val channelId = request.channelId.trim()
    if (channelId.isEmpty()) throw badRequest("invalid_iq_test", "缺少渠道 id")
    val channel = app.channelRepository.find(channelId)?.let { channelWithCredentials(app, it) }
        ?: throw notFound("channel_not_found", "渠道不存在")
    val model = request.model.trim()
    if (model.isEmpty() || model.length > 200) {
        throw badRequest("invalid_iq_test", "模型名长度必须在 1..200 之间")
    }
    if (request.useQuestionBank && benchmark != IqBenchmark.CANDY) {
        throw badRequest("invalid_iq_test", "题库仅用于糖果测试")
    }
    if (request.useQuestionBank && !request.prompt.isNullOrBlank()) {
        throw badRequest("invalid_iq_test", "题库模式不能同时提交自定义提示词，请在题库中编辑题干")
    }
    if (model !in channel.models) {
        throw badRequest("model_not_authorized", "渠道「${channel.name}」尚未授权模型「$model」")
    }
    val credential = resolveChannelCredentialForModel(channel, model, request.keyId)
    val protocol = request.protocol?.trim()?.takeIf { it.isNotEmpty() }?.let {
        GatewayProtocol.fromValue(it) ?: throw badRequest("invalid_iq_test_protocol", "检测协议无效")
    } ?: preferredProbeProtocol(channel)
    if (protocol !in channel.protocols) {
        throw badRequest("iq_test_protocol_unsupported", "渠道未启用协议 ${protocol.value}")
    }
    val judge = resolveIqTestJudge(app, benchmark, persisted?.judgeId ?: request.judgeId)
    request.timeoutMs?.let { requested ->
        if (requested !in 1_000..GatewayConfig.IQ_TEST_TIMEOUT_MAX_MS) {
            throw badRequest(
                "invalid_iq_test_timeout",
                "检测超时必须在 1000..${GatewayConfig.IQ_TEST_TIMEOUT_MAX_MS} 毫秒之间",
            )
        }
    }
    val timeoutMs = benchmark.resolveTimeoutMs(request.timeoutMs, app.config.iqTestTimeoutMs)
    val selectedQuestion = if (persisted == null && request.useQuestionBank) {
        selectIqQuestion(app.iqQuestionRepository.enabled())
            ?: throw badRequest("iq_question_bank_empty", "没有启用的题目，请先添加或启用题目")
    } else null
    val prompt = persisted?.prompt ?: run {
        val text = selectedQuestion?.let(::iqQuestionPrompt)
            ?: request.prompt?.trim()?.takeIf { it.isNotEmpty() } ?: benchmark.prompt
        if (text.length > IQ_TEST_MAX_PROMPT_CHARS && selectedQuestion == null) {
            throw badRequest("invalid_iq_test", "提示词长度不能超过 $IQ_TEST_MAX_PROMPT_CHARS 个字符")
        }
        text
    }
    val question = persisted?.let { snapshot ->
        if (snapshot.questionId == null) null else IqQuestion(
            id = snapshot.questionId,
            title = snapshot.questionTitle.orEmpty(),
            prompt = prompt,
            answerType = snapshot.answerType.orEmpty(),
            expectedAnswer = snapshot.expectedAnswerValue.orEmpty(),
            enabled = true,
            updatedAt = 0,
        )
    } ?: selectedQuestion
    return IqTestJobSpec(request, benchmark, channel, credential, model, protocol, prompt, question, judge, timeoutMs)
}

private fun resolveIqTestJudge(
    app: GatewayApplication,
    benchmark: IqBenchmark,
    judgeId: String?,
): IqJudge? {
    if (benchmark != IqBenchmark.PELICAN) return null
    val selected = judgeId?.trim()?.takeIf { it.isNotEmpty() } ?: app.effectiveIqDefaultJudge()
    return app.iqJudgeRegistry.find(selected)
        ?: throw badRequest("iq_judge_not_found", "判分器「$selected」不存在")
}

private fun persistedIqTestJob(jobId: String, spec: IqTestJobSpec) = NewIqTestJob(
    jobId = jobId,
    requestJson = GatewayApplication.gatewayJson.encodeToString(IqTestRunRequest.serializer(), spec.request),
    prompt = spec.prompt,
    questionId = spec.question?.id,
    questionTitle = spec.question?.title,
    answerType = spec.question?.answerType,
    expectedAnswerValue = spec.question?.expectedAnswer,
    judgeId = spec.judge?.id,
)

private suspend fun runIqTest(app: GatewayApplication, spec: IqTestJobSpec): IqTestRunResponse {
    val result = withUpstreamClient(app, channelEgressProxy(app, spec.channel, spec.credential)) { egressClient ->
        testChannelModelConnectivity(
            channel = spec.channel,
            credentialRef = spec.credential,
            model = spec.model,
            protocol = spec.protocol,
            prompt = spec.prompt,
            credentials = app.oauthTokenService,
            httpClient = egressClient,
            timeoutMs = spec.timeoutMs,
            maxOutputTokens = spec.benchmark.maxOutputTokens,
            maxResponseChars = IQ_TEST_MAX_RESPONSE_CHARS,
            globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
            headerProfiles = app.upstreamHeaderCatalogService.profiles(),
            isolatedIqRequest = spec.benchmark == IqBenchmark.CANDY,
        )
    }
    val html = if (spec.benchmark == IqBenchmark.PELICAN) extractHtmlDocument(result.responseText) else null
    val structure = if (spec.benchmark == IqBenchmark.PELICAN) {
        analyzePelicanStructure(result.responseText)
    } else {
        null
    }
    val judgeResult = when {
        spec.judge == null || !result.success -> null
        html == null -> IqJudgeResult(
            verdict = IqJudgeVerdict.FAILED,
            label = "无法判定",
            reason = "模型未返回可识别的 HTML",
        )
        else -> app.iqJudgeService.judge(
            judgeId = spec.judge.id,
            request = IqJudgeRequest(
                benchmark = spec.benchmark.value,
                html = html,
                model = spec.model,
                structure = checkNotNull(structure),
            ),
        )
    }
    val evaluation = evaluateIqTest(
        benchmark = spec.benchmark,
        success = result.success,
        responseText = result.responseText,
        errorMessage = result.errorMessage,
        structure = structure,
        judgeResult = judgeResult,
        answerType = spec.question?.answerType,
        expectedAnswerValue = spec.question?.expectedAnswer,
    )
    val record = app.iqTestRunRepository.insert(
        NewIqTestRun(
            benchmark = spec.benchmark.value,
            channelId = spec.channel.id,
            channelName = spec.channel.name.take(100),
            channelKeyId = spec.credential.id,
            channelKeyName = spec.credential.name.take(100),
            model = spec.model,
            upstreamModel = spec.model,
            protocol = spec.protocol.value,
            success = result.success,
            statusCode = result.statusCode,
            latencyMs = result.latencyMs,
            verdict = evaluation.verdict.value,
            prompt = spec.prompt,
            responseText = result.responseText,
            expectedAnswer = evaluation.expectedAnswer,
            matchedAnswer = evaluation.matchedAnswer,
            questionId = spec.question?.id,
            questionTitle = spec.question?.title,
            answerType = spec.question?.answerType,
            expectedAnswerValue = spec.question?.expectedAnswer,
            actualAnswer = evaluation.actualAnswer,
            errorMessage = result.errorMessage,
            usage = result.usage,
            upstreamReportedModel = result.upstreamReportedModel?.take(200),
            judgeId = spec.judge?.id,
            judgeLabel = spec.judge?.displayName?.take(120),
            judgeVerdict = judgeResult?.verdict?.value,
            judgeResultLabel = judgeResult?.label?.take(120),
            judgeReason = judgeResult?.reason,
            judgeScore = judgeResult?.score,
            judgeDetails = judgeResult?.details?.takeIf { it.isNotEmpty() }?.let { details ->
                buildJsonObject { details.forEach { (key, value) -> put(key, value) } }.toString()
            },
            judgeCheckedAt = judgeResult?.let { System.currentTimeMillis() },
        ),
    )
    return record.toResponse(includeDetail = true)
}
