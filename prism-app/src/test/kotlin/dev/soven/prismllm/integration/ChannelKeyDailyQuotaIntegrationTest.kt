package dev.soven.prismllm.integration

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.shared.domain.nextDailyQuotaReset
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import io.ktor.client.request.get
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 渠道密钥每日额度集成测试：真实 PostgreSQL、假上游、Ktor 测试宿主。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-1")
@Tag("channel")
class ChannelKeyDailyQuotaIntegrationTest : GatewayIntegrationTestBase() {
    private val shanghaiSchedule = parseDailyResetSchedule("Asia/Shanghai", "08:30")

    @Test
    fun `admin channel API persists daily rate limits and reports usage`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (sessionCookie, csrf) = client.loginAdmin()
            suspend fun postChannel(name: String, rateLimit: String) = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "name":"$name",
                      "baseUrl":"${fake.baseUrl}/ok/v1",
                      "authType":"bearer",
                      "protocols":["chat_completions"],
                      "enabled":true,
                      "modelMappings":[{"upstreamModel":"m1"}],
                      "keys":[{
                        "name":"primary","credential":"secret","models":["m1"],
                        "rateLimit":$rateLimit
                      }]
                    }
                    """.trimIndent(),
                )
            }

            val created = postChannel(
                "daily-channel",
                """{"enabled":true,"dailyRequestLimit":100,"dailyTokenLimit":2000,"dailyUsdLimit":"1.50","dailyResetTimezone":"Asia/Shanghai","dailyResetTime":"08:30"}""",
            )
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val createdJson = Json.parseToJsonElement(created.bodyAsText()).jsonObject
            val createdKey = createdJson["keys"]!!.jsonArray.single().jsonObject
            val rateLimit = createdKey["rateLimit"]!!.jsonObject
            assertEquals("100", rateLimit["dailyRequestLimit"]!!.jsonPrimitive.content)
            assertEquals("2000", rateLimit["dailyTokenLimit"]!!.jsonPrimitive.content)
            assertEquals("1.5", rateLimit["dailyUsdLimit"]!!.jsonPrimitive.content)
            assertEquals("Asia/Shanghai", rateLimit["dailyResetTimezone"]!!.jsonPrimitive.content)
            assertEquals("08:30", rateLimit["dailyResetTime"]!!.jsonPrimitive.content)
            assertEquals("0", createdKey["dailyUsage"]!!.jsonObject["requests"]!!.jsonPrimitive.content)

            val keyId = createdKey["id"]!!.jsonPrimitive.content
            val period = dailyQuotaPeriod(System.currentTimeMillis(), shanghaiSchedule)
            app.channelKeyDailyUsageRepository.addUsage(keyId, period, tokens = 42, usdCost = BigDecimal("0.50"))

            val listed = client.get("/admin/api/channels") { header(HttpHeaders.Cookie, sessionCookie) }
            assertEquals(HttpStatusCode.OK, listed.status)
            val listedKey = Json.parseToJsonElement(listed.bodyAsText()).jsonArray.single()
                .jsonObject["keys"]!!.jsonArray.single().jsonObject
            val usage = listedKey["dailyUsage"]!!.jsonObject
            assertEquals("42", usage["tokens"]!!.jsonPrimitive.content)
            assertEquals("0.5", usage["usdCost"]!!.jsonPrimitive.content)

            val invalidLimits = listOf(
                """{"enabled":true,"dailyRequestLimit":-1}""",
                """{"enabled":true,"dailyTokenLimit":-1}""",
                """{"enabled":true,"dailyUsdLimit":"-0.01"}""",
                """{"enabled":true,"dailyUsdLimit":"0.000000001"}""",
                """{"enabled":true,"dailyResetTimezone":"Mars/Olympus","dailyRequestLimit":1}""",
                """{"enabled":true,"dailyResetTime":"24:00","dailyRequestLimit":1}""",
                """{"enabled":true}""",
            )
            invalidLimits.forEachIndexed { index, rateLimitJson ->
                val response = postChannel("invalid-daily-$index", rateLimitJson)
                assertEquals(HttpStatusCode.BadRequest, response.status, "expected 400 for $rateLimitJson: ${response.bodyAsText()}")
                assertTrue(response.bodyAsText().contains("invalid_channel"), response.bodyAsText())
            }
        }
    }

    @Test
    fun `daily request limit temporarily disables the channel key until next reset`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-request-limit",
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyRequestLimit = 1,
                resetSchedule = shanghaiSchedule,
            ),
        )
        exposeAsModel("daily-request-model", channel to "m1")
        val clientKey = createClientKey()
        val keyId = channel.keys.single().id
        val before = System.currentTimeMillis()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"daily-request-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            awaitCondition("每日请求用尽后临时停用渠道密钥", timeoutMs = 5_000) {
                app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
            }
            val updated = assertNotNull(app.channelRepository.find(channel.id)).keys.single()
            assertEquals(ChannelKeyState.AUTO_TEMPORARY, updated.state)
            assertEquals("每日请求上限已用完", updated.autoDisableReason)
            assertEquals(nextDailyQuotaReset(before, shanghaiSchedule), updated.autoDisableUntil)
            assertEquals(1L, app.channelKeyDailyQuotaService.currentUsage(updated).requests)

            val rejected = send()
            assertEquals(HttpStatusCode.ServiceUnavailable, rejected.status, rejected.bodyAsText())
            assertTrue(rejected.bodyAsText().contains("model_credentials_unavailable"))
            assertEquals(1, fake.requests.size)
        }
    }

    @Test
    fun `daily token limit disables the channel key after settlement`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-token-limit",
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyTokenLimit = 13,
                resetSchedule = shanghaiSchedule,
            ),
        )
        exposeAsModel("daily-token-model", channel to "m1")
        val clientKey = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"daily-token-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            awaitCondition("每日 token 结算后临时停用渠道密钥", timeoutMs = 5_000) {
                app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
            }
            val updated = app.channelRepository.find(channel.id)!!.keys.single()
            assertEquals("每日 token 上限已用完", updated.autoDisableReason)
            assertEquals(13L, app.channelKeyDailyQuotaService.currentUsage(updated).tokens)

            val rejected = send()
            assertEquals(HttpStatusCode.ServiceUnavailable, rejected.status, rejected.bodyAsText())
            assertEquals(1, fake.requests.size)
        }
    }

    @Test
    fun `daily USD limit disables the channel key after settlement`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-usd-limit",
            upstreamModel = "gpt-4o-mini",
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyUsdLimit = BigDecimal("0.000016"),
                resetSchedule = shanghaiSchedule,
            ),
        )
        createPrice(channel, "gpt-4o-mini", input = "1", output = "2")
        exposeAsModel("daily-usd-model", channel to "gpt-4o-mini")
        val clientKey = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"daily-usd-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            awaitCondition("每日 USD 结算后临时停用渠道密钥", timeoutMs = 5_000) {
                app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
            }
            val updated = app.channelRepository.find(channel.id)!!.keys.single()
            assertEquals("每日 USD 上限已用完", updated.autoDisableReason)
            assertTrue(app.channelKeyDailyQuotaService.currentUsage(updated).usdCost >= BigDecimal("0.000016"))

            val rejected = send()
            assertEquals(HttpStatusCode.ServiceUnavailable, rejected.status, rejected.bodyAsText())
            assertEquals(1, fake.requests.size)
        }
    }

    @Test
    fun `daily request exhausted key is skipped in favor of another candidate`() = runBlocking {
        val limited = createDailyChannel(
            name = "daily-failover-limited",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 1, resetSchedule = shanghaiSchedule),
        )
        val backup = createDailyChannel(
            name = "daily-failover-backup",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 1, resetSchedule = shanghaiSchedule),
        )
        exposeAsModel("daily-failover-model", limited to "m1", backup to "m1")
        val clientKey = createClientKey()

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"daily-failover-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            awaitCondition("首个渠道密钥每日请求耗尽后临时停用", timeoutMs = 5_000) {
                listOf(limited, backup).count { channel ->
                    app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
                } == 1
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(2, fake.requests.size)
            awaitCondition("第二个渠道密钥也在用尽后临时停用", timeoutMs = 5_000) {
                listOf(limited, backup).all { channel ->
                    app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
                }
            }
        }
    }

    @Test
    fun `concurrent daily request admissions never exceed the channel key limit`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-concurrent-limit",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 3, resetSchedule = shanghaiSchedule),
        )
        val keyId = channel.keys.single().id
        val period = dailyQuotaPeriod(System.currentTimeMillis(), shanghaiSchedule)

        val results = (1..8).map {
            async(Dispatchers.IO) {
                app.channelKeyDailyUsageRepository.tryConsumeDailyRequest(keyId, period, limit = 3)
            }
        }.awaitAll()

        assertEquals(3, results.count { it.allowed })
        assertTrue(results.filter { !it.allowed }.all { it.exhausted })
        assertEquals(3L, app.channelKeyDailyUsageRepository.usage(keyId, period).requests)
    }

    private suspend fun createDailyChannel(
        name: String,
        upstreamModel: String = "m1",
        rateLimit: ChannelKeyRateLimitPolicy,
    ): ChannelRecord = app.channelRepository.create(
        name = name,
        baseUrl = "${fake.baseUrl}/ok/v1",
        keys = listOf(
            NewChannelKey(
                name = "primary",
                credential = app.credentialCipher.encrypt("primary-secret"),
                priority = 1,
                models = listOf(upstreamModel),
                rateLimit = rateLimit,
            ),
        ),
        authType = "bearer",
        protocols = GatewayProtocol.default,
        enabled = true,
        modelMappings = mappingsOf(upstreamModel),
    )
}
