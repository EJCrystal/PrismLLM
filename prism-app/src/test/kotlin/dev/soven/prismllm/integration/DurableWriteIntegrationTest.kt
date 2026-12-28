package dev.soven.prismllm.integration

import dev.soven.prismllm.api.DurableAdminAudit
import dev.soven.prismllm.api.DurableWritePayload
import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.domain.key.KeyAttemptSignal
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("integration")
@Tag("shard-4")
class DurableWriteIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun restoresDatabaseAndEncryptedJournalToAnIsolatedInstance() = runBlocking {
        val source = app.config
        createClientKey()
        val id = app.clientKeyRepository.list().single().id
        val period = dailyQuotaPeriod(System.currentTimeMillis())
        val attempt = dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord(
            index = 1, elapsedMs = 4, billing = dev.soven.prismllm.api.attemptBilling(null, null, false),
        )
        val event = app.durableWriteOutbox.requestPayload(
            requestLog("restore-drill", System.currentTimeMillis()).copy(clientKeyId = id, totalTokens = 17, attempts = listOf(attempt)),
            id, period, 17, BigDecimal.ZERO,
        )
        app.close()
        val database = databaseUrl.substringBefore('?').substringAfterLast('/')
        require(database.matches(Regex("prism_test_[0-9]+")))
        val target = database + "_restore"
        val dump = "/tmp/$target.dump"
        fun pg(vararg command: String) {
            val result = postgres.execInContainer(*command)
            assertEquals(0, result.exitCode, result.stderr)
        }
        val backup = dev.soven.prismllm.api.DurableWriteOutbox(source.masterKey, source.durableWriteDirectory)
        try { backup.append(event) } finally { backup.close() }
        pg("pg_dump", "-U", postgres.username, "-Fc", "-f", dump, database)
        pg("createdb", "-U", postgres.username, target)
        pg("pg_restore", "-U", postgres.username, "--exit-on-error", "-d", target, dump)
        val journal = Files.createTempDirectory(source.durableWriteDirectory.parent, "restore-drill")
        Files.newDirectoryStream(source.durableWriteDirectory, "*.event").use { files ->
            files.forEach {
                val envelope = kotlinx.serialization.json.Json.parseToJsonElement(Files.readString(it)) as kotlinx.serialization.json.JsonObject
                assertEquals("2", envelope["version"].toString())
                Files.copy(it, journal.resolve(it.fileName))
            }
        }
        app = GatewayApplication(source.copy(databaseUrl = databaseUrl.replace("/$database", "/$target"), durableWriteDirectory = journal))
        app.databaseFactory.migrate()
        assertEquals(1, app.durableWriteOutbox.pendingCount())
        app.replayPendingWrites()
        assertEquals(0, app.durableWriteOutbox.pendingCount())
        assertEquals(17L, app.clientKeyQuotaRepository.usage(id, period).dailyTokens)
        assertEquals("restore-drill", app.requestLogRepository.list(10).single().requestId)
        assertEquals(attempt, app.requestLogRepository.list(10).single().attempts.single())
        app.durableWriteOutbox.append(event)
        app.replayPendingWrites()
        assertEquals(0, app.durableWriteOutbox.pendingCount())
        assertEquals(17L, app.clientKeyQuotaRepository.usage(id, period).dailyTokens)
        assertEquals("restore-drill", app.requestLogRepository.list(10).single().requestId)
    }

    @Test
    fun databaseCanCommitWhileLocalStorageIsUnavailableAndReplayRemainsIdempotent() = runBlocking {
        createClientKey()
        val client = app.clientKeyRepository.list().single()
        val period = dailyQuotaPeriod(System.currentTimeMillis())
        val location = app.config.durableWriteDirectory
        val moved = location.resolveSibling(location.fileName.toString() + "-offline")
        val record = requestLog("disk-error", System.currentTimeMillis()).copy(requestBody = "disk-error-body")
        val amount = BigDecimal("0.12500000")
        val payload = app.durableWriteOutbox.requestPayload(record, client.id, period, 7, amount)
        val previousRevision = app.adminEvents.requestLogs
        Files.move(location, moved)
        try {
            app.appendDurableWrite(payload)
            assertFalse(app.durableWriteOutbox.storageReady)
            assertEquals(0, app.durableWriteOutbox.pendingCount())
            assertEquals(7L, app.clientKeyQuotaRepository.usage(client.id, period).dailyTokens)
            assertEquals(1, scalarInt("select count(*) from request_logs"))
            assertEquals(1, scalarInt("select count(*) from request_log_bodies"))
        } finally {
            Files.move(moved, location)
        }
        assertEquals(previousRevision + 1, app.adminEvents.requestLogs)
        app.appendDurableWrite(payload, replayImmediately = true)
        assertEquals(previousRevision + 1, app.adminEvents.requestLogs)
        assertEquals(0, app.durableWriteOutbox.pendingCount())
        assertEquals(7L, app.clientKeyQuotaRepository.usage(client.id, period).dailyTokens)
        assertEquals(1, scalarInt("select count(*) from durable_quota_receipts"))
        assertEquals(1, scalarInt("select count(*) from durable_request_log_receipts"))
    }

    @Test
    fun auditFallbackUsesTheSameReceiptWhenStorageReturns() = runBlocking {
        val location = app.config.durableWriteDirectory
        val moved = location.resolveSibling(location.fileName.toString() + "-offline")
        val payload = DurableWritePayload(
            kind = "audit",
            audit = DurableAdminAudit(
                actor = "admin", action = "admin.logout", method = "POST", path = "/admin/api/logout",
                statusCode = 204, requestId = "offline-audit", sourceIp = "127.0.0.1", errorCode = null,
            ),
        )
        Files.move(location, moved)
        try {
            app.appendDurableWrite(payload)
            assertEquals(0, app.durableWriteOutbox.unpersistedCount())
            assertEquals(1, scalarInt("select count(*) from durable_admin_audit_receipts where event_id = ?", payload.id))
        } finally {
            Files.move(moved, location)
        }
        app.appendDurableWrite(payload, replayImmediately = true)
        assertEquals(0, app.durableWriteOutbox.pendingCount())
        assertEquals(1, scalarInt("select count(*) from admin_audit_logs where request_id = 'offline-audit'"))
        assertEquals(1, scalarInt("select count(*) from durable_admin_audit_receipts"))
    }

    @Test
    fun fallbackWaitsForEarlierOutcomesOnTheSameKeyOnly() = runBlocking {
        val key = createChannel("ordered-key", "key-health").keys.first()
        val otherKey = createChannel("other-key", "key-health").keys.first()
        val outbox = app.durableWriteOutbox
        val first = outbox.outcomePayload(key, KeyAttemptSignal.Success, "earlier", null)
            .copy(outcomeReceiptId = "00000000-0000-0000-0000-000000000001")
        val second = outbox.outcomePayload(key, KeyAttemptSignal.Success, "later", null)
        val other = outbox.outcomePayload(otherKey, KeyAttemptSignal.Success, "independent", null)
        val location = app.config.durableWriteDirectory
        val moved = location.resolveSibling(location.fileName.toString() + "-offline")
        outbox.append(first)
        sql(
            "alter table durable_key_outcome_receipts add constraint hold_earlier " +
                "check (event_id <> '00000000-0000-0000-0000-000000000001') not valid",
        )
        try {
            Files.move(location, moved)
            assertFailsWith<IOException> { app.appendDurableWrite(second) }
            app.appendDurableWrite(other)
            assertEquals(1, outbox.unpersistedCount())
            assertTrue(outbox.isUnpersisted(second.id))
            assertEquals(2, outbox.pendingCount())
            assertEquals(1, scalarInt("select count(*) from durable_key_outcome_receipts"))
            assertEquals(1, scalarInt(
                "select count(*) from durable_key_outcome_receipts where event_id = ?", requireNotNull(other.outcomeReceiptId),
            ))
        } finally {
            try {
                if (Files.exists(moved)) Files.move(moved, location)
            } finally {
                sql("alter table durable_key_outcome_receipts drop constraint if exists hold_earlier")
            }
        }
        app.replayPendingWrites()
        assertEquals(0, outbox.pendingCount())
        assertEquals(0, outbox.unpersistedCount())
        assertEquals(3, scalarInt("select count(*) from durable_key_outcome_receipts"))
    }

    @Test
    fun staleOutcomeIsAcknowledgedOnceWithoutChangingKeyState() = runBlocking {
        val key = createChannel("stale-outcome-key", "key-health").keys.first()
        val outbox = app.durableWriteOutbox
        val stale = outbox.outcomePayload(key, KeyAttemptSignal.Success, "stale-outcome", null)
            .copy(expectedStateVersion = key.stateVersion + 99)
        outbox.append(stale)
        app.replayPendingWrites()
        assertEquals(0, outbox.pendingCount())
        assertFalse(outbox.hasPendingOutcome(key.id))
        assertEquals(
            1,
            scalarInt(
                "select count(*) from durable_key_outcome_receipts where event_id = ?",
                requireNotNull(stale.outcomeReceiptId),
            ),
        )
        // 重复回放不会重新处理，也不改写密钥状态。
        app.replayPendingWrites()
        assertEquals(1, scalarInt("select count(*) from durable_key_outcome_receipts where event_id = ?", requireNotNull(stale.outcomeReceiptId)))
        assertEquals(ChannelKeyState.ACTIVE, assertNotNull(app.channelRepository.find(key.channelId)).keys.first().state)
    }

    @Test
    fun failedTransactionsSurviveRestartAndReplayExactlyOnceWithOriginalUsageAndBody() = runBlocking {
        val channel = createChannel("durable-key", "key-health")
        val channelKey = channel.keys.first()
        createClientKey()
        val clientKey = app.clientKeyRepository.list().single()
        val period = dailyQuotaPeriod(System.currentTimeMillis())
        val amount = BigDecimal("0.00001600")
        val record = requestLog("durable-request", System.currentTimeMillis()).copy(
            clientKeyId = clientKey.id,
            clientKeyName = clientKey.name,
            channelId = channel.id,
            channelName = channel.name,
            channelKeyId = channelKey.id,
            channelKeyName = channelKey.name,
            upstreamModel = "gpt-4o-mini",
            inputTokens = 10,
            outputTokens = 3,
            totalTokens = 13,
            costAmount = amount,
            costCurrency = "USD",
            requestBody = "private-durable-prompt",
        )
        val restartConfig = app.config
        app.durableWriteOutbox.appendRequest(record, clientKey.id, period, 13, amount)
        app.durableWriteOutbox.appendOutcome(
            channelKey, KeyAttemptSignal.UpstreamResponse(402, "INSUFFICIENT_BALANCE"), "durable-key-outcome", null,
        )
        app.durableWriteOutbox.append(
            DurableWritePayload(
                kind = "audit",
                audit = DurableAdminAudit(
                    actor = "admin",
                    action = "durable.test",
                    method = "POST",
                    path = "/admin/api/durable-test",
                    statusCode = 503,
                    requestId = "durable-admin-audit",
                    sourceIp = "127.0.0.1",
                    errorCode = "database_unavailable",
                ),
            ),
        )
        val journalFiles = Files.list(restartConfig.durableWriteDirectory).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".event") }
                .toList().associate { it.fileName.toString() to Files.readAllBytes(it) }
        }
        assertEquals(3, journalFiles.size)
        assertTrue(journalFiles.values.none { String(it).contains("private-durable-prompt") })
        sql(
            "alter table client_key_quota_usage add constraint durable_test_quota check (tokens < 0) not valid",
            "alter table request_logs add constraint durable_test_log check (status_code < 0) not valid",
            "alter table durable_key_outcome_receipts add constraint durable_test_key check (event_id = 'never') not valid",
            "alter table admin_audit_logs add constraint durable_test_audit check (status_code < 0) not valid",
        )
        try {
            app.replayPendingWrites()
            assertEquals(3, app.durableWriteOutbox.pendingCount())
            assertEquals(0, scalarInt("select count(*) from durable_quota_receipts"))
            assertEquals(0, scalarInt("select count(*) from durable_request_log_receipts"))
            assertEquals(0, scalarInt("select count(*) from durable_key_outcome_receipts"))
            assertEquals(0, scalarInt("select count(*) from durable_admin_audit_receipts"))
            assertEquals(ChannelKeyState.ACTIVE, assertNotNull(app.channelRepository.find(channel.id)).keys.first().state)
            app.close()
            app = GatewayApplication(restartConfig)
            assertEquals(3, app.durableWriteOutbox.pendingCount())
        } finally {
            sql(
                "alter table client_key_quota_usage drop constraint if exists durable_test_quota",
                "alter table request_logs drop constraint if exists durable_test_log",
                "alter table durable_key_outcome_receipts drop constraint if exists durable_test_key",
                "alter table admin_audit_logs drop constraint if exists durable_test_audit",
            )
        }
        app.databaseFactory.migrate()
        app.replayPendingWrites()
        assertEquals(0, app.durableWriteOutbox.pendingCount())
        val usage = app.clientKeyQuotaRepository.usage(clientKey.id, period)
        assertEquals(13L, usage.dailyTokens)
        assertEquals(0, amount.compareTo(usage.dailyUsdCost))
        val logged = app.requestLogRepository.list(10).single()
        assertEquals(record.requestId, logged.requestId)
        assertEquals(13L, logged.totalTokens)
        assertEquals(0, amount.compareTo(logged.costAmount))
        assertEquals(record.requestBody, app.requestLogRepository.findRequestBody(logged.id))
        val disabled = assertNotNull(app.channelRepository.find(channel.id)).keys.first()
        assertEquals(ChannelKeyState.AUTO_PERMANENT, disabled.state)
        assertEquals(1, app.adminAuditRepository.list(100).count { it.requestId == "durable-admin-audit" })
        app.close()
        journalFiles.forEach { (name, bytes) -> Files.write(restartConfig.durableWriteDirectory.resolve(name), bytes) }
        app = GatewayApplication(restartConfig)
        repeat(2) { app.replayPendingWrites() }
        assertEquals(0, app.durableWriteOutbox.pendingCount())
        assertEquals(13L, app.clientKeyQuotaRepository.usage(clientKey.id, period).dailyTokens)
        assertEquals(1, scalarInt("select count(*) from request_logs"))
        assertEquals(1, scalarInt("select count(*) from request_log_bodies"))
        assertEquals(1, scalarInt("select count(*) from durable_quota_receipts"))
        assertEquals(1, scalarInt("select count(*) from durable_request_log_receipts"))
        assertEquals(1, scalarInt("select count(*) from durable_key_outcome_receipts"))
        assertEquals(1, scalarInt("select count(*) from durable_admin_audit_receipts"))
        assertEquals(disabled.stateVersion, assertNotNull(app.channelRepository.find(channel.id)).keys.first().stateVersion)
        assertEquals(1, scalarInt("select count(*) from admin_audit_logs where action = 'channel_key.auto_disable'"))
        assertEquals(1, scalarInt("select count(*) from admin_audit_logs where request_id = 'durable-admin-audit'"))
        assertFalse(Files.list(restartConfig.durableWriteDirectory).use { paths ->
            paths.anyMatch { it.fileName.toString().endsWith(".event") }
        })
    }

    @Test
    fun requestLogFailureCannotPreventQuotaSettlementAndRetryCannotDoubleCharge() = runBlocking {
        createClientKey()
        val clientKey = app.clientKeyRepository.list().single()
        val period = dailyQuotaPeriod(System.currentTimeMillis())
        val amount = BigDecimal("0.12500000")
        val restartConfig = app.config
        app.durableWriteOutbox.appendRequest(
            requestLog("durable-log-failure", System.currentTimeMillis()), clientKey.id, period, 2, amount,
        )
        sql("alter table request_logs add constraint durable_test_log check (status_code < 0) not valid")
        try {
            app.replayPendingWrites()
            assertEquals(1, app.durableWriteOutbox.pendingCount())
            assertEquals(2L, app.clientKeyQuotaRepository.usage(clientKey.id, period).dailyTokens)
            assertEquals(0, scalarInt("select count(*) from durable_request_log_receipts"))
            assertEquals(1, scalarInt("select count(*) from durable_quota_receipts"))
            app.close()
            app = GatewayApplication(restartConfig)
            assertEquals(1, app.durableWriteOutbox.pendingCount())
        } finally {
            sql("alter table request_logs drop constraint if exists durable_test_log")
        }
        app.databaseFactory.migrate()
        repeat(2) { app.replayPendingWrites() }
        assertEquals(0, app.durableWriteOutbox.pendingCount())
        assertEquals(2L, app.clientKeyQuotaRepository.usage(clientKey.id, period).dailyTokens)
        assertEquals(1, scalarInt("select count(*) from request_logs"))
        assertEquals(1, scalarInt("select count(*) from durable_quota_receipts"))
        assertEquals(1, scalarInt("select count(*) from durable_request_log_receipts"))
    }

    @Test
    fun settledQuotaWithPendingLogDoesNotBlockTheNextAdmission() = runBlocking {
        createClientKey()
        val clientKey = app.clientKeyRepository.list().single()
        val period = dailyQuotaPeriod(System.currentTimeMillis())
        app.durableWriteOutbox.appendRequest(
            requestLog("durable-log-pending-admission", System.currentTimeMillis()), clientKey.id, period, 2, BigDecimal.ZERO,
        )
        sql("alter table request_logs add constraint durable_test_admission check (status_code < 0) not valid")
        try {
            app.replayPendingWrites()
            assertEquals(1, app.durableWriteOutbox.pendingCount())
            assertTrue(app.durableWriteOutbox.hasPendingQuota(clientKey.id, 0, period))
            // 额度收据已落库、只有日志待重试时，后续请求必须正常准入，而不是持续返回 503。
            val lease = app.requestLimitService.acquire(clientKey)
            app.requestLimitService.release(lease)
        } finally {
            sql("alter table request_logs drop constraint if exists durable_test_admission")
        }
        app.replayPendingWrites()
        assertEquals(0, app.durableWriteOutbox.pendingCount())
    }

    @Test
    fun deletedClientDoesNotLeaveAnUnreplayableQuotaEvent() = runBlocking {
        createClientKey()
        val client = app.clientKeyRepository.list().single()
        val now = System.currentTimeMillis()
        val event = app.durableWriteOutbox.appendRequest(
            requestLog("deleted-client", now), client.id, dailyQuotaPeriod(now), 5, BigDecimal.ZERO,
        )
        assertTrue(app.clientKeyRepository.delete(client.id))
        app.replayPendingWrites()
        assertFalse(app.durableWriteOutbox.isPending(event.id))
        assertEquals(1, scalarInt("select count(*) from durable_quota_receipts"))
        assertEquals(0, scalarInt("select count(*) from client_key_quota_usage"))
        assertEquals(1, scalarInt("select count(*) from request_logs"))
    }

    @Test
    fun admissionOnlyRecoversTheCurrentClientAndQuotaPeriod() = runBlocking {
        createClientKey()
        val client = app.clientKeyRepository.list().single()
        createClientKey()
        val other = app.clientKeyRepository.list().single { it.id != client.id }
        val now = System.currentTimeMillis()
        val period = dailyQuotaPeriod(now)
        val outbox = app.durableWriteOutbox
        val unrelated = outbox.appendRequest(requestLog("other-client", now), other.id, period, 4, BigDecimal.ZERO)
        val previous = outbox.appendRequest(requestLog("previous-day", now), client.id, period - 1, 3, BigDecimal.ZERO)
        outbox.appendRequest(requestLog("current-day", now), client.id, period, 2, BigDecimal.ZERO)

        val replay = launch(start = CoroutineStart.UNDISPATCHED) {
            outbox.replay { awaitCancellation() }
        }
        try {
            val lease = withTimeout(3_000) { app.requestLimitService.acquire(client) }
            app.requestLimitService.release(lease)
        } finally {
            replay.cancelAndJoin()
        }
        assertEquals(2L, app.clientKeyQuotaRepository.usage(client.id, period).dailyTokens)
        assertTrue(outbox.isPending(unrelated.id))
        assertTrue(outbox.isPending(previous.id))
        assertEquals(1, scalarInt("select count(*) from durable_quota_receipts"))
        app.replayPendingWrites()
        assertEquals(0, outbox.pendingCount())
        assertEquals(3, scalarInt("select count(*) from durable_quota_receipts"))
        assertEquals(2L, app.clientKeyQuotaRepository.usage(client.id, period).dailyTokens)
    }

    @Test
    fun failedQuotaRecoveryRejectsAdmissionUntilTheSameReceiptCanCommit() = runBlocking {
        createClientKey(quotas = dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits(requestsPerMinute = 1))
        val client = app.clientKeyRepository.list().single()
        val now = System.currentTimeMillis()
        val period = dailyQuotaPeriod(now)
        val event = app.durableWriteOutbox.appendRequest(
            requestLog("failed-quota-admission", now), client.id, period, 3, BigDecimal.ZERO,
        )
        sql("alter table client_key_quota_usage add constraint reject_quota check (tokens < 0) not valid")
        try {
            val error = assertFailsWith<dev.soven.prismllm.shared.error.GatewayError> {
                app.requestLimitService.acquire(client)
            }
            assertEquals("quota_settlement_pending", error.code)
            assertEquals(503, error.status.value)
            assertTrue(app.durableWriteOutbox.isPending(event.id))
            assertEquals(0, scalarInt("select count(*) from durable_quota_receipts"))
            assertTrue(app.requestLimitService.clientKeyOccupancy().isEmpty())
        } finally {
            sql("alter table client_key_quota_usage drop constraint if exists reject_quota")
        }
        val lease = app.requestLimitService.acquire(client)
        app.requestLimitService.release(lease)
        app.replayPendingWrites()
        assertEquals(3L, app.clientKeyQuotaRepository.usage(client.id, period).dailyTokens)
        assertEquals(1, scalarInt("select count(*) from durable_quota_receipts"))
        assertEquals(0, app.durableWriteOutbox.pendingCount())
    }

    @Test
    fun admissionSettlesCompletedUsageBeforeGrantingTheNextRequest() = runBlocking {
        createClientKey(quotas = dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits(dailyTokens = 5))
        val clientKey = app.clientKeyRepository.list().single()
        val period = dailyQuotaPeriod(System.currentTimeMillis())
        app.durableWriteOutbox.appendRequest(
            requestLog("durable-pending-usage", System.currentTimeMillis()), clientKey.id, period, 5, BigDecimal.ZERO,
        )
        // 上一个请求已经完成但用量尚未入库：准入必须先结算它，再按最新用量拒绝，而不是放行。
        val error = assertFailsWith<dev.soven.prismllm.shared.error.GatewayError> {
            app.requestLimitService.acquire(clientKey)
        }
        assertEquals(io.ktor.http.HttpStatusCode.TooManyRequests, error.status)
        assertEquals(5L, app.clientKeyQuotaRepository.usage(clientKey.id, period).dailyTokens)
        assertEquals(0, scalarInt("select count(*) from request_logs"))
        assertEquals(1, app.durableWriteOutbox.pendingCount())
        app.replayPendingWrites()
        assertEquals(1, scalarInt("select count(*) from request_logs"))
        assertEquals(5L, app.clientKeyQuotaRepository.usage(clientKey.id, period).dailyTokens)
        assertEquals(0, app.durableWriteOutbox.pendingCount())
    }

    private fun sql(vararg statements: String) {
        require(databaseUrl.substringBefore('?').substringAfterLast('/').matches(Regex("prism_test_[0-9]+")))
        DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
            connection.commit()
        }
    }
}
