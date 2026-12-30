package dev.soven.prismllm.api

import dev.soven.prismllm.config.GatewayConfig
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.domain.key.KeyDisableAction
import dev.soven.prismllm.channel.domain.key.KeyDisablePolicy
import dev.soven.prismllm.channel.domain.key.KeyDisableRule
import dev.soven.prismllm.channel.domain.key.KeyRuleMatchLogic
import dev.soven.prismllm.channel.domain.key.KeyRuleRequestAction
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.requestlog.infra.UpstreamAttemptCodec
import dev.soven.prismllm.fake.FakeUpstream
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.requestlog.domain.RetentionPolicy
import dev.soven.prismllm.requestlog.domain.ChannelHealthReport
import dev.soven.prismllm.requestlog.domain.ChannelHealthDetail
import dev.soven.prismllm.resilience.FailureKind
import dev.soven.prismllm.shared.crypto.ClientKeyHasher
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import java.net.ServerSocket
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("channel")
class ProxyAttemptLoggingIntegrationTest {
    private lateinit var postgres: PostgreSQLContainer<*>
    private lateinit var fake: FakeUpstream
    private lateinit var app: GatewayApplication
    private lateinit var clientKey: String

    @BeforeAll
    fun startInfrastructure() {
        postgres = PostgreSQLContainer("postgres:16-alpine").apply { start() }
        fake = FakeUpstream().apply { start() }
    }

    @AfterAll
    fun stopInfrastructure() {
        fake.stop()
        postgres.stop()
    }

    @BeforeEach
    fun setUp() = runBlocking {
        fake.requests.clear()
        val config = GatewayConfig.fromEnv(mapOf(
            "DATABASE_URL" to postgres.jdbcUrl,
            "DATABASE_USER" to postgres.username,
            "DATABASE_PASSWORD" to postgres.password,
            "GATEWAY_MASTER_KEY" to Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            "ADMIN_PASSWORD" to "test-password",
            "CONNECT_TIMEOUT_MS" to "1000",
            "TOTAL_TIMEOUT_MS" to "5000",
        )).copy(
            retention = RetentionPolicy(cleanupEnabled = false),
            upstreamHeaderRefreshEnabled = false,
            modelPriceCatalogUrl = fake.baseUrl + "/catalog.json",
        )
        app = GatewayApplication(config)
        app.databaseFactory.migrate()
        val generated = ClientKeyHasher.generate()
        app.clientKeyRepository.create("attempt-log-test", generated.hash, generated.prefix, true, null)
        clientKey = generated.raw
    }

    @AfterEach
    fun tearDown() {
        if (::app.isInitialized) app.close()
    }

