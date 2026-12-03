package dev.soven.prismllm.admin.persistence

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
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
        FingerprintTestJobs.selectAll().where { FingerprintTestJobs.jobId eq jobId }.singleOrNull()?.let { row ->
            FingerprintTestJobRecord(
                jobId = row[FingerprintTestJobs.jobId],
                status = row[FingerprintTestJobs.status],
                requestJson = row[FingerprintTestJobs.requestJson],
                runId = row[FingerprintTestJobs.runId],
                error = row[FingerprintTestJobs.error],
            )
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
        FingerprintTestJobs.update({ FingerprintTestJobs.status eq "running" }) {
            it[status] = "failed"
            it[error] = "服务重启，指纹检测已中断；为避免重复计费，不会自动重新发起检测"
            it[completedAt] = System.currentTimeMillis()
        }
    }
}
