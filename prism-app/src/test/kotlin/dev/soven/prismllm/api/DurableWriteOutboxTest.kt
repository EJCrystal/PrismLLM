package dev.soven.prismllm.api

import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("unit")
class DurableWriteOutboxTest {
    @TempDir lateinit var directory: Path

    @Test
    fun onlyTheLockOwnerCanRemoveAbandonedTemporaryFiles() = runBlocking {
        val masterKey = ByteArray(32) { 3 }
        val first = DurableWriteOutbox(masterKey, directory)
        val id = first.append(DurableWritePayload(kind = "audit"))
        val abandoned = Files.writeString(directory.resolve(".pending-23456.tmp"), "incomplete")
        val unrelated = Files.writeString(directory.resolve(".pending-unrelated.tmp"), "keep")
        assertFailsWith<IllegalStateException> { DurableWriteOutbox(masterKey, directory) }
        assertTrue(Files.exists(abandoned))
        first.close()
        val next = DurableWriteOutbox(masterKey, directory)
        try {
            assertFalse(Files.exists(abandoned))
            assertTrue(Files.exists(unrelated))
            assertFalse(first.storageReady)
            assertFailsWith<IllegalStateException> { first.append(DurableWritePayload(kind = "audit")) }
            val ids = mutableListOf<String>()
            first.replay { ids.add(it.id) }
            assertTrue(ids.isEmpty())
            next.replay { ids.add(it.id) }
            assertEquals(listOf(id), ids)
        } finally {
            next.close()
        }
    }

    @Test
    fun unavailableDirectoryRetriesUnconfirmedEventsWithoutTrafficOrDatabase() = runBlocking {
        val location = directory.resolve("outbox")
        val moved = directory.resolve("unavailable")
        val masterKey = ByteArray(32) { 4 }
        val first = DurableWriteOutbox(masterKey, location)
        val event = DurableWritePayload(
            kind = "request", id = java.util.UUID.randomUUID().toString(), clientKeyId = "client", period = 42, tokens = 9,
        )
        try {
            Files.move(location, moved)
            assertFailsWith<IOException> { first.append(event) }
            assertFalse(first.storageReady)
            assertEquals(1, first.pendingCount())
            assertTrue(first.hasPendingQuota("client", 0, 42))
            assertEquals(1, first.unpersistedCount())
            Files.move(moved, location)
            first.start(this, { false }) { error("database unavailable") }
            withTimeout(5_000) { while (!first.storageReady) delay(10) }
            assertEquals(0, first.unpersistedCount())
            assertEquals(1, first.pendingCount())
        } finally {
            first.close()
        }
        val next = DurableWriteOutbox(masterKey, location)
        try {
            val replayed = mutableListOf<DurableWritePayload>()
            next.replay { replayed.add(it) }
            assertEquals(listOf(event), replayed)
        } finally {
            next.close()
        }
    }