    @Test
    fun `credential decryption failures do not create upstream attempts`() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (stream in listOf(false, true)) {
                val modelId = "invalid-credential-$stream"
                createChannel(modelId, "${fake.baseUrl}/ok/v1", invalidCredential = true)
                val requestId = UUID.randomUUID().toString()
                val response = client.sendRequest(modelId, stream, requestId)
                assertEquals(HttpStatusCode.BadGateway, response.status, response.bodyAsText())
                val log = awaitRequestLog(requestId)
                assertEquals("upstream_credential_invalid", log.errorCode)
                assertEquals(0, log.upstreamAttempts)
                assertNull(log.upstreamProtocol)
                assertTrue(log.attempts.isEmpty())
            }
        }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `connection failures still create upstream attempts without a response`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        testApplication {
            application { app.install(this) }
            for (stream in listOf(false, true)) {
                val modelId = "connection-failure-$stream"
                createChannel(modelId, "http://127.0.0.1:$port/v1")
                val requestId = UUID.randomUUID().toString()
                val response = client.sendRequest(modelId, stream, requestId)
                assertEquals(HttpStatusCode.BadGateway, response.status, response.bodyAsText())
                val log = awaitRequestLog(requestId)
                assertEquals(1, log.upstreamAttempts)
                val attempt = log.attempts.single()
                assertEquals("upstream_unreachable", attempt.errorCode)
                assertNull(attempt.statusCode)
            }
        }
    }

    @Test
    fun `records upstream reported model for non-stream and stream attempts`() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (stream in listOf(false, true)) {
                val modelId = "requested-model-$stream"
                createChannel(modelId, "${fake.baseUrl}/reported-model/v1")
                val requestId = UUID.randomUUID().toString()
                val response = client.sendRequest(modelId, stream, requestId)
                assertEquals(HttpStatusCode.OK, response.status)
                val attempt = awaitRequestLog(requestId).attempts.single()
                assertEquals(modelId, attempt.upstreamModel)
                assertEquals("reported-by-upstream", attempt.upstreamReportedModel)
                assertEquals("reported-by-upstream", awaitRequestLog(requestId).toResponse().attempts.single().upstreamReportedModel)
            }
        }
    }

    @Test
    fun `request log records client ip and user agent`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "client-info"
            createChannel(modelId, "${fake.baseUrl}/ok/v1")
            val requestId = UUID.randomUUID().toString()
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                header("X-Request-Id", requestId)
                header(HttpHeaders.UserAgent, "prism-llm-integration-test/1.0")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"$modelId","messages":[]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val log = awaitRequestLog(requestId)
            assertEquals("prism-llm-integration-test/1.0", log.clientUserAgent)
            assertTrue(!log.clientIp.isNullOrBlank(), "clientIp 应记录，实际为 ${log.clientIp}")
            // 管理面响应同样携带来源信息。
            assertEquals(log.clientIp, awaitRequestLog(requestId).toResponse().clientIp)
            assertEquals(log.clientUserAgent, awaitRequestLog(requestId).toResponse().clientUserAgent)
        }
    }

    @Test
    fun `request log sanitizes whitespace and truncates user agent`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "client-info-sanitized"
            createChannel(modelId, "${fake.baseUrl}/ok/v1")
            val requestId = UUID.randomUUID().toString()
            val rawUa = "curl/7.88.1\tCustomClient/" + "x".repeat(350)
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                header("X-Request-Id", requestId)
                header(HttpHeaders.UserAgent, rawUa)
                contentType(ContentType.Application.Json)
                setBody("""{"model":"$modelId","messages":[]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val log = awaitRequestLog(requestId)
            val expectedUa = ("curl/7.88.1 CustomClient/" + "x".repeat(350)).take(300)
            assertEquals(expectedUa, log.clientUserAgent)
            assertEquals(300, log.clientUserAgent?.length)
        }
    }

    @Test
    fun `request log records client info on failure`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val requestId = UUID.randomUUID().toString()
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer invalid-key-token")
                header("X-Request-Id", requestId)
                header(HttpHeaders.UserAgent, "unauthorized-client/2.0")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"non-existent-model","messages":[]}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            val log = awaitRequestLog(requestId)
            assertEquals("unauthorized-client/2.0", log.clientUserAgent)
            assertTrue(!log.clientIp.isNullOrBlank(), "clientIp 应记录，实际为 ${log.clientIp}")
        }
    }

    @Test
    fun `malformed stream metadata does not interrupt delivery or erase reported model`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "reported-model-malformed"
            createChannel(modelId, "${fake.baseUrl}/reported-model-malformed/v1")
            val requestId = UUID.randomUUID().toString()
            val response = client.sendRequest(modelId, true, requestId)
            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.bodyAsText()
            assertTrue(body.contains("{not-json}"))
            assertTrue(body.contains("data: []"))
            assertTrue(body.contains("[DONE]"))
            val log = awaitRequestLog(requestId)
            assertNull(log.errorCode)
            assertEquals("reported-by-upstream", log.attempts.single().upstreamReportedModel)
        }
    }

    @Test
    fun `responses rate limit before output fails over before committing stream`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "responses-rate-limit-retry"
            createChannel(modelId, "${fake.baseUrl}/responses-rate-limit/v1", protocol = GatewayProtocol.RESPONSES)
            createChannel(modelId, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.RESPONSES, namePrefix = "2")
            val primary = app.channelRepository.list().single { it.name == "1-$modelId" }
            val requestId = UUID.randomUUID().toString()
            val requestCount = fake.requests.size

            val response = client.sendProtocolStreamRequest(modelId, GatewayProtocol.RESPONSES, requestId)
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(body.contains("response.completed"), body)
            assertFalse(body.contains("rate_limit_exceeded"), body)
            assertEquals(requestCount + 2, fake.requests.size)
            val log = awaitRequestLog(requestId)
            assertEquals(2, log.upstreamAttempts)
            assertEquals(2, log.attempts.size)
            val failed = log.attempts.first()
            assertEquals(primary.id, failed.channelId)
            assertEquals(200, failed.statusCode)
            assertEquals(429, failed.upstreamErrorStatusCode)
            assertEquals("rate_limit_exceeded", failed.upstreamErrorCode)
            assertEquals("upstream_error", failed.errorCode)
            assertTrue(failed.retryable)
            assertFalse(failed.committed)
            assertNull(failed.firstTokenMs)
            assertEquals("Upstream rate limit exceeded Bearer [REDACTED] sk-[REDACTED]", failed.errorMessage)
            assertFalse(failed.errorMessage!!.contains("abc.def.ghi"))
            assertFalse(failed.errorMessage!!.contains("sk-1234567890abcdef"))
            assertTrue(app.candidateCooldown.isBlocked(primary.id, primary.keys.single().id, modelId))
            val cooldownRemainingMs =
                app.candidateCooldown.cooldownUntil(primary.id, primary.keys.single().id, modelId)!! - System.currentTimeMillis()
            assertTrue(cooldownRemainingMs in 45_000L..55_000L, "cooldownRemainingMs=$cooldownRemainingMs")
            val succeeded = log.attempts.last()
            assertEquals(200, succeeded.statusCode)
            assertNull(succeeded.upstreamErrorStatusCode)
            assertNull(succeeded.errorCode)
            assertTrue(succeeded.committed)
            assertEquals(failed.index, succeeded.failoverFromIndex)
            assertEquals("upstream_error", succeeded.failoverReason)
            assertEquals(failed.index, log.toResponse().attempts.last().failoverFromIndex)
            assertEquals("upstream_error", log.toResponse().attempts.last().failoverReason)
            assertTrue(app.candidateCooldown.isBlocked(primary.id, primary.keys.single().id, modelId))
        }
    }

    @Test
    fun `responses rate limit with no fallback returns 429 before committing stream`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "responses-rate-limit-exhausted"
            createChannel(modelId, "${fake.baseUrl}/responses-rate-limit-error/v1", protocol = GatewayProtocol.RESPONSES)
            val requestId = UUID.randomUUID().toString()

            val response = client.sendProtocolStreamRequest(modelId, GatewayProtocol.RESPONSES, requestId)
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.TooManyRequests, response.status)
            assertTrue(body.contains("rate_limit_exceeded"), body)
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog(requestId)
            assertEquals(HttpStatusCode.TooManyRequests.value, log.statusCode)
            assertEquals(1, log.upstreamAttempts)
            val failed = log.attempts.single()
            assertEquals(200, failed.statusCode)
            assertEquals(429, failed.upstreamErrorStatusCode)
            assertEquals("rate_limit_exceeded", failed.upstreamErrorCode)
            assertTrue(failed.retryable)
            assertFalse(failed.committed)
            assertNull(log.firstTokenMs)
        }
    }

    @Test
    fun `responses rate limit after output is not retried`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "responses-rate-limit-after-output"
            createChannel(modelId, "${fake.baseUrl}/responses-rate-limit-after-output/v1", protocol = GatewayProtocol.RESPONSES)
            createChannel(modelId, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.RESPONSES, namePrefix = "2")
            val requestId = UUID.randomUUID().toString()
            val requestCount = fake.requests.size

            val response = client.sendProtocolStreamRequest(modelId, GatewayProtocol.RESPONSES, requestId)
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(body.contains("Hel"), body)
            assertTrue(body.contains("response.failed"), body)
            assertEquals(requestCount + 1, fake.requests.size)
            val log = awaitRequestLog(requestId)
            assertEquals(1, log.upstreamAttempts)
            val failed = log.attempts.single()
            assertEquals("responses_failed", failed.errorCode)
            assertTrue(failed.committed)
            assertFalse(failed.retryable)
            assertEquals(429, failed.upstreamErrorStatusCode)
            val primary = app.channelRepository.list().single { it.name == "1-$modelId" }
            val until = app.candidateCooldown.cooldownUntil(primary.id, primary.keys.single().id, modelId)!!
            val remaining = until - System.currentTimeMillis()
            assertTrue(remaining in 45_000L..50_000L, "remaining=$remaining")
        }
    }

    @Test
    fun nonSuccessHttpResponsesApplyFailoverAndFailFastForJsonAndStreams() = runBlocking {
        val rules = listOf(
            KeyDisableRule(
                id = "retry_400", name = "参数错误切换", statusCodes = listOf(400),
                requestAction = KeyRuleRequestAction.FAILOVER, action = KeyDisableAction.NONE,
            ),
            KeyDisableRule(
                id = "stop_500", name = "上游错误直接返回", statusCodes = listOf(500),
                requestAction = KeyRuleRequestAction.FAIL_FAST, action = KeyDisableAction.NONE,
            ),
        )
        app.keyAutoDisableRepository.saveSettings(KeyDisablePolicy(rules = rules))
        testApplication {
            application { app.install(this) }
            for (stream in listOf(false, true)) {
                for (scenario in listOf("standard-400", "500")) {
                    val modelId = "http-rule-$scenario-$stream"
                    createChannel(modelId, "${fake.baseUrl}/$scenario/v1")
                    createChannel(modelId, "${fake.baseUrl}/ok/v1", namePrefix = "2")
                    val requestId = UUID.randomUUID().toString()
                    val response = client.sendRequest(modelId, stream, requestId)
                    val failover = scenario == "standard-400"
                    assertEquals(if (failover) HttpStatusCode.OK else HttpStatusCode.BadGateway, response.status, response.bodyAsText())
                    val attempts = awaitRequestLog(requestId).attempts
                    assertEquals(if (failover) listOf(400, 200) else listOf(500), attempts.map { it.statusCode })
                    assertEquals(failover, attempts.first().retryable)
                    assertFalse(attempts.first().committed)
                }
            }
        }
    }

    @Test
    fun `custom rule fails over on http 200 stream error without disabling key and respects fail fast`() = runBlocking {
        app.keyAutoDisableRepository.saveSettings(
            KeyDisablePolicy(
                rules = listOf(
                    KeyDisableRule(
                        id = "custom_200_failover",
                        name = "自定义200流内错误重试",
                        statusCodes = listOf(200),
                        bodyPatterns = listOf("channel_overloaded_custom"),
                        matchLogic = KeyRuleMatchLogic.AND,
                        requestAction = KeyRuleRequestAction.FAILOVER,
                        action = KeyDisableAction.NONE,
                    ),
                    KeyDisableRule(
                        id = "custom_400_fail_fast",
                        name = "自定义400直接报错",
                        statusCodes = listOf(400),
                        bodyPatterns = listOf("must positive"),
                        matchLogic = KeyRuleMatchLogic.OR,
                        requestAction = KeyRuleRequestAction.FAIL_FAST,
                        action = KeyDisableAction.NONE,
                    ),
                ),
            ),
        )
        testApplication {
            application { app.install(this) }
            val modelId = "custom-rule-200-stream"
            createChannel(modelId, "${fake.baseUrl}/responses-custom-failed/v1", protocol = GatewayProtocol.RESPONSES)
            createChannel(modelId, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.RESPONSES, namePrefix = "2")
            val primary = app.channelRepository.list().single { it.name == "1-$modelId" }
            val requestId = UUID.randomUUID().toString()
            val requestCount = fake.requests.size

            val response = client.sendProtocolStreamRequest(modelId, GatewayProtocol.RESPONSES, requestId)
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(body.contains("response.completed"), body)
            assertFalse(body.contains("channel_overloaded_custom"), body)
            assertEquals(requestCount + 2, fake.requests.size)
            val log = awaitRequestLog(requestId)
            assertEquals(2, log.upstreamAttempts)
            val failed = log.attempts.first()
            assertEquals(200, failed.statusCode)
            assertEquals("channel_overloaded", failed.upstreamErrorCode)
            assertTrue(failed.retryable)
            assertFalse(failed.committed)
            // action = NONE：只做请求级故障转移，密钥仍保持 ACTIVE。
            assertEquals(ChannelKeyState.ACTIVE, app.channelRepository.find(primary.id)!!.keys.single().state)

            // 规则配置 FAIL_FAST 时，即使是原本默认会重试的 400/伪400 也不切换候选。
            val failFastModel = "custom-rule-fail-fast"
            createChannel(failFastModel, "${fake.baseUrl}/pseudo-400/v1", protocol = GatewayProtocol.RESPONSES)
            createChannel(failFastModel, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.RESPONSES, namePrefix = "2")
            val fastRequestId = UUID.randomUUID().toString()
            val beforeFastCount = fake.requests.size
            val fastResp = client.sendProtocolStreamRequest(failFastModel, GatewayProtocol.RESPONSES, fastRequestId)
            assertEquals(HttpStatusCode.BadGateway, fastResp.status)
            assertEquals(beforeFastCount + 1, fake.requests.size)
        }
    }

    @Test
    fun `http 200 empty stream still counts as transport failure and records rate-limit usage`() = runBlocking {
        app.keyAutoDisableRepository.saveSettings(
            KeyDisablePolicy(
                rules = listOf(
                    KeyDisableRule(
                        id = "transport_disable",
                        name = "传输故障禁用",
                        statusCodes = emptyList(),
                        includeTransportFailures = true,
                        threshold = 1,
                        action = KeyDisableAction.TEMPORARY,
                        disableMinutes = 10,
                    ),
                ),
            ),
        )
        testApplication {
            application { app.install(this) }
            val transportModel = "transport-after-200"
            createChannel(transportModel, "${fake.baseUrl}/responses-empty-stream/v1", protocol = GatewayProtocol.RESPONSES)
            val channel = app.channelRepository.list().single { it.name == "1-$transportModel" }
            val reqId = UUID.randomUUID().toString()

            val emptyResp = client.sendProtocolStreamRequest(transportModel, GatewayProtocol.RESPONSES, reqId)
            assertEquals(HttpStatusCode.BadGateway, emptyResp.status)
            assertEquals(
                ChannelKeyState.AUTO_TEMPORARY,
                app.channelRepository.find(channel.id)!!.keys.single().state,
                "收到 200 响应头后发生空流仍应走 TransportFailure 分支触发传输规则",
            )

            // 限流失败事件携带 usage 时应在抛异常前计入请求日志。
            val usageModel = "responses-rate-limit-usage"
            createChannel(usageModel, "${fake.baseUrl}/responses-custom-failed-with-usage/v1", protocol = GatewayProtocol.RESPONSES)
            val usageReqId = UUID.randomUUID().toString()
            val usageResp = client.sendProtocolStreamRequest(usageModel, GatewayProtocol.RESPONSES, usageReqId)
            assertEquals(HttpStatusCode.TooManyRequests, usageResp.status)
            val usageLog = awaitRequestLog(usageReqId)
            assertEquals(7L, usageLog.inputTokens)
            assertEquals(2L, usageLog.outputTokens)
        }
    }

    @Test
    fun `transport failure FAIL_FAST blocks fallback and custom FAILOVER works when default failover disabled`() = runBlocking {
        app.keyAutoDisableRepository.saveSettings(
            KeyDisablePolicy(
                rules = listOf(
                    KeyDisableRule(
                        id = "transport_fail_fast",
                        name = "空流直接失败",
                        statusCodes = emptyList(),
                        includeTransportFailures = true,
                        requestAction = KeyRuleRequestAction.FAIL_FAST,
                        action = KeyDisableAction.NONE,
                    ),
                    KeyDisableRule(
                        id = "responses_custom_failover",
                        name = "自定义非限流200错误切换",
                        statusCodes = listOf(200),
                        bodyPatterns = listOf("channel_overloaded_custom"),
                        requestAction = KeyRuleRequestAction.FAILOVER,
                        action = KeyDisableAction.NONE,
                    ),
                ),
            ),
        )
        testApplication {
            application { app.install(this) }
            // 1. 传输故障命中 FAIL_FAST 后不应尝试备用候选。
            val fastModel = "transport-fail-fast"
            createChannel(fastModel, "${fake.baseUrl}/responses-empty-stream/v1", protocol = GatewayProtocol.RESPONSES)
            createChannel(fastModel, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.RESPONSES, namePrefix = "2")
            val beforeCount = fake.requests.size
            val fastReqId = UUID.randomUUID().toString()
            val fastResp = client.sendProtocolStreamRequest(fastModel, GatewayProtocol.RESPONSES, fastReqId)
            assertEquals(HttpStatusCode.BadGateway, fastResp.status)
            assertEquals(beforeCount + 1, fake.requests.size)

            // 2. 单候选（allowUpstreamErrorFailover = false）时，显式 FAILOVER 仍应中止错误事件并返回错误而非透传 200 SSE。
            val singleModel = "single-custom-sse-failover"
            createChannel(singleModel, "${fake.baseUrl}/responses-custom-failed/v1", protocol = GatewayProtocol.RESPONSES)
            val singleReqId = UUID.randomUUID().toString()
            val singleResp = client.sendProtocolStreamRequest(singleModel, GatewayProtocol.RESPONSES, singleReqId)
            assertEquals(HttpStatusCode.BadGateway, singleResp.status)
            val singleLog = awaitRequestLog(singleReqId)
            assertFalse(singleLog.attempts.single().committed)
            assertTrue(singleLog.attempts.single().retryable)
        }
    }

    @Test
    fun `stream errors retain HTTP and error status when retrying successfully`() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (protocol in listOf(GatewayProtocol.MESSAGES, GatewayProtocol.GEMINI)) {
                val modelId = "retry-error-${protocol.value}"
                val version = if (protocol == GatewayProtocol.GEMINI) "v1beta" else "v1"
                createChannel(modelId, "${fake.baseUrl}/sse-rate-limit/$version", protocol = protocol)
                createChannel(modelId, "${fake.baseUrl}/ok/$version", protocol = protocol, namePrefix = "2")
                val requestId = UUID.randomUUID().toString()
                val response = client.sendStreamRequest(modelId, protocol, requestId)
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val log = awaitRequestLog(requestId)
                assertEquals(2, log.upstreamAttempts)
                assertEquals(2, log.attempts.size)
                val failed = log.attempts.first()
                assertEquals(200, failed.statusCode)
                assertEquals(429, failed.upstreamErrorStatusCode)
                assertEquals(if (protocol == GatewayProtocol.MESSAGES) "rate_limit_error" else "429", failed.upstreamErrorCode)
                assertEquals("上游限流", failed.errorMessage)
                assertEquals(429, log.toResponse().attempts.first().upstreamErrorStatusCode)
                val succeeded = log.attempts.last()
                assertEquals(200, succeeded.statusCode)
                assertNull(succeeded.upstreamErrorStatusCode)
                assertNull(succeeded.errorCode)
            }
        }
    }

    @Test
    fun `stream errors after content retain their status without retrying`() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (protocol in listOf(GatewayProtocol.MESSAGES, GatewayProtocol.GEMINI)) {
                val modelId = "committed-error-${protocol.value}"
                val version = if (protocol == GatewayProtocol.GEMINI) "v1beta" else "v1"
                createChannel(modelId, "${fake.baseUrl}/sse-rate-limit-after-content/$version", protocol = protocol)
                createChannel(modelId, "${fake.baseUrl}/ok/$version", protocol = protocol, namePrefix = "2")
                val requestId = UUID.randomUUID().toString()
                val requestCount = fake.requests.size
                val response = client.sendStreamRequest(modelId, protocol, requestId)
                assertEquals(HttpStatusCode.OK, response.status)
                assertTrue(response.bodyAsText().contains("rate limited"))
                assertEquals(requestCount + 1, fake.requests.size)
                val log = awaitRequestLog(requestId)
                assertEquals(1, log.upstreamAttempts)
                val attempt = log.attempts.single()
                assertEquals(200, attempt.statusCode)
                assertEquals(429, attempt.upstreamErrorStatusCode)
                assertEquals(if (protocol == GatewayProtocol.MESSAGES) "messages_failed" else "gemini_failed", attempt.errorCode)
                assertEquals("上游限流", attempt.errorMessage)
                assertTrue(attempt.committed)
            }
        }
    }

    @Test
    fun `health endpoints enforce authentication validate windows and observe real proxy requests`() = runBlocking {
        val modelId = "health-live-request"
        createChannel(modelId, "${fake.baseUrl}/ok/v1")
        val channel = app.channelRepository.list().single { it.name == "1-$modelId" }
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/channel-health").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/channels/${channel.id}/health").status)
            suspend fun healthGet(path: String) = client.get(path) {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
            }
            assertEquals(HttpStatusCode.BadRequest, healthGet("/admin/api/channel-health?window=90d").status)
            assertEquals(HttpStatusCode.BadRequest, healthGet("/admin/api/channels/${channel.id}/health?window=90d").status)
            assertEquals(HttpStatusCode.NotFound, healthGet("/admin/api/channels/missing/health").status)
            val requestId = UUID.randomUUID().toString()
            val response = client.sendRequest(modelId, true, requestId)
            assertEquals(HttpStatusCode.OK, response.status)
            response.bodyAsText()
            awaitRequestLog(requestId)
            val overview = healthGet("/admin/api/channel-health?window=24h")
            assertEquals(HttpStatusCode.OK, overview.status)
            assertEquals("no-store", overview.headers["Cache-Control"])
            val report = Json.decodeFromString<ChannelHealthReport>(overview.bodyAsText())
            // 大盘阈值与冷却阈值解耦：这里走 fromEnv 默认配置，报告下发健康度自己的阈值。
            assertEquals(30_000L, report.slowFirstTokenMs)
            assertEquals(10_000L, report.slowP50FirstTokenMs)
            val summary = report.channels.single { it.channelId == channel.id }
            assertEquals(1, summary.metrics.attempts)
            assertEquals(1, summary.metrics.successes)
            // 展示不设最少样本门槛：单次新鲜成功即按实际失败率判定为健康，不足 minimumSamples 仅供小样本提示。
            assertTrue(summary.metrics.attempts < report.minimumSamples)
            assertEquals("HEALTHY", summary.state)
            assertEquals(1, summary.recent!!.metrics.attempts)
            assertEquals("HEALTHY", summary.recent!!.state)
            assertEquals(report.to - 3_600_000, summary.recent!!.from)
            assertEquals("SUCCESS", summary.recentAttempts.single().outcome)
            assertEquals(modelId, summary.recentAttempts.single().upstreamModel)
            val compactResponse = healthGet("/admin/api/channel-health?window=24h&compact=true")
            val compact = Json.decodeFromString<ChannelHealthReport>(compactResponse.bodyAsText())
            val listRow = compact.channels.single { it.channelId == channel.id }
            assertEquals(summary.metrics.successRate, listRow.metrics.successRate)
            assertEquals(summary.recentAttempts, listRow.recentAttempts)
            assertEquals(summary.totalCandidates, listRow.totalCandidates)
            assertEquals(0, listRow.requests.requests)
            val detailResponse = healthGet("/admin/api/channels/${channel.id}/health?window=7d")
            assertEquals(HttpStatusCode.OK, detailResponse.status)
            assertEquals("no-store", detailResponse.headers["Cache-Control"])
            val detail = Json.decodeFromString<ChannelHealthDetail>(detailResponse.bodyAsText())
            assertEquals(28, detail.trend.size)
            assertTrue(detail.trend.all { it.to - it.from == 6 * 3_600_000L })
            assertEquals(modelId, detail.byModel.single().id)
            assertEquals("ACTIVE", detail.availability.single().state)
            assertTrue(!detailResponse.bodyAsText().contains("upstream-secret"))
        }
    }

    @Test
    fun `channel health reports cooldown deadline instead of stale key disable deadline`() = runBlocking {
        val modelId = "health-cooldown-deadline"
        createChannel(modelId, "${fake.baseUrl}/ok/v1")
        val channel = app.channelRepository.list().single { it.name == "1-$modelId" }
        val key = channel.keys.single()
        val permit = checkNotNull(app.candidateCooldown.acquire(channel.id, key.id, modelId))
        app.candidateCooldown.recordFailure(permit, FailureKind.AUTH_REJECTED)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement("update channel_keys set state = 'AUTO_TEMPORARY', auto_disable_until = 1 where id = ?").use { statement ->
                statement.setString(1, key.id)
                statement.executeUpdate()
            }
        }
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val response = client.get("/admin/api/channels/${channel.id}/health") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val detail = Json.decodeFromString<ChannelHealthDetail>(response.bodyAsText())
            val availability = detail.availability.single()
            assertEquals("COOLDOWN", availability.state)
            val until = availability.until
            assertTrue(until != null && until > System.currentTimeMillis())
            assertTrue(availability.until != 1L)
            assertTrue(detail.cooldownEvents.any { !it.cleared && it.keyName == key.name })
        }
    }

    @Test
    fun `channel health availability deduplicates repeated models on a key`() = runBlocking {
        val modelId = "health-duplicate-model"
        createChannel(modelId, "${fake.baseUrl}/ok/v1", models = listOf(modelId, modelId))
        val channel = app.channelRepository.list().single { it.name == "1-$modelId" }
        val session = app.sessions.create("admin")
        testApplication {
            application { app.install(this) }
            val response = client.get("/admin/api/channels/${channel.id}/health") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val detail = Json.decodeFromString<ChannelHealthDetail>(response.bodyAsText())
            assertEquals(listOf(modelId), detail.availability.map { it.model })
        }
    }

    @Test
    fun `cooldown skipped candidates are logged without health attempts`() = runBlocking {
        val modelId = "cooldown-skip-log"
        createChannel(modelId, "${fake.baseUrl}/ok/v1")
        createChannel(modelId, "${fake.baseUrl}/ok/v1", namePrefix = "2")
        val cooling = app.channelRepository.list().single { it.name == "1-$modelId" }
        val key = cooling.keys.single()
        val permit = checkNotNull(app.candidateCooldown.acquire(cooling.id, key.id, modelId))
        app.candidateCooldown.recordFailure(permit, FailureKind.SERVER_ERROR)
        testApplication {
            application { app.install(this) }
            val requestId = UUID.randomUUID().toString()
            val response = client.sendRequest(modelId, false, requestId)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val log = awaitRequestLog(requestId)
            assertEquals(1, log.upstreamAttempts)
            assertEquals(2, log.attempts.size)
            val skipped = log.attempts.first()
            assertTrue(skipped.skipped)
            assertEquals("cooldown", skipped.skipReason)
            assertEquals(cooling.id, skipped.channelId)
            assertNull(skipped.statusCode)
            val attempted = log.attempts.last()
            assertFalse(attempted.skipped)
            assertEquals(200, attempted.statusCode)
            assertTrue(log.toResponse().attempts.first().skipped)
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.prepareStatement("select count(*) from request_attempts where log_id = ?").use { statement ->
                    statement.setLong(1, log.id)
                    statement.executeQuery().use { result ->
                        assertTrue(result.next())
                        assertEquals(1, result.getInt(1))
                    }
                }
            }
        }
    }

    @Test
    fun `skipped events keep route order between upstream attempts`() = runBlocking {
        val modelId = "cooldown-order"
        val credential = app.credentialCipher.encrypt(UUID.randomUUID().toString())
        val channel = app.channelRepository.create(
            name = "1-$modelId",
            baseUrl = "${fake.baseUrl}/500/v1",
            keys = listOf(
                NewChannelKey("key-a", credential, models = listOf(modelId)),
                NewChannelKey("key-b", credential, models = listOf(modelId)),
            ),
            authType = "bearer",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            enabled = true,
            modelMappings = listOf(ChannelModelRecord(modelId)),
        )
        createChannel(modelId, "${fake.baseUrl}/ok/v1", namePrefix = "2")
        testApplication {
            application { app.install(this) }
            val requestId = UUID.randomUUID().toString()
            val response = client.sendRequest(modelId, false, requestId)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val log = awaitRequestLog(requestId)
            assertEquals(2, log.upstreamAttempts)
            assertEquals(3, log.attempts.size)
            val failed = log.attempts[0]
            assertFalse(failed.skipped)
            assertEquals(500, failed.statusCode)
            assertEquals("key-a", failed.channelKeyName)
            val skipped = log.attempts[1]
            assertTrue(skipped.skipped)
            assertEquals("cooldown", skipped.skipReason)
            assertEquals("key-b", skipped.channelKeyName)
            assertNull(skipped.statusCode)
            val succeeded = log.attempts[2]
            assertFalse(succeeded.skipped)
            assertEquals(200, succeeded.statusCode)
            assertEquals("2-$modelId", succeeded.channelName)
            assertEquals(failed.index, succeeded.failoverFromIndex)
            assertEquals("upstream_error", succeeded.failoverReason)
        }
    }

    @Test
    fun `protocol conversion skip is logged before fallback attempt`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "protocol-conversion-skip"
            val upstreamSecret = "upstream-credential-marker-7f3a"
            createChannel(
                modelId, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.MESSAGES,
                credentialSecret = upstreamSecret,
            )
            createChannel(modelId, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.CHAT_COMPLETIONS, namePrefix = "2")
            val requestId = UUID.randomUUID().toString()
            val marker = "sensitive-prompt-marker-7f3a"
            val requestCount = fake.requests.size

            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                header("X-Request-Id", requestId)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"model":"$modelId","messages":[{"role":"user","content":[{"type":"input_audio","input_audio":{"data":"$marker","format":"wav"}}]}]}""",
                )
            }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(requestCount + 1, fake.requests.size)
            val log = awaitRequestLog(requestId)
            assertEquals(1, log.upstreamAttempts)
            assertEquals(2, log.attempts.size)
            val skipped = log.attempts.first()
            assertTrue(skipped.skipped)
            assertEquals("protocol_conversion_unsupported", skipped.skipReason)
            assertEquals("1-$modelId", skipped.channelName)
            assertNull(skipped.statusCode)
            val attempted = log.attempts.last()
            assertFalse(attempted.skipped)
            assertEquals("2-$modelId", attempted.channelName)
            assertEquals(200, attempted.statusCode)
            assertNull(attempted.failoverFromIndex)
            assertEquals("protocol_conversion_unsupported", log.toResponse().attempts.first().skipReason)
            val encoded = UpstreamAttemptCodec.encode(log.attempts)
            assertFalse(encoded.contains(marker))
            assertFalse(encoded.contains(clientKey))
            assertFalse(encoded.contains(upstreamSecret))
        }
    }

    @Test
    fun `fail-open cooling candidate is attempted instead of logged as skipped`() = runBlocking {
        val modelId = "cooldown-fail-open"
        createChannel(modelId, "${fake.baseUrl}/ok/v1")
        val cooling = app.channelRepository.list().single { it.name == "1-$modelId" }
        val key = cooling.keys.single()
        val permit = checkNotNull(app.candidateCooldown.acquire(cooling.id, key.id, modelId))
        app.candidateCooldown.recordFailure(permit, FailureKind.SERVER_ERROR)
        testApplication {
            application { app.install(this) }
            val requestId = UUID.randomUUID().toString()
            val response = client.sendRequest(modelId, false, requestId)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val log = awaitRequestLog(requestId)
            assertEquals(1, log.upstreamAttempts)
            val attempt = log.attempts.single()
            assertFalse(attempt.skipped)
            assertEquals(cooling.id, attempt.channelId)
        }
    }

    @Test
    fun oversizedProtocolLinesBeforeContentAreNotRetried() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (inbound in listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.MESSAGES, GatewayProtocol.RESPONSES)) {
                val modelId = "oversized-before-" + inbound.value
                val upstream = if (inbound == GatewayProtocol.CHAT_COMPLETIONS) GatewayProtocol.RESPONSES else GatewayProtocol.CHAT_COMPLETIONS
                createChannel(modelId, fake.baseUrl + "/oversized-line-before-content/v1", protocol = upstream)
                createChannel(modelId, fake.baseUrl + "/ok/v1", protocol = upstream, namePrefix = "2")
                val requestId = UUID.randomUUID().toString()
                val count = fake.requests.size
                val response = client.sendProtocolStreamRequest(modelId, inbound, requestId)
                assertEquals(HttpStatusCode.BadGateway, response.status)
                val body = response.bodyAsText()
                assertFalse(body.contains("private-upstream-payload"))
                assertEquals(count + 1, fake.requests.size)
                val log = awaitRequestLog(requestId)
                assertEquals("upstream_event_too_large", log.errorCode)
                val attempt = log.attempts.single()
                assertEquals(200, attempt.statusCode)
                assertEquals("upstream_event_too_large", attempt.errorCode)
                assertFalse(attempt.retryable)
                assertFalse(attempt.committed)
            }
        }
    }

    @Test
    fun oversizedProtocolLinesAfterContentEmitFailureFramesAndKeepAttemptDiagnostics() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (inbound in listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.MESSAGES, GatewayProtocol.RESPONSES)) {
                val modelId = "oversized-after-" + inbound.value
                val upstream = if (inbound == GatewayProtocol.CHAT_COMPLETIONS) GatewayProtocol.RESPONSES else GatewayProtocol.CHAT_COMPLETIONS
                createChannel(modelId, fake.baseUrl + "/oversized-line-after-content/v1", protocol = upstream)
                createChannel(modelId, fake.baseUrl + "/ok/v1", protocol = upstream, namePrefix = "2")
                val requestId = UUID.randomUUID().toString()
                val count = fake.requests.size
                val response = client.sendProtocolStreamRequest(modelId, inbound, requestId)
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.bodyAsText()
                assertTrue(body.contains("Hel"), body)
                assertFalse(body.contains("private-upstream-payload"))
                assertFalse(body.contains("response.completed"))
                assertFalse(body.contains("message_stop"))
                val terminal = when (inbound) {
                    GatewayProtocol.RESPONSES -> "event: response.failed"
                    GatewayProtocol.MESSAGES -> "event: error"
                    else -> "data: [DONE]"
                }
                assertEquals(1, body.lineSequence().count { it == terminal }, body)
                assertEquals(count + 1, fake.requests.size)
                val log = awaitRequestLog(requestId)
                assertEquals("stream_interrupted", log.errorCode)
                val attempt = log.attempts.single()
                assertEquals(200, attempt.statusCode)
                assertEquals("upstream_event_too_large", attempt.errorCode)
                assertFalse(attempt.retryable)
                assertTrue(attempt.committed)
            }
        }
    }

    @Test
    fun converterFailuresAreNotReportedAsSuccessfulUpstreamAttempts() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (inbound in listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.MESSAGES, GatewayProtocol.RESPONSES)) {
                for (scenario in listOf("malformed", "malformed-after-content", "malformed-at-eof")) {
                    val modelId = scenario + "-converted-" + inbound.value
                    val upstream = if (inbound == GatewayProtocol.CHAT_COMPLETIONS) GatewayProtocol.RESPONSES else GatewayProtocol.CHAT_COMPLETIONS
                    createChannel(modelId, fake.baseUrl + "/" + scenario + "/v1", protocol = upstream)
                    createChannel(modelId, fake.baseUrl + "/ok/v1", protocol = upstream, namePrefix = "2")
                    val requestId = UUID.randomUUID().toString()
                    val count = fake.requests.size
                    val response = client.sendProtocolStreamRequest(modelId, inbound, requestId)
                    assertEquals(HttpStatusCode.OK, response.status)
                    val body = response.bodyAsText()
                    assertFalse(body.contains("response.completed"), body)
                    assertFalse(body.contains("message_stop"), body)
                    val terminal = when (inbound) {
                        GatewayProtocol.RESPONSES -> "event: response.failed"
                        GatewayProtocol.MESSAGES -> "event: error"
                        else -> "data: [DONE]"
                    }
                    assertEquals(1, body.lineSequence().count { it == terminal }, body)
                    assertEquals(count + 1, fake.requests.size)
                    val log = awaitRequestLog(requestId)
                    assertEquals("protocol_conversion_failed", log.errorCode)
                    assertEquals("上游流无法转换为调用方协议", log.errorMessage)
                    val attempt = log.attempts.single()
                    assertEquals(200, attempt.statusCode)
                    assertEquals("protocol_conversion_failed", attempt.errorCode)
                    assertTrue(attempt.committed)
                    assertFalse(attempt.retryable)
                }
            }
        }
    }

    @Test
    fun rejectedFirstConvertedFrameDoesNotRecordFirstToken() = runBlocking {
        testApplication {
            application { app.install(this) }
            val modelId = "oversized-first-converted-event"
            createChannel(modelId, fake.baseUrl + "/oversized-event-without-space/v1")
            val requestId = UUID.randomUUID().toString()
            val response = client.sendProtocolStreamRequest(modelId, GatewayProtocol.RESPONSES, requestId)
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("response.failed"))
            val log = awaitRequestLog(requestId)
            assertEquals("protocol_conversion_failed", log.errorCode)
            assertNull(log.firstTokenMs)
            assertNull(log.attempts.single().firstTokenMs)
        }
    }

    @Test
    fun chatRulesMatchOriginalVendorFieldsButLogOnlyTheError() = runBlocking {
        val rule = KeyDisableRule(
            id = "chat_vendor_fail_fast", name = "扩展字段阻止切换", statusCodes = listOf(200),
            bodyPatterns = listOf("vendor_marker\": \"stop_here"), matchLogic = KeyRuleMatchLogic.AND,
            requestAction = KeyRuleRequestAction.FAIL_FAST, action = KeyDisableAction.TEMPORARY, disableMinutes = 10,
        )
        app.keyAutoDisableRepository.saveSettings(KeyDisablePolicy(rules = listOf(rule)))
        testApplication {
            application { app.install(this) }
            for (stream in listOf(false, true)) {
                val modelId = "chat-extension-rule-$stream"
                createChannel(modelId, fake.baseUrl + "/chat-extension-error/v1")
                createChannel(modelId, fake.baseUrl + "/ok/v1", namePrefix = "2")
                val primary = app.channelRepository.list().single { it.name == "1-$modelId" }
                app.modelRoutePinRepository.save(modelId, primary.id, expectedRevision = 0)
                val requestId = UUID.randomUUID().toString()
                val response = client.sendRequest(modelId, stream, requestId)
                assertEquals(HttpStatusCode.OK, response.status)
                assertTrue(response.bodyAsText().contains("stop_here"))
                val log = awaitRequestLog(requestId)
                assertEquals("chat_failed", log.errorCode)
                assertEquals(1, log.upstreamAttempts)
                assertEquals(ChannelKeyState.AUTO_TEMPORARY, app.channelRepository.find(primary.id)!!.keys.single().state)
                assertEquals(
                    """{"error":{"message":"upstream down","code":"upstream_down"}}""",
                    log.upstreamErrorBody,
                )
            }
        }
    }

    @Test
    fun responsesStreamRuleCanMatchVendorFieldsWithoutLoggingThem() = runBlocking {
        val rule = KeyDisableRule(
            id = "vendor_failover", name = "扩展字段触发切换", statusCodes = listOf(200),
            bodyPatterns = listOf("retry_via_backup"), matchLogic = KeyRuleMatchLogic.AND,
            requestAction = KeyRuleRequestAction.FAILOVER, action = KeyDisableAction.NONE,
        )
        app.keyAutoDisableRepository.saveSettings(KeyDisablePolicy(rules = listOf(rule)))
        testApplication {
            application { app.install(this) }
            val primary = fake.baseUrl + "/responses-extension-error/v1"
            val singleModel = "responses-extension-rule-without-backup"
            createChannel(singleModel, primary, protocol = GatewayProtocol.RESPONSES)
            val requestId = UUID.randomUUID().toString()
            client.sendProtocolStreamRequest(singleModel, GatewayProtocol.RESPONSES, requestId).bodyAsText()
            val failed = awaitRequestLog(requestId)
            assertTrue(failed.upstreamErrorBody?.contains("upstream failed") == true)
            assertFalse(failed.upstreamErrorBody.orEmpty().contains("retry_via_backup"))
            assertFalse(failed.upstreamErrorBody.orEmpty().contains("generated_content"))

            val modelId = "responses-extension-rule-with-backup"
            createChannel(modelId, primary, protocol = GatewayProtocol.RESPONSES)
            createChannel(modelId, fake.baseUrl + "/ok/v1", protocol = GatewayProtocol.RESPONSES, namePrefix = "2")
            val retryId = UUID.randomUUID().toString()
            val response = client.sendProtocolStreamRequest(modelId, GatewayProtocol.RESPONSES, retryId)
            assertTrue(response.bodyAsText().contains("response.completed"))
            val attempts = awaitRequestLog(retryId).attempts.filterNot { it.skipped }
            assertEquals(2, attempts.size)
            assertFalse(attempts.first().committed)
            assertTrue(attempts.first().retryable)
        }
    }

    @Test
    fun responsesStreamFailureAfterOutputAppliesKeyRulesWithoutLoggingVendorFields() = runBlocking {
        app.keyAutoDisableRepository.saveSettings(
            KeyDisablePolicy(rules = listOf(
                KeyDisableRule(
                    id = "vendor_disable", name = "扩展字段停用密钥", statusCodes = listOf(200),
                    bodyPatterns = listOf("disable_this_key"), matchLogic = KeyRuleMatchLogic.AND,
                    threshold = 1, action = KeyDisableAction.TEMPORARY, disableMinutes = 10,
                ),
            )),
        )
        testApplication {
            application { app.install(this) }
            val modelId = "responses-vendor-disable-after-output"
            createChannel(
                modelId, "${fake.baseUrl}/responses-extension-error-after-output/v1",
                protocol = GatewayProtocol.RESPONSES,
            )
            val channel = app.channelRepository.list().single { it.name == "1-$modelId" }
            val requestId = UUID.randomUUID().toString()
            val response = client.sendProtocolStreamRequest(modelId, GatewayProtocol.RESPONSES, requestId)
            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.bodyAsText()
            assertTrue(body.contains("response.output_text.delta"), body)
            assertTrue(body.contains("response.failed"), body)
            val log = awaitRequestLog(requestId)
            assertEquals("responses_failed", log.errorCode)
            assertTrue(log.upstreamErrorBody?.contains("upstream failed") == true)
            assertFalse(log.upstreamErrorBody.orEmpty().contains("disable_this_key"))
            assertFalse(log.upstreamErrorBody.orEmpty().contains("generated_content"))
            assertEquals(ChannelKeyState.AUTO_TEMPORARY, app.channelRepository.find(channel.id)!!.keys.single().state)
        }
    }

    @Test
    fun convertedMessagesStreamErrorsRetainUpstreamDiagnostics() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (inbound in listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES)) {
                for (scenario in listOf("sse-rate-limit", "sse-rate-limit-after-content")) {
                    val modelId = "converted-messages-error-${inbound.value}-$scenario"
                    createChannel(modelId, "${fake.baseUrl}/$scenario/v1", protocol = GatewayProtocol.MESSAGES)
                    if (scenario == "sse-rate-limit-after-content") {
                        createChannel(modelId, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.MESSAGES, namePrefix = "2")
                    }
                    val requestId = UUID.randomUUID().toString()
                    val requestCount = fake.requests.size
                    val response = client.sendProtocolStreamRequest(modelId, inbound, requestId)
                    assertEquals(HttpStatusCode.OK, response.status)
                    val body = response.bodyAsText()
                    assertTrue(body.contains("rate limited"), body)
                    assertFalse(body.contains("response.completed"), body)
                    assertEquals(requestCount + 1, fake.requests.size)
                    val log = awaitRequestLog(requestId)
                    assertEquals("messages_failed", log.errorCode)
                    assertTrue(log.upstreamErrorBody?.contains("rate limited") == true)
                    val attempt = log.attempts.single()
                    assertEquals(200, attempt.statusCode)
                    assertEquals(429, attempt.upstreamErrorStatusCode)
                    assertEquals("messages_failed", attempt.errorCode)
                    assertEquals("rate_limit_error", attempt.upstreamErrorCode)
                    assertEquals("上游限流", attempt.errorMessage)
                    assertTrue(attempt.committed)
                    assertFalse(attempt.retryable)
                }
            }
        }
    }

    @Test
    fun convertedResponsesStreamErrorsRetainUpstreamDiagnostics() = runBlocking {
        testApplication {
            application { app.install(this) }
            for (inbound in listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.MESSAGES)) {
                val modelId = "converted-responses-error-${inbound.value}"
                createChannel(modelId, "${fake.baseUrl}/responses-failed/v1", protocol = GatewayProtocol.RESPONSES)
                createChannel(modelId, "${fake.baseUrl}/ok/v1", protocol = GatewayProtocol.RESPONSES, namePrefix = "2")
                val requestId = UUID.randomUUID().toString()
                val requestCount = fake.requests.size
                val response = client.sendProtocolStreamRequest(modelId, inbound, requestId)
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.bodyAsText()
                assertTrue(body.contains("upstream failed"), body)
                assertFalse(body.contains("message_stop"), body)
                assertEquals(requestCount + 1, fake.requests.size)
                val log = awaitRequestLog(requestId)
                assertEquals("responses_failed", log.errorCode)
                assertTrue(log.upstreamErrorBody?.contains("upstream failed") == true)
                val attempt = log.attempts.single()
                assertEquals(200, attempt.statusCode)
                assertEquals("responses_failed", attempt.errorCode)
                assertTrue(attempt.committed)
                assertFalse(attempt.retryable)
            }
        }
    }

    private suspend fun HttpClient.sendProtocolStreamRequest(modelId: String, protocol: GatewayProtocol, requestId: String) =
        post(when (protocol) {
            GatewayProtocol.RESPONSES -> "/v1/responses"
            GatewayProtocol.MESSAGES -> "/v1/messages"
            else -> "/v1/chat/completions"
        }) {
            header(HttpHeaders.Authorization, "Bearer " + clientKey)
            header("X-Request-Id", requestId)
            contentType(ContentType.Application.Json)
            val input = if (protocol == GatewayProtocol.RESPONSES) "input" else "messages"
            setBody("""{"model":"$modelId","$input":[],"stream":true}""")
        }

    private suspend fun createChannel(
        modelId: String,
        baseUrl: String,
        invalidCredential: Boolean = false,
        protocol: GatewayProtocol = GatewayProtocol.CHAT_COMPLETIONS,
        namePrefix: String = "1",
        models: List<String> = listOf(modelId),
        credentialSecret: String = UUID.randomUUID().toString(),
    ) {
        val credential = app.credentialCipher.encrypt(credentialSecret)
        val channel = app.channelRepository.create(
            name = "$namePrefix-$modelId",
            baseUrl = baseUrl,
            keys = listOf(NewChannelKey(
                "test-key",
                if (invalidCredential) credential.copy(ciphertext = "invalid-base64") else credential,
                models = models,
            )),
            authType = "bearer",
            protocols = listOf(protocol),
            enabled = true,
            modelMappings = listOf(ChannelModelRecord(modelId)),
        )
    }

    private suspend fun HttpClient.sendRequest(modelId: String, stream: Boolean, requestId: String) =
        post("/v1/chat/completions") {
            header(HttpHeaders.Authorization, "Bearer $clientKey")
            header("X-Request-Id", requestId)
            contentType(ContentType.Application.Json)
            setBody("""{"model":"$modelId","messages":[],"stream":$stream}""")
        }

    private suspend fun awaitRequestLog(requestId: String): RequestLogRecord {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            app.requestLogRepository.list(20).firstOrNull { it.requestId == requestId }?.let { return it }
            delay(50)
        }
        error("request log not written for $requestId")
    }

    private suspend fun HttpClient.sendStreamRequest(modelId: String, protocol: GatewayProtocol, requestId: String) =
        post(if (protocol == GatewayProtocol.GEMINI) "/v1beta/models/$modelId:streamGenerateContent" else "/v1/messages") {
            header(HttpHeaders.Authorization, "Bearer $clientKey")
            header("X-Request-Id", requestId)
            contentType(ContentType.Application.Json)
            setBody(if (protocol == GatewayProtocol.GEMINI) """{"contents":[]}""" else """{"model":"$modelId","messages":[],"max_tokens":8,"stream":true}""")
        }
}
