package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.authTypeFor
import dev.soven.prismllm.proxy.fetchUpstreamModels
import dev.soven.prismllm.proxy.validSyncModelId
import dev.soven.prismllm.shared.domain.GatewayProtocol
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
    val channels = app.channelRepository.list().filter { it.enabled }
    val keyTargets = channels.flatMap { channel ->
        channel.keys.filter { it.autoSyncModels && it.enabled }.map { channel to it }
    }
    keyTargets.chunked(SYNC_PARALLELISM).forEach { batch ->
        coroutineScope {
            batch.forEach { (channel, key) ->
                launch {
                    syncTarget("channel key", key.id) {
                        syncChannelKeyModels(app, channel, key)
                        // 定时同步不经过管理面写入钩子，事务成功提交后再通知订阅者。
                        app.adminEvents.providersChanged()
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
        if (!channel.enabled || !key.enabled || !key.autoSyncModels) {
            throw badRequest("model_sync_unavailable", "请先启用渠道、密钥和定时同步")
        }
        val models = withUpstreamClient(app, channelEgressProxy(app, channel, key)) { client ->
            fetchUpstreamModels(
                channel, key, app.channelCredentials, client, authorizedOnly = false,
                globalOverrides = app.upstreamRequestSettingsRepository.load().overrides,
                headerProfiles = app.upstreamHeaderCatalogService.profiles(),
                strictCatalog = true,
            ).map { it.id }.toSet()
        }
        if (models.isEmpty()) throw unavailableModelCatalog()
        val saved = app.channelRepository.inTransaction {
            app.channelRepository.syncKeyModelsInTransaction(channel, key, models)
        }
        if (!saved) throw modelSyncSourceChanged()
        models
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

private fun unavailableModelCatalog() = GatewayError(
    HttpStatusCode.BadGateway, "model_catalog_unavailable", "上游没有返回可用模型", "upstream_error", retryable = true,
)
