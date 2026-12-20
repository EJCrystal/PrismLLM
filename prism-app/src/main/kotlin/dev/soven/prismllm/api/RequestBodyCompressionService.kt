package dev.soven.prismllm.api

import dev.soven.prismllm.requestlog.infra.RequestBodyCodec
import dev.soven.prismllm.requestlog.persistence.LegacyRequestBodyRow
import dev.soven.prismllm.requestlog.persistence.RequestBodyCompressionStateRecord
import dev.soven.prismllm.requestlog.persistence.RequestBodyCompressionStateRepository
import dev.soven.prismllm.requestlog.persistence.RequestLogRepository
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class RequestBodyCompressionMode(val value: String) {
    VERIFY("verify"),
    COMPRESS("compress"),
    ;

    companion object {
        fun fromValue(value: String): RequestBodyCompressionMode? = entries.firstOrNull { it.value == value }
    }
}

internal data class RequestBodyCompressionStatus(
    val state: String,
    val mode: String?,
    val cursorLogId: Long,
    val scannedRows: Long,
    val processedRows: Long,
    val failedRows: Long,
    val bytesBefore: Long,
    val bytesAfter: Long,
    val lastVerifiedAt: Long?,
    val lastVerifiedRows: Long?,
    val remainingRows: Long,
    val error: String?,
    val updatedAt: Long,
    val completedAt: Long?,
)

/**
 * 历史请求正文压缩维护任务。
 *
 * - verify 只读并做 Base64 解码与 gzip 往返校验，不写正文；
 * - compress 仅在最近一次 verify 完整通过后允许执行；
 * - 每处理一行立即提交游标，进程中止后从最后游标继续；
 * - 每次只取少量行并主动 sleep，避免长时间占用数据库与 CPU。
 */
