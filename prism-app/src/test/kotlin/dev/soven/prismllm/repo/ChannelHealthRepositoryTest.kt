package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.persistence.ChannelRepository
import dev.soven.prismllm.channel.persistence.NewChannelKey

import dev.soven.prismllm.config.GatewayConfig
import dev.soven.prismllm.db.DatabaseFactory
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.shared.domain.FailureStage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.requestlog.domain.HealthMetrics
import dev.soven.prismllm.requestlog.domain.HealthPolicy
import dev.soven.prismllm.requestlog.domain.HealthChannelSubject
import dev.soven.prismllm.requestlog.infra.ChannelHealthRepository
import dev.soven.prismllm.requestlog.persistence.RequestLogRepository
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.crypto.CredentialCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("component")
class ChannelHealthRepositoryTest {
    private lateinit var postgres: PostgreSQLContainer<*>
    private lateinit var factory: DatabaseFactory
    private lateinit var logs: RequestLogRepository
    private lateinit var health: ChannelHealthRepository
    private val now = 1_800_000_000_000L
    private val a = channel("a")
    private val b = channel("b")

    @BeforeAll
    fun start() {
        postgres = PostgreSQLContainer("postgres:16-alpine").apply { start() }
        factory = DatabaseFactory(GatewayConfig.fromEnv(mapOf(
            "DATABASE_URL" to postgres.jdbcUrl,
            "DATABASE_USER" to postgres.username,
            "DATABASE_PASSWORD" to postgres.password,
            "GATEWAY_MASTER_KEY" to Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            "ADMIN_PASSWORD" to "test-password",
        )))
        factory.migrate()
        logs = RequestLogRepository(factory.database, RequestLogCurrentNames())
        health = ChannelHealthRepository(
            factory.database,
            HealthPolicy(slowFirstTokenMs = 10_000, slowP50FirstTokenMs = 5_000),
            ChannelHealthDirectoryRepository(factory.database),
        )
    }

    @AfterAll
    fun stop() {
        if (::factory.isInitialized) factory.close()
        if (::postgres.isInitialized) postgres.stop()
    }

    @BeforeEach
    fun clear() {
        sql("truncate table request_logs cascade")
        sql("truncate table oauth_accounts cascade")
        sql("truncate table channels cascade")
    }

    @Test
    fun overviewLoadsChannelIdentityAndEnabledStateWithoutDecodingFullRecords() = runBlocking {
        val cipher = CredentialCipher(ByteArray(32) { 7 })
        val channels = ChannelRepository(factory.database, cipher)
        val active = channels.create(
            name = "enabled", baseUrl = "https://example.invalid/v1",
            keys = listOf(NewChannelKey("key", cipher.encrypt("test-secret"), models = listOf("m1"))),
            authType = "bearer", enabled = true,
            modelMappings = listOf(ChannelModelRecord("m1")),
        )
        val disabled = channels.create(
            name = "disabled", baseUrl = "https://example.invalid/v1",
            keys = listOf(NewChannelKey("key", cipher.encrypt("test-secret"), models = listOf("m1"))),
            authType = "bearer", enabled = false,
            modelMappings = listOf(ChannelModelRecord("m1")),
        )
        // Full channel loading rejects this JSON; the overview only needs identity and enabled state.
        sql("update channels set request_overrides = 'invalid-json'")
        // 健康概览不需要额度设置，坏 JSON 不应让整个概览失败。
        sql(
            "insert into channel_key_quota_settings (key_id, settings, updated_at) " +
                "values ('${active.keys.single().id}', 'invalid-json', 0) " +
                "on conflict (key_id) do update set settings = 'invalid-json'",
        )
        val identities = channels.listHealthChannels()
        assertEquals(mapOf(active.id to true, disabled.id to false), identities)
        val overviews = health.listHealthChannelOverviews()
        assertEquals(setOf(active.id, disabled.id), overviews.map { it.id }.toSet())
        assertEquals(1, overviews.first { it.id == active.id }.keys.size)
        // 两个渠道的密钥都是 ACTIVE，但只有一个渠道启用；可路由凭据数与会话状态无关。
        assertEquals(1, overviews.first { it.id == active.id }.routableCredentials)
        val report = health.report(
            "24h", identities, 30, now,
            routableCredentials = overviews.associate { it.id to it.routableCredentials },
        )
        assertEquals("DISABLED", report.channels.first { it.channelId == disabled.id }.state)
        assertEquals("UNKNOWN", report.channels.first { it.channelId == active.id }.state)
    }

