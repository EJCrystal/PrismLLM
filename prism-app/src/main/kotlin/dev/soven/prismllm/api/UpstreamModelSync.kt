package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.oauth.domain.OAuthAccountModelCatalogEntry
import dev.soven.prismllm.oauth.domain.OAuthAccountRecord
import dev.soven.prismllm.oauth.domain.OAuthAuthState
import dev.soven.prismllm.oauth.infra.OAuthRefreshException
import dev.soven.prismllm.oauth.infra.proxyAddress
import dev.soven.prismllm.oauth.supportsAutomaticModelSync
import dev.soven.prismllm.proxy.codeassist.AntigravityModels
import dev.soven.prismllm.proxy.fetchUpstreamModels
import dev.soven.prismllm.proxy.validSyncModelId
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.OAuthProvider
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import io.ktor.http.HttpStatusCode
import java.time.Duration
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

private const val MODEL_SYNC_FALLBACK_DELAY_MS = 5 * 60_000L
private const val MODEL_REFRESH_TIMEOUT_MS = 60_000L
private const val SYNC_PARALLELISM = 4
private val modelSyncLogger = LoggerFactory.getLogger("UpstreamModelSync")

internal fun startUpstreamModelSync(app: GatewayApplication, scope: CoroutineScope): Job = scope.launch {
    while (isActive) {
        val expression = loadModelSyncExpression(app)
        val now = ZonedDateTime.now()
        var next = expression.nextAfter(now)
        if (next == null) {
            modelSyncLogger.warn("Upstream model sync cron has no future occurrence; falling back to the default")
            next = CronExpression.parse(CronExpression.DEFAULT_EXPRESSION).nextAfter(now)
        }
        if (next == null) {
            modelSyncLogger.warn("Upstream model sync default cron has no future occurrence; retrying in 5 minutes")
            waitForModelSyncReschedule(app, MODEL_SYNC_FALLBACK_DELAY_MS)
            continue
        }

        val waitMs = Duration.between(now, next).toMillis().coerceAtLeast(0)
        if (waitMs > 0 && waitForModelSyncReschedule(app, waitMs)) continue
        if (!isActive) break
        try {
            syncUpstreamModelsOnce(app)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            modelSyncLogger.warn("Could not load upstream model sync targets ({})", cause.javaClass.simpleName)
        }
    }
}

private suspend fun loadModelSyncExpression(app: GatewayApplication): CronExpression {
    val raw = try {
        app.upstreamModelSyncSettingsRepository.load().cronExpression
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        modelSyncLogger.warn("Could not load upstream model sync cron; using default ({})", cause.javaClass.simpleName)
        CronExpression.DEFAULT_EXPRESSION
    }
    return try {
        CronExpression.parse(raw)
    } catch (cause: IllegalArgumentException) {
        modelSyncLogger.warn("Invalid upstream model sync cron; using default ({})", cause.message)
        CronExpression.parse(CronExpression.DEFAULT_EXPRESSION)
    }
}

private suspend fun waitForModelSyncReschedule(app: GatewayApplication, waitMs: Long): Boolean =
    withTimeoutOrNull(waitMs) {
        app.awaitUpstreamModelSyncReschedule()
        true
    } ?: false

internal suspend fun syncUpstreamModelsOnce(app: GatewayApplication) {
    val channels = app.channelRepository.list().filter { it.enabled && !it.isProviderChannel }
    val keyTargets = channels.flatMap { channel ->
        channel.keys.filter { it.autoSyncModels && it.enabled }.map { channel to it }
    }
    keyTargets.chunked(SYNC_PARALLELISM).forEach { batch ->
        coroutineScope {
            batch.forEach { (channel, key) ->
                launch {
                    syncTarget("channel key", key.id) {
                        syncChannelKeyModels(app, channel, key)
                    }
                }
            }
        }
    }

    val accounts = app.oauthAccountRepository.listForModelSync().filter { it.supportsAutomaticModelSync() }
    accounts.chunked(SYNC_PARALLELISM).forEach { batch ->
        coroutineScope {
            batch.forEach { account ->
                launch {
                    syncTarget("subscription account", account.id) {
                        syncFollowingOAuthModels(app, account)
                    }
                }
            }
        }
    }
}

