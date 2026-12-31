package dev.soven.prismllm.integration

import dev.soven.prismllm.channel.domain.ChannelKeyRateLimitPolicy
import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyDecision
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.channel.domain.key.ChannelKeyRateLimitReason
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyWindow
import dev.soven.prismllm.channel.persistence.ChannelKeyUpdate
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.proxy.ChannelQuotaCharge
import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.shared.domain.nextDailyQuotaReset
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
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
import java.sql.DriverManager
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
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

            // 渠道更新、模型同步等写接口同样应返回真实用量，避免管理台把默认零值当作用量。
            val updated = client.put("/admin/api/channels/${createdJson["id"]!!.jsonPrimitive.content}") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"daily-channel","baseUrl":"${fake.baseUrl}/ok/v1","authType":"bearer","protocols":["chat_completions"],"enabled":true,"modelMappings":[{"upstreamModel":"m1"}],"keys":[{"id":"$keyId","name":"primary","models":["m1"],"configVersion":${createdKey["configVersion"]!!.jsonPrimitive.content}}]}""",
                )
            }
            assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
            val updatedUsage = Json.parseToJsonElement(updated.bodyAsText()).jsonObject["keys"]!!
                .jsonArray.single().jsonObject["dailyUsage"]!!.jsonObject
            assertEquals("42", updatedUsage["tokens"]!!.jsonPrimitive.content)
            assertEquals("0.5", updatedUsage["usdCost"]!!.jsonPrimitive.content)

            val invalidLimits = listOf(
                """{"enabled":true,"dailyRequestLimit":-1}""",
                """{"enabled":true,"dailyTokenLimit":-1}""",
                """{"enabled":true,"dailyUsdLimit":"-0.01"}""",
                """{"enabled":true,"dailyUsdLimit":"0.000000001"}""",
                """{"enabled":true,"dailyUsdLimit":"10000000000"}""",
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
    fun `daily usage batch lookup matches exact composite windows`() = runBlocking {
        val channel = app.channelRepository.create(
            name = "daily-usage-batch",
            baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(
                NewChannelKey(
                    name = "a",
                    credential = app.credentialCipher.encrypt("a-secret"),
                    models = listOf("m1"),
                    rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 100),
                ),
                NewChannelKey(
                    name = "b",
                    credential = app.credentialCipher.encrypt("b-secret"),
                    models = listOf("m1"),
                    rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 100),
                ),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("m1"),
        )
        val keyA = channel.keys.first { it.name == "a" }
        val keyB = channel.keys.first { it.name == "b" }
        app.channelKeyDailyUsageRepository.addUsage(keyA.id, 101L, tokens = 11, usdCost = BigDecimal("0.11"), resetRevision = 0L)
        app.channelKeyDailyUsageRepository.addUsage(keyB.id, 202L, tokens = 22, usdCost = BigDecimal("0.22"), resetRevision = 1L)
        app.channelKeyDailyUsageRepository.addUsage(keyA.id, 202L, tokens = 33, usdCost = BigDecimal("0.33"), resetRevision = 1L)
        app.channelKeyDailyUsageRepository.addUsage(keyB.id, 101L, tokens = 44, usdCost = BigDecimal("0.44"), resetRevision = 0L)

        val wanted = setOf(
            ChannelKeyDailyWindow(keyA.id, 101L, 0L),
            ChannelKeyDailyWindow(keyB.id, 202L, 1L),
        )
        val usages = app.channelKeyDailyUsageRepository.usages(wanted)

        assertEquals(wanted, usages.keys)
        assertEquals(11L, usages.getValue(ChannelKeyDailyWindow(keyA.id, 101L, 0L)).tokens)
        assertEquals(22L, usages.getValue(ChannelKeyDailyWindow(keyB.id, 202L, 1L)).tokens)
    }

    @Test
    fun `legacy channel key updates preserve daily rules and stale config versions are rejected`() = runBlocking {
        var createdChannelId = ""
        var createdKeyId = ""
        testApplication {
            application { app.install(this) }
            val (sessionCookie, csrf) = client.loginAdmin()
            val created = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{
                      "name":"legacy-daily-channel",
                      "baseUrl":"${fake.baseUrl}/ok/v1",
                      "authType":"bearer",
                      "protocols":["chat_completions"],
                      "enabled":true,
                      "modelMappings":[{"upstreamModel":"m1"}],
                      "keys":[{"name":"primary","credential":"secret","models":["m1"],"rateLimit":{"enabled":true,"dailyRequestLimit":10,"dailyTokenLimit":20,"dailyUsdLimit":"1.50","dailyResetTimezone":"Asia/Shanghai","dailyResetTime":"08:30"}}]
                    }""".trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val createdJson = Json.parseToJsonElement(created.bodyAsText()).jsonObject
            createdChannelId = createdJson["id"]!!.jsonPrimitive.content
            val createdKey = createdJson["keys"]!!.jsonArray.single().jsonObject
            createdKeyId = createdKey["id"]!!.jsonPrimitive.content

            // 旧版管理台只提交 RPM/并发字段，不携带每日规则与 configVersion。
            val legacy = client.put("/admin/api/channels/$createdChannelId") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"legacy-daily-channel","baseUrl":"${fake.baseUrl}/ok/v1","authType":"bearer","protocols":["chat_completions"],"enabled":true,"keys":[{"id":"$createdKeyId","name":"primary","models":["m1"],"rateLimit":{"enabled":true,"requestsPerMinute":60}}]}""",
                )
            }
            assertEquals(HttpStatusCode.OK, legacy.status, legacy.bodyAsText())
            val preserved = app.channelRepository.find(createdChannelId)!!.keys.single().rateLimit
            assertEquals(10, preserved.dailyRequestLimit)
            assertEquals(20, preserved.dailyTokenLimit)
            assertEquals(0, preserved.dailyUsdLimit?.compareTo(BigDecimal("1.50")))
            assertEquals("Asia/Shanghai", preserved.resetSchedule.timezoneId)
            assertEquals("08:30", preserved.resetSchedule.timeText)
            assertEquals(60, preserved.requestsPerMinute)

            val stale = client.put("/admin/api/channels/$createdChannelId") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"legacy-daily-channel","baseUrl":"${fake.baseUrl}/ok/v1","authType":"bearer","protocols":["chat_completions"],"enabled":true,"keys":[{"id":"$createdKeyId","name":"primary","models":["m1"],"configVersion":0,"rateLimit":{"enabled":true,"dailyRequestLimit":99}}]}""",
                )
            }
            assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
            assertTrue(stale.bodyAsText().contains("channel_key_config_changed"), stale.bodyAsText())
            assertEquals(10, app.channelRepository.find(createdChannelId)!!.keys.single().rateLimit.dailyRequestLimit)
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
    fun `expired daily quota disable recovers on next request and resets in the new period`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-quota-recovery",
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyRequestLimit = 2,
                resetSchedule = shanghaiSchedule,
            ),
        )
        exposeAsModel("daily-recovery-model", channel to "m1")
        val clientKey = createClientKey()
        val keyId = channel.keys.single().id

        testApplication {
            application { app.install(this) }
            suspend fun send() = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"daily-recovery-model","messages":[]}""")
            }

            assertEquals(HttpStatusCode.OK, send().status)
            assertEquals(HttpStatusCode.OK, send().status)
            awaitCondition("第二个请求用尽每日请求后临时停用", timeoutMs = 5_000) {
                app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
            }

            simulateDailyReset(keyId)
            assertEquals(HttpStatusCode.OK, send().status)
            val recovered = assertNotNull(app.channelRepository.find(channel.id)).keys.single()
            assertEquals(ChannelKeyState.ACTIVE, recovered.state)
            assertNull(recovered.autoDisableUntil)
            assertNull(recovered.probeUntil)
            assertEquals(3, fake.requests.size)
        }
    }

    @Test
    fun preferredKeyResumesAheadOfSameChannelFallbackAfterDailyReset() = runBlocking {
        val model = "daily-preferred-key"
        // 将真实的每日边界设在半天后，用例中仅通过模拟重置切换周期。
        val reset = LocalTime.now(shanghaiSchedule.timezone).plusHours(12).truncatedTo(ChronoUnit.MINUTES)
        val channel = app.channelRepository.create(
            name = "daily-key-pool",
            baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(
                NewChannelKey("a-paid", app.credentialCipher.encrypt("paid"), models = listOf(model)),
                NewChannelKey(
                    name = "z-gift",
                    credential = app.credentialCipher.encrypt("gift"),
                    models = listOf(model),
                    rateLimit = ChannelKeyRateLimitPolicy(
                        enabled = true, dailyRequestLimit = 2, resetSchedule = shanghaiSchedule.copy(time = reset),
                    ),
                ),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf(model),
        )
        val gift = channel.keys.single { it.name == "z-gift" }
        val clientKey = createClientKey()

        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            suspend fun configure(path: String, body: String) {
                val response = client.put("/admin/api/model-routes$path") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            }
            suspend fun send() {
                val response = client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $clientKey")
                    header("x-session-id", "daily-key-session")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"$model","messages":[]}""")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            }

            configure(
                "/credential-policy",
                """{"modelId":"$model","channelId":"${channel.id}","credentialId":"${gift.id}","weight":1,"expectedRevision":0}""",
            )
            configure(
                "",
                """{
                  "modelId":"$model",
                  "preferredTargets":[{"channelId":"${channel.id}","credentialId":"${gift.id}"},{"channelId":"${channel.id}"}],
                  "expectedRevision":1
                }""".trimIndent(),
            )

            send()
            val candidates = app.routingLiveTraces.snapshot().traces.single().candidates
            assertEquals(gift.id, candidates.first().credentialId)
            assertEquals(listOf(1, 2), candidates.map { it.score?.preferredRank })
            assertEquals(listOf(1, 100), candidates.map { it.score?.value?.routeWeight })
            send()
            assertEquals(listOf("Bearer gift", "Bearer gift"), fake.requests.map { it.authorization })
            awaitCondition("福利密钥用尽每日请求额度", timeoutMs = 5_000) {
                app.channelRepository.find(channel.id)?.keys?.single { it.id == gift.id }?.state == ChannelKeyState.AUTO_TEMPORARY
            }
            send()
            assertEquals("Bearer paid", fake.requests.last().authorization)

            simulateDailyReset(gift.id)
            send()
            assertEquals(listOf("Bearer gift", "Bearer gift", "Bearer paid", "Bearer gift"), fake.requests.map { it.authorization })
            assertEquals(1L, app.channelKeyDailyQuotaService.currentUsage(gift).requests)
        }
    }

    // 将用量移至上个周期并使自动停用到期，下一次请求会走真实的恢复逻辑。
    private fun simulateDailyReset(keyId: String) {
        val now = System.currentTimeMillis()
        DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
            connection.autoCommit = false
            connection.prepareStatement("update channel_keys set auto_disable_until = ? where id = ?").use { statement ->
                statement.setLong(1, now - 1)
                statement.setString(2, keyId)
                assertEquals(1, statement.executeUpdate())
            }
            connection.prepareStatement("update channel_key_daily_usage set period = period - 1 where channel_key_id = ?").use { statement ->
                statement.setString(1, keyId)
                assertEquals(1, statement.executeUpdate())
            }
            connection.commit()
        }
    }

    @Test
    fun `expired daily quota disable recovers via background cleanup and updates status`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-quota-cleanup-recovery",
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyRequestLimit = 1,
                resetSchedule = shanghaiSchedule,
            ),
        )
        val keyId = channel.keys.single().id
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            assertEquals(
                HttpStatusCode.OK,
                client.put("/admin/api/channels/${channel.id}") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"name":"${channel.name}","baseUrl":"${channel.baseUrl}","enabled":true,"keys":[{"id":"$keyId","name":"primary","models":["m1"],"rateLimit":{"enabled":true,"dailyRequestLimit":1,"dailyResetTimezone":"Asia/Shanghai","dailyResetTime":"08:30"}}]}""",
                    )
                }.status,
            )
            val disabled = ChannelKeyState.AUTO_TEMPORARY
            DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
                connection.prepareStatement("update channel_keys set state = ?, auto_disable_until = ? where id = ?").use { statement ->
                    statement.setString(1, disabled.value)
                    statement.setLong(2, System.currentTimeMillis() - 1)
                    statement.setString(3, keyId)
                    statement.executeUpdate()
                }
            }
            val recovered = app.keyAutoDisableRepository.recoverExpired()
            assertEquals(listOf(keyId), recovered.map { it.keyId })
            assertEquals(ChannelKeyState.ACTIVE, app.channelRepository.find(channel.id)!!.keys.single().state)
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

    @Test
    fun `exhausted request lease does not disable after daily limit is raised`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-stale-rule",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 1, resetSchedule = shanghaiSchedule),
        )
        val admissionKey = channel.keys.single()
        val lease = assertIs<ChannelKeyDailyDecision.Allowed>(app.channelKeyDailyQuotaService.acquire(admissionKey)).lease!!
        assertTrue(lease.requestExhausted)

        val current = app.channelRepository.find(channel.id)!!
        val currentKey = current.keys.single()
        app.channelRepository.update(
            id = current.id,
            name = current.name,
            baseUrl = current.baseUrl,
            keys = listOf(
                ChannelKeyUpdate(
                    id = currentKey.id,
                    name = currentKey.name,
                    models = currentKey.models,
                    rateLimit = currentKey.rateLimit.copy(dailyRequestLimit = 2),
                    stateVersion = currentKey.stateVersion,
                    configVersion = currentKey.configVersion,
                ),
            ),
            authType = current.authType,
            protocols = current.protocols,
            enabled = true,
            modelMappings = current.modelMappings,
        )

        assertFalse(
            app.keyAutoDisableRepository.disableForDailyQuota(
                admissionKey,
                nextDailyQuotaReset(System.currentTimeMillis(), shanghaiSchedule),
                "daily_request_limit",
                "旧规则停用",
            ),
        )
        app.channelKeyDailyQuotaService.disableAfterExhaustion(admissionKey, lease)
        val updated = app.channelRepository.find(channel.id)!!.keys.single()
        assertEquals(ChannelKeyState.ACTIVE, updated.state)
        assertNull(updated.autoDisableUntil)
    }

    @Test
    fun `admin channel update clears explicit limits and preserves omitted reset fields`() = runBlocking {
        val channel = createDailyChannel(
            name = "daily-update-semantics",
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                requestsPerMinute = 60,
                dailyRequestLimit = 100,
                dailyTokenLimit = 200,
                dailyUsdLimit = BigDecimal("1.50"),
                resetSchedule = shanghaiSchedule,
            ),
        )
        val key = channel.keys.single()
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val response = client.put("/admin/api/channels/${channel.id}") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{
                      "name":"daily-update-semantics",
                      "baseUrl":"${fake.baseUrl}/ok/v1",
                      "authType":"bearer",
                      "protocols":["chat_completions"],
                      "enabled":true,
                      "modelMappings":[{"upstreamModel":"m1"}],
                      "keys":[{
                        "id":"${key.id}","name":"primary","models":["m1"],"configVersion":${key.configVersion},
                        "rateLimit":{
                          "enabled":true,"requestsPerMinute":60,"dailyRequestLimit":null,"dailyTokenLimit":30,
                          "dailyUsdLimit":null,"dailyResetTime":"09:00"
                        }
                      }]
                    }""".trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val updated = app.channelRepository.find(channel.id)!!.keys.single().rateLimit
            assertEquals(true, updated.enabled)
            assertEquals(60, updated.requestsPerMinute)
            assertNull(updated.dailyRequestLimit)
            assertEquals(30L, updated.dailyTokenLimit)
            assertNull(updated.dailyUsdLimit)
            assertEquals("Asia/Shanghai", updated.resetSchedule.timezoneId)
            assertEquals("09:00", updated.resetSchedule.timeText)
        }
    }

    @Test
    fun `admin channel toggle keeps explicit model selection`() = runBlocking {
        val channel = app.channelRepository.create(
            name = "toggle-models",
            baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(
                NewChannelKey(
                    name = "primary",
                    credential = app.credentialCipher.encrypt("secret"),
                    models = listOf("m1", "m2"),
                ),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("m1", "m2"),
        )
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val response = client.put("/admin/api/channels/${channel.id}") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"toggle-models","baseUrl":"${fake.baseUrl}/ok/v1","authType":"bearer","protocols":["chat_completions"],"enabled":false,"models":["m1"]}""",
                )
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val updated = app.channelRepository.find(channel.id)!!
            assertFalse(updated.enabled)
            assertEquals(listOf("m1"), updated.keys.single().models)
            assertEquals(listOf("m1"), updated.modelMappings.map { it.upstreamModel })
        }
    }

    @Test
    fun `disabled channel key policy keeps custom reset schedule`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val (cookie, csrf) = client.loginAdmin()
            val response = client.post("/admin/api/channels") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{
                      "name":"disabled-custom-reset",
                      "baseUrl":"${fake.baseUrl}/ok/v1",
                      "authType":"bearer",
                      "protocols":["chat_completions"],
                      "enabled":true,
                      "modelMappings":[{"upstreamModel":"m1"}],
                      "keys":[{
                        "name":"primary","credential":"secret","models":["m1"],
                        "rateLimit":{"enabled":false,"dailyResetTimezone":"Asia/Shanghai","dailyResetTime":"08:30"}
                      }]
                    }""".trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val channelId = Json.parseToJsonElement(response.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val policy = app.channelRepository.find(channelId)!!.keys.single().rateLimit
            assertFalse(policy.enabled)
            assertFalse(policy.hasAnyLimit)
            assertEquals("Asia/Shanghai", policy.resetSchedule.timezoneId)
            assertEquals("08:30", policy.resetSchedule.timeText)
        }
    }

    @Test
    fun `stale channel key snapshot is re-evaluated against the latest daily limit`() = runBlocking {
        val channel = createDailyChannel(
            name = "stale-admission",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 100),
        )
        val staleKey = channel.keys.single()
        val current = app.channelRepository.find(channel.id)!!
        val currentKey = current.keys.single()
        app.channelRepository.update(
            id = current.id,
            name = current.name,
            baseUrl = current.baseUrl,
            keys = listOf(
                ChannelKeyUpdate(
                    id = currentKey.id,
                    name = currentKey.name,
                    models = currentKey.models,
                    rateLimit = currentKey.rateLimit.copy(dailyRequestLimit = 0),
                    stateVersion = currentKey.stateVersion,
                    configVersion = currentKey.configVersion,
                ),
            ),
            authType = current.authType,
            protocols = current.protocols,
            enabled = true,
            modelMappings = current.modelMappings,
        )
        val period = dailyQuotaPeriod(System.currentTimeMillis(), staleKey.rateLimit.resetSchedule)
        val staleAdmission = app.channelKeyDailyUsageRepository.tryConsumeDailyRequest(
            staleKey.id,
            period,
            limit = 1,
            resetRevision = staleKey.rateLimit.resetRevision,
            expectedConfigVersion = staleKey.configVersion,
        )
        assertFalse(staleAdmission.allowed)
        assertTrue(staleAdmission.stale)

        val denied = assertIs<ChannelKeyDailyDecision.Denied>(app.channelKeyDailyQuotaService.acquire(staleKey))
        assertEquals(ChannelKeyRateLimitReason.DAILY_REQUESTS, denied.reason)
        assertEquals(ChannelKeyState.AUTO_TEMPORARY, app.channelRepository.find(channel.id)!!.keys.single().state)
    }

    @Test
    fun `local conversion failure does not consume daily request quota`() = runBlocking {
        val channel = createDailyChannel(
            name = "conversion-fail",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 1),
            protocols = listOf(GatewayProtocol.RESPONSES),
        )
        exposeAsModel("conversion-fail-model", channel to "m1")
        val clientKey = createClientKey()
        val key = channel.keys.single()

        testApplication {
            application { app.install(this) }
            val invalid = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"conversion-fail-model","messages":[],"stop":["END"]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.bodyAsText())
            assertTrue(fake.requests.isEmpty())
            assertEquals(ChannelKeyState.ACTIVE, app.channelRepository.find(channel.id)!!.keys.single().state)
            assertEquals(0L, app.channelKeyDailyQuotaService.currentUsage(key).requests)

            val valid = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"conversion-fail-model","input":"hi"}""")
            }
            assertEquals(HttpStatusCode.OK, valid.status, valid.bodyAsText())
            awaitCondition("正常请求用尽每日名额后停用", timeoutMs = 5_000) {
                app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
            }
            assertEquals(1L, app.channelKeyDailyQuotaService.currentUsage(key).requests)
        }
    }

    @Test
    fun `settlement pending candidate is skipped in favor of a healthy key`() = runBlocking {
        val channel = app.channelRepository.create(
            name = "settlement-pending-skip",
            baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(
                NewChannelKey(
                    name = "a-primary",
                    credential = app.credentialCipher.encrypt("key-a"),
                    models = listOf("m1"),
                    rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 10),
                ),
                NewChannelKey(
                    name = "b-backup",
                    credential = app.credentialCipher.encrypt("key-b"),
                    models = listOf("m1"),
                ),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("m1"),
        )
        exposeAsModel("settlement-pending-model", channel to "m1")
        val clientKey = createClientKey()
        val primary = channel.keys.first { it.name == "a-primary" }
        val period = dailyQuotaPeriod(System.currentTimeMillis(), primary.rateLimit.resetSchedule)
        val lease = ChannelKeyDailyLease(channel.id, primary.id, period, resetRevision = primary.rateLimit.resetRevision)

        try {
            DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use {
                    it.execute("alter table channel_key_daily_usage add constraint reject_channel_quota check (tokens < 0) not valid")
                }
            }
            testApplication {
                application { app.install(this) }
                app.durableWriteOutbox.appendRequest(
                    requestLog("pending-channel-quota", System.currentTimeMillis()),
                    null,
                    null,
                    1,
                    BigDecimal("0.01"),
                    channelQuotaLease = lease,
                )
                val response = client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $clientKey")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"settlement-pending-model","messages":[]}""")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertEquals("Bearer key-b", fake.requests.single().authorization)
            }
        } finally {
            DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use {
                    it.execute("alter table channel_key_daily_usage drop constraint if exists reject_channel_quota")
                }
            }
        }
    }

    @Test
    fun `failover attributes failed attempt usage to the channel key that produced it`() = runBlocking {
        val failed = createDailyChannel(
            name = "a-usage-failover",
            rateLimit = ChannelKeyRateLimitPolicy(
                enabled = true,
                dailyTokenLimit = 5,
                dailyRequestLimit = 10,
            ),
            scenario = "responses-custom-failed-with-usage",
            protocols = listOf(GatewayProtocol.RESPONSES),
        )
        val backup = createDailyChannel(
            name = "b-usage-failover",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1000),
            scenario = "500",
            protocols = listOf(GatewayProtocol.RESPONSES),
        )
        for ((channel, rate) in listOf(failed to "10", backup to "2")) {
            app.modelPriceRepository.create(
                channelId = channel.id, upstreamModel = "m1", currency = "USD",
                inputPricePerMillion = BigDecimal(rate), outputPricePerMillion = BigDecimal(rate),
                cachedInputPricePerMillion = null,
            )
        }
        exposeAsModel("usage-failover-model", failed to "m1", backup to "m1")
        val clientKey = createClientKey()
        val failedKey = failed.keys.single()
        val backupKey = backup.keys.single()
        val period = dailyQuotaPeriod(System.currentTimeMillis(), failedKey.rateLimit.resetSchedule)

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"usage-failover-model","input":"hi","stream":true}""")
            }
            assertTrue(response.status.value >= 400, response.bodyAsText())
            awaitCondition("失败尝试的用量结算到产生它的密钥", timeoutMs = 5_000) {
                app.channelKeyDailyUsageRepository.usage(
                    failedKey.id, period, failedKey.rateLimit.resetRevision,
                ).tokens == 9L && app.channelRepository.find(failed.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
            }
            assertEquals(2, fake.requests.size)
            assertEquals(0L, app.channelKeyDailyUsageRepository.usage(
                backupKey.id, period, backupKey.rateLimit.resetRevision,
            ).tokens)
            awaitRequestLogCount(1)
            val log = app.requestLogRepository.list(1).single()
            val attempts = log.attempts.filterNot { it.skipped }
            assertEquals(2, attempts.size)
            assertEquals("0.00009000", attempts.first().billing?.costUsd)
            assertEquals(BigDecimal("0.00009000"), log.costAmount)
            val caller = app.clientKeyRepository.list().single()
            assertEquals(0, BigDecimal("0.00009000").compareTo(app.clientKeyQuotaRepository.usage(caller.id, period).dailyUsdCost))
            assertEquals(ChannelKeyState.AUTO_TEMPORARY, app.channelRepository.find(failed.id)!!.keys.single().state)
            assertEquals(ChannelKeyState.ACTIVE, app.channelRepository.find(backup.id)!!.keys.single().state)
        }
    }

    @Test
    fun `durable request payload replays multiple channel quota charges`() = runBlocking {
        val channel = app.channelRepository.create(
            name = "durable-multi-charge",
            baseUrl = "${fake.baseUrl}/ok/v1",
            keys = listOf(
                NewChannelKey(
                    name = "a",
                    credential = app.credentialCipher.encrypt("a"),
                    models = listOf("m1"),
                    rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 100),
                ),
                NewChannelKey(
                    name = "b",
                    credential = app.credentialCipher.encrypt("b"),
                    models = listOf("m1"),
                    rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 100),
                ),
            ),
            authType = "bearer",
            protocols = GatewayProtocol.default,
            enabled = true,
            modelMappings = mappingsOf("m1"),
        )
        val keyA = channel.keys.first { it.name == "a" }
        val keyB = channel.keys.first { it.name == "b" }
        val period = dailyQuotaPeriod(System.currentTimeMillis(), keyA.rateLimit.resetSchedule)
        testApplication {
            application { app.install(this) }
            val payload = app.durableWriteOutbox.requestPayload(
                requestLog("multi-charge", System.currentTimeMillis()),
                null,
                null,
                0,
                BigDecimal.ZERO,
                channelQuotaCharges = listOf(
                    ChannelQuotaCharge(
                        ChannelKeyDailyLease(channel.id, keyA.id, period, resetRevision = keyA.rateLimit.resetRevision),
                        tokens = 3,
                        cost = BigDecimal("0.01"),
                    ),
                    ChannelQuotaCharge(
                        ChannelKeyDailyLease(channel.id, keyB.id, period, resetRevision = keyB.rateLimit.resetRevision),
                        tokens = 4,
                        cost = BigDecimal("0.02"),
                    ),
                ),
            )
            assertEquals(2, payload.channelQuotaCharges.size)
            assertNull(payload.channelQuotaKeyId)
            app.appendDurableWrite(payload)
            app.replayPendingWrites()
            assertEquals(3L, app.channelKeyDailyUsageRepository.usage(keyA.id, period, keyA.rateLimit.resetRevision).tokens)
            assertEquals(4L, app.channelKeyDailyUsageRepository.usage(keyB.id, period, keyB.rateLimit.resetRevision).tokens)
        }
    }

    @Test
    fun `per-request channel price is settled even when response has no token usage`() = runBlocking {
        val channel = createDailyChannel(
            name = "per-request-usage-less",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyUsdLimit = BigDecimal("0.05")),
            scenario = "no-usage",
        )
        app.modelPriceRepository.create(
            channelId = channel.id,
            upstreamModel = "m1",
            currency = "USD",
            inputPricePerMillion = BigDecimal.ZERO,
            outputPricePerMillion = BigDecimal.ZERO,
            cachedInputPricePerMillion = null,
            pricingMode = PricingMode.PER_REQUEST,
            perRequestPrice = BigDecimal("0.05"),
        )
        exposeAsModel("per-request-usage-less-model", channel to "m1")
        val clientKey = createClientKey()
        val key = channel.keys.single()
        val period = dailyQuotaPeriod(System.currentTimeMillis(), key.rateLimit.resetSchedule)

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"per-request-usage-less-model","stream":true,"messages":[]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            awaitCondition("无 usage 的成功请求仍按次结算并停用", timeoutMs = 5_000) {
                val usage = app.channelKeyDailyUsageRepository.usage(key.id, period, key.rateLimit.resetRevision)
                usage.usdCost >= BigDecimal("0.05") &&
                    app.channelRepository.find(channel.id)?.keys?.single()?.state == ChannelKeyState.AUTO_TEMPORARY
            }
        }
    }

    @Test
    fun responsesConversionFailureDoesNotTaintSuccessfulFallbackBilling() = runBlocking {
        val policy = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1000)
        val primary = createDailyChannel("primary", rateLimit = policy, scenario = "responses-unsupported-output",
            protocols = listOf(GatewayProtocol.RESPONSES))
        val backup = createDailyChannel("backup", rateLimit = policy, protocols = listOf(GatewayProtocol.RESPONSES))
        val price = BigDecimal("0.05000000")
        for (channel in listOf(primary, backup)) {
            app.modelPriceRepository.create(
                channelId = channel.id, upstreamModel = "m1", currency = "USD",
                inputPricePerMillion = BigDecimal.ZERO, outputPricePerMillion = BigDecimal.ZERO,
                cachedInputPricePerMillion = null, pricingMode = PricingMode.PER_REQUEST, perRequestPrice = price,
            )
        }
        val model = "responses-conversion-failure-fallback"
        exposeAsModel(model, primary to "m1", backup to "m1")
        pinModelChannels(model, primary, backup)
        val clientKey = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"$model","messages":[{"role":"user","content":"hi"}],"stream":false}""")
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            awaitRequestLogCount(1)
            val log = app.requestLogRepository.list(1).single()
            val attempts = log.attempts.filterNot { it.skipped }
            assertEquals(listOf(primary.id, backup.id), attempts.map { it.channelId })
            assertEquals(listOf("protocol_conversion_unsupported", null), attempts.map { it.errorCode })
            assertEquals(listOf("0.00000000", price.toPlainString()), attempts.map { it.billing?.costUsd })
            assertNull(log.errorCode)
            assertEquals(price, log.costAmount)
            val caller = app.clientKeyRepository.list().single()
            val period = dailyQuotaPeriod(System.currentTimeMillis(), caller.quotas.resetSchedule)
            awaitCondition("调用方和备用渠道的按次费用已结算", timeoutMs = 5_000) {
                val callerCost = app.clientKeyQuotaRepository.usage(caller.id, period).dailyUsdCost
                val backupCost = app.channelKeyDailyQuotaService.currentUsage(backup.keys.single()).usdCost
                callerCost.compareTo(price) == 0 && backupCost.compareTo(price) == 0
            }
            assertEquals(0, app.channelKeyDailyQuotaService.currentUsage(primary.keys.single()).usdCost.signum())
        }
    }

    @Test
    fun localSkipAfterFailurePreservesTheActualAttemptAndInferredTotal() = runBlocking {
        val primary = createDailyChannel(
            name = "primary", scenario = "responses-failed-without-total", protocols = listOf(GatewayProtocol.RESPONSES),
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1000),
        )
        val backup = createDailyChannel(
            name = "backup", upstreamModel = "m2", protocols = listOf(GatewayProtocol.RESPONSES),
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 0),
        )
        exposeAsModel("fallback", primary to "m1", backup to "m2")
        pinModelChannel("fallback", primary)
        createPrice(primary, "m1", input = "10", output = "10")
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fallback","input":"hi","stream":true}""")
            }
            assertEquals(HttpStatusCode.TooManyRequests, response.status, response.bodyAsText())
            val log = awaitRequestLog()
            assertEquals(1, fake.requests.size)
            assertEquals(listOf(false, true), log.attempts.map { it.skipped })
            assertNull(log.attempts.first().billing?.totalTokens)
            assertEquals(9L, log.totalTokens)
            assertEquals(BigDecimal("0.00009000"), log.costAmount)
            assertEquals(primary.id, log.channelId)
            assertEquals(primary.keys.single().id, log.channelKeyId)
            assertEquals("m1", log.upstreamModel)
            assertEquals(GatewayProtocol.RESPONSES, log.upstreamProtocol)
            val report = app.requestLogRepository.report(
                UsageReportQuery(log.createdAt - 1_000, log.createdAt + 1_000),
            )
            assertEquals(primary.id, report.byChannel.single().id)
            assertEquals(9L, report.total.totalTokens)
            awaitCondition("实际调用的渠道记账") {
                app.channelKeyDailyQuotaService.currentUsage(primary.keys.single()).tokens == 9L
            }
        }
    }

    @Test
    fun lastNativeChatErrorIsPreservedAfterAKeyWasSkipped() = runBlocking {
        val exhausted = createDailyChannel("blocked", rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyRequestLimit = 0))
        val backup = createChannel("backup", "chat-error")
        pinModelChannel("m1", exhausted)
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","stream":true,"messages":[]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("upstream down"))
            val log = awaitRequestLog()
            assertEquals("chat_failed", log.errorCode)
            assertEquals(backup.id, log.channelId)
            assertEquals(listOf(true, false), log.attempts.map { it.skipped })
        }
    }

    @Test
    fun retryAccountsForMissingTotalAndIndexesOnlyEachAttemptsOutput() = runBlocking {
        val a = createDailyChannel("a-first", rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1000),
            scenario = "responses-failed-without-total", protocols = listOf(GatewayProtocol.RESPONSES))
        val b = createDailyChannel("b-backup", rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1000),
            scenario = "ok", protocols = listOf(GatewayProtocol.RESPONSES))
        exposeAsModel("mixed-usage", a to "m1", b to "m1")
        pinModelChannels("mixed-usage", a, b)
        val clientKey = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $clientKey")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"mixed-usage","input":"hi","stream":true}""")
            }
            assertEquals(200, response.status.value, response.bodyAsText())
            awaitRequestLogCount(1)
            val log = app.requestLogRepository.list(1).single()
            val attempts = log.attempts.filterNot { it.skipped }
            assertEquals(2, attempts.size)
            val period = dailyQuotaPeriod(System.currentTimeMillis(), a.keys.single().rateLimit.resetSchedule)
            val caller = app.clientKeyRepository.list().single()
            awaitCondition("调用方与各次尝试的渠道用量均已结算", timeoutMs = 5_000) {
                val charged = app.clientKeyQuotaRepository.usage(caller.id, period).dailyTokens
                val channels = listOf(a, b).map { app.channelKeyDailyQuotaService.currentUsage(it.keys.single()).tokens }
                charged == 22L && channels == listOf(9L, 13L)
            }
            val indexedOutputs = DriverManager.getConnection(databaseUrl, postgres.username, postgres.password).use { cn ->
                cn.createStatement().use { statement ->
                    statement.executeQuery("select output_tokens from request_attempts order by attempt_index").use { rs ->
                        buildList { while (rs.next()) add(rs.getLong(1)) }
                    }
                }
            }
            val outputs = attempts.map { it.billing?.outputTokens }
            assertEquals(5L, log.outputTokens)
            assertEquals(listOf(2L, 3L), outputs)
            assertEquals(outputs, indexedOutputs)
            assertEquals(22L, log.totalTokens)
            assertNull(attempts.first().billing?.totalTokens)
        }
    }

    @Test
    fun failedResponsesBodyIsNotBilledPerRequest() =
        assertResponsesBilling("turn-state-failed", false, "responses_failed", "0.00000000")

    @Test
    fun incompleteResponsesBodyDoesNotChargeOrCoolDownChannel() =
        assertResponsesBilling("turn-state-incomplete", false, "responses_incomplete", "0.00000000")

    @Test
    fun completedDoneEventIsBilledPerRequest() = assertResponsesBilling("responses-done", true, null, "0.05000000")

    @Test
    fun namedFailureFollowedByDoneIsFree() = assertResponsesBilling("named-failed", true, "responses_failed", "0.00000000")

    @Test
    fun trailingFailureBeforeAdjacentDoneIsFree() = assertResponsesBilling("trailing-failed", true, "responses_failed", "0.00000000")

    @Test
    fun namedCompletionIsBilledPerRequest() = assertResponsesBilling("named-completed", true, null, "0.05000000")

    @Test
    fun incompleteDoneEventIsNotBilledPerRequest() =
        assertResponsesBilling("responses-done-incomplete", true, "responses_incomplete", "0.00000000")

    @Test
    fun incompleteCompletedEventDoesNotChargeOrCoolDownChannel() =
        assertResponsesBilling("responses-completed-incomplete", true, "responses_incomplete", "0.00000000")

    @Test
    fun failedDoneEventStillBillsReportedTokens() =
        assertResponsesBilling("responses-done-failed", true, "responses_failed", "0.00009000", perRequest = false)

    private fun assertResponsesBilling(
        scenario: String, stream: Boolean, error: String?, expected: String, perRequest: Boolean = true,
    ) = runBlocking {
        val channel = createDailyChannel(
            name = "responses-billing",
            rateLimit = ChannelKeyRateLimitPolicy(enabled = true, dailyTokenLimit = 1000),
            scenario = scenario, protocols = listOf(GatewayProtocol.RESPONSES),
        )
        app.modelPriceRepository.create(
            channelId = channel.id, upstreamModel = "m1", currency = "USD",
            inputPricePerMillion = BigDecimal.TEN, outputPricePerMillion = BigDecimal.TEN,
            cachedInputPricePerMillion = null,
            pricingMode = if (perRequest) PricingMode.PER_REQUEST else PricingMode.TOKEN,
            perRequestPrice = if (perRequest) BigDecimal("0.05") else null,
        )
        val key = createClientKey()
        testApplication {
            application { app.install(this) }
            val response = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","input":"hi","stream":$stream}""")
            }
            val body = response.bodyAsText()
            assertEquals(200, response.status.value, body)
            val expectedBody = when (scenario) {
                "trailing-failed" -> "\nevent: response.failed\n\n"
                "named-failed" -> "event: response.failed\ndata: {\"response\":"
                "named-completed" -> "event: response.completed\ndata: {\"response\":"
                "turn-state-failed" -> "upstream echoed private input"
                "turn-state-incomplete", "responses-completed-incomplete" -> "max_output_tokens"
                else -> "response.done"
            }
            assertTrue(body.contains(expectedBody), body)
            awaitRequestLogCount(1)
            val log = app.requestLogRepository.list(1).single()
            assertEquals(error, log.errorCode)
            assertEquals(error, log.attempts.single().errorCode)
            assertEquals(BigDecimal(expected), log.costAmount)
            val limited = scenario == "turn-state-incomplete" || scenario == "responses-completed-incomplete"
            assertEquals(limited, log.attempts.single().outputLimitReached)
            val metrics = app.channelHealthRepository.report("24h", mapOf(channel.id to true), 30,
                now = System.currentTimeMillis() + 1).channels.single().metrics
            assertEquals(if (limited) 1L else 0L, metrics.excluded)
            assertEquals(if (!limited && error != null) 1L else 0L, metrics.failures)
            if (!stream) assertNull(log.upstreamErrorBody)
            if (!stream || error == null || error == "responses_incomplete") {
                assertFalse(app.candidateCooldown.isBlocked(channel.id, channel.keys.single().id, "m1"))
            }
            val caller = app.clientKeyRepository.list().single()
            val period = dailyQuotaPeriod(System.currentTimeMillis(), caller.quotas.resetSchedule)
            val expectedCost = BigDecimal(expected)
            val expectedTokens = when (scenario) {
                "named-failed", "named-completed", "trailing-failed" -> 7L
                "responses-done" -> 13L
                "responses-done-failed" -> 9L
                else -> 0L
            }
            // 零费用场景也要等回放完成，避免在结算写入之前读到默认零值。
            awaitCondition("请求的调用方和渠道配额已结算", timeoutMs = 5_000) {
                if (app.durableWriteOutbox.pendingCount() != 0) return@awaitCondition false
                val callerUsage = app.clientKeyQuotaRepository.usage(caller.id, period)
                val channelUsage = app.channelKeyDailyQuotaService.currentUsage(channel.keys.single())
                callerUsage.dailyUsdCost.compareTo(expectedCost) == 0 && callerUsage.dailyTokens == expectedTokens &&
                    channelUsage.usdCost.compareTo(expectedCost) == 0 && channelUsage.tokens == expectedTokens
            }
        }
    }

    private suspend fun createDailyChannel(
        name: String,
        upstreamModel: String = "m1",
        rateLimit: ChannelKeyRateLimitPolicy,
        scenario: String = "ok",
        protocols: List<GatewayProtocol> = GatewayProtocol.default,
    ): ChannelRecord = app.channelRepository.create(
        name = name,
        baseUrl = "${fake.baseUrl}/$scenario/v1",
        keys = listOf(
            NewChannelKey(
                name = "primary",
                credential = app.credentialCipher.encrypt("primary-secret"),
                models = listOf(upstreamModel),
                rateLimit = rateLimit,
            ),
        ),
        authType = "bearer",
        protocols = protocols,
        enabled = true,
        modelMappings = mappingsOf(upstreamModel),
    )
}