    @Test
    fun overviewMarksKeysWithoutAuthorizedModelsAndDisabledStatesAsUnroutable() = runBlocking {
        val cipher = CredentialCipher(ByteArray(32) { 7 })
        val channels = ChannelRepository(factory.database, cipher)
        val routable = channels.create(
            name = "routable", baseUrl = "https://example.invalid/v1",
            keys = listOf(NewChannelKey("key", cipher.encrypt("test-secret"), models = listOf("m1"))),
            authType = "bearer", enabled = true, modelMappings = listOf(ChannelModelRecord("m1")),
        )
        val suspended = channels.create(
            name = "suspended", baseUrl = "https://example.invalid/v1",
            keys = listOf(
                NewChannelKey(
                    "manual", cipher.encrypt("test-secret"),
                    state = ChannelKeyState.MANUAL_DISABLED, models = listOf("m1"),
                ),
            ),
            authType = "bearer", enabled = true, modelMappings = listOf(ChannelModelRecord("m1")),
        )
        val overviews = health.listHealthChannelOverviews().associateBy { it.id }
        assertEquals(1, overviews.getValue(routable.id).routableCredentials)
        assertEquals(0, overviews.getValue(suspended.id).routableCredentials)
        assertTrue(overviews.getValue(routable.id).keys.single().routable)
        assertFalse(overviews.getValue(suspended.id).keys.single().routable)

        val report = health.report(
            "24h", mapOf(routable.id to true, suspended.id to true), 30, now,
            routableCredentials = overviews.mapValues { it.value.routableCredentials },
        )
        assertEquals("NO_CREDENTIALS", report.channels.first { it.channelId == suspended.id }.state)
        assertEquals("没有可用的上游凭据", report.channels.first { it.channelId == suspended.id }.reason)
        assertEquals("UNKNOWN", report.channels.first { it.channelId == routable.id }.state)
    }

    @Test
    fun overviewRequiresKeysToSupportTheCurrentChannelCatalog() = runBlocking {
        val cipher = CredentialCipher(ByteArray(32) { 7 })
        val channels = ChannelRepository(factory.database, cipher)
        val stale = channels.create(
            name = "stale-key-models", baseUrl = "https://example.invalid/v1",
            keys = listOf(NewChannelKey("key", cipher.encrypt("test-secret"), models = listOf("m1"))),
            authType = "bearer", enabled = true, modelMappings = listOf(ChannelModelRecord("m1")),
        )
        // 模拟历史遗留数据：渠道目录已收缩到 m2，密钥仍保留指向 m1 的旧授权。
        assertTrue(channels.replaceModels(stale.id, listOf(ChannelModelRecord("m2"))))
        sql(
            "insert into channel_key_models (key_id, upstream_model, created_at) " +
                "values ('${stale.keys.single().id}', 'm1', 0)",
        )

        // 概览与详情必须同口径：授权模型与渠道目录无交集时都算 0。
        val overviews = health.listHealthChannelOverviews().associateBy { it.id }
        assertEquals(0, overviews.getValue(stale.id).routableCredentials)
        assertFalse(overviews.getValue(stale.id).keys.single().routable)
        assertEquals(0, assertNotNull(channels.find(stale.id)).routableCredentialCount())

        val report = health.report(
            "24h", mapOf(stale.id to true), 30, now,
            routableCredentials = overviews.mapValues { it.value.routableCredentials },
        )
        assertEquals("NO_CREDENTIALS", report.channels.single().state)
    }


    @Test
    fun overviewExcludesDormantChannelMappings() = runBlocking {
        val cipher = CredentialCipher(ByteArray(32) { 7 })
        val channels = ChannelRepository(factory.database, cipher)
        val channel = channels.create(
            name = "dormant-model", baseUrl = "https://example.invalid/v1",
            keys = listOf(NewChannelKey("key", cipher.encrypt("secret"), models = listOf("m1"))),
            authType = "bearer", enabled = true,
            modelMappings = listOf(ChannelModelRecord("m1", "canonical-m1", "manual")),
        )
        sql("update channel_models set catalog_active = false where channel_id = '" + channel.id + "'")
        assertEquals(0, health.listHealthChannelOverviews().single().routableCredentials)
        assertEquals(0, channels.find(channel.id)!!.routableCredentialCount())
        assertTrue(channels.replaceModels(channel.id, listOf(ChannelModelRecord("m1", "canonical-m1", "manual"))))
        assertEquals(1, health.listHealthChannelOverviews().single().routableCredentials)
    }