private suspend fun syncTarget(kind: String, id: String, sync: suspend () -> Unit) {
    try {
        sync()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        val code = (cause as? GatewayError)?.code
        if (code == "model_sync_in_progress" || code == "model_sync_unavailable" || code == "model_sync_source_changed") return
        modelSyncLogger.warn("Upstream model sync failed: {} {} ({})", kind, id, code ?: cause.javaClass.simpleName)
    }
}

internal suspend fun syncChannelKeyModels(app: GatewayApplication, channel: ChannelRecord, key: ChannelKeyRecord): Set<String> =
    withModelSync(app, "channel-key:${key.id}") {
        if (!channel.enabled || channel.isProviderChannel || !key.enabled || !key.autoSyncModels) {
            throw badRequest("model_sync_unavailable", "请先启用渠道、密钥和定时同步")
        }
        if (app.channelRepository.inTransaction { app.oauthAccountRepository.hasChannelBindingsInTransaction(channel.id) }) {
            throw badRequest("model_sync_unavailable", "关联了订阅账号的自建渠道不支持按密钥同步")
        }
        val models = withUpstreamClient(app, channelEgressProxy(app, channel, key)) { client ->
            fetchUpstreamModels(
                channel, key, app.oauthTokenService, client, authorizedOnly = false,
                globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                strictCatalog = true,
            ).map { it.id }.toSet()
        }
        if (models.isEmpty()) throw unavailableModelCatalog()
        val saved = app.channelRepository.inTransaction {
            app.channelRepository.syncKeyModelsInTransaction(channel, key, models) {
                app.oauthAccountRepository.hasChannelBindingsInTransaction(channel.id)
            }
        }
        if (!saved) throw modelSyncSourceChanged()
        models
    }

internal suspend fun syncFollowingOAuthModels(app: GatewayApplication, account: OAuthAccountRecord): List<OAuthAccountModelCatalogEntry> =
    withModelSync(app, "oauth-account:${account.id}") {
        if (!account.enabled || !account.autoSyncModels || account.authState != OAuthAuthState.ACTIVE || !account.supportsAutomaticModelSync()) {
            throw badRequest("model_sync_unavailable", "请确认账号已启用、授权有效且支持定时同步")
        }
        val channel = account.channelIds.singleOrNull()?.let { app.channelRepository.find(it) }
            ?.takeIf { it.enabled && it.isProviderChannel && it.provider == account.provider }
            ?: throw badRequest("model_sync_unavailable", "订阅账号的端点渠道未启用或未关联")
        val fetched = fetchOAuthModelCatalog(app, account, channel, followUpstream = true)
        if (!app.providerChannelProvisioner.syncModelCatalog(account.id, fetched.entries, scheduledSource = account)) {
            throw modelSyncSourceChanged()
        }
        // 账号目录保存成功后再发布数据面快照；来源校验失败时保留旧快照。
        fetched.snapshot?.let { snapshot ->
            app.codeAssistModelCatalog.remember(snapshot.project, snapshot.tier, snapshot.raw)
        }
        fetched.entries
    }

private suspend fun <Result : Any> withModelSync(app: GatewayApplication, target: String, sync: suspend () -> Result): Result {
    if (!app.upstreamModelSyncInFlight.add(target)) {
        throw GatewayError(
            HttpStatusCode.Conflict, "model_sync_in_progress", "此凭据正在同步模型，请稍后再试", "invalid_request_error",
        )
    }
    try {
        return withTimeoutOrNull(90_000L) { sync() } ?: throw GatewayError(
            HttpStatusCode.GatewayTimeout, "model_catalog_timeout", "读取上游模型目录超时", "timeout_error", retryable = true,
        )
    } finally {
        app.upstreamModelSyncInFlight.remove(target)
    }
}