internal class RequestBodyCompressionService(
    private val requestLogRepository: RequestLogRepository,
    private val stateRepository: RequestBodyCompressionStateRepository,
    private val logger: org.slf4j.Logger = LoggerFactory.getLogger(RequestBodyCompressionService::class.java),
) {
    private val startLock = Mutex()
    private val activeJob = AtomicReference<Job?>(null)
    private val stopRequested = AtomicBoolean(false)

    suspend fun markInterruptedOnStartup() {
        stateRepository.markRunningAsInterrupted(System.currentTimeMillis())
    }

    suspend fun status(): RequestBodyCompressionStatus = startLock.withLock {
        val state = stateRepository.load()
        val normalized = if (state.status == "running" && activeJob.get()?.isActive != true) {
            state.copy(status = "paused", error = "任务未在运行，可手动继续")
        } else {
            state
        }
        normalized.toStatus(requestLogRepository.countLegacyRequestBodyRows())
    }

    suspend fun start(
        mode: RequestBodyCompressionMode,
        batchSize: Int,
        pauseMs: Long,
        scope: CoroutineScope,
    ): RequestBodyCompressionStatus = startLock.withLock {
        require(batchSize in 1..100) { "batchSize must be between 1 and 100" }
        require(pauseMs in 0..5_000) { "pauseMs must be between 0 and 5000" }
        val running = activeJob.get()
        if (running?.isActive == true) {
            throw GatewayError(HttpStatusCode.Conflict, "request_body_compression_running", "正文压缩任务正在运行")
        }
        var current = stateRepository.load()
        if (current.status == "running") {
            stateRepository.markRunningAsInterrupted(System.currentTimeMillis())
            current = stateRepository.load()
        }
        val now = System.currentTimeMillis()
        if (mode == RequestBodyCompressionMode.COMPRESS) {
            val remaining = requestLogRepository.countLegacyRequestBodyRows()
            val verifiedRows = current.lastVerifiedRows
            if (current.lastVerifiedAt == null || verifiedRows == null || remaining > verifiedRows) {
                throw GatewayError(
                    HttpStatusCode.BadRequest,
                    "request_body_compression_not_verified",
                    "请先完成历史正文验证，再执行压缩",
                )
            }
        }
        val fresh = current.copy(
            mode = mode.value,
            status = "running",
            cursorLogId = 0,
            scannedRows = 0,
            processedRows = 0,
            failedRows = 0,
            bytesBefore = 0,
            bytesAfter = 0,
            lastVerifiedAt = if (mode == RequestBodyCompressionMode.VERIFY) null else current.lastVerifiedAt,
            lastVerifiedRows = if (mode == RequestBodyCompressionMode.VERIFY) null else current.lastVerifiedRows,
            error = null,
            startedAt = now,
            updatedAt = now,
            completedAt = null,
        )
        stateRepository.save(fresh)
        stopRequested.set(false)
        activeJob.set(scope.launch { runJob(mode, batchSize, pauseMs) })
        fresh.toStatus(requestLogRepository.countLegacyRequestBodyRows())
    }

    suspend fun resume(
        batchSize: Int,
        pauseMs: Long,
        scope: CoroutineScope,
    ): RequestBodyCompressionStatus = startLock.withLock {
        require(batchSize in 1..100) { "batchSize must be between 1 and 100" }
        require(pauseMs in 0..5_000) { "pauseMs must be between 0 and 5000" }
        val running = activeJob.get()
        if (running?.isActive == true) {
            throw GatewayError(HttpStatusCode.Conflict, "request_body_compression_running", "正文压缩任务正在运行")
        }
        val current = stateRepository.load()
        val staleRunning = current.status == "running" && activeJob.get()?.isActive != true
        if (current.status != "paused" && current.status != "failed" && !staleRunning) {
            throw GatewayError(HttpStatusCode.BadRequest, "request_body_compression_not_resumable", "没有可继续的正文压缩任务")
        }
        val mode = current.mode?.let(RequestBodyCompressionMode::fromValue)
            ?: throw GatewayError(HttpStatusCode.BadRequest, "request_body_compression_mode_missing", "任务缺少模式")
        val now = System.currentTimeMillis()
        val resumed = current.copy(status = "running", error = null, updatedAt = now, completedAt = null)
        stateRepository.save(resumed)
        stopRequested.set(false)
        activeJob.set(scope.launch { runJob(mode, batchSize, pauseMs) })
        resumed.toStatus(requestLogRepository.countLegacyRequestBodyRows())
    }

    suspend fun stop(): RequestBodyCompressionStatus {
        stopRequested.set(true)
        activeJob.get()?.let { if (!it.isActive) activeJob.set(null) }
        return status()
    }

    suspend fun stopAndJoin() {
        stopRequested.set(true)
        activeJob.get()?.cancelAndJoin()
    }

    private suspend fun runJob(mode: RequestBodyCompressionMode, batchSize: Int, pauseMs: Long) {
        var lastState: RequestBodyCompressionStateRecord? = null
        try {
            var state = stateRepository.load()
            lastState = state
            while (true) {
                if (stopRequested.get()) {
                    pause(state)
                    return
                }
                val rows = requestLogRepository.nextLegacyRequestBodyBatch(state.cursorLogId, batchSize)
                if (rows.isEmpty()) {
                    complete(state)
                    return
                }
                for (row in rows) {
                    if (stopRequested.get()) {
                        pause(state)
                        return
                    }
                    state = processRow(mode, state, row)
                    stateRepository.save(state)
                    lastState = state
                    if (pauseMs > 0) delay(pauseMs)
                }
            }
        } catch (cause: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    lastState?.let {
                        stateRepository.save(
                            it.copy(
                                status = "paused",
                                error = "任务已中断，可手动继续",
                                updatedAt = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
            }
            throw cause
        } catch (cause: Throwable) {
            logger.error("request body compression task failed at log id {}", lastState?.cursorLogId, cause)
            runCatching {
                val current = lastState ?: stateRepository.load()
                stateRepository.save(
                    current.copy(
                        status = if (lastState == null) "paused" else "failed",
                        failedRows = if (lastState == null) current.failedRows else current.failedRows + 1,
                        error = (cause.message ?: cause::class.simpleName ?: "未知错误").take(500),
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        } finally {
            activeJob.compareAndSet(currentCoroutineContext()[Job], null)
        }
    }

    private suspend fun processRow(
        mode: RequestBodyCompressionMode,
        state: RequestBodyCompressionStateRecord,
        row: LegacyRequestBodyRow,
    ): RequestBodyCompressionStateRecord {
        val (before, _, gzip) = withContext(Dispatchers.Default) {
            val bytes = try {
                Base64.getDecoder().decode(row.bodyBase64)
            } catch (cause: IllegalArgumentException) {
                throw IllegalStateException("请求日志 ${row.logId} 的 Base64 正文无法解码", cause)
            }
            val raw = bytes.toString(Charsets.UTF_8)
            val compressed = RequestBodyCodec.compress(raw)
            if (RequestBodyCodec.decompress(compressed) != raw) {
                throw IllegalStateException("请求日志 ${row.logId} 的正文 gzip 往返校验失败")
            }
            Triple(bytes, raw, compressed)
        }
        val replaced = if (mode == RequestBodyCompressionMode.COMPRESS) {
            requestLogRepository.replaceLegacyRequestBody(row.logId, gzip)
        } else {
            true
        }
        return state.copy(
            cursorLogId = row.logId,
            scannedRows = state.scannedRows + 1,
            processedRows = state.processedRows + if (replaced) 1 else 0,
            bytesBefore = state.bytesBefore + if (replaced) before.size.toLong() else 0,
            bytesAfter = state.bytesAfter + if (replaced) gzip.size.toLong() else 0,
            error = null,
            updatedAt = System.currentTimeMillis(),
        )
    }

    private suspend fun pause(state: RequestBodyCompressionStateRecord) {
        stateRepository.save(
            state.copy(
                status = "paused",
                error = "任务已暂停，可手动继续",
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    private suspend fun complete(state: RequestBodyCompressionStateRecord) {
        val now = System.currentTimeMillis()
        val completed = state.copy(
            status = "completed",
            error = null,
            updatedAt = now,
            completedAt = now,
            lastVerifiedAt = if (state.mode == RequestBodyCompressionMode.VERIFY.value) now else state.lastVerifiedAt,
            lastVerifiedRows = if (state.mode == RequestBodyCompressionMode.VERIFY.value) state.scannedRows else state.lastVerifiedRows,
        )
        stateRepository.save(completed)
    }

    private fun RequestBodyCompressionStateRecord.toStatus(remainingRows: Long) = RequestBodyCompressionStatus(
        state = status,
        mode = mode,
        cursorLogId = cursorLogId,
        scannedRows = scannedRows,
        processedRows = processedRows,
        failedRows = failedRows,
        bytesBefore = bytesBefore,
        bytesAfter = bytesAfter,
        lastVerifiedAt = lastVerifiedAt,
        lastVerifiedRows = lastVerifiedRows,
        remainingRows = remainingRows,
        error = error,
        updatedAt = updatedAt,
        completedAt = completedAt,
    )
}
