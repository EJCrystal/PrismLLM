package dev.soven.prismllm.resilience

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class KeyAvailabilityGate {
    private class State {
        var readers: Int = 0
        var writerActive: Boolean = false
        var waitingWriters: Int = 0
        var changed = CompletableDeferred<Unit>()
    }

    private val mutex = Mutex()
    private val states = ConcurrentHashMap<String, State>()

    suspend fun <T> withReader(keyId: String, block: suspend () -> T): T {
        val state = stateFor(keyId)
        while (true) {
            val waitFor = mutex.withLock {
                if (!state.writerActive && state.waitingWriters == 0) {
                    state.readers += 1
                    null
                } else {
                    state.changed
                }
            }
            if (waitFor == null) break
            waitFor.await()
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    state.readers -= 1
                    if (state.readers == 0) signal(state)
                }
            }
        }
    }

    /**
     * 只在没有读者和写者时取得写锁；否则立即返回 null。
     * 补偿回放用它避免在全局回放锁内等待长流排空。
     */
    suspend fun <T> tryWithWriter(keyId: String, block: suspend () -> T): T? {
        val state = stateFor(keyId)
        val acquired = mutex.withLock {
            if (!state.writerActive && state.readers == 0) {
                state.writerActive = true
                true
            } else {
                false
            }
        }
        if (!acquired) return null
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    state.writerActive = false
                    signal(state)
                }
            }
        }
    }

    suspend fun <T> withWriter(keyId: String, block: suspend () -> T): T {
        val state = stateFor(keyId)
        mutex.withLock { state.waitingWriters += 1 }
        var acquired = false
        try {
            while (true) {
                val waitFor = mutex.withLock {
                    if (!state.writerActive && state.readers == 0) {
                        state.waitingWriters -= 1
                        state.writerActive = true
                        acquired = true
                        null
                    } else {
                        state.changed
                    }
                }
                if (waitFor == null) break
                waitFor.await()
            }
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (acquired) {
                        state.writerActive = false
                        signal(state)
                    } else {
                        state.waitingWriters -= 1
                        signal(state)
                    }
                }
            }
        }
    }

    private fun stateFor(keyId: String): State = states.computeIfAbsent(keyId) { State() }

    private fun signal(state: State) {
        val previous = state.changed
        state.changed = CompletableDeferred()
        previous.complete(Unit)
    }
}
