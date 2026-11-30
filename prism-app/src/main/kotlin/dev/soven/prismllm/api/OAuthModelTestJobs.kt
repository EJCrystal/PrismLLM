package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.serviceUnavailable
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

@Serializable
internal data class OAuthModelTestJobResponse(
    val jobId: String,
    val status: String,
    val result: ChannelModelTestResponse? = null,
    val errorMessage: String? = null,
)

internal class OAuthModelTestJobs(
    parent: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val retentionMs: Long = 600_000,
    private val capacity: Int = 64,
) {
    private data class Entry(
        val owner: String,
        val accountId: String,
        val request: ChannelModelTestRequest,
        var snapshot: OAuthModelTestJobResponse,
        var completedAt: Long? = null,
    )

    private val logger = LoggerFactory.getLogger(OAuthModelTestJobs::class.java)
    private val lifetime = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + lifetime)
    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun start(
        owner: String,
        accountId: String,
        jobId: String,
        request: ChannelModelTestRequest,
        execute: suspend () -> ChannelModelTestResponse,
    ): OAuthModelTestJobResponse {
        prune()
        if (!lifetime.isActive) throw serviceUnavailable("model_test_stopping", "测试服务正在停止")
        entries[jobId]?.let { existing ->
            if (existing.owner != owner || existing.accountId != accountId || existing.request != request) {
                throw GatewayError(HttpStatusCode.Conflict, "model_test_id_conflict", "测试 ID 已被其他请求使用，请勿复用", "invalid_request_error")
            }
            return existing.snapshot
        }
        if (entries.size >= capacity) {
            throw serviceUnavailable("model_test_capacity", "暂存测试任务已满，请稍后重试")
        }
        val entry = Entry(owner, accountId, request, OAuthModelTestJobResponse(jobId, "running"))
        entries[jobId] = entry
        scope.launch {
            try {
                finish(entry, OAuthModelTestJobResponse(jobId, "completed", result = execute()))
            } catch (cause: CancellationException) {
                finish(entry, OAuthModelTestJobResponse(jobId, "failed", errorMessage = "测试已停止，执行结果未确认，请勿自动重试"))
                throw cause
            } catch (cause: Exception) {
                logger.warn("OAuth model test failed, jobId={}, exceptionType={}", jobId, cause.javaClass.simpleName)
                finish(entry, OAuthModelTestJobResponse(jobId, "failed", errorMessage = "未能取得测试结果，请查看服务端日志；请勿自动重试"))
            }
        }
        return entry.snapshot
    }

    @Synchronized
    fun find(owner: String, accountId: String, jobId: String): OAuthModelTestJobResponse? {
        prune()
        return entries[jobId]?.takeIf { it.owner == owner && it.accountId == accountId }?.snapshot
    }

    suspend fun close() = lifetime.cancelAndJoin()

    @Synchronized
    private fun finish(entry: Entry, snapshot: OAuthModelTestJobResponse) {
        entry.snapshot = snapshot
        entry.completedAt = now()
    }

    private fun prune() {
        val cutoff = now() - retentionMs
        entries.entries.removeIf { (_, entry) -> entry.completedAt?.let { it <= cutoff } == true }
    }
}