    @Test
    fun failoverExclusionsAndStreamFailuresAreAggregatedIndependently() = runBlocking {
        logs.insert(log(listOf(
            attempt("a", 429).copy(index = 1, upstreamErrorCode = "rate_limit"),
            attempt("b").copy(index = 2),
        )))
        logs.insert(log(listOf(attempt("a").copy(elapsedMs = 3_000, firstTokenMs = 1_000)), outputTokens = 200))
        logs.insert(log(listOf(attempt("a").copy(errorCode = "client_cancelled")), failed = true))
        logs.insert(log(listOf(attempt("a").copy(upstreamErrorCode = "stream_error")), failed = true))

        val report = health.report("24h", mapOf("a" to true, "b" to true, "empty" to true), 30, now)
        val observedA = report.channels.first()
        assertFalse(report.indexing)
        assertEquals(3, observedA.metrics.attempts)
        assertEquals(1, observedA.metrics.successes)
        assertEquals(2, observedA.metrics.failures)
        assertEquals(1, observedA.metrics.excluded)
        assertEquals(1.0 / 3, observedA.metrics.successRate)
        assertEquals(3, observedA.requests.requests)
        assertEquals(2, observedA.requests.successes)
        assertEquals(1, observedA.requests.failoverRequests)
        assertEquals(1_000.0, observedA.metrics.p95FirstTokenMs)
        assertEquals(100.0, observedA.metrics.outputTokensPerSecond)
        assertEquals(1, report.channels[1].metrics.successes)
        // 历史重试没有分次用量，不能将请求输出总量记入最后一次尝试。
        assertEquals(0, report.channels[1].metrics.throughputSamples)
        assertEquals(HealthMetrics(), report.channels[2].metrics)
        assertEquals("CRITICAL", observedA.state)
        assertEquals("HEALTHY", report.channels[1].state)
        assertEquals("UNKNOWN", report.channels[2].state)

        val detail = health.detail("24h", subject(a), 30, emptyList(), now)
        assertEquals(mapOf("limited" to 1L, "other" to 1L), observedA.metrics.failureKinds)
        assertEquals("model-a", detail.byModelKey.single().model)
        assertEquals("key-a", detail.byModelKey.single().keyId)
        assertEquals(3L, detail.trend.sumOf { it.requests })
        assertEquals(1.0 / 3, detail.trend.last().failoverRate)
        assertEquals(24, detail.trend.size)
        assertEquals(3, detail.trend.sumOf { it.metrics.attempts })
        assertEquals("model-a", detail.byModel.single().id)
        assertEquals("responses", detail.byProtocol.single().id)
        assertEquals("key-a", detail.byKey.single().id)
        assertEquals("CRITICAL", detail.report.channels.single().state)
        assertEquals(setOf("rate_limit", "stream_error"), detail.errors.map { it.code }.toSet())
    }

    @Test
    fun throughputExcludesLegacyRetryTotalsButIncludesKnownAttemptOutput() = runBlocking {
        val billing = dev.soven.prismllm.api.attemptBilling(null, null, false)
        logs.insert(log(listOf(
            attempt("a", 429).copy(billing = billing.copy(outputTokens = 40)),
            attempt("b").copy(index = 2, billing = billing.copy(outputTokens = 90)),
        ), outputTokens = 130))
        suspend fun metrics() = health.report("24h", mapOf("b" to true), 30, now).channels.single().metrics
        assertEquals(100.0, metrics().outputTokensPerSecond)
        sql("update request_attempts set output_tokens_per_attempt = false, output_tokens = 130 where attempt_index = 2")
        assertEquals(0, metrics().throughputSamples)
        assertNull(metrics().outputTokensPerSecond)
    }

    @Test
    fun timeWindowsAreHalfOpenAndNonStreamingDoesNotContributeTokenLatency() = runBlocking {
        val day = 86_400_000L
        for (offset in listOf(day + 1, day, 1L, 0L)) {
            logs.insert(log(listOf(attempt("a")), createdAt = now - offset, stream = false))
        }
        val report = health.report("24h", mapOf("a" to true), 30, now)
        val metrics = report.channels.single().metrics
        assertEquals(2, metrics.attempts)
        assertEquals(0, metrics.firstTokenSamples)
        assertNull(metrics.p95FirstTokenMs)
        assertNull(metrics.outputTokensPerSecond)
        assertEquals(1_000.0, metrics.p95TotalMs)
        for ((window, days) in listOf("7d" to 7, "15d" to 15, "30d" to 30)) {
            val detail = health.detail(window, subject(a), 30, emptyList(), now)
            assertEquals(if (window == "7d") 28 else days, detail.trend.size)
            assertEquals(3, detail.report.channels.single().metrics.attempts)
            assertEquals(3, detail.trend.sumOf { it.metrics.attempts })
        }
    }

