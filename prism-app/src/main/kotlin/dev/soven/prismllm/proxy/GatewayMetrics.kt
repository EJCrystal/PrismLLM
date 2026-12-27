package dev.soven.prismllm.proxy

import dev.soven.prismllm.shared.domain.Usage

import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.binder.MeterBinder
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 网关自有指标。只记录路由与用量维度，不记录调用方密钥或正文。
 *
 * @author 文杰
 * @since 2026-10-21
 */
class GatewayMetrics : AutoCloseable {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    fun keyOutcomeWait(result: String, nanos: Long) {
        registry.timer("gateway_key_outcome_wait", "result", result).record(nanos, TimeUnit.NANOSECONDS)
    }

    /**
     * HikariCP 的线程本地缓存可能比连接池存活更久。关闭时解除转发，避免连接条目
     * 通过 Ktor 注册的 MeterFilter 持有整个应用，同时保留统一的 Prometheus 出口。
     */
    internal val poolRegistry = CompositeMeterRegistry().add(registry)

    private val logger = LoggerFactory.getLogger(GatewayMetrics::class.java)
    private val closeableMeterBinders = mutableListOf<AutoCloseable>()
    /** 已识别为流式的在途请求，包含等待首数据、故障转移和发送响应阶段。 */
    internal val activeStreams = java.util.concurrent.atomic.AtomicInteger()
    private val databaseReadyValue = AtomicReference(0.0)
    private val adminAuditWriteFailures =
        registry.counter("gateway_admin_audit_write_failures_total")
    private val keyAutoDisableFailures =
        registry.counter("gateway_key_auto_disable_write_failures_total")
    private val requestLogWriteFailures =
        registry.counter("gateway_request_log_write_failures_total")
    private val requestLogDropped =
        registry.counter("gateway_request_log_dropped_total")
    private val requestSettlementFailures = listOf("pricing", "quota", "channel_quota", "metrics", "request_log", "durable_write")
        .associateWith { stage ->
            registry.counter("gateway_request_settlement_failures_total", Tags.of("stage", stage))
        }

    init {
        Gauge.builder("gateway_active_streams", activeStreams) { it.get().toDouble() }.register(registry)
        Gauge.builder("gateway_database_ready", databaseReadyValue) { it.get() }
            .description("Database readiness status")
            .register(registry)
    }

    fun request(alias: String, channel: String?, status: Int, durationMs: Long, failed: Boolean) {
        val outcome = if (failed || status >= 400) "error" else "success"
        val tags = Tags.of("alias", alias, "channel", channel ?: "none", "status", status.toString(), "outcome", outcome)
        registry.counter(
            "gateway_requests_total",
            tags,
        ).increment()
        Timer.builder("gateway_request_duration_seconds")
            .description("Complete client request latency")
            .publishPercentileHistogram()
            .tags(tags)
            .register(registry)
            .record(durationMs, TimeUnit.MILLISECONDS)
    }

    /** 记录首 token 延迟，保留 30 秒告警桶以及阈值以上的有限桶。 */
    fun firstToken(alias: String, channel: String, millis: Long) {
        Timer.builder("gateway_ttft_seconds")
            .description("Time to first token")
            .publishPercentileHistogram()
            .serviceLevelObjectives(Duration.ofSeconds(30))
            .maximumExpectedValue(Duration.ofSeconds(120))
            .tags(Tags.of("alias", alias, "channel", channel))
            .register(registry)
            .record(millis, TimeUnit.MILLISECONDS)
    }

    fun usage(alias: String, usage: Usage) {
        usage.input?.let { recordTokens(alias, "input", it) }
        usage.output?.let { recordTokens(alias, "output", it) }
        usage.cached?.let { recordTokens(alias, "cached", it) }
        usage.total?.let { recordTokens(alias, "total", it) }
    }

    fun upstreamError(channel: String, code: String) {
        registry.counter("gateway_upstream_errors_total", Tags.of("channel", channel, "code", code)).increment()
        upstreamAttempt(channel, false)
    }

    fun upstreamRetry(fromChannel: String, toChannel: String, reason: String) {
        registry.counter(
            "gateway_upstream_retries_total",
            Tags.of("from_channel", fromChannel, "to_channel", toChannel, "reason", reason),
        ).increment()
    }

    fun upstreamCooldownSkipped(channel: String) {
        registry.counter("gateway_upstream_cooldown_skips_total", Tags.of("channel", channel)).increment()
    }

    fun upstreamKeyRateLimitSkipped(channel: String, reason: String) {
        registry.counter(
            "gateway_upstream_key_rate_limit_skips_total",
            Tags.of("channel", channel, "reason", reason),
        ).increment()
    }

    fun upstreamCooldownStarted(channel: String, reason: String) {
        registry.counter(
            "gateway_upstream_cooldown_started_total",
            Tags.of("channel", channel, "reason", reason),
        ).increment()
    }

    fun upstreamAttempt(channel: String, healthy: Boolean) {
        registry.counter(
            "gateway_upstream_attempts_total",
            Tags.of("channel", channel, "outcome", if (healthy) "success" else "error"),
        ).increment()
    }

    fun quotaRejection(reason: String) {
        registry.counter("gateway_quota_rejections_total", Tags.of("reason", reason)).increment()
    }

    fun requestSettlementFailed(stage: String) {
        checkNotNull(requestSettlementFailures[stage]) { "unknown request finalization stage" }.increment()
    }

    fun requestLogWriteFailed() {
        requestLogWriteFailures.increment()
    }

    fun requestLogDropped() {
        requestLogDropped.increment()
    }

    fun notificationObservationDropped() {
        registry.counter("gateway_notification_observations_dropped_total").increment()
    }

    fun notificationFailed(stage: String) {
        registry.counter("gateway_notification_failures_total", Tags.of("stage", stage)).increment()
    }

    fun notificationDelivery(status: String) {
        registry.counter("gateway_notification_deliveries_total", Tags.of("status", status)).increment()
    }

    fun protocolConversion(from: String, to: String) {
        registry.counter(
            "gateway_protocol_conversions_total",
            Tags.of("from", from, "to", to),
        ).increment()
    }

    fun protocolConversionFailed(from: String, to: String, reason: String) {
        registry.counter(
            "gateway_protocol_conversion_failures_total",
            Tags.of("from", from, "to", to, "reason", reason),
        ).increment()
    }

    fun adminAuditWriteFailed() {
        adminAuditWriteFailures.increment()
    }

    fun keyAutoDisableWriteFailed() {
        keyAutoDisableFailures.increment()
    }

    fun keyAutoDisabled(channel: String, reason: String) {
        registry.counter("gateway_key_auto_disabled_total", Tags.of("channel", channel, "reason", reason)).increment()
    }

    fun databaseReady(ready: Boolean) {
        databaseReadyValue.set(if (ready) 1.0 else 0.0)
    }

    private fun recordTokens(alias: String, kind: String, value: Long) {
        registry.summary("gateway_tokens", Tags.of("alias", alias, "kind", kind)).record(value.toDouble())
    }

    fun scrape(): String = registry.scrape()

    internal fun ownMeterBinders(binders: List<MeterBinder>) {
        closeableMeterBinders.addAll(binders.filterIsInstance<AutoCloseable>())
    }

    override fun close() {
        poolRegistry.remove(registry)
        poolRegistry.close()
        val bindersToClose = closeableMeterBinders.toList()
        closeableMeterBinders.clear()
        bindersToClose.forEach { binder ->
            runCatching { binder.close() }.onFailure { logger.warn("failed to close metrics binder", it) }
        }
        registry.close()
    }
}
