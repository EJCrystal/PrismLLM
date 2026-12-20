package dev.soven.prismllm.requestlog.persistence

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update

/** 单实例维护任务状态；只记录一个任务，便于重启后从游标继续。 */
object RequestBodyCompressionState : Table("request_body_compression_state") {
    val id = integer("id")
    val mode = varchar("mode", 16).nullable()
    val status = varchar("status", 20)
    val cursorLogId = long("cursor_log_id")
    val scannedRows = long("scanned_rows")
    val processedRows = long("processed_rows")
    val failedRows = long("failed_rows")
    val bytesBefore = long("bytes_before")
    val bytesAfter = long("bytes_after")
    val lastVerifiedAt = long("last_verified_at").nullable()
    val lastVerifiedRows = long("last_verified_rows").nullable()
    val error = text("error").nullable()
    val startedAt = long("started_at").nullable()
    val updatedAt = long("updated_at")
    val completedAt = long("completed_at").nullable()

    override val primaryKey = PrimaryKey(id)
}

data class RequestBodyCompressionStateRecord(
    val mode: String?,
    val status: String,
    val cursorLogId: Long,
    val scannedRows: Long,
    val processedRows: Long,
    val failedRows: Long,
    val bytesBefore: Long,
    val bytesAfter: Long,
    val lastVerifiedAt: Long?,
    val lastVerifiedRows: Long?,
    val error: String?,
    val startedAt: Long?,
    val updatedAt: Long,
    val completedAt: Long?,
)

class RequestBodyCompressionStateRepository(private val database: Database) {
    suspend fun load(): RequestBodyCompressionStateRecord = suspendTransaction(database) {
        val row = RequestBodyCompressionState.selectAll()
            .where { RequestBodyCompressionState.id eq SINGLETON_ID }
            .singleOrNull()
        if (row != null) {
            row.toRecord()
        } else {
            val now = System.currentTimeMillis()
            RequestBodyCompressionState.insert {
                it[id] = SINGLETON_ID
                it[status] = "idle"
                it[updatedAt] = now
            }
            RequestBodyCompressionStateRecord(
                mode = null,
                status = "idle",
                cursorLogId = 0,
                scannedRows = 0,
                processedRows = 0,
                failedRows = 0,
                bytesBefore = 0,
                bytesAfter = 0,
                lastVerifiedAt = null,
                lastVerifiedRows = null,
                error = null,
                startedAt = null,
                updatedAt = now,
                completedAt = null,
            )
        }
    }

    suspend fun save(record: RequestBodyCompressionStateRecord) = suspendTransaction(database) {
        RequestBodyCompressionState.update({ RequestBodyCompressionState.id eq SINGLETON_ID }) {
            it[mode] = record.mode
            it[status] = record.status
            it[cursorLogId] = record.cursorLogId
            it[scannedRows] = record.scannedRows
            it[processedRows] = record.processedRows
            it[failedRows] = record.failedRows
            it[bytesBefore] = record.bytesBefore
            it[bytesAfter] = record.bytesAfter
            it[lastVerifiedAt] = record.lastVerifiedAt
            it[lastVerifiedRows] = record.lastVerifiedRows
            it[error] = record.error
            it[startedAt] = record.startedAt
            it[updatedAt] = record.updatedAt
            it[completedAt] = record.completedAt
        }
    }

    suspend fun markRunningAsInterrupted(now: Long) = suspendTransaction(database) {
        RequestBodyCompressionState.update({
            (RequestBodyCompressionState.id eq SINGLETON_ID) and
                (RequestBodyCompressionState.status eq "running")
        }) {
            it[status] = "paused"
            it[error] = "服务重启，任务已暂停，可手动继续"
            it[updatedAt] = now
        }
    }

    private fun ResultRow.toRecord() = RequestBodyCompressionStateRecord(
        mode = this[RequestBodyCompressionState.mode],
        status = this[RequestBodyCompressionState.status],
        cursorLogId = this[RequestBodyCompressionState.cursorLogId],
        scannedRows = this[RequestBodyCompressionState.scannedRows],
        processedRows = this[RequestBodyCompressionState.processedRows],
        failedRows = this[RequestBodyCompressionState.failedRows],
        bytesBefore = this[RequestBodyCompressionState.bytesBefore],
        bytesAfter = this[RequestBodyCompressionState.bytesAfter],
        lastVerifiedAt = this[RequestBodyCompressionState.lastVerifiedAt],
        lastVerifiedRows = this[RequestBodyCompressionState.lastVerifiedRows],
        error = this[RequestBodyCompressionState.error],
        startedAt = this[RequestBodyCompressionState.startedAt],
        updatedAt = this[RequestBodyCompressionState.updatedAt],
        completedAt = this[RequestBodyCompressionState.completedAt],
    )

    private companion object {
        const val SINGLETON_ID = 1
    }
}
