package dev.soven.prismllm.api

import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

internal class AdminEvents(maxConnections: Int = 32) {
    private val connections = Semaphore(maxConnections)
    private val logRevision = AtomicLong()
    private val providerRevision = AtomicLong()

    val requestLogs: Long get() = logRevision.get()
    val providers: Long get() = providerRevision.get()

    fun requestLogWritten() { logRevision.incrementAndGet() }
    fun providersChanged() { providerRevision.incrementAndGet() }
    fun tryConnect(): Boolean = connections.tryAcquire()
    fun disconnect() { connections.release() }
}