private fun modelSyncSourceChanged() = GatewayError(
    HttpStatusCode.Conflict, "model_sync_source_changed", "同步期间配置或目录已变化，请刷新后重试", "invalid_request_error",
)

/** 抓取结果；严格拉取的原始目录要等账号目录保存成功后再发布为数据面快照。 */
internal data class FetchedOAuthModelCatalog(
    val entries: List<OAuthAccountModelCatalogEntry>,
    val snapshot: PendingCatalogSnapshot? = null,
)

internal data class PendingCatalogSnapshot(
    val project: String,
    val tier: String,
    val raw: List<AntigravityModels.Model>,
)

internal suspend fun fetchOAuthModelCatalog(
    app: GatewayApplication,
    account: OAuthAccountRecord,
    channel: ChannelRecord,
    followUpstream: Boolean = false,
): FetchedOAuthModelCatalog {
    val token = try {
        app.oauthTokenService.accessToken(account.id)
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        throw GatewayError(
            HttpStatusCode.BadGateway, "oauth_credential_unavailable",
            "读取账号凭据失败: " + (cause.message ?: cause::class.simpleName), "upstream_error", retryable = true,
        )
    } ?: throw badRequest("oauth_credential_unavailable", "账号还没有可用的 access token")
    val proxy = try {
        proxyAddress(account.proxyUrl, app.config.oauth.proxyAllowedHosts)
    } catch (cause: OAuthRefreshException) {
        throw badRequest("invalid_oauth_proxy", cause.message ?: "账号代理地址无效")
    }
    val fetched = withTimeoutOrNull(MODEL_REFRESH_TIMEOUT_MS) {
        when (account.provider) {
            OAuthProvider.CHATGPT -> FetchedOAuthModelCatalog(
                fetchUpstreamModels(
                    channel.baseUrl, token.accessToken, upstreamClient(app, proxy), channel.authTypeFor(GatewayProtocol.RESPONSES),
                    protocol = GatewayProtocol.RESPONSES,
                    globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                    channelOverrides = channel.requestOverrides,
                    headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                    strictCatalog = followUpstream,
                ).map { OAuthAccountModelCatalogEntry(upstreamModel = it.id, displayName = it.name) },
            )
            else -> {
                val probe = app.codeAssistProjectResolver.probe(account, token.accessToken, proxy, allowOnboarding = !followUpstream)
                if (followUpstream && probe.project.isNullOrBlank()) throw unavailableModelCatalog()
                val project = probe.project.orEmpty()
                val catalog = app.codeAssistModelCatalog.fetchFor(
                    token.accessToken, project, probe.tiers(), proxy, useCache = !followUpstream,
                )
                FetchedOAuthModelCatalog(
                    entries = catalog.models.map { model ->
                        val upstream = catalog.upstreamId(model)
                        OAuthAccountModelCatalogEntry(upstreamModel = upstream, canonicalModelId = model.id.takeIf { it != upstream })
                    },
                    snapshot = if (followUpstream) PendingCatalogSnapshot(project, catalog.tier, catalog.raw) else null,
                )
            }
        }
    } ?: throw GatewayError(
        HttpStatusCode.GatewayTimeout, "model_catalog_timeout", "读取上游模型目录超时", "timeout_error", retryable = true,
    )
    val entries = fetched.entries
    if (entries.isEmpty() || (followUpstream && entries.any { !validSyncModelId(it.upstreamModel) ||
            (it.canonicalModelId != null && !validSyncModelId(it.canonicalModelId.orEmpty())) })) {
        throw unavailableModelCatalog()
    }
    return fetched
}

private fun unavailableModelCatalog() = GatewayError(
    HttpStatusCode.BadGateway, "model_catalog_unavailable", "上游没有返回可用模型", "upstream_error", retryable = true,
)
