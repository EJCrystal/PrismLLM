package dev.soven.prismllm.api

import java.util.TreeMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal enum class OutcomeWait { NONE, CONFIRMED, TIMEOUT, FAILURE_PENDING, DATABASE_UNAVAILABLE }

/**
 * 按落盘顺序保存补偿事件，同时维护准入检查所需的索引。重启时按文件名顺序重建。
 * 仅在复制索引快照时持锁，磁盘和数据库操作都在锁外执行。
 */
internal class PendingWrites {
    private data class Window(val key: String, val revision: Long, val period: Long, val channel: Boolean)

    private val ordered = TreeMap<String, DurableWritePayload>()
    private val byWindow = mutableMapOf<Window, MutableSet<String>>()
    private val outcomes = mutableMapOf<String, MutableSet<String>>()
    private val databaseBlocked = mutableSetOf<String>()
    private val drained = mutableMapOf<String, CompletableDeferred<OutcomeWait>>()

    /** 仅为正常成功结果留一个短暂的确认窗口。不可在密钥读锁内等待写入。 */
    suspend fun awaitSuccess(key: String, remainingMs: Long): OutcomeWait {
        val done = synchronized(this) {
            val pending = outcomes[key] ?: return OutcomeWait.NONE
            if (key in databaseBlocked) return OutcomeWait.DATABASE_UNAVAILABLE
            if (pending.any { ordered.getValue(it).signalType != "success" }) return OutcomeWait.FAILURE_PENDING
            drained.getOrPut(key) { CompletableDeferred() }
        }
        return withTimeoutOrNull(remainingMs) { done.await() } ?: OutcomeWait.TIMEOUT
    }

    fun databaseUnavailable(key: String) {
        synchronized(this) {
            if (key !in outcomes) return
            databaseBlocked.add(key)
            drained.remove(key)
        }?.complete(OutcomeWait.DATABASE_UNAVAILABLE)
    }

    private val byId = mutableMapOf<String, MutableSet<String>>()

    /** 同一事件可能包含多次渠道扣费；同一窗口只索引一次。兼容旧单渠道事件。 */
    private fun windows(event: DurableWritePayload): Set<Window> = buildSet {
        if (event.kind != "request") return@buildSet
        val charged = event.tokens > 0 || event.usdCost.toBigDecimal().signum() > 0
        if (charged && event.clientKeyId != null && event.period != null) {
            add(Window(event.clientKeyId, event.quotaRevision, event.period, false))
        }
        if (event.channelQuotaCharges.isNotEmpty()) {
            for (charge in event.channelQuotaCharges) {
                if (charge.tokens > 0 || charge.usdCost.toBigDecimal().signum() > 0) {
                    add(Window(charge.channelKeyId, charge.resetRevision, charge.period, true))
                }
            }
        } else if (charged && event.channelQuotaKeyId != null && event.channelQuotaPeriod != null) {
            add(Window(event.channelQuotaKeyId, event.channelQuotaRevision, event.channelQuotaPeriod, true))
        }
    }

    fun add(file: String, event: DurableWritePayload) {
        val waiter = synchronized(this) {
            ordered[file] = event
            byId.getOrPut(event.id) { linkedSetOf() }.add(file)
            for (window in windows(event)) byWindow.getOrPut(window) { linkedSetOf() }.add(file)
            if (event.kind != "outcome" || event.keyId == null) return
            outcomes.getOrPut(event.keyId) { linkedSetOf() }.add(file)
            if (event.signalType != "success") drained.remove(event.keyId) else null
        }
        waiter?.complete(OutcomeWait.FAILURE_PENDING)
    }

    @Synchronized
    fun remove(file: String): CompletableDeferred<OutcomeWait>? {
        val event = ordered.remove(file) ?: return null
        fun <K> MutableMap<K, MutableSet<String>>.unlink(key: K) {
            val files = get(key) ?: return
            files.remove(file)
            if (files.isEmpty()) remove(key)
        }
        byId.unlink(event.id)
        for (window in windows(event)) byWindow.unlink(window)
        val key = event.keyId?.takeIf { event.kind == "outcome" } ?: return null
        databaseBlocked.remove(key)
        outcomes.unlink(key)
        return if (key !in outcomes) drained.remove(key) else null
    }

    @Synchronized fun getValue(file: String) = ordered.getValue(file)
    @Synchronized fun contains(file: String, id: String) = ordered[file]?.id == id
    @Synchronized fun count() = ordered.size
    @Synchronized fun pending(id: String) = byId.containsKey(id)
    @Synchronized fun hasOutcome(key: String) = outcomes.containsKey(key)
    @Synchronized fun lastFile(): String? = ordered.lastEntry()?.key
    @Synchronized fun oldestMillis(now: Long): Long = ordered.firstEntry()?.value?.let { (now - it.createdAt).coerceAtLeast(0) } ?: 0L

    @Synchronized
    fun quota(key: String, revision: Long, period: Long, channel: Boolean) =
        byWindow[Window(key, revision, period, channel)].orEmpty().map { ordered.getValue(it) }

    /** 以本轮开始时的队尾为界，避免新写入无限延长一次回放。 */
    @Synchronized
    fun batch(after: String?, end: String, limit: Int): List<String> {
        val remaining = if (after == null) ordered else ordered.tailMap(after, false)
        return remaining.headMap(end, true).keys.asSequence().take(limit).toList()
    }

    /** 同一密钥只允许最早未确认的结果入库，独立密钥可越过尚未恢复的事件。 */
    @Synchronized
    fun ready(file: String): DurableWritePayload? {
        val event = ordered[file] ?: return null
        if (event.kind == "outcome" && event.keyId != null && outcomes[event.keyId]?.firstOrNull() != file) return null
        return event
    }

    @Synchronized
    fun immediate(event: DurableWritePayload, limit: Int): List<String> {
        val file = byId[event.id]?.lastOrNull() ?: return emptyList()
        if (event.kind != "outcome" || event.keyId == null) return listOf(file)
        return outcomes[event.keyId].orEmpty().asSequence().takeWhile { it <= file }.take(limit).toList()
    }
}
