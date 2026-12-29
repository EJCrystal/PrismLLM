package dev.soven.prismllm.requestlog.infra

import dev.soven.prismllm.requestlog.domain.CleanupResult
import dev.soven.prismllm.requestlog.domain.RetentionPolicy
import dev.soven.prismllm.requestlog.domain.retentionCutoff
import dev.soven.prismllm.shared.domain.nextOccurrenceAfter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/** 请求日志保留清理。按批次删除，避免一次大事务影响数据面。 */
class LogRetentionService(
    private val deleteBatch: suspend (Long, Int) -> CleanupResult,
    policy: RetentionPolicy,
    private val now: () -> Long = System::currentTimeMillis,
    private val cleanupAuxiliary: suspend (Long) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(LogRetentionService::class.java)
    private val running = AtomicBoolean(false)
    private val cleanupMutex = Mutex()
    @Volatile
    private var policy = policy

    val scheduledCleanupRunning: Boolean
        get() = running.get()

    fun currentPolicy(): RetentionPolicy = policy

    fun updatePolicy(policy: RetentionPolicy) {
        this.policy = policy
    }

    suspend fun cleanExpired(): CleanupResult = cleanupMutex.withLock {
        val policy = currentPolicy()
        val cutoff = retentionCutoff(now(), policy.retentionDays)
        var total = 0L
        try {
            while (true) {
                val result = deleteBatch(cutoff, policy.batchSize)
                total += result.deleted
                if (result.deleted < policy.batchSize) break
            }
            try {
                cleanupAuxiliary(cutoff)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                logger.warn("auxiliary retention cleanup failed, cutoff={}", cutoff, cause)
            }
            logger.info("request log cleanup completed, deleted={}, cutoff={}", total, cutoff)
            CleanupResult(total, cutoff)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            logger.error("request log cleanup failed, totalDeleted={}, cutoff={}", total, cutoff, cause)
            throw cause
        }
    }

    fun start(scope: CoroutineScope): Job? {
        val schedule = currentPolicy()
        if (!schedule.cleanupEnabled || !running.compareAndSet(false, true)) return null
        logger.info("request log scheduled cleanup started")
        return scope.launch {
            while (isActive) {
                // 每日模式在首次启动和改期时都等待下一个时刻，避免保存设置时立即删除日志。
                schedule.dailyCleanup?.let {
                    val current = now()
                    delay(it.nextOccurrenceAfter(current) - current)
                }
                try {
                    cleanExpired()
                } catch (cause: CancellationException) {
                    throw cause
                } catch (_: Throwable) {
                    // Retry on the next interval; failures are logged by cleanExpired.
                }
                if (schedule.dailyCleanup == null) delay(schedule.cleanupIntervalMs)
            }
        }.also { job ->
            // Completion handlers also run when cancellation prevents the body from starting.
            job.invokeOnCompletion {
                running.set(false)
                logger.info("request log scheduled cleanup stopped")
            }
        }
    }
}
