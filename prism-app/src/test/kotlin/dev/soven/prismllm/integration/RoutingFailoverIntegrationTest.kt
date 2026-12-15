package dev.soven.prismllm.integration

import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.shared.domain.FailureStage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.resilience.persistence.CooldownStateRepository
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.resilience.CooldownStateSnapshot
import dev.soven.prismllm.resilience.FailureKind
import io.ktor.client.request.header
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseBodyReadyForSend
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import io.ktor.util.cio.ChannelWriteException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.io.IOException
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 数据面集成测试：真实 PostgreSQL、假上游、Ktor 测试宿主。
 *
 * @author 文杰
 * @since 2026-10-21
 */

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-4")
@Tag("channel")
class RoutingFailoverIntegrationTest : GatewayIntegrationTestBase() {

    @Test
    fun `falls back to next candidate before first token`() = runBlocking {
        val primary = createChannel("primary", "500")
        val secondary = createChannel("secondary", "ok")
        exposeAsModel("fast-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("[DONE]"))
            assertEquals(2, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(secondary.id, log.channelId)
            assertEquals(200, log.statusCode)
            assertEquals(2, log.upstreamAttempts)
            // 每次尝试都应保留渠道、密钥、上游模型、状态码、错误原因和耗时。
            assertEquals(listOf(1, 2), log.attempts.map { it.index })
            val failedAttempt = log.attempts.first()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals("primary", failedAttempt.channelName)
            assertEquals(primary.keys.single().id, failedAttempt.channelKeyId)
            assertEquals("m1", failedAttempt.upstreamModel)
            assertEquals(500, failedAttempt.statusCode)
            assertEquals("upstream_error", failedAttempt.errorCode)
            assertTrue(failedAttempt.errorMessage!!.contains("上游服务不可用"), failedAttempt.errorMessage)
            assertTrue(failedAttempt.retryable)
            assertTrue(failedAttempt.elapsedMs >= 0, "attempt elapsed should be recorded")
            val succeededAttempt = log.attempts.last()
            assertEquals(secondary.id, succeededAttempt.channelId)
            assertEquals(200, succeededAttempt.statusCode)
            assertNull(succeededAttempt.errorCode)
            assertTrue(succeededAttempt.committed)
            assertNotNull(succeededAttempt.firstTokenMs)
            assertTrue(app.metrics.scrape().contains("gateway_upstream_retries_total"))
        }
    }

    @Test
    fun `upstream pseudo 400 triggers failover to next candidate and cools down failed channel`() = runBlocking {
        val primary = createChannel("pseudo-400-primary", "pseudo-400")
        val secondary = createChannel("pseudo-400-secondary", "ok")
        exposeAsModel("pseudo-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"pseudo-chat","stream":true,"input":"hi"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(2, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(secondary.id, log.channelId)
            assertEquals(200, log.statusCode)
            assertEquals(2, log.upstreamAttempts)
            assertEquals(listOf(1, 2), log.attempts.map { it.index })

            val failedAttempt = log.attempts.first()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals("pseudo-400-primary", failedAttempt.channelName)
            assertEquals(400, failedAttempt.statusCode)
            assertEquals("upstream_error", failedAttempt.errorCode)
            assertTrue(failedAttempt.errorMessage!!.contains("上游服务不可用"), failedAttempt.errorMessage)
            assertTrue(failedAttempt.retryable)

            val succeededAttempt = log.attempts.last()
            assertEquals(secondary.id, succeededAttempt.channelId)
            assertEquals(200, succeededAttempt.statusCode)
            assertNull(succeededAttempt.errorCode)
            assertTrue(succeededAttempt.committed)
        }
    }

    @Test
    fun `422 shape refusal fails over to next candidate without cooling down the channel`() = runBlocking {
        val primary = createChannel("shape-422-primary", "shape-422")
        val secondary = createChannel("shape-422-secondary", "ok")
        exposeAsModel("shape-422-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"shape-422-chat","stream":true,"input":"hi"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(2, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(secondary.id, log.channelId)
            assertEquals(2, log.upstreamAttempts)

            val failedAttempt = log.attempts.first()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals(422, failedAttempt.statusCode)
            assertEquals("upstream_error", failedAttempt.errorCode)
            assertTrue(failedAttempt.retryable)
            // 形状拒绝是请求与上游不匹配，不是渠道故障，不应让主渠道进入冷却。
            assertFalse(app.candidateCooldown.isBlocked(primary.id, primary.keys.single().id, "m1"))

            val succeededAttempt = log.attempts.last()
            assertEquals(secondary.id, succeededAttempt.channelId)
            assertEquals(200, succeededAttempt.statusCode)
            assertTrue(succeededAttempt.committed)
        }
    }

    @Test
    fun `all 422 candidates exhausted returns unprocessable entity`() = runBlocking {
        val primary = createChannel("all-shape-422", "shape-422")
        exposeAsModel("exhausted-shape-422-chat", primary to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"exhausted-shape-422-chat","stream":false,"input":"hi"}""")
            }

            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(1, log.upstreamAttempts)
            val failedAttempt = log.attempts.single()
            assertEquals(422, failedAttempt.statusCode)
            assertTrue(failedAttempt.retryable)
        }
    }

    @Test
    fun `standard 400 does not retry and returns bad request immediately`() = runBlocking {
        val primary = createChannel("standard-400-primary", "standard-400")
        val secondary = createChannel("standard-400-secondary", "ok")
        exposeAsModel("standard-400-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"standard-400-chat","stream":false,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(primary.id, log.channelId)
            assertEquals(400, log.statusCode)
            assertEquals(1, log.upstreamAttempts)

            val failedAttempt = log.attempts.single()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals(400, failedAttempt.statusCode)
            assertFalse(failedAttempt.retryable)
        }
    }

    @Test
    fun `all pseudo 400 candidates exhausted returns bad gateway 502`() = runBlocking {
        val primary = createChannel("all-pseudo-400", "pseudo-400")
        exposeAsModel("exhausted-pseudo-chat", primary to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"exhausted-pseudo-chat","stream":false,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.BadGateway, response.status)
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(502, log.statusCode)
            val failedAttempt = log.attempts.single()
            assertEquals(400, failedAttempt.statusCode)
            assertTrue(failedAttempt.retryable)
        }
    }

    @Test
    fun `upstream pseudo 400 with blank code falls back to error type and triggers failover`() = runBlocking {
        val primary = createChannel("pseudo-blank-code-primary", "pseudo-400-blank-code")
        val secondary = createChannel("pseudo-blank-code-secondary", "ok")
        exposeAsModel("pseudo-blank-code-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"pseudo-blank-code-chat","stream":false,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(2, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(secondary.id, log.channelId)
            assertEquals(200, log.statusCode)
            assertEquals(2, log.upstreamAttempts)

            val failedAttempt = log.attempts.first()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals(400, failedAttempt.statusCode)
            assertEquals("upstream_error", failedAttempt.upstreamErrorCode)
            assertTrue(failedAttempt.retryable)
        }
    }

    @Test
    fun `standard 400 with upstream error keyword in message does not trigger failover`() = runBlocking {
        val primary = createChannel("standard-msg-primary", "standard-400-with-upstream-error-message")
        val secondary = createChannel("standard-msg-secondary", "ok")
        exposeAsModel("standard-msg-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"standard-msg-chat","stream":false,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(primary.id, log.channelId)
            assertEquals(400, log.statusCode)
            assertEquals(1, log.upstreamAttempts)

            val failedAttempt = log.attempts.single()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals(400, failedAttempt.statusCode)
            assertFalse(failedAttempt.retryable)
        }
    }

    @Test
    fun `structured 400 without message does not trigger failover even if other fields contain keyword`() = runBlocking {
        val primary = createChannel("structured-no-msg-primary", "structured-400-no-message-debug-keyword")
        val secondary = createChannel("structured-no-msg-secondary", "ok")
        exposeAsModel("structured-no-msg-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"structured-no-msg-chat","stream":false,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(primary.id, log.channelId)
            assertEquals(400, log.statusCode)
            assertEquals(1, log.upstreamAttempts)

            val failedAttempt = log.attempts.single()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals(400, failedAttempt.statusCode)
            assertFalse(failedAttempt.retryable)
        }
    }

    @Test
    fun `unstructured plaintext 400 with failure keyword triggers failover`() = runBlocking {
        val primary = createChannel("unstructured-primary", "unstructured-400-pseudo")
        val secondary = createChannel("unstructured-secondary", "ok")
        exposeAsModel("unstructured-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"unstructured-chat","stream":false,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(2, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(secondary.id, log.channelId)
            assertEquals(200, log.statusCode)
            assertEquals(2, log.upstreamAttempts)

            val failedAttempt = log.attempts.first()
            assertEquals(primary.id, failedAttempt.channelId)
            assertEquals(400, failedAttempt.statusCode)
            assertTrue(failedAttempt.retryable)
        }
    }

    @Test
    fun `cools down unhealthy channel and skips it on later requests`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 60_000))
        val primary = createChannel("primary", "500")
        val secondary = createChannel("secondary", "ok")
        exposeAsModel("fast-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            val firstLog = awaitRequestLog()
            assertEquals(2, firstLog.upstreamAttempts)
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)

            val scenarios = fake.requests.map { it.scenario }
            assertEquals(listOf("500", "ok", "ok"), scenarios)
            assertEquals(1, app.requestLogRepository.list(10).first().upstreamAttempts)
            val metrics = app.metrics.scrape()
            assertTrue(metrics.contains("gateway_upstream_cooldown_started_total"))
            assertTrue(metrics.contains("gateway_upstream_cooldown_skips_total"))
        }
    }

    @Test
    fun `direct routing follows configured order and skips a cooled first credential`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 60_000))
        val preferred = createChannelWithBaseUrl("preferred", "${fake.baseUrl}/500/v1", priority = 100)
        val backup = createChannelWithBaseUrl("backup", "${fake.baseUrl}/ok/v1", priority = 1)
        configureModelRoute("gpt-4o-mini", preferred to preferred.keys.single(), backup to backup.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-4o-mini","messages":[]}""")
            }