    @Test
    fun historicalIndexingIsBoundedIdempotentAndDeletedWithLogs() = runBlocking {
        logs.insert(log(listOf(attempt("a"))))
        logs.insert(log(emptyList()).copy(upstreamAttempts = null))
        sql("delete from request_attempts")
        sql("update request_logs set health_indexed = false")
        assertTrue(health.report("24h", mapOf("a" to true), 30, now).indexing)
        assertEquals(1, logs.indexHealthBatch(now - 86_400_000, 1))
        assertEquals(1, logs.indexHealthBatch(now - 86_400_000, 1))
        assertEquals(0, logs.indexHealthBatch(now - 86_400_000, 1))
        val report = health.report("24h", mapOf("a" to true), 30, now)
        assertFalse(report.indexing)
        assertEquals(1, report.channels.single().metrics.attempts)
        assertEquals(1, report.channels.single().requests.legacyRequests)
        sql("delete from request_logs")
        assertEquals(0, health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics.attempts)
    }

    @Test
    fun selectedBatchRemainsNonEmptyWhenAnotherInstanceIndexesItsRowsFirst() = runBlocking {
        val record = log(listOf(attempt("a")))
        logs.insert(record)
        sql("update request_logs set health_indexed = false")
        val id = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement("select id from request_logs where request_id = ?").use { statement ->
                statement.setString(1, record.requestId)
                statement.executeQuery().use { result ->
                    assertTrue(result.next())
                    result.getLong(1)
                }
            }
        }

