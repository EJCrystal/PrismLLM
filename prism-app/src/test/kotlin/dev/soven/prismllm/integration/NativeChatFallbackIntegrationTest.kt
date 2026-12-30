package dev.soven.prismllm.integration

import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.KeyDisableAction
import dev.soven.prismllm.channel.domain.key.KeyDisablePolicy
import dev.soven.prismllm.channel.domain.key.KeyDisableRule
import dev.soven.prismllm.channel.domain.key.KeyRuleRequestAction
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.fake.FakeUpstream
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.resilience.FailureKind
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-4")
@Tag("channel")
@Tag("protocol")
class NativeChatFallbackIntegrationTest : GatewayIntegrationTestBase() {
    @Test
    fun messagesConversionSettlesTrailingUsageAfterInitialError() = checkConvertedChatError(afterContent = false)

    @Test
    fun messagesConversionSettlesTrailingUsageAfterCommittedError() = checkConvertedChatError(afterContent = true)

    @Test
    fun convertedChatErrorKeepsFirstFailureAndOnlyTakesUsageBeforeDone() =
        checkConvertedChatError(afterContent = false, scenario = "chat-error-mixed-tail")

    private fun checkConvertedChatError(
        afterContent: Boolean,
        scenario: String = if (afterContent) "chat-error-with-usage-after-content" else "chat-error-with-usage",
    ) = runBlocking {
        val primary = dailyChannel("primary", scenario, requestLimit = 10)
        if (afterContent) pinModelChannels("m1", primary, dailyChannel("backup", "ok", requestLimit = 10))
        createPrice(primary, "m1", input = "10", output = "20")
        val key = createClientKey(ClientKeyQuotaLimits(dailyTokens = 1_000, dailyRequestLimit = 10))
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/messages") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","stream":true,"max_tokens":32,"messages":[{"role":"user","content":"hi"}]}""")
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertEquals(afterContent, body.contains("Hel"), body)
            assertEquals(1, body.lineSequence().count { it == "event: error" }, body)
            assertTrue(body.contains("upstream down"), body)
            assertFalse(body.contains("rate limited") || body.contains("response.completed"), body)
            assertFalse(body.contains("message_stop"), body)
            assertFalse(body.contains("[DONE]"), body)
            assertEquals(listOf(scenario), fake.requests.map { it.scenario })
            val log = awaitRequestLog()
            val cost = BigDecimal("0.00011000")
            assertEquals("chat_failed", log.errorCode)
            assertEquals(9L, log.totalTokens)
            assertEquals(cost, log.costAmount)
            val attempt = log.attempts.single()
            assertEquals("upstream_down", attempt.upstreamErrorCode)
            assertNull(attempt.upstreamReportedModel)
            assertEquals(9L, attempt.billing?.totalTokens)
            assertSingleCharge(primary, cost)
        }
    }

    @Test
    fun failFastStillHonoursTheUpstreamRateLimitDeadline() = runBlocking {
        val rule = KeyDisableRule(
            id = "no_failover", name = "快速失败", statusCodes = listOf(200),
            requestAction = KeyRuleRequestAction.FAIL_FAST, action = KeyDisableAction.NONE,
        )
        app.keyAutoDisableRepository.saveSettings(KeyDisablePolicy(rules = listOf(rule)))
        val primary = createChannel("primary", "chat-throttled")
        pinModelChannels("m1", primary, createChannel("backup", "ok"))
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.chat(key, stream = true)
            assertTrue(response.bodyAsText().contains("rate_limit_exceeded"))
            assertEquals(listOf("chat-throttled"), fake.requests.map { it.scenario })
            val attempt = awaitRequestLog().attempts.single()
            assertEquals(429, attempt.upstreamErrorStatusCode)
            assertFalse(attempt.retryable)
            val until = app.candidateCooldown.cooldownUntil(primary.id, primary.keys.single().id, "m1")!!
            val remaining = until - System.currentTimeMillis()
            assertTrue(remaining in 15_000L..20_000L, "remaining=$remaining")
        }
    }

    @Test
    fun jsonErrorSurvivesSkippedBackup() = checkSkippedBackup(stream = false)

    @Test
    fun sseErrorPreservesTrailingUsageAndOneDoneAfterSkippedBackup() = checkSkippedBackup(stream = true)

    @Test
    fun replayedErrorDoesNotIncurPerRequestCharge() = checkSkippedBackup(stream = true, perRequest = true)

    private fun checkSkippedBackup(stream: Boolean, perRequest: Boolean = false) = runBlocking {
        val primary = dailyChannel("primary", "chat-error-with-usage", requestLimit = 10)
        val backup = dailyChannel("backup", "ok", requestLimit = 0)
        pinModelChannels("m1", primary, backup)
        if (perRequest) {
            app.modelPriceRepository.create(
                channelId = primary.id, upstreamModel = "m1", currency = "USD",
                inputPricePerMillion = BigDecimal.ZERO, outputPricePerMillion = BigDecimal.ZERO,
                cachedInputPricePerMillion = null, pricingMode = PricingMode.PER_REQUEST,
                perRequestPrice = BigDecimal("0.05"),
            )
        } else {
            createPrice(primary, "m1", input = "10", output = "20")
        }
        val cost = BigDecimal(if (perRequest) "0.00000000" else "0.00011000")
        val key = createClientKey(ClientKeyQuotaLimits(dailyTokens = 1_000, dailyRequestLimit = 10))
        testApplication {
            application { app.install(this) }
            val response = client.chat(key, stream)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertNull(response.headers[HttpHeaders.RetryAfter])
            if (stream) {
                assertEquals(ContentType.Text.EventStream, response.contentType()?.withoutParameters())
                assertEquals(FakeUpstream.CHAT_ERROR_WITH_USAGE_SSE, body.removePrefix(": connected\n"))
                assertEquals(1, body.lineSequence().count { it == "data: [DONE]" })
                assertEquals(body.toByteArray().size.toLong(), app.routingLiveTraces.snapshot().traces.single().bytesOut)
            } else {
                assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
                assertEquals(FakeUpstream.CHAT_ERROR_WITH_USAGE_JSON, body)
            }
            assertEquals(listOf("chat-error-with-usage"), fake.requests.map { it.scenario })
            val log = awaitRequestLog()
            assertEquals(200, log.statusCode)
            assertEquals("chat_failed", log.errorCode)
            assertEquals("""{"error":{"message":"upstream down","code":"upstream_down"}}""", log.upstreamErrorBody)
            assertEquals(primary.id, log.channelId)
            assertEquals(primary.keys.single().id, log.channelKeyId)
            assertEquals(1, log.upstreamAttempts)
            assertEquals(listOf(false, true), log.attempts.map { it.skipped })
            val attempt = log.attempts.first()
            assertTrue(attempt.committed)
            assertEquals(200, attempt.statusCode)
            assertEquals(500, attempt.upstreamErrorStatusCode)
            assertEquals("upstream_down", attempt.upstreamErrorCode)
            assertEquals(9L, attempt.billing?.totalTokens)
            assertEquals(cost.toPlainString(), attempt.billing?.costUsd)
            val skipped = log.attempts.last()
            assertEquals(backup.id, skipped.channelId)
            assertEquals("key_rate_limit_daily_requests", skipped.skipReason)
            assertNull(skipped.billing)
            assertEquals(9L, log.totalTokens)
            assertEquals(cost, log.costAmount)
            assertSingleCharge(primary, cost)
            assertEquals(0L, app.channelKeyDailyQuotaService.currentUsage(backup.keys.single()).requests)
        }
    }

    private suspend fun assertSingleCharge(primary: ChannelRecord, cost: BigDecimal) {
        val caller = app.clientKeyRepository.list().single()
        val period = dailyQuotaPeriod(System.currentTimeMillis(), caller.quotas.resetSchedule)
        awaitCondition("调用方与首选渠道只结算一次失败尝试的用量") {
            val clientUsage = app.clientKeyQuotaRepository.usage(caller.id, period)
            val channelUsage = app.channelKeyDailyQuotaService.currentUsage(primary.keys.single())
            clientUsage.dailyRequests == 1L && clientUsage.dailyTokens == 9L && clientUsage.dailyUsdCost.compareTo(cost) == 0 &&
                channelUsage.requests == 1L && channelUsage.tokens == 9L && channelUsage.usdCost.compareTo(cost) == 0
        }
    }

    @Test
    fun explicitFailoverStillAccountsForTrailingUsageWithoutReplayingTheEnvelope() = runBlocking {
        val rule = KeyDisableRule(
            id = "mandatory_failover", name = "强制切换", statusCodes = listOf(200),
            requestAction = KeyRuleRequestAction.FAILOVER, action = KeyDisableAction.NONE,
        )
        app.keyAutoDisableRepository.saveSettings(KeyDisablePolicy(rules = listOf(rule)))
        createChannel("primary", "chat-error-with-usage")
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.chat(key, stream = true)
            assertEquals(HttpStatusCode.BadGateway, response.status)
            assertFalse(response.bodyAsText().contains("vendor_marker"))
            val log = awaitRequestLog()
            assertEquals(9L, log.totalTokens)
            assertFalse(log.attempts.single().committed)
        }
    }

    @Test
    fun cooldownFallbackFailureSupersedesTheBufferedChatResponse() = runBlocking {
        // 保留一次尝试预算，覆盖两个候选池自然耗尽的分支。
        app.close()
        app = GatewayApplication(config(maxAttempts = 3))
        val primary = createChannel("primary", "chat-error-with-usage")
        val cooled = createChannel("cooled", "429-retry-after")
        pinModelChannels("m1", primary, cooled)
        val permit = app.candidateCooldown.forceAcquire(cooled.id, cooled.keys.single().id, "m1")
        app.candidateCooldown.recordFailure(permit, FailureKind.RATE_LIMITED, retryAfterMs = 60_000)
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.chat(key, stream = true)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.TooManyRequests, response.status, body)
            assertEquals("1", response.headers[HttpHeaders.RetryAfter])
            assertFalse(body.contains("vendor_marker"))
            assertEquals(listOf("chat-error-with-usage", "429-retry-after"), fake.requests.map { it.scenario })
            val log = awaitRequestLog()
            assertEquals(cooled.id, log.channelId)
            assertEquals(listOf(200, 429), log.attempts.map { it.statusCode })
            assertEquals("rate_limit_exceeded", log.attempts.last().upstreamErrorCode)
            assertEquals(9L, log.totalTokens)
        }
    }

    @Test
    fun laterUpstreamErrorSupersedesTheBufferedResponseEvenWhenTheLastKeyIsSkipped() = runBlocking {
        app.close()
        app = GatewayApplication(config(maxAttempts = 3))
        val primary = createChannel("primary", "chat-error-with-usage")
        val second = createChannel("second", "429-retry-after")
        val exhausted = dailyChannel("exhausted", "ok", requestLimit = 0)
        pinModelChannels("m1", primary, second, exhausted)
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.chat(key, stream = true)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.TooManyRequests, response.status, body)
            assertEquals("1", response.headers[HttpHeaders.RetryAfter])
            assertFalse(body.contains("vendor_marker"))
            assertEquals(listOf("chat-error-with-usage", "429-retry-after"), fake.requests.map { it.scenario })
            val log = awaitRequestLog()
            assertEquals(second.id, log.channelId)
            assertEquals(2, log.upstreamAttempts)
            assertEquals(listOf(false, false, true), log.attempts.map { it.skipped })
            assertFalse(log.attempts.first().committed)
            assertEquals(1, log.attempts[1].failoverFromIndex)
            assertEquals("rate_limit_exceeded", log.attempts[1].upstreamErrorCode)
            assertEquals(9L, log.totalTokens)
            val attempts = app.routingLiveTraces.snapshot().traces.single().attempts
            assertEquals(2L, attempts.first().outputTokens)
            assertNull(attempts.last().outputTokens)
        }
    }

    private suspend fun dailyChannel(name: String, scenario: String, requestLimit: Long) = app.channelRepository.create(
        name = name,
        baseUrl = "${fake.baseUrl}/$scenario/v1",
        keys = listOf(NewChannelKey(
            name = name, credential = app.credentialCipher.encrypt("test-secret"), models = listOf("m1"),
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = requestLimit, dailyTokenLimit = 1_000),
        )),
        authType = "bearer", protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
        enabled = true, modelMappings = mappingsOf("m1"),
    )

    private suspend fun HttpClient.chat(key: String, stream: Boolean) = post("/v1/chat/completions") {
        header(HttpHeaders.Authorization, "Bearer $key")
        contentType(ContentType.Application.Json)
        setBody("""{"model":"m1","stream":$stream,"messages":[]}""")
    }
}
