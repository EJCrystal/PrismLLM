package dev.soven.prismllm.admin.persistence

import dev.soven.prismllm.admin.domain.AdminSessionRecord
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.upsert

/**
 * 管理面登录会话持久化，避免单实例重启导致管理员掉线。
 */
class AdminSessionRepository(private val database: Database) {
    suspend fun save(record: AdminSessionRecord) {
        suspendTransaction(database) {
            AdminSessionsTable.deleteWhere { AdminSessionsTable.expiresAt lessEq record.createdAt }
            AdminSessionsTable.upsert(AdminSessionsTable.tokenHash) {
                it[tokenHash] = record.tokenHash
                it[username] = record.username
                it[csrf] = record.csrf
                it[expiresAt] = record.expiresAt
                it[createdAt] = record.createdAt
            }
        }
    }

    suspend fun findValid(tokenHash: String, nowMs: Long): AdminSessionRecord? = suspendTransaction(database) {
        AdminSessionsTable.selectAll()
            .where { (AdminSessionsTable.tokenHash eq tokenHash) and (AdminSessionsTable.expiresAt greater nowMs) }
            .singleOrNull()
            ?.let(::toRecord)
    }

    suspend fun delete(tokenHash: String) {
        suspendTransaction(database) {
            AdminSessionsTable.deleteWhere { AdminSessionsTable.tokenHash eq tokenHash }
        }
    }

    suspend fun deleteByUsername(username: String) {
        suspendTransaction(database) {
            AdminSessionsTable.deleteWhere { AdminSessionsTable.username eq username }
        }
    }

    suspend fun deleteExpired(nowMs: Long): Int = suspendTransaction(database) {
        AdminSessionsTable.deleteWhere { AdminSessionsTable.expiresAt lessEq nowMs }
    }

    private fun toRecord(row: ResultRow) = AdminSessionRecord(
        tokenHash = row[AdminSessionsTable.tokenHash],
        username = row[AdminSessionsTable.username],
        csrf = row[AdminSessionsTable.csrf],
        expiresAt = row[AdminSessionsTable.expiresAt],
        createdAt = row[AdminSessionsTable.createdAt],
    )
}