        // Model two workers selecting the same pending ID: the first finishes
        // before the second begins processing its already selected batch.
        assertEquals(1, logs.indexHealthBatch(now - 86_400_000, 10))
        assertEquals(1, logs.indexSelectedHealthBatch(listOf(id)))
        assertEquals(1, health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics.attempts)
    }

    @Test
    fun historicalIndexingPrioritizesTheMostRecentPendingRequests() = runBlocking {
        logs.insert(log(listOf(attempt("a")), createdAt = now - 100))
        logs.insert(log(listOf(attempt("a")), createdAt = now - 10))
        sql("delete from request_attempts")
        sql("update request_logs set health_indexed = false")

        assertEquals(1, logs.indexHealthBatch(now - 86_400_000, 1))
        val indexedTimestamp = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select created_at from request_logs where health_indexed = true").use { result ->
                    assertTrue(result.next())
                    result.getLong(1)
                }
            }
        }
        assertEquals(now - 10, indexedTimestamp)
    }

    @Test
    fun historicalIndexingContinuesWhenPricingTiersAreCorrupted() = runBlocking {
        val brokenPrice = log(listOf(attempt("a")), createdAt = now - 1)
        val validPrice = log(listOf(attempt("a")), createdAt = now - 2)
        logs.insert(brokenPrice)
        logs.insert(validPrice)
        sql("update request_logs set price_tiers_json = 'not-json' where request_id = '${brokenPrice.requestId}'")
        sql("delete from request_attempts")
        sql("update request_logs set health_indexed = false")

        assertEquals(2, logs.indexHealthBatch(now - 86_400_000, 10))
        assertEquals(0, logs.indexHealthBatch(now - 86_400_000, 10))
        assertEquals(2, health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics.attempts)
    }

    @Test
    fun legacyRequestCountExcludesRequestsWithoutAnUpstreamAttempt() = runBlocking {
        logs.insert(log(emptyList()).copy(upstreamAttempts = null))
        logs.insert(log(emptyList(), failed = true).copy(upstreamAttempts = 0))

        val requests = health.report("24h", mapOf("a" to true), 30, now).channels.single().requests
        assertEquals(1, requests.legacyRequests, "Pre-migration logs have unknown attempt counts and remain eligible")
    }

    @Test
    fun historicalIndexingIsolatesSqlFailuresAndRetriesOnlyTheFailedRow() = runBlocking {
        logs.insert(log(listOf(attempt("a")), createdAt = now - 1))
        logs.insert(log(listOf(attempt("a")), createdAt = now - 2))
        sql("delete from request_attempts")
        sql("update request_logs set health_indexed = false")
        sql("alter table request_attempts add constraint reject_test_timestamp check (created_at <> ${now - 1})")
        try {
            assertFailsWith<org.jetbrains.exposed.v1.exceptions.ExposedSQLException> {
                logs.indexHealthBatch(now - 86_400_000, 10)
            }
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("select created_at, health_indexed from request_logs order by created_at desc").use { result ->
                        assertTrue(result.next())
                        assertEquals(now - 1, result.getLong(1))
                        assertFalse(result.getBoolean(2), "Failed row must remain pending for retry")
                        assertTrue(result.next())
                        assertEquals(now - 2, result.getLong(1))
                        assertTrue(result.getBoolean(2), "Healthy batch peer must commit independently")
                    }
                }
            }
            assertEquals(1, health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics.attempts)
        } finally {
            sql("alter table request_attempts drop constraint reject_test_timestamp")
        }
        assertEquals(1, logs.indexHealthBatch(now - 86_400_000, 10))
        assertEquals(0, logs.indexHealthBatch(now - 86_400_000, 10))
        assertEquals(2, health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics.attempts)
    }

    @Test
    fun pendingLegacyIndexingOnlyMasksTheAffectedChannels() = runBlocking {
        logs.insert(log(listOf(attempt("a"))))
        logs.insert(log(listOf(attempt("b"))))
        sql("update request_logs set health_indexed = false where channel_id = 'b'")
        val report = health.report("24h", mapOf("a" to true, "b" to true), 30, now)
        assertEquals("UNKNOWN", report.channels.first { it.channelId == "b" }.state)
        assertFalse(report.channels.first { it.channelId == "a" }.reason.contains("补齐"))
        val detailA = health.detail("24h", subject(a), 30, emptyList(), now)
        assertFalse(detailA.report.channels.single().reason.contains("补齐"))
    }

    @Test
    fun pendingLegacyIndexingIncludesChannelsSeenOnlyInAttempts() = runBlocking {
        logs.insert(log(listOf(attempt("a").copy(index = 1), attempt("b").copy(index = 2))))
        sql("delete from request_attempts")
        sql("update request_logs set health_indexed = false")

        val detailA = health.detail("24h", subject(a), 30, emptyList(), now)
        val detailB = health.detail("24h", subject(b), 30, emptyList(), now)
        val detailC = health.detail("24h", subject(channel("c")), 30, emptyList(), now)

        assertTrue(detailA.report.indexing)
        assertTrue(detailA.report.channels.single().reason.contains("补齐"))
        assertTrue(detailB.report.indexing)
        assertTrue(detailB.report.channels.single().reason.contains("补齐"))
        assertFalse(detailC.report.indexing)
    }

    @Test
    fun fullReportKeepsAttemptAndRequestCountsConsistentDuringCleanup() = runBlocking {
        logs.insert(log(listOf(attempt("a"))))
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { writer ->
            writer.autoCommit = false
            writer.createStatement().use { statement ->
                // 阻塞第一次访问 request_logs，让报告先完成 request_attempts 聚合。
                statement.execute("lock table request_logs in access exclusive mode")
                val reader = async(Dispatchers.IO) { health.report("24h", mapOf("a" to true), 30, now) }
                try {
                    withTimeout(5_000) {
                        val waiting = "select 1 from pg_locks where relation = 'request_logs'::regclass and not granted"
                        while (!statement.executeQuery(waiting).use { it.next() }) delay(10)
                    }
                    statement.executeUpdate("delete from request_logs")
                    writer.commit()
                } finally {
                    writer.rollback()
                }
                val first = reader.await().channels.single()
                assertEquals(1L, first.metrics.attempts)
                assertEquals(1L, first.requests.requests)
                assertEquals(0L, health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics.attempts)
            }
        }
    }

    @Test
    fun transactionalAlterAndIndexKeepTheAccessExclusiveLockUntilCommit() {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val table = "v45_lock_probe_$suffix"
        val index = "idx_v45_lock_probe_${suffix}_pending"
        sql("create table $table (id bigint primary key)")
        try {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { migration ->
                migration.autoCommit = false
                migration.createStatement().use { statement ->
                    statement.execute("alter table $table add column health_indexed boolean not null default false")
                    statement.execute("create index $index on $table (id) where not health_indexed")
                }
                try {
                    DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { reader ->
                        reader.createStatement().use { statement ->
                            statement.execute("set lock_timeout = '100ms'")
                            val error = assertFailsWith<SQLException> { statement.executeQuery("select * from $table") }
                            assertEquals("55P03", error.sqlState)
                        }
                    }
                } finally {
                    migration.rollback()
                }
            }
        } finally {
            sql("drop table if exists $table")
        }
    }

    @Test
    fun percentilesAndLongUpstreamErrorCodesDoNotLoseRequestLogs() = runBlocking {
        for (index in 1..20) {
            logs.insert(log(listOf(attempt("a").copy(firstTokenMs = index * 10L))))
        }
        val metrics = health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics
        assertEquals(105.0, metrics.p50FirstTokenMs!!, 0.001)
        assertEquals(190.5, metrics.p95FirstTokenMs!!, 0.001)
        assertEquals("HEALTHY", health.report("24h", mapOf("a" to true), 30, now).channels.single().state)
        val longError = "upstream_" + "a".repeat(180)
        logs.insert(log(listOf(attempt("a", 503).copy(upstreamErrorCode = longError)), failed = true))
        assertEquals(21, health.report("24h", mapOf("a" to true), 30, now).channels.single().metrics.attempts)
        assertEquals(longError, health.detail("24h", subject(a), 30, emptyList(), now).errors.single().code)
    }

    @Test
    fun recentFailuresAreNotHiddenByDaySuccesses() = runBlocking {
        repeat(80) {
            logs.insert(log(listOf(attempt("a")), createdAt = now - 7_200_000))
        }
        repeat(20) { index ->
            logs.insert(log(listOf(attempt("a", if (index < 4) 503 else 200)), failed = index < 4))
        }
        val summary = health.report("24h", mapOf("a" to true), 30, now).channels.single()
        assertEquals("HEALTHY", summary.state)
        assertEquals(0.96, summary.metrics.successRate)
        val recent = assertNotNull(summary.recent)
        assertEquals(now - 3_600_000, recent.from)
        assertEquals(now, recent.to)
        assertEquals(20, recent.metrics.attempts)
        assertEquals(4, recent.metrics.failures)
        assertEquals("CRITICAL", recent.state)
    }

    @Test
    fun recentWindowDoesNotReuseDaySamplesOrIgnoreCredentialState() = runBlocking {
        repeat(25) {
            logs.insert(log(listOf(attempt("a")), createdAt = now - 7_200_000))
        }
        val summary = health.report("24h", mapOf("a" to true), 30, now).channels.single()
        assertEquals(25, summary.metrics.attempts)
        assertEquals("HEALTHY", summary.state)
        assertEquals("成功率正常", summary.reason)
        assertEquals(0, summary.recent!!.metrics.attempts)
        assertEquals("UNKNOWN", summary.recent!!.state)
        assertEquals(25, summary.recentAttempts.size)
        assertEquals("DISABLED", health.report("24h", mapOf("a" to false), 30, now).channels.single().recent!!.state)
        assertEquals("NO_CREDENTIALS", health.report(
            "24h", mapOf("a" to true), 30, now, routableCredentials = mapOf("a" to 0),
        ).channels.single().recent!!.state)
    }

    @Test
    fun detailJudgesEachWindowIndependentlyOfAnIdleHour() = runBlocking {
        val lastAttempt = now - 6 * 3_600_000L
        logs.insert(log(listOf(attempt("a", 503)), createdAt = lastAttempt, failed = true))
        logs.insert(log(listOf(attempt("a").copy(errorCode = "client_cancelled"))))
        for (window in listOf("15m", "1h", "6h", "24h", "7d", "15d", "30d")) {
            val summary = health.detail(window, subject(a), 30, emptyList(), now).report.channels.single()
            val hasSample = window !in setOf("15m", "1h")
            assertEquals(if (hasSample) "CRITICAL" else "UNKNOWN", summary.state, window)
            assertEquals(if (hasSample) lastAttempt else null, summary.metrics.lastObservedAt, window)
            val recent = assertNotNull(summary.recent)
            assertEquals(0L, recent.metrics.attempts, window)
            assertEquals("UNKNOWN", recent.state, window)
        }
    }

    @Test
    fun compactOverviewSharesStatisticsButHonorsRefreshExpiryAndConfiguration() = runBlocking {
        logs.insert(log(listOf(attempt("a")), createdAt = now - 7_200_000))
        suspend fun compact(at: Long = now, count: Int = 1, refresh: Boolean = false) =
            health.compactOverview(mapOf("a" to true), 30, mapOf("a" to count), refresh, at)
        val full = health.report("24h", mapOf("a" to true), 30, now).channels.single()
        val concurrent = List(6) { async { compact() } }.awaitAll()
        assertTrue(concurrent.all { it === concurrent.first() })
        val summary = concurrent.first().channels.single()
        assertEquals(full.recentAttempts, summary.recentAttempts)
        assertEquals(full.metrics.p95FirstTokenMs, summary.metrics.p95FirstTokenMs)
        assertEquals(full.state, summary.state)
        assertEquals("HEALTHY", summary.state)
        assertEquals("UNKNOWN", summary.recent!!.state)
        assertEquals(0, summary.requests.requests)
        assertNull(summary.metrics.p95TotalMs)
        logs.insert(log(listOf(attempt("a", 503)), failed = true))
        assertEquals(1, compact(now + 4999).channels.single().metrics.attempts)
        assertEquals(2, compact(now + 5000).channels.single().metrics.attempts)
        assertEquals("NO_CREDENTIALS", compact(now + 5001, count = 0).channels.single().state)
        assertEquals("CRITICAL", compact(now + 5002).channels.single().state)
        logs.insert(log(listOf(attempt("a"))))
        assertEquals(3, compact(now + 5003, refresh = true).channels.single().metrics.attempts)
        assertTrue(health.compactOverview(emptyMap(), 30, emptyMap(), now = now + 5004).channels.isEmpty())
    }

    @Test
    fun recentAttemptsAreBoundedPerChannelAndExcludeCancelledAttempts() = runBlocking {
        repeat(35) { index ->
            logs.insert(log(listOf(attempt("a")), createdAt = now - 1000 + index))
        }
        repeat(5) { index ->
            logs.insert(log(listOf(attempt("b")), createdAt = now - 100 + index))
        }
        logs.insert(log(listOf(attempt("a").copy(errorCode = "client_cancelled"))))
        logs.insert(log(listOf(attempt("a", 400))))
        logs.insert(log(listOf(attempt("a").copy(skipped = true))))
        val report = health.report("24h", mapOf("a" to true, "b" to true), 30, now)
        val recent = report.channels.first { it.channelId == "a" }.recentAttempts
        assertEquals(30, recent.size)
        assertEquals(now - 995, recent.first().createdAt)
        assertEquals(now - 966, recent.last().createdAt)
        assertTrue(recent.all { it.outcome == "SUCCESS" })
        assertEquals(5, report.channels.first { it.channelId == "b" }.recentAttempts.size)
        val detail = health.detail("24h", subject(a), 30, emptyList(), now)
        assertEquals(recent, detail.report.channels.single().recentAttempts)
    }

    @Test
    fun recentAttemptsKeepStreamFailuresAndStableOrderWithinARequest() = runBlocking {
        logs.insert(log(listOf(
            attempt("a", 503),
            attempt("a").copy(index = 2, errorCode = "responses_failed"),
        ), failed = true))
        val summary = health.report("24h", mapOf("a" to true), 30, now).channels.single()
        assertEquals(listOf(1, 2), summary.recentAttempts.map { it.attemptIndex })
        assertEquals(listOf("FAILURE", "FAILURE"), summary.recentAttempts.map { it.outcome })
        assertEquals(200, summary.recentAttempts.last().statusCode)
        assertEquals("responses_failed", summary.recentAttempts.last().errorCode)
        assertEquals(2, summary.recent!!.metrics.failures)
        assertEquals("CRITICAL", summary.state)
        assertEquals("CRITICAL", summary.recent!!.state)
    }

    @Test
    fun recentWindowIsHalfOpenAndOldPendingRowsDoNotOverrideIt() = runBlocking {
        repeat(20) {
            logs.insert(log(listOf(attempt("a")), createdAt = now - 3_600_000))
        }
        logs.insert(log(listOf(attempt("a", 503)), createdAt = now, failed = true))
        logs.insert(log(listOf(attempt("a", 503)), createdAt = now - 86_400_001, failed = true))
        logs.insert(log(listOf(attempt("a")), createdAt = now - 7_200_000))
        sql("update request_logs set health_indexed = false where created_at = " + (now - 7_200_000))
        val summary = health.report("24h", mapOf("a" to true), 30, now).channels.single()
        assertEquals("UNKNOWN", summary.state)
        assertEquals(20, summary.recent!!.metrics.attempts)
        assertEquals("HEALTHY", summary.recent!!.state)
        assertEquals(21, summary.recentAttempts.size)
        assertTrue(summary.recentAttempts.all { it.outcome == "SUCCESS" })
        sql("update request_logs set health_indexed = false")
        assertEquals("UNKNOWN", health.report("24h", mapOf("a" to true), 30, now).channels.single().recent!!.state)
    }

    @Test
    fun notificationSnapshotMatchesRecentHealthAndPreservesPendingIndexSemantics() = runBlocking {
        val cipher = CredentialCipher(java.security.SecureRandom().generateSeed(32))
        val channels = ChannelRepository(factory.database, cipher)
        val channel = channels.create(
            name = "notification-health", baseUrl = "https://example.invalid/v1",
            keys = listOf(NewChannelKey("key", cipher.encrypt(UUID.randomUUID().toString()), models = listOf("m1"))),
            authType = "bearer", enabled = true, modelMappings = listOf(ChannelModelRecord("m1")),
        )
        val sample = attempt(channel.id).copy(channelKeyId = channel.keys.single().id, upstreamModel = "m1")
        repeat(80) { logs.insert(log(listOf(sample), createdAt = now - 7_200_000)) }
        repeat(20) { index -> logs.insert(log(listOf(sample.copy(statusCode = if (index < 4) 503 else 200)), failed = index < 4)) }
        val recent = health.report("24h", mapOf(channel.id to true), 30, now).channels.single().recent!!
        val notification = health.recentHealth(now).single()
        assertEquals(recent.metrics, notification.metrics)
        assertEquals("CRITICAL", notification.state)
        assertTrue(notification.recentAttempts.isEmpty())
        sql("update request_logs set health_indexed = false")
        assertEquals("UNKNOWN", health.recentHealth(now).single().state)
        sql("update channel_keys set state = 'MANUAL_DISABLED'")
        assertEquals("NO_CREDENTIALS", health.recentHealth(now).single().state)
        sql("update channels set enabled = false")
        assertEquals("DISABLED", health.recentHealth(now).single().state)
    }

    @Test
    fun shortWindowsSeparateRecentHistoryAndFilterFailuresBeforeFallback() = runBlocking {
        val first = attempt("a", 429).copy(upstreamErrorCode = "limited")
        val record = log(listOf(first, attempt("b").copy(index = 2)))
        logs.insert(record)
        logs.insert(log(listOf(attempt("a")), createdAt = now - 1_000_000L))
        val filter = dev.soven.prismllm.requestlog.domain.RequestLogQuery(
            failedAttemptChannel = "a", attemptError = "limited", attemptModel = "model-a", attemptKeyId = "key-a",
        )
        assertEquals(record.requestId, logs.listForDisplay(10, filters = filter).single().requestId)
        assertTrue(logs.listForDisplay(10, filters = filter.copy(attemptKeyId = "key-b")).isEmpty())
        assertTrue(logs.listForDisplay(10, filters = filter.copy(to = now - 1)).isEmpty())
        for ((window, size) in mapOf("15m" to 15, "1h" to 12, "6h" to 24)) {
            val detail = health.detail(window, subject(a), 30, emptyList(), now)
            assertEquals(size, detail.trend.size)
            assertEquals(if (window == "15m") 1L else 2L, detail.trend.sumOf { it.metrics.attempts })
            assertEquals(2L, detail.report.channels.single().recent?.metrics?.attempts)
            assertEquals(1.0, detail.trend.last().failoverRate)
        }
    }

    private fun subject(channel: ChannelRecord) = HealthChannelSubject(
        channel.id, channel.enabled, channel.keys.associate { it.id to it.name },
    )

    private fun channel(id: String) = ChannelRecord(id, id, "https://example.invalid/v1", "bearer", listOf(GatewayProtocol.RESPONSES), true, now, now)

    private fun attempt(channel: String, status: Int = 200) = UpstreamAttemptRecord(
        index = 1, channelId = channel, channelKeyId = "key-$channel", upstreamModel = "model-$channel",
        upstreamProtocol = GatewayProtocol.RESPONSES, statusCode = status, elapsedMs = 1_000, firstTokenMs = 100,
    )

    private fun log(attempts: List<UpstreamAttemptRecord>, outputTokens: Long = 90, createdAt: Long = now - 1, stream: Boolean = true, failed: Boolean = false) = RequestLogRecord(
        requestId = UUID.randomUUID().toString(), clientKeyId = null, clientKeyName = null, alias = "test-model",
        channelId = attempts.lastOrNull()?.channelId ?: a.id, channelName = "test-channel", upstreamModel = "test-model",
        protocol = GatewayProtocol.RESPONSES, stream = stream, statusCode = if (failed) 502 else 200,
        firstTokenMs = null, totalMs = 2_000, inputTokens = 10, outputTokens = outputTokens, cachedTokens = null,
        reasoningTokens = null, reasoningEffort = null, totalTokens = outputTokens + 10, usageKnown = true,
        costAmount = null, costCurrency = null, inputPricePerMillion = null, outputPricePerMillion = null,
        cachedInputPricePerMillion = null, errorCode = if (failed) "failed" else null,
        failureStage = if (failed) FailureStage.UPSTREAM else null, errorMessage = null, upstreamErrorCode = null,
        createdAt = createdAt, upstreamAttempts = attempts.size, attempts = attempts,
    )

    private fun sql(statement: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }
}
