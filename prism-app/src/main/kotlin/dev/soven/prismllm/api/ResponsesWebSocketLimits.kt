package dev.soven.prismllm.api

import dev.soven.prismllm.proxy.GatewayMetrics
import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.serviceUnavailable
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Job
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
internal data class SocketSnapshot(val limit: Int, val perKeyLimit: Int, val sessions: List<SocketSummary>)

@Serializable
internal data class SocketSummary(
    val id: String, val clientKeyId: String, val channel: String?, val active: Boolean, val turns: Long, val ageMs: Long,
)

internal class SocketSlot(private val keyId: String, private val job: Job) {
    val id = UUID.randomUUID().toString()
    private val start = System.nanoTime()
    @Volatile var channel: String? = null
    @Volatile var active = false
    @Volatile var turns = 0L
    @Volatile private var handler: Job? = null
    @Volatile private var stopping = false

    fun attach(session: Job) {
        handler = session
        if (stopping) session.cancel()
    }
    fun stop() {
        stopping = true
        (handler ?: job).cancel()
    }
    fun view() = SocketSummary(id, keyId, channel, active, turns, (System.nanoTime() - start) / 1_000_000)
}

/** 连接名额独立于每轮的请求配额，覆盖握手、等待首帧和轮次之间的空闲期。 */
internal class ResponsesWebSocketLimits(private val totalLimit: Int, private val keyLimit: Int, private val metrics: GatewayMetrics) {
    private val byKey = mutableMapOf<String, Int>()
    private val slots = mutableMapOf<String, SocketSlot>()

    init {
        metrics.registry.gauge("gateway_responses_ws_connections", this) { it.count().toDouble() }
        metrics.registry.gauge("gateway_responses_ws_active", this) { it.count(true).toDouble() }
        metrics.registry.gauge("gateway_responses_ws_limit", this) { it.totalLimit.toDouble() }
    }

    @Synchronized private fun count(activeOnly: Boolean = false) = if (activeOnly) slots.values.count { it.active } else slots.size
    @Synchronized fun snapshot() = SocketSnapshot(totalLimit, keyLimit, slots.values.map { it.view() })
    fun disconnect(id: String): Boolean {
        val slot = synchronized(this) { slots[id] } ?: return false
        slot.stop()
        return true
    }

    @Synchronized
    fun acquire(keyId: String, maxConcurrentRequests: Int?, callJob: Job): SocketSlot {
        val count = byKey[keyId] ?: 0
        if (count >= minOf(keyLimit, maxConcurrentRequests ?: keyLimit)) {
            metrics.registry.counter("gateway_responses_ws_rejections", "reason", "key").increment()
            throw GatewayError(HttpStatusCode.TooManyRequests, "key_websocket_limit_exceeded", "调用方 WebSocket 连接已满", "rate_limit_error")
        }
        if (slots.size >= totalLimit) {
            metrics.registry.counter("gateway_responses_ws_rejections", "reason", "instance").increment()
            throw serviceUnavailable("websocket_capacity_exceeded", "网关 WebSocket 连接已满")
        }
        byKey[keyId] = count + 1
        val slot = SocketSlot(keyId, callJob)
        slots[slot.id] = slot
        // Netty 的升级请求等待 WebSocket 会话结束。绑定请求 Job，握手失败和取消也会释放。
        callJob.invokeOnCompletion { release(keyId, slot.id) }
        return slot
    }

    @Synchronized
    private fun release(keyId: String, id: String) {
        val count = byKey.getValue(keyId)
        if (count == 1) byKey.remove(keyId) else byKey[keyId] = count - 1
        slots.remove(id)
    }
}