    @Test
    fun closePersistsUnconfirmedEventsWhenStorageRecovered() = runBlocking {
        val location = directory.resolve("close-flush")
        val offline = directory.resolve("close-flush-offline")
        val masterKey = ByteArray(32) { 8 }
        val first = DurableWriteOutbox(masterKey, location)
        val event = DurableWritePayload(
            kind = "request", id = java.util.UUID.randomUUID().toString(), clientKeyId = "client", period = 42, tokens = 9,
        )
        Files.move(location, offline)
        assertFailsWith<IOException> { first.append(event) }
        assertEquals(1, first.unpersistedCount())
        assertTrue(first.isPending(event.id))
        Files.move(offline, location)
        // 补偿盘已恢复但后台尚未刷新时立即关闭：未确认事件必须先落盘，而不是随内存状态丢失。
        first.close()
        val reopened = DurableWriteOutbox(masterKey, location)
        try {
            val replayed = mutableListOf<DurableWritePayload>()
            reopened.replay { replayed.add(it) }
            assertEquals(listOf(event), replayed)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun missingReserveBlocksAdmissionUntilTheWorkerRecreatesIt() = runBlocking {
        val outbox = DurableWriteOutbox(ByteArray(32) { 5 }, directory)
        try {
            val reserve = directory.resolve(".wal-reserve")
            assertTrue(outbox.storageReady)
            assertEquals(4L * 1024 * 1024, Files.size(reserve))
            Files.delete(reserve)
            // 存储状态由后台任务刷新，健康应从不健康恢复为可用。
            Files.setPosixFilePermissions(directory, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"))
            outbox.start(this, { false }) { error("database unavailable") }
            withTimeout(5_000) { while (outbox.storageReady) delay(10) }
            assertFailsWith<IOException> { outbox.append(DurableWritePayload(kind = "audit")) }
            assertEquals(1, outbox.pendingCount())
            Files.setPosixFilePermissions(directory, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
            withTimeout(5_000) { while (!outbox.storageReady) delay(10) }
            assertEquals(4L * 1024 * 1024, Files.size(reserve))
        } finally {
            outbox.close()
        }
    }

    @Test
    fun encryptedOutboxSurvivesReopenAndKeepsFailedEvents() = runBlocking {
        val key = ByteArray(32) { it.toByte() }
        val record = RequestLogRecord(
            requestId = "request-1", clientKeyId = null, clientKeyName = null, alias = "model",
            channelId = null, channelName = null, upstreamModel = null, protocol = GatewayProtocol.CHAT_COMPLETIONS,
            statusCode = 200, firstTokenMs = 1, totalMs = 2, inputTokens = 3, outputTokens = 4,
            cachedTokens = null, reasoningTokens = null, reasoningEffort = null, totalTokens = 7,
            usageKnown = true, costAmount = BigDecimal("0.12500000"), costCurrency = "USD",
            inputPricePerMillion = BigDecimal("1"), outputPricePerMillion = BigDecimal("2"),
            cachedInputPricePerMillion = null, errorCode = null, failureStage = null,
            errorMessage = null, upstreamErrorCode = null, createdAt = 42,
            reasoningMode = "ultra",
            requestBody = "sensitive prompt",
        )
        val first = DurableWriteOutbox(key, directory)
        val payload = first.appendRequest(record, "key-1", 20261214, 7, BigDecimal("0.125"))
        val file = Files.list(directory).use { paths -> paths.filter { it.fileName.toString().endsWith(".event") }.findFirst().orElseThrow() }
        assertFalse(Files.readString(file).contains("sensitive prompt"))
        assertEquals(1, first.pendingCount())
        first.close()

        val reopened = DurableWriteOutbox(key, directory)
        reopened.replay { throw IllegalStateException("database unavailable") }
        assertEquals(1, reopened.pendingCount())
        val recovered = mutableListOf<DurableWritePayload>()
        reopened.replay { recovered += it }
        assertEquals(payload.id, recovered.single().id)
        assertEquals(record, recovered.single().requestLog?.toRecord())
        assertEquals(0, reopened.pendingCount())
        reopened.close()
    }

    @Test
    fun durableSnapshotTruncatesAliasToTheDatabaseColumnWidth() = runBlocking {
        val outbox = DurableWriteOutbox(ByteArray(32) { 6 }, directory)
        try {
            val record = RequestLogRecord(
                requestId = "request-long-alias", clientKeyId = "key", clientKeyName = "key", alias = "a".repeat(120),
                channelId = null, channelName = null, upstreamModel = null, protocol = GatewayProtocol.CHAT_COMPLETIONS,
                statusCode = 400, firstTokenMs = null, totalMs = 1, inputTokens = null, outputTokens = null,
                cachedTokens = null, reasoningTokens = null, reasoningEffort = null, totalTokens = null, usageKnown = false,
                costAmount = null, costCurrency = null, inputPricePerMillion = null,
                outputPricePerMillion = null, cachedInputPricePerMillion = null,
                errorCode = "invalid_model", failureStage = null, errorMessage = null, upstreamErrorCode = null, createdAt = 1,
            )
            val payload = outbox.requestPayload(record, null, null, 0, BigDecimal.ZERO)
            assertEquals(100, payload.requestLog!!.alias.length)
            assertEquals(100, payload.requestLog!!.toRecord().alias.length)
        } finally {
            outbox.close()
        }
    }

    @Test
    fun pendingQuotaEventsIdentifyUsageForTheRequestedClientAndPeriod() = runBlocking {
        val outbox = DurableWriteOutbox(ByteArray(32) { 7 }, directory)
        try {
            outbox.append(
                DurableWritePayload(
                    kind = "request", clientKeyId = "client", period = 7, tokens = 2,
                    quotaReceiptId = "quota-receipt-1",
                ),
            )
            assertEquals(listOf("quota-receipt-1"), outbox.pendingQuotaEvents("client", 0, 7).map { it.quotaReceiptId })
            assertTrue(outbox.pendingQuotaEvents("client", 0, 8).isEmpty())
            assertTrue(outbox.pendingQuotaEvents("other", 0, 7).isEmpty())
        } finally {
            outbox.close()
        }
    }

    @Test
    fun outboxRejectsWrongMasterKey() = runBlocking {
        val first = DurableWriteOutbox(ByteArray(32) { 1 }, directory)
        first.appendRequest(
            RequestLogRecord(
                requestId = "request-1", clientKeyId = null, clientKeyName = null, alias = "model",
            channelId = null, channelName = null, upstreamModel = null, protocol = GatewayProtocol.CHAT_COMPLETIONS,
                statusCode = 200, firstTokenMs = null, totalMs = 1, inputTokens = null, outputTokens = null,
                cachedTokens = null, reasoningTokens = null, reasoningEffort = null, totalTokens = null, usageKnown = false,
                costAmount = null, costCurrency = null, inputPricePerMillion = null,
                outputPricePerMillion = null, cachedInputPricePerMillion = null,
                errorCode = null, failureStage = null, errorMessage = null, upstreamErrorCode = null, createdAt = 1,
            ), null, null, 0, BigDecimal.ZERO,
        )
        first.close()
        assertFailsWith<Exception> { DurableWriteOutbox(ByteArray(32) { 2 }, directory) }
        Unit
    }
}