            // 列表首项 500：当次请求内按保存顺序故障转移，忽略相反的渠道优先级。
            assertEquals(HttpStatusCode.OK, send().status)
            val firstLog = awaitRequestLog()
            assertEquals(backup.id, firstLog.channelId)
            assertEquals(2, firstLog.upstreamAttempts)

            // 后续请求预分拣直接跳过列表首项的冷却凭据。
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val secondLog = app.requestLogRepository.list(10).first()
            assertEquals(backup.id, secondLog.channelId)
            assertEquals(1, secondLog.upstreamAttempts)
            assertEquals(listOf("500", "ok", "ok"), fake.requests.map { it.scenario })
        }
    }

    @Test
    fun `direct routing keeps the first configured credential across repeated requests`() = runBlocking {
        app.close()
        app = GatewayApplication(config())
        val first = createChannelWithBaseUrl("first", "${fake.baseUrl}/ok/v1")
        val second = createChannelWithBaseUrl("second", "${fake.baseUrl}/ok/v1")
        configureModelRoute("gpt-4o-mini", first to first.keys.single(), second to second.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-4o-mini","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val logs = app.requestLogRepository.list(10)
            assertEquals(2, logs.size)
            assertEquals(listOf(first.id, first.id), logs.map { it.channelId })
            assertEquals(2, fake.requests.size)
            logs.forEach { assertEquals(1, it.upstreamAttempts) }
        }
    }

    @Test
    fun `cache affinity keeps a session on the fallback after the primary recovers`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 300))
        val primary = createChannelWithBaseUrl("affinity-primary", "${fake.baseUrl}/500/v1")
        val backup = createChannelWithBaseUrl("affinity-backup", "${fake.baseUrl}/ok/v1")
        exposeAsModel("affinity-model", primary to "m1", backup to "m2")
        configureModelRoute("affinity-model", primary to primary.keys.single(), backup to backup.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("x-session-id", "affinity-session")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"affinity-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            val first = awaitRequestLog()
            assertEquals(backup.id, first.channelId)
            assertEquals(2, first.upstreamAttempts)

            awaitCondition("primary cooldown to expire", timeoutMs = 5_000) {
                !app.candidateCooldown.isBlocked(primary.id, primary.keys.single().id, "m1")
            }
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val second = app.requestLogRepository.list(10).first()
            assertEquals(backup.id, second.channelId)
            assertEquals(1, second.upstreamAttempts)
            assertEquals(listOf("500", "ok", "ok"), fake.requests.map { it.scenario })
        }
    }

    @Test
    fun `cache affinity uses an explicit prompt cache key without a session header`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 300))
        val primary = createChannelWithBaseUrl("affinity-key-primary", "${fake.baseUrl}/500/v1")
        val backup = createChannelWithBaseUrl("affinity-key-backup", "${fake.baseUrl}/ok/v1")
        exposeAsModel("affinity-key-model", primary to "m1", backup to "m2")
        configureModelRoute("affinity-key-model", primary to primary.keys.single(), backup to backup.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"affinity-key-model","prompt_cache_key":"cache-key-1","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            val first = awaitRequestLog()
            assertEquals(backup.id, first.channelId)
            assertEquals(2, first.upstreamAttempts)

            awaitCondition("primary cooldown to expire", timeoutMs = 5_000) {
                !app.candidateCooldown.isBlocked(primary.id, primary.keys.single().id, "m1")
            }
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val second = app.requestLogRepository.list(10).first()
            assertEquals(backup.id, second.channelId)
            assertEquals(1, second.upstreamAttempts)
        }
    }

    @Test
    fun `cache affinity resets when the saved route revision changes`() = runBlocking {
        app.close()
        app = GatewayApplication(config())
        val first = createChannelWithBaseUrl("affinity-first", "${fake.baseUrl}/ok/v1")
        val second = createChannelWithBaseUrl("affinity-second", "${fake.baseUrl}/ok/v1")
        exposeAsModel("affinity-revision", first to "m1", second to "m2")
        configureModelRoute("affinity-revision", first to first.keys.single(), second to second.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("x-session-id", "affinity-revision-session")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"affinity-revision","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(first.id, awaitRequestLog().channelId)

            // 管理员明确重排后，旧缓存键不能继续固定在旧首选。
            configureModelRoute("affinity-revision", second to second.keys.single(), first to first.keys.single())
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val secondLog = app.requestLogRepository.list(10).first()
            assertEquals(second.id, secondLog.channelId)
            assertEquals(1, secondLog.upstreamAttempts)
        }
    }

    @Test
    fun `local admission denial moves the affinity only after the fallback succeeds`() = runBlocking {
        app.close()
        app = GatewayApplication(config())
        val home = app.channelRepository.create(
            name = "affinity-home",
            baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(
                NewChannelKey(
                    name = "home-key",
                    credential = app.credentialCipher.encrypt("home-secret"),
                    models = listOf("m1"),
                    rateLimit = ChannelKeyRateLimitPolicy(enabled = true, requestsPerMinute = 1),
                ),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("m1"),
        )
        val backup = createChannelWithBaseUrl("affinity-backup", "${fake.baseUrl}/ok/v1")
        exposeAsModel("affinity-admission", home to "m1", backup to "m2")
        configureModelRoute("affinity-admission", home to home.keys.single(), backup to backup.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("x-session-id", "affinity-admission-session")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"affinity-admission","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(home.id, awaitRequestLog().channelId)

            // home 的本地 RPM 已耗尽：本次由 fallback 承接，不产生 home 的上游失败记录。
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val fallback = app.requestLogRepository.list(10).first()
            assertEquals(backup.id, fallback.channelId)
            assertEquals(1, fallback.upstreamAttempts)

            // fallback 成功后成为新 home，下一次请求不再先试已限流的原 home。
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(3)
            val sticky = app.requestLogRepository.list(10).first()
            assertEquals(backup.id, sticky.channelId)
            assertEquals(1, sticky.upstreamAttempts)
        }
    }

    @Test
    fun `post-commit stream failure invalidates the affinity home`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 300))
        val failing = createChannelWithBaseUrl(
            "affinity-post-commit",
            "${fake.baseUrl}/responses-failed/v1",
            protocols = listOf(GatewayProtocol.RESPONSES),
            modelMappings = mappingsOf("m1"),
        )
        val backup = createChannelWithBaseUrl(
            "affinity-post-commit-backup",
            "${fake.baseUrl}/ok/v1",
            protocols = listOf(GatewayProtocol.RESPONSES),
            modelMappings = mappingsOf("m1"),
        )
        exposeAsModel("affinity-post-commit-model", failing to "m1", backup to "m1")
        configureModelRoute(
            "affinity-post-commit-model",
            failing to failing.keys.single(),
            backup to backup.keys.single(),
        )
        // 本用例验证亲和 home 失效后按负载改选，必须使用确定性的 ordered 调度；
        // 默认 adaptive 会在 topK 内加权随机，无法断言固定的首选候选。
        app.modelRoutingPolicyRepository.save(
            "affinity-post-commit-model", RoutingStrategy.ORDERED, RoutingPriorityMode.HARD, topK = 0, expectedRevision = 0,
        )
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header("x-session-id", "affinity-post-commit-session")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"affinity-post-commit-model","input":[],"stream":true}""")
            }

            // 原生 Responses 流先输出内容（已提交）再发送 response.failed：不故障转移，但 home 必须失效。
            val failed = send()
            assertEquals(HttpStatusCode.OK, failed.status)
            assertTrue(failed.bodyAsText().contains("event: response.failed"))
            assertEquals(failing.id, awaitRequestLog().channelId)

            awaitCondition("failing channel cooldown to expire", timeoutMs = 5_000) {
                !app.candidateCooldown.isBlocked(failing.id, failing.keys.single().id, "m1")
            }
            // 让原 home 的在途负载高于备用渠道：home 未失效时请求仍会先试它，失效后才会按负载改选备用。
            val slot = app.upstreamOccupancy.begin(failing.id, failing.keys.single().id, "m1")
            try {
                assertEquals(HttpStatusCode.OK, send().status)
                awaitRequestLogCount(2)
                val second = app.requestLogRepository.list(10).first()
                assertEquals(backup.id, second.channelId)
                assertEquals(1, second.upstreamAttempts)
            } finally {
                app.upstreamOccupancy.end(slot)
            }
        }
    }

    @Test
    fun `omitted credentials are never attempted during retries or fail open`() = runBlocking {
        val selectedCredential = UUID.randomUUID().toString()
        val omittedKeyCredential = UUID.randomUUID().toString()
        val selected = app.channelRepository.create(
            name = "selected-identity", baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(
                NewChannelKey("selected", app.credentialCipher.encrypt(selectedCredential), priority = 100, models = listOf("selected-upstream")),
                NewChannelKey("omitted-key", app.credentialCipher.encrypt(omittedKeyCredential), priority = 1, models = listOf("selected-upstream")),
            ),
            authType = "bearer", protocols = GatewayProtocol.default, enabled = true,
            modelMappings = listOf(ChannelModelRecord("selected-upstream", "selected-only")),
        )
        val omitted = app.channelRepository.create(
            name = "omitted-channel", baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(NewChannelKey("omitted", app.credentialCipher.encrypt(UUID.randomUUID().toString()), models = listOf("omitted-upstream"))),
            authType = "bearer", protocols = GatewayProtocol.default, enabled = true,
            modelMappings = listOf(ChannelModelRecord("omitted-upstream", "selected-only")),
        )
        val selectedKey = selected.keys.single { it.name == "selected" }
        configureModelRoute("selected-only", selected to selectedKey)
        fake.keyStatuses["Bearer $selectedCredential"] = 500
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            repeat(2) { index ->
                val response = client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"selected-only","messages":[]}""")
                }
                assertEquals(HttpStatusCode.BadGateway, response.status, response.bodyAsText())
                val log = awaitRequestLog()
                assertEquals(1, log.upstreamAttempts)
                assertEquals(listOf(selectedKey.id), log.attempts.filterNot { it.skipped }.map { it.channelKeyId })
                assertTrue(log.attempts.none { it.channelId == omitted.id || it.channelKeyName == "omitted-key" })
                assertEquals(index + 1, fake.requests.size)
                assertTrue(fake.requests.all { it.authorization == "Bearer $selectedCredential" })
                assertTrue(app.candidateCooldown.isBlocked(selected.id, selectedKey.id, "selected-upstream"))
            }
        }
    }

    @Test
    fun `mapped models with absent or empty routes never forward to available credentials`() = runBlocking {
        val models = listOf("unconfigured-route", "empty-route")
        app.channelRepository.create(
            name = "available-but-unselected", baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(NewChannelKey("available", app.credentialCipher.encrypt(UUID.randomUUID().toString()), models = models)),
            authType = "bearer", protocols = GatewayProtocol.default, enabled = true,
            modelMappings = mappingsOf(*models.toTypedArray()),
        )
        configureModelRoute("empty-route")
        assertNull(app.modelCredentialRouteRepository.find("unconfigured-route"))
        assertTrue(assertNotNull(app.modelCredentialRouteRepository.find("empty-route")).entries.isEmpty())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            for (model in models) {
                for (stream in listOf(false, true)) {
                    val response = client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $key")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"$model","stream":$stream,"messages":[]}""")
                    }
                    assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
                    assertTrue(response.bodyAsText().contains("model_credentials_unavailable"))
                    val log = awaitRequestLog()
                    assertEquals(0, log.upstreamAttempts)
                    assertTrue(log.attempts.isEmpty())
                }
            }
            val listing = client.get("/v1/models") { header(HttpHeaders.Authorization, "Bearer $key") }
            assertEquals(HttpStatusCode.OK, listing.status, listing.bodyAsText())
            assertTrue(Json.parseToJsonElement(listing.bodyAsText()).jsonObject["data"]!!.jsonArray.isEmpty())
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `channel priority defaults to one and validates one to one thousand`() = runBlocking {
        val session = app.sessions.create("admin")

        testApplication {
            application { app.install(this) }
            val created = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"prio-default","baseUrl":"${fake.baseUrl}/ok/v1","credential":"sk-test"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            assertTrue(created.bodyAsText().contains("\"priority\":1"), created.bodyAsText())

            val upper = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"prio-upper","baseUrl":"${fake.baseUrl}/ok/v1","credential":"sk-test","priority":1000}""")
            }
            assertEquals(HttpStatusCode.Created, upper.status)

            val rejected = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, "gw_session=${session.token}")
                header("X-CSRF-Token", session.session.csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"prio-invalid","baseUrl":"${fake.baseUrl}/ok/v1","credential":"sk-test","priority":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, rejected.status)
            assertTrue(rejected.bodyAsText().contains("invalid_channel"))
        }
    }

    @Test
    fun `same channel keys fail over in configured order and record key name`() = runBlocking {
        val primaryCredential = UUID.randomUUID().toString()
        val backupCredential = UUID.randomUUID().toString()
        val channel = app.channelRepository.create(
            name = "key-priority",
            baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(
                NewChannelKey(
                    name = "primary",
                    credential = app.credentialCipher.encrypt(primaryCredential),
                    priority = 100,
                    models = listOf("gpt-4o-mini"),
                ),
                NewChannelKey(
                    name = "backup",
                    credential = app.credentialCipher.encrypt(backupCredential),
                    priority = 1,
                    models = listOf("gpt-4o-mini"),
                ),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("gpt-4o-mini"),
            priority = 1,
        )
        configureModelRoute(
            "gpt-4o-mini",
            channel to channel.keys.single { it.name == "primary" },
            channel to channel.keys.single { it.name == "backup" },
        )
        fake.keyStatuses["Bearer $primaryCredential"] = 401
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-4o-mini","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(
                listOf("Bearer $primaryCredential", "Bearer $backupCredential", "Bearer $backupCredential"),
                fake.requests.map { it.authorization },
            )
            awaitRequestLogCount(2)
            val logs = app.requestLogRepository.list(10)
            assertEquals(setOf("backup"), logs.map { it.channelKeyName }.toSet())
            assertEquals(listOf(1, 2), logs.mapNotNull { it.upstreamAttempts }.sorted())
        }
    }

    @Test
    fun `public models have independent configured credential orders`() = runBlocking {
        val ordinaryCredential = UUID.randomUUID().toString()
        val welfareCredential = UUID.randomUUID().toString()
        val ordinary = app.channelRepository.create(
            name = "ordinary-channel",
            baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(NewChannelKey(
                name = "ordinary",
                credential = app.credentialCipher.encrypt(ordinaryCredential),
                priority = 100,
                models = listOf("ordinary-a", "ordinary-b"),
            )),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = listOf(
                ChannelModelRecord("ordinary-a", "model-a", "manual"),
                ChannelModelRecord("ordinary-b", "model-b", "manual"),
            ),
            priority = 1,
        )
        val welfare = app.channelRepository.create(
            name = "welfare-channel",
            baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(NewChannelKey(
                name = "welfare",
                credential = app.credentialCipher.encrypt(welfareCredential),
                priority = 1,
                models = listOf("welfare-a", "welfare-b"),
            )),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = listOf(
                ChannelModelRecord("welfare-a", "model-a", "manual"),
                ChannelModelRecord("welfare-b", "model-b", "manual"),
            ),
            priority = 20,
        )
        configureModelRoute("model-a", ordinary to ordinary.keys.single(), welfare to welfare.keys.single())
        configureModelRoute("model-b", welfare to welfare.keys.single(), ordinary to ordinary.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            for (stream in listOf(false, true)) {
                for ((model, expectedChannel, upstreamModel) in listOf(
                    Triple("model-a", ordinary, "ordinary-a"),
                    Triple("model-b", welfare, "welfare-b"),
                )) {
                    val expectedCredential = if (model == "model-a") ordinaryCredential else welfareCredential
                    val requestCount = fake.requests.size
                    val response = client.post("/v1/chat/completions") {
                        header(HttpHeaders.Authorization, "Bearer $key")
                        contentType(ContentType.Application.Json)
                        setBody("""{"model":"$model","stream":$stream,"messages":[]}""")
                    }
                    val body = response.bodyAsText()
                    assertEquals(HttpStatusCode.OK, response.status, body)
                    if (stream) assertTrue(body.contains("[DONE]"), body)
                    assertEquals(requestCount + 1, fake.requests.size)
                    val upstream = fake.requests.last()
                    assertEquals("Bearer $expectedCredential", upstream.authorization)
                    assertEquals(upstreamModel, Json.parseToJsonElement(upstream.body).jsonObject["model"]!!.jsonPrimitive.content)

                    val log = awaitRequestLog()
                    assertEquals(model, log.alias)
                    assertEquals(expectedChannel.id, log.channelId)
                    assertEquals(expectedChannel.keys.single().id, log.channelKeyId)
                    assertEquals(upstreamModel, log.upstreamModel)
                    assertEquals(stream, log.stream)
                    assertEquals(1, log.upstreamAttempts)
                    assertEquals(expectedChannel.keys.single().id, log.attempts.single().channelKeyId)
                    assertEquals(upstreamModel, log.attempts.single().upstreamModel)
                }
            }
        }
    }

    @Test
    fun `retries credentials in the configured interleaved channel order`() = runBlocking {
        app.close()
        app = GatewayApplication(config(maxAttempts = 3))
        val firstCredential = UUID.randomUUID().toString()
        val middleCredential = UUID.randomUUID().toString()
        val lastCredential = UUID.randomUUID().toString()
        val channelA = app.channelRepository.create(
            name = "channel-a",
            baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(
                NewChannelKey("key-1", app.credentialCipher.encrypt(firstCredential), priority = 100, models = listOf("upstream-a")),
                NewChannelKey("key-100", app.credentialCipher.encrypt(lastCredential), priority = 1, models = listOf("upstream-a")),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("upstream-a"),
            priority = 20,
        )
        val channelB = app.channelRepository.create(
            name = "channel-b",
            baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(NewChannelKey(
                "key-10", app.credentialCipher.encrypt(middleCredential), priority = 10, models = listOf("upstream-b"),
            )),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("upstream-b"),
            priority = 1,
        )
        exposeAsModel("global-key-retry", channelA to "upstream-a", channelB to "upstream-b")
        // 通过显式路由交错两个渠道的所有密钥，验证失败重试只沿保存顺序推进。
        configureModelRoute(
            "global-key-retry",
            channelA to channelA.keys.first { it.name == "key-1" },
            channelB to channelB.keys.single(),
            channelA to channelA.keys.first { it.name == "key-100" },
        )
        fake.keyStatuses["Bearer $firstCredential"] = 429
        fake.keyStatuses["Bearer $middleCredential"] = 429
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"global-key-retry","stream":true,"messages":[]}""")
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertTrue(body.contains("[DONE]"), body)
            assertEquals(
                listOf("Bearer $firstCredential", "Bearer $middleCredential", "Bearer $lastCredential"),
                fake.requests.map { it.authorization },
            )
            val expectedModels = listOf("upstream-a", "upstream-b", "upstream-a")
            assertEquals(expectedModels, fake.requests.map { Json.parseToJsonElement(it.body).jsonObject["model"]!!.jsonPrimitive.content })

            val log = awaitRequestLog()
            val lastKey = channelA.keys.single { it.name == "key-100" }
            assertEquals(channelA.id, log.channelId)
            assertEquals(lastKey.id, log.channelKeyId)
            assertEquals(3, log.upstreamAttempts)
            assertEquals(listOf(1, 2, 3), log.attempts.map { it.index })
            assertEquals(listOf(channelA.id, channelB.id, channelA.id), log.attempts.map { it.channelId })
            assertEquals(
                listOf(channelA.keys.single { it.name == "key-1" }.id, channelB.keys.single().id, lastKey.id),
                log.attempts.map { it.channelKeyId },
            )
            assertEquals(expectedModels, log.attempts.map { it.upstreamModel })
            assertEquals(listOf(429, 429, 200), log.attempts.map { it.statusCode })
            assertTrue(log.attempts.take(2).all { it.retryable })
            assertTrue(log.attempts.last().committed)
        }
    }

    @Test
    fun `all cooled fail-open retries only in configured credential order`() = runBlocking {
        app.close()
        app = GatewayApplication(config(maxAttempts = 2))
        val ordinaryCredential = UUID.randomUUID().toString()
        val welfareCredential = UUID.randomUUID().toString()
        val ordinary = app.channelRepository.create(
            name = "cooled-ordinary",
            baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(NewChannelKey(
                "ordinary", app.credentialCipher.encrypt(ordinaryCredential), priority = 100, models = listOf("ordinary-upstream"),
            )),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("ordinary-upstream"),
            priority = 1,
        )
        val welfare = app.channelRepository.create(
            name = "cooled-welfare",
            baseUrl = "${fake.baseUrl}/key-health/v1",
            keys = listOf(NewChannelKey(
                "welfare", app.credentialCipher.encrypt(welfareCredential), priority = 200, models = listOf("welfare-upstream"),
            )),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("welfare-upstream"),
            priority = 20,
        )
        exposeAsModel("cooled-key-priority", ordinary to "ordinary-upstream", welfare to "welfare-upstream")
        // 路由顺序故意与渠道/密钥优先级相反；fail-open 仍只按已保存顺序尝试。
        configureModelRoute("cooled-key-priority", welfare to welfare.keys.single(), ordinary to ordinary.keys.single())
        fake.keyStatuses["Bearer $welfareCredential"] = 429
        for ((channel, model) in listOf(ordinary to "ordinary-upstream", welfare to "welfare-upstream")) {
            val channelKey = channel.keys.single()
            val permit = app.candidateCooldown.forceAcquire(channel.id, channelKey.id, model)
            app.candidateCooldown.recordFailure(permit, FailureKind.RATE_LIMITED, retryAfterMs = 60_000)
            assertTrue(app.candidateCooldown.isBlocked(channel.id, channelKey.id, model))
        }
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"cooled-key-priority","stream":false,"messages":[]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf("Bearer $welfareCredential", "Bearer $ordinaryCredential"), fake.requests.map { it.authorization })
            assertEquals(listOf("welfare-upstream", "ordinary-upstream"), fake.requests.map {
                Json.parseToJsonElement(it.body).jsonObject["model"]!!.jsonPrimitive.content
            })
            val log = awaitRequestLog()
            assertEquals(ordinary.id, log.channelId)
            assertEquals(ordinary.keys.single().id, log.channelKeyId)
            assertEquals("ordinary-upstream", log.upstreamModel)
            assertEquals(2, log.upstreamAttempts)
            val attempted = log.attempts.filterNot { it.skipped }
            assertEquals(listOf(welfare.keys.single().id, ordinary.keys.single().id), attempted.map { it.channelKeyId })
            assertEquals(listOf(429, 200), attempted.map { it.statusCode })
        }
    }

    @Test
    fun `fail-open retries cooled candidates when all are blocked`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 60_000))
        val primary = createChannel("primary", "500")
        exposeAsModel("fast-chat", primary to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","messages":[]}""")
            }

            assertEquals(HttpStatusCode.BadGateway, send().status)
            assertEquals(1, awaitRequestLog().upstreamAttempts)

            // 唯一候选已冷却：fail-open 照常尝试，返回真实上游错误而不是 503
            val second = send()
            assertEquals(HttpStatusCode.BadGateway, second.status)
            assertTrue(!second.bodyAsText().contains("upstream_circuit_open"))
            assertEquals(2, fake.requests.size)

            awaitRequestLogCount(2)
            assertEquals(1, app.requestLogRepository.list(10).first().upstreamAttempts)
        }
    }

    @Test
    fun `same priority candidates remain in their configured order`() = runBlocking {
        val primary = createChannel("primary", "ok")
        val secondary = createChannel("secondary", "ok")
        exposeUnderCanonicalIdInOrder("fast-chat", Triple(primary, "m1", 0), Triple(secondary, "m2", 0))
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val logs = app.requestLogRepository.list(10)
            assertEquals(2, logs.size)
            assertEquals(listOf(primary.id, primary.id), logs.map { it.channelId })
            assertEquals(listOf("m1", "m1"), fake.requests.map {
                Json.parseToJsonElement(it.body).jsonObject["model"]!!.jsonPrimitive.content
            })
            logs.forEach { assertEquals(1, it.upstreamAttempts) }
        }
    }

    @Test
    fun `shared public id falls back across aliases and recovers after candidate cooldown`() = runBlocking {
        app.close()
        app = GatewayApplication(
            config(
                maxAttempts = 2,
                cooldownRateLimitDefaultMs = 300,
                cooldownRateLimitMaxMs = 300,
            ),
        )
        val channel = createChannelWithBaseUrl(
            name = "shared-alias-channel",
            baseUrl = "${fake.baseUrl}/model-route/v1",
            modelMappings = listOf(
                ChannelModelRecord("alias-fail", "shared-model", "manual"),
                ChannelModelRecord("alias-ok", "shared-model", "manual"),
            ),
            priority = 1,
        )
        fake.failingModels.add("alias-fail")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"shared-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            val firstLog = awaitRequestLog()
            assertEquals(channel.id, firstLog.channelId)
            assertEquals("alias-ok", firstLog.upstreamModel)
            assertEquals(2, firstLog.upstreamAttempts)

            // 失败别名仍在冷却，下一次请求直接使用同渠道的可用别名
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            val secondLog = app.requestLogRepository.list(10).first()
            assertEquals("alias-ok", secondLog.upstreamModel)
            assertEquals(1, secondLog.upstreamAttempts)

            // 冷却到期后主别名重新参与，并可在恢复后独立承接请求
            fake.failingModels.remove("alias-fail")
            awaitCondition("candidate cooldown to expire", timeoutMs = 5_000) {
                app.candidateCooldown.cooldownState(channel.id, channel.keys.single().id, "alias-fail") == null
            }
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(3)
            val thirdLog = app.requestLogRepository.list(10).first()
            assertEquals("alias-fail", thirdLog.upstreamModel)
            assertEquals(1, thirdLog.upstreamAttempts)

            val requestedModels = fake.requests.map {
                Json.parseToJsonElement(it.body).jsonObject["model"]!!.jsonPrimitive.content
            }
            assertEquals(listOf("alias-fail", "alias-ok", "alias-ok", "alias-fail"), requestedModels)
            assertEquals(1, app.modelCatalog.listEnabledModels().count { it == "shared-model" })
        }
    }

    @Test
    fun `shared public id falls back to a sibling alias after channel level failure`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 60_000))
        val channel = createChannelWithBaseUrl(
            name = "shared-alias-500-channel",
            baseUrl = "${fake.baseUrl}/model-route-500/v1",
            modelMappings = listOf(
                ChannelModelRecord("alias-fail", "shared-500-model", "manual"),
                ChannelModelRecord("alias-ok", "shared-500-model", "manual"),
            ),
            priority = 1,
        )
        fake.failingModels.add("alias-fail")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"shared-500-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val log = awaitRequestLog()
            assertEquals(channel.id, log.channelId)
            assertEquals("alias-ok", log.upstreamModel)
            assertEquals(2, log.upstreamAttempts)
            val requestedModels = fake.requests.map {
                Json.parseToJsonElement(it.body).jsonObject["model"]!!.jsonPrimitive.content
            }
            assertEquals(listOf("alias-fail", "alias-ok"), requestedModels)
        }
    }

    @Test
    fun `shared public id keeps configured first channel without duplicating the public model`() = runBlocking {
        val first = createChannelWithBaseUrl(
            name = "shared-channel-a",
            baseUrl = "${fake.baseUrl}/ok/v1",
            modelMappings = listOf(ChannelModelRecord("upstream-a", "shared-channel-model", "manual")),
            priority = 1,
        )
        val second = createChannelWithBaseUrl(
            name = "shared-channel-b",
            baseUrl = "${fake.baseUrl}/ok/v1",
            modelMappings = listOf(ChannelModelRecord("upstream-b", "shared-channel-model", "manual")),
            priority = 1,
        )
        configureModelRoute("shared-channel-model", first to first.keys.single(), second to second.keys.single())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"shared-channel-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)

            val logs = app.requestLogRepository.list(10)
            assertEquals(listOf(first.id, first.id), logs.map { it.channelId })
            assertEquals(2, fake.requests.size)
            logs.forEach { assertEquals(1, it.upstreamAttempts) }
            assertEquals(1, app.modelCatalog.listEnabledModels().count { it == "shared-channel-model" })
        }
    }

    @Test
    fun `slow first token stream cools candidate after streak`() = runBlocking {
        app.close()
        app = GatewayApplication(
            config(
                firstTokenTimeoutMs = 5_000,
                idleTimeoutMs = 5_000,
                totalTimeoutMs = 15_000,
                ttftSlowThresholdMs = 1_000,
                ttftSlowStreak = 2,
            ),
        )
        // 把慢渠道显式配置在首位，以验证首 token 冷却后使用下一个凭据。
        val primary = createChannelWithBaseUrl("slow", "${fake.baseUrl}/slow/v1", priority = 0)
        val secondary = createChannelWithBaseUrl("secondary", "${fake.baseUrl}/ok/v1", priority = 10)
        exposeAsModel("fast-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)

            // 连续两次首 token 超过软阈值后，第三个请求应绕开慢渠道
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(3)
            val third = app.requestLogRepository.list(10).first()
            assertEquals(secondary.id, third.channelId)
            assertEquals(1, third.upstreamAttempts)
            assertEquals(listOf("slow", "slow", "ok"), fake.requests.map { it.scenario })
        }
    }

    @Test
    fun `retries cooled down candidates after cooldown expires`() = runBlocking {
        app.close()
        app = GatewayApplication(
            config(
                maxAttempts = 3,
                cooldownTransientBaseMs = 300,
            ),
        )
        val primary = createChannelWithBaseUrl("primary", "${fake.baseUrl}/500/v1", priority = 0)
        val secondary = createChannelWithBaseUrl("secondary", "${fake.baseUrl}/500/v1", priority = 10)
        val tertiary = createChannelWithBaseUrl("tertiary", "${fake.baseUrl}/ok/v1", priority = 20)
        exposeAsModel("fast-chat", primary to "m1", secondary to "m2", tertiary to "deepseek-chat")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(3, awaitRequestLog().upstreamAttempts)

            // 两个渠道各自按渠道键冷却，secondary 的失败晚于 primary；必须等两者都到期，
            // 否则第二次请求合法地跳过仍在冷却的 secondary，尝试次数会少一次。
            awaitCondition("transient cooldowns to expire", timeoutMs = 5_000) {
                !app.candidateCooldown.isBlocked(primary.id, primary.keys.single().id, "m1") &&
                    !app.candidateCooldown.isBlocked(secondary.id, secondary.keys.single().id, "m2")
            }
            assertEquals(HttpStatusCode.OK, send().status)
            awaitRequestLogCount(2)
            assertEquals(3, app.requestLogRepository.list(10).first().upstreamAttempts)
            assertEquals(listOf("500", "500", "ok", "500", "500", "ok"), fake.requests.map { it.scenario })
        }
    }

    @Test
    fun `cooldown reason survives persistence round trip`() = runBlocking {
        val repository = CooldownStateRepository(app.databaseFactory.database)
        repository.upsert(
            CooldownStateSnapshot(
                stateKey = "ch:persisted",
                consecutiveFailures = 2,
                cooldownUntil = 123_456L,
                reason = "rate_limited",
            ),
        )
        try {
            val snapshot = repository.loadAll().single { it.stateKey == "ch:persisted" }
            assertEquals(2, snapshot.consecutiveFailures)
            assertEquals(123_456L, snapshot.cooldownUntil)
            assertEquals("rate_limited", snapshot.reason)
        } finally {
            repository.delete("ch:persisted")
        }
    }

    @Test
    fun `clear cooldown api clears scopes and audits the action`() = runBlocking {
        val channel = createChannel("cooldown-clear", "ok")
        val key = channel.keys.single()
        val other = createChannel("cooldown-other", "ok")
        val otherKey = other.keys.single()

        fun cool(channelId: String, keyId: String, model: String, kind: FailureKind) {
            val permit = assertNotNull(app.candidateCooldown.forceAcquire(channelId, keyId, model))
            app.candidateCooldown.recordFailure(permit, kind)
        }

        cool(channel.id, key.id, "m1", FailureKind.RATE_LIMITED)
        cool(other.id, otherKey.id, "m1", FailureKind.RATE_LIMITED)

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            suspend fun clear(body: String) = client.post("/admin/api/channels/${channel.id}/cooldown/clear") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(body)
            }

            assertEquals(HttpStatusCode.BadRequest, clear("""{"scope":"key"}""").status)
            assertEquals(HttpStatusCode.NotFound, clear("""{"scope":"key","keyId":"missing"}""").status)
            assertEquals(HttpStatusCode.BadRequest, clear("""{"scope":"candidate","keyId":"${key.id}"}""").status)
            assertEquals(HttpStatusCode.BadRequest, clear("""{"scope":"unknown"}""").status)

            assertEquals(
                HttpStatusCode.NoContent,
                clear("""{"scope":"candidate","keyId":"${key.id}","upstreamModel":"m1"}""").status,
            )
            assertFalse(app.candidateCooldown.isBlocked(channel.id, key.id, "m1"))
            assertTrue(app.candidateCooldown.isBlocked(other.id, otherKey.id, "m1"))

            // 密钥级冷却：清掉 key 本身及其候选
            cool(channel.id, key.id, "m1", FailureKind.AUTH_REJECTED)
            assertTrue(app.candidateCooldown.isBlocked(channel.id, key.id, "m1"))
            assertEquals(
                HttpStatusCode.NoContent,
                clear("""{"scope":"key","keyId":"${key.id}"}""").status,
            )
            assertFalse(app.candidateCooldown.isBlocked(channel.id, key.id, "m1"))

            // 渠道级冷却：先留一个候选冷却，再触发渠道键，最后一次性清掉
            cool(channel.id, key.id, "m2", FailureKind.RATE_LIMITED)
            cool(channel.id, key.id, "m1", FailureKind.TRANSPORT)
            assertTrue(app.candidateCooldown.isBlocked(channel.id, key.id, "m2"))
            assertEquals(HttpStatusCode.NoContent, clear("""{"scope":"channel"}""").status)
            assertFalse(app.candidateCooldown.isBlocked(channel.id, key.id, "m1"))
            assertFalse(app.candidateCooldown.isBlocked(channel.id, key.id, "m2"))
            assertTrue(app.candidateCooldown.isBlocked(other.id, otherKey.id, "m1"))
            val persisted = app.cooldownStateRepository.loadAll().map { it.stateKey }
            assertFalse(persisted.any { it == "ch:${channel.id}" || it.startsWith("key:${channel.id}:") || it.startsWith("kc:${channel.id}:") })

            val audit = app.adminAuditRepository.list(100).first {
                it.action == "channel.cooldown.clear" && it.result == "success" &&
                    it.details?.get("scope")?.jsonPrimitive?.content == "channel"
            }
            assertEquals(channel.id, audit.details?.get("channelId")?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `channel health exposes cooldown reason and candidate counts`() = runBlocking {
        val channel = createChannel("cooldown-health", "ok")
        val key = channel.keys.single()
        val permit = assertNotNull(app.candidateCooldown.acquire(channel.id, key.id, "m1"))
        app.candidateCooldown.recordFailure(permit, FailureKind.RATE_LIMITED, retryAfterMs = 60_000)
        val state = assertNotNull(app.candidateCooldown.cooldownState(channel.id, key.id, "m1"))

        testApplication {
            application { app.install(this) }
            val (cookie, _) = client.loginAdmin()

            val reportResponse = client.get("/admin/api/channel-health?window=24h") {
                header(HttpHeaders.Cookie, cookie)
            }
            assertEquals(HttpStatusCode.OK, reportResponse.status)
            val row = Json.parseToJsonElement(reportResponse.bodyAsText()).jsonObject["channels"]!!.jsonArray
                .map { it.jsonObject }
                .first { it["channelId"]!!.jsonPrimitive.content == channel.id }
            assertEquals("rate_limited", row["cooldownReason"]!!.jsonPrimitive.content)
            assertEquals("1", row["coolingCandidates"]!!.jsonPrimitive.content)
            assertEquals("4", row["totalCandidates"]!!.jsonPrimitive.content)
            assertEquals(state.until.toString(), row["cooldownUntil"]!!.jsonPrimitive.content)

            val detailResponse = client.get("/admin/api/channels/${channel.id}/health?window=24h") {
                header(HttpHeaders.Cookie, cookie)
            }
            assertEquals(HttpStatusCode.OK, detailResponse.status)
            val availability = Json.parseToJsonElement(detailResponse.bodyAsText()).jsonObject["availability"]!!.jsonArray
                .map { it.jsonObject }
                .first { it["model"]!!.jsonPrimitive.content == "m1" }
            assertEquals("COOLDOWN", availability["state"]!!.jsonPrimitive.content)
            assertEquals("rate_limited", availability["reason"]!!.jsonPrimitive.content)
            assertEquals("candidate", availability["cooldownScope"]!!.jsonPrimitive.content)
            assertEquals(state.until.toString(), availability["until"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `falls back when upstream connection fails before first token`() = runBlocking {
        val primary = createChannelWithBaseUrl("unreachable", "http://127.0.0.1:1/v1")
        val secondary = createChannel("secondary", "ok")
        exposeAsModel("fast-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("[DONE]"))
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(secondary.id, log.channelId)
            assertEquals(200, log.statusCode)
        }
    }

    @Test
    fun `does not switch candidate after first token`() = runBlocking {
        val primary = createChannel("primary", "disconnect")
        val secondary = createChannel("secondary", "ok")
        exposeAsModel("fast-chat", primary to "m1", secondary to "m2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(1, fake.requests.size)
            val log = awaitRequestLog()
            assertEquals(primary.id, log.channelId)
            assertEquals("stream_interrupted", log.errorCode)
            assertEquals(FailureStage.STREAMING, log.failureStage)
            assertEquals("上游连接中断", log.errorMessage)
            assertEquals(200, log.statusCode)
        }
    }

    @Test
    fun `stream interruption cools channel but fail-open still attempts`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 60_000))
        val channel = createChannel("primary", "disconnect")
        exposeAsModel("fast-chat", channel to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals("stream_interrupted", awaitRequestLog().errorCode)

            // 渠道已冷却：fail-open 照常尝试，仍返回真实流结果而不是 503
            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(2, fake.requests.size)

            awaitRequestLogCount(2)
            assertEquals(1, app.requestLogRepository.list(10).first().upstreamAttempts)
        }
    }

    @Test
    fun `client disconnect after first token does not cool channel`() = runBlocking {
        app.close()
        app = GatewayApplication(config(cooldownTransientBaseMs = 60_000))
        val channel = createChannel("primary", "ok")
        exposeAsModel("fast-chat", channel to "m1")
        val key = createClientKey()
        val failNextWrite = AtomicBoolean(false)

        testApplication {
            application {
                app.install(this)
                install(createApplicationPlugin("test-client-disconnect") {
                    on(ResponseBodyReadyForSend) { _, _ ->
                        if (failNextWrite.compareAndSet(true, false)) {
                            throw ChannelWriteException("test client disconnect", IOException("test"))
                        }
                    }
                })
            }

            failNextWrite.set(true)
            val first = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }
            assertEquals(499, first.status.value)

            val log = awaitRequestLog()
            assertEquals("client_disconnect", log.errorCode)
            assertEquals(FailureStage.CLIENT, log.failureStage)
            assertEquals(499, log.statusCode)
            assertEquals(1, fake.requests.size)

            val second = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }
            assertEquals(HttpStatusCode.OK, second.status)
            assertTrue(second.bodyAsText().contains("[DONE]"))
            assertEquals(2, fake.requests.size)
        }
    }

    @Test
    fun `returns gateway timeout when first token is too slow`() = runBlocking {
        app.close()
        app = GatewayApplication(config(firstTokenTimeoutMs = 300, idleTimeoutMs = 300, totalTimeoutMs = 2_000))
        val channel = createChannel("slow", "slow")
        exposeAsModel("fast-chat", channel to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":true,"messages":[]}""")
            }

            assertEquals(HttpStatusCode.GatewayTimeout, response.status)
            val log = awaitRequestLog()
            assertEquals(504, log.statusCode)
            assertEquals("upstream_timeout", log.errorCode)
            assertEquals(FailureStage.UPSTREAM, log.failureStage)
            assertEquals("上游响应超时", log.errorMessage)
        }
        awaitCancellationWithin()
    }

    @Test
    fun `admin rejects malformed json with 400`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val response = client.post("/admin/api/login") {
                contentType(ContentType.Application.Json)
                setBody("{not-json}")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("invalid_request"))
        }
    }

    @Test
    fun `admin rejects retention update with missing field as 400`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()
            val response = client.put("/admin/api/request-log-retention") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("invalid_request"))
        }
    }

    @Test
    fun `canonical model mapping controls exposure and direct routing`() = runBlocking {
        app.close()
        app = GatewayApplication(config())
        val channel = createChannelWithBaseUrl(
            "canonical",
            "${fake.baseUrl}/ok/v1",
            modelMappings = listOf(
                ChannelModelRecord("Qwen3.8-Flash", "qwen3.8-flash", "models_dev"),
                ChannelModelRecord("gpt-4o-mini"),
            ),
        )
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val models = client.get("/v1/models") {
                header(HttpHeaders.Authorization, "Bearer $key")
            }
            assertEquals(HttpStatusCode.OK, models.status)
            val body = models.bodyAsText()
            assertTrue(body.contains("qwen3.8-flash"), "BODY=[$body]")
            assertTrue(body.contains("gpt-4o-mini"), "BODY=[$body]")
            assertTrue(!body.contains("Qwen3.8-Flash"), "BODY=[$body]")

            val canonicalRequest = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"qwen3.8-flash","stream":false,"messages":[]}""")
            }
            assertEquals(HttpStatusCode.OK, canonicalRequest.status)
            assertTrue(fake.requests.last().body.contains("\"model\":\"Qwen3.8-Flash\""))

            val rawUpstreamRequest = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"Qwen3.8-Flash","stream":false,"messages":[]}""")
            }
            assertEquals(HttpStatusCode.NotFound, rawUpstreamRequest.status)
            assertTrue(rawUpstreamRequest.bodyAsText().contains("model_not_found"))

            // 同一上游模型只按 canonical ID 对外暴露一次。
            val duplicateNameRequest = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"custom-qwen","stream":false,"messages":[]}""")
            }
            assertEquals(HttpStatusCode.NotFound, duplicateNameRequest.status)
        }
    }

    @Test
    fun `falls back to upstream model default when canonical default is missing`() = runBlocking {
        val channel = createChannelWithBaseUrl(
            "openai-canonical",
            "${fake.baseUrl}/ok/v1",
            modelMappings = listOf(ChannelModelRecord("gpt-4o-mini", "gpt-4o-mini-canonical")),
        )
        exposeAsModel("fallback-priced-chat", channel to "gpt-4o-mini")
        createDefaultPrice("gpt-4o-mini", input = "1", output = "2")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fallback-priced-chat","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val log = awaitRequestLog()
            assertEquals(0, log.costAmount?.compareTo(BigDecimal("0.000016")))
            assertEquals(0, log.inputPricePerMillion?.compareTo(BigDecimal("1")))
        }
    }

    @Test
    fun `channel authorization persists and restricts direct routing`() = runBlocking {
        app.close()
        app = GatewayApplication(config())
        val channel = createChannelWithBaseUrl(
            "authorized-only",
            "${fake.baseUrl}/ok/v1",
        ).let { created ->
            app.channelRepository.update(
                id = created.id,
                name = created.name,
                baseUrl = created.baseUrl,
                authType = created.authType,
                protocols = created.protocols,
                enabled = true,
                modelMappings = mappingsOf("gpt-4o-mini"),
            )!!
        }
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val models = client.get("/v1/models") {
                header(HttpHeaders.Authorization, "Bearer $key")
            }
            assertEquals(HttpStatusCode.OK, models.status)
            val body = models.bodyAsText()
            assertTrue(body.contains("gpt-4o-mini"), "BODY=[$body]")
            assertTrue(!body.contains("deepseek-chat"), "BODY=[$body]")

            val unauthorized = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"deepseek-chat","stream":false,"messages":[]}""")
            }
            assertTrue(unauthorized.status.value >= 400)
        }
        assertEquals(listOf("gpt-4o-mini"), channel.models)
    }

    @Test
    fun `conversion failure falls back to native candidate instead of aborting`() = runBlocking {
        val conversion = createChannelWithBaseUrl(
            name = "conversion-rejects-image",
            baseUrl = fake.baseUrl + "/ok/v1",
            protocols = listOf(GatewayProtocol.MESSAGES),
            modelMappings = listOf(ChannelModelRecord("claude-sonnet-4-5")),
            authType = "anthropic",
        )
        val native = createChannelWithBaseUrl(
            name = "native-handles-image",
            baseUrl = fake.baseUrl + "/ok/v1",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            modelMappings = listOf(ChannelModelRecord("gpt-4o-mini")),
        )
        exposeAsModel("conversion-fallback", conversion to "claude-sonnet-4-5", native to "gpt-4o-mini")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(
                    """{"model":"conversion-fallback","messages":[{"role":"user","content":[{"type":"input_audio","input_audio":{"data":"AAAA","format":"wav"}}]}]}""",
                )
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf("/ok/v1/chat/completions"), fake.requests.map { it.path })
            val log = awaitRequestLog()
            assertEquals(native.id, log.channelId)
            assertEquals(1, log.upstreamAttempts)
        }
    }
}
