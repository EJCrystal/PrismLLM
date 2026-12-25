package dev.soven.prismllm.api

import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

internal class AdminEvents(maxConnections: Int = 32) {
    private val connections = Semaphore(maxConnections)
    private val logRevision = AtomicLong()
    private val instance = UUID.randomUUID()
    private val providerRevision = AtomicLong()
    private val routingRevision = AtomicLong()

    val requestLogs: Long get() = logRevision.get()
    val providers: Long get() = providerRevision.get()
    val routing: Long get() = routingRevision.get()

    // 重启或切换实例后，即使修订号相同也不能复用上一实例的快照。
    fun providerVersion(revision: Long = providers): String = "$instance:$revision"

    fun requestLogWritten() { logRevision.incrementAndGet() }
    fun providersChanged() { providerRevision.incrementAndGet() }
    fun routingChanged() { routingRevision.incrementAndGet() }
    fun tryConnect(): Boolean = connections.tryAcquire()
    fun disconnect() { connections.release() }
}
