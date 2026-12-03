package dev.soven.prismllm.admin.persistence

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update

data class FingerprintTestJobRecord(
    val jobId: String,
    val status: String,
    val requestJson: String,
    val runId: Long?,
    val error: String?,
    val createdAt: Long,
)

class FingerprintTestJobRepository(private val database: Database) {
    suspend fun create(jobId: String, requestJson: String): Boolean = suspendTransaction(database) {
        FingerprintTestJobs.insertIgnore {
            it[FingerprintTestJobs.jobId] = jobId
            it[status] = "running"
            it[FingerprintTestJobs.requestJson] = requestJson
            it[createdAt] = System.currentTimeMillis()
        }.insertedCount > 0
    }

    suspend fun find(jobId: String): FingerprintTestJobRecord? = suspendTransaction(database) {
        findInTransaction(jobId)?.let { record ->
            if (record.status == "running" && record.createdAt <= System.currentTimeMillis() - STALE_AFTER_MS) {
                expire(jobId)
                findInTransaction(jobId)
            } else {
                record
            }
        }
    }

    private fun findInTransaction(jobId: String): FingerprintTestJobRecord? =
        FingerprintTestJobs.selectAll().where { FingerprintTestJobs.jobId eq jobId }.singleOrNull()?.let { row ->
            FingerprintTestJobRecord(
                jobId = row[FingerprintTestJobs.jobId],
                status = row[FingerprintTestJobs.status],
                requestJson = row[FingerprintTestJobs.requestJson],
                runId = row[FingerprintTestJobs.runId],
                error = row[FingerprintTestJobs.error],
                createdAt = row[FingerprintTestJobs.createdAt],
            )
        }

    /** 只终止超过采样上限仍未完成的任务；滚动更新期间其他实例仍在执行的任务不会被误标失败。 */
    private fun expire(jobId: String) {
        FingerprintTestJobs.update({
            (FingerprintTestJobs.jobId eq jobId) and (FingerprintTestJobs.status eq "running")
        }) {
            it[status] = "failed"
            it[error] = STALE_ERROR
            it[completedAt] = System.currentTimeMillis()
        }
    }

    suspend fun fail(jobId: String, error: String) = suspendTransaction(database) {
        FingerprintTestJobs.update({ (FingerprintTestJobs.jobId eq jobId) and (FingerprintTestJobs.status eq "running") }) {
            it[status] = "failed"
            it[FingerprintTestJobs.error] = error.take(300).ifBlank { "指纹检测任务失败" }
            it[completedAt] = System.currentTimeMillis()
        }
    }

    suspend fun interruptRunning() = suspendTransaction(database) {
        FingerprintTestJobs.update({
            (FingerprintTestJobs.status eq "running") and
                (FingerprintTestJobs.createdAt lessEq System.currentTimeMillis() - STALE_AFTER_MS)
        }) {
            it[status] = "failed"
            it[error] = STALE_ERROR
            it[completedAt] = System.currentTimeMillis()
        }
    }

    private companion object {
        /** 三条样本并行采样最长 4 分钟；超过 8 分钟仍未完成的任务视为已失去执行者。 */
        const val STALE_AFTER_MS = 8 * 60 * 1000L
        const val STALE_ERROR = "检测任务超过 8 分钟未完成，已标记失败；为避免重复计费，不会自动重新发起检测"
    }
}
