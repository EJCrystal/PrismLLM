package dev.soven.prismllm.db

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull

internal class DatabaseReadinessProbe(
    private val timeoutMs: Long = 1_000,
    private val check: () -> Boolean,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pending: Deferred<Boolean>? = null
    private var closed = false

    suspend fun ping(): Boolean {
        val probe = synchronized(this) {
            if (closed) return false
            pending?.takeUnless { it.isCompleted }
                ?: scope.async { runCatching(check).getOrDefault(false) }.also { pending = it }
        }
        return withTimeoutOrNull(timeoutMs) { probe.await() } ?: false
    }

    override fun close() {
        synchronized(this) { closed = true }
        scope.cancel()
    }
}
