package dev.soven.prismllm.integration

import dev.soven.prismllm.api.GatewayApplication
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.admin.domain.NewIqTestRun
import io.ktor.client.request.header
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
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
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
@Tag("shard-3")
class AdminConsoleIntegrationTest : GatewayIntegrationTestBase() {

    /** 三类上限都应在提交响应前返回明确错误，并释放在途计数。 */
    @Test
    fun nativeUpstreamLimitsRejectBodyLineAndPrefixBeforeCommit() = runBlocking {
        app.close()
        app = GatewayApplication(config().copy(upstreamBodyLimitBytes = 8, sseLineLimitBytes = 32, ssePrefixLimitBytes = 16))
        val key = createClientKey()
        val cases = listOf(
            Triple("body", false, "upstream_response_too_large"),
            Triple("line", true, "upstream_event_too_large"),
            Triple("prefix", true, "upstream_prefix_too_large"),
        )
        for ((id) in cases) {
            val channel = createChannel(id, if (id == "prefix") "oversized-prefix" else "ok")
            exposeAsModel(id, channel to "m1")
        }
        testApplication {
            application { app.install(this) }
            for ((id, stream, code) in cases) {
                val response = client.post("/v1/chat/completions") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"$id","stream":$stream,"messages":[{"role":"user","content":"hello"}]}""")
                }
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.BadGateway, response.status, body)
                assertTrue(body.contains(code), body)
                assertEquals(0, app.metrics.activeStreams.get())
            }
            assertEquals(cases.size, fake.requests.size)
        }
    }

    @Test
    fun `rejects invalid model and stream types`() = runBlocking {
        val channel = createChannel("openai", "ok")
        exposeAsModel("fast-chat", channel to "m1")
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val invalidModel = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":{},"messages":[]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, invalidModel.status)
            assertTrue(invalidModel.bodyAsText().contains("invalid_model"))

            val invalidStream = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"fast-chat","stream":"yes","messages":[]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, invalidStream.status)
            assertTrue(invalidStream.bodyAsText().contains("invalid_stream"))
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `search proxy rejects an oversized model response`() = runBlocking {
        assertOversizedSearchResponseRejected("oversized-search-response")
    }

    @Test
    fun `search proxy rejects an oversized model error response`() = runBlocking {
        assertOversizedSearchResponseRejected("oversized-search-error")
    }

    @Test
    fun `admin updates model test settings`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            val initial = client.get("/admin/api/model-test-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, initial.status)
            assertTrue(initial.bodyAsText().contains("请只回复 OK"))

            val updated = client.put("/admin/api/model-test-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"defaultPrompt":"  custom prompt  ","defaultReasoningEffort":"high"}""")
            }
            assertEquals(HttpStatusCode.OK, updated.status)
            val json = Json.parseToJsonElement(updated.bodyAsText()).jsonObject
            assertEquals("custom prompt", json["defaultPrompt"]?.jsonPrimitive?.content)
            assertTrue("defaultReasoningEffort" in json)
            assertEquals(JsonNull, json["defaultReasoningEffort"])
            assertEquals(true, json["iqTestEnabled"]?.jsonPrimitive?.boolean)
            assertEquals(true, json["fingerprintTestEnabled"]?.jsonPrimitive?.boolean)
            assertEquals(true, json["iqTestAvailable"]?.jsonPrimitive?.boolean)
            assertEquals(true, json["fingerprintTestAvailable"]?.jsonPrimitive?.boolean)
        }
    }

    @Test
    fun `admin can toggle iq and fingerprint tests off at runtime while keeping history readable`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            val disableBoth = client.put("/admin/api/model-test-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"defaultPrompt":"runtime prompt","iqTestEnabled":false,"fingerprintTestEnabled":false}""")
            }
            assertEquals(HttpStatusCode.OK, disableBoth.status, disableBoth.bodyAsText())
            val disabledJson = Json.parseToJsonElement(disableBoth.bodyAsText()).jsonObject
            assertEquals(false, disabledJson["iqTestEnabled"]?.jsonPrimitive?.boolean)
            assertEquals(false, disabledJson["fingerprintTestEnabled"]?.jsonPrimitive?.boolean)

            // 省略开关字段更新默认提示词时，已保存的启停状态保持不变
            val promptOnly = client.put("/admin/api/model-test-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"defaultPrompt":"prompt only"}""")
            }
            assertEquals(HttpStatusCode.OK, promptOnly.status)
            val promptOnlyJson = Json.parseToJsonElement(promptOnly.bodyAsText()).jsonObject
            assertEquals("prompt only", promptOnlyJson["defaultPrompt"]?.jsonPrimitive?.content)
            assertEquals(false, promptOnlyJson["iqTestEnabled"]?.jsonPrimitive?.boolean)
            assertEquals(false, promptOnlyJson["fingerprintTestEnabled"]?.jsonPrimitive?.boolean)

            for ((method, path, body) in listOf(
                Triple("GET", "/admin/api/iq-tests/benchmarks", null),
                Triple("GET", "/admin/api/iq-tests/judges", null),
                Triple("GET", "/admin/api/iq-tests/questions", null),
                Triple("GET", "/admin/api/iq-tests/targets", null),
                Triple("POST", "/admin/api/iq-tests", "{}"),
                Triple("PUT", "/admin/api/iq-tests/1/manual-verdict", "{}"),
                Triple("GET", "/admin/api/model-tests/fingerprint/info", null),
                Triple("POST", "/admin/api/model-tests/fingerprint", "{}"),
            )) {
                val res = if (method == "GET") {
                    client.get(path) { header(HttpHeaders.Cookie, sessionCookie) }
                } else if (method == "PUT") {
                    client.put(path) {
                        header(HttpHeaders.Cookie, sessionCookie)
                        header("X-CSRF-Token", csrf)
                        contentType(ContentType.Application.Json)
                        setBody(body!!)
                    }
                } else {
                    client.post(path) {
                        header(HttpHeaders.Cookie, sessionCookie)
                        header("X-CSRF-Token", csrf)
                        contentType(ContentType.Application.Json)
                        setBody(body!!)
                    }
                }
                assertEquals(HttpStatusCode.Forbidden, res.status, "$method $path -> ${res.bodyAsText()}")
                assertTrue(res.bodyAsText().contains("feature_disabled"), "$method $path -> ${res.bodyAsText()}")
            }

            // 历史列表查询在关闭期间仍可访问
            assertEquals(HttpStatusCode.OK, client.get("/admin/api/iq-tests") {
                header(HttpHeaders.Cookie, sessionCookie)
            }.status)
            assertEquals(HttpStatusCode.OK, client.get("/admin/api/model-tests/fingerprint") {
                header(HttpHeaders.Cookie, sessionCookie)
            }.status)

            val reenable = client.put("/admin/api/model-test-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"defaultPrompt":"prompt only","iqTestEnabled":true,"fingerprintTestEnabled":true}""")
            }
            assertEquals(HttpStatusCode.OK, reenable.status)
            assertEquals(HttpStatusCode.OK, client.get("/admin/api/iq-tests/benchmarks") {
                header(HttpHeaders.Cookie, sessionCookie)
            }.status)
            assertEquals(HttpStatusCode.OK, client.get("/admin/api/model-tests/fingerprint/info") {
                header(HttpHeaders.Cookie, sessionCookie)
            }.status)
        }
    }

    @Test
    fun `deploy flags disable iq judges and fingerprint detector loading without overwriting db toggles`() = runBlocking {
        app.close()
        app = GatewayApplication(config().copy(iqTestEnabled = false, fingerprintEnabled = false))
        assertNull(app.fingerprintDetector)
        assertTrue(app.iqJudgeRegistry.judges.isEmpty())

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            val loaded = client.get("/admin/api/model-test-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, loaded.status)
            val json = Json.parseToJsonElement(loaded.bodyAsText()).jsonObject
            assertEquals(false, json["iqTestEnabled"]?.jsonPrimitive?.boolean)
            assertEquals(false, json["fingerprintTestEnabled"]?.jsonPrimitive?.boolean)
            assertEquals(false, json["iqTestAvailable"]?.jsonPrimitive?.boolean)
            assertEquals(false, json["fingerprintTestAvailable"]?.jsonPrimitive?.boolean)

            val updated = client.put("/admin/api/model-test-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"defaultPrompt":"keep db toggles","iqTestEnabled":false,"fingerprintTestEnabled":false}""")
            }
            assertEquals(HttpStatusCode.OK, updated.status)
            assertEquals(1, scalarInt("select count(*) from model_test_settings where iq_test_enabled = true and fingerprint_test_enabled = true"))

            val iqForbidden = client.get("/admin/api/iq-tests/benchmarks") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.Forbidden, iqForbidden.status)
            assertTrue(iqForbidden.bodyAsText().contains("feature_disabled"))

            val fpForbidden = client.get("/admin/api/model-tests/fingerprint/info") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.Forbidden, fpForbidden.status)
            assertTrue(fpForbidden.bodyAsText().contains("feature_disabled"))
        }
    }

    @Test
    fun `admin session survives memory cache eviction across restarts and revokes on logout`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()
            val token = sessionCookie.substringAfter("gw_session=")
            assertEquals(0, scalarInt("select count(*) from admin_sessions where token_hash = ?", token))
            assertEquals(1, scalarInt("select count(*) from admin_sessions where username = ?", "admin"))

            // 模拟容器重启：内存会话缓存清空，请求仍应通过 PostgreSQL 中的哈希会话恢复
            app.sessions.evictMemoryCache()
            val me = client.get("/admin/api/me") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, me.status)
            assertTrue(me.bodyAsText().contains("admin"))

            val logout = client.post("/admin/api/logout") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
            }
            assertEquals(HttpStatusCode.NoContent, logout.status)
            assertEquals(0, scalarInt("select count(*) from admin_sessions where username = ?", "admin"))

            app.sessions.evictMemoryCache()
            val afterLogout = client.get("/admin/api/me") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.Unauthorized, afterLogout.status)
        }
    }

    @Test
    fun `admin updates upstream model sync cron and rejects invalid expressions`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            suspend fun readSettings() = client.get("/admin/api/upstream-model-sync-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
            }

            suspend fun writeSettings(expression: String) = client.put("/admin/api/upstream-model-sync-settings") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"cronExpression":"$expression"}""")
            }

            val initial = readSettings()
            assertEquals(HttpStatusCode.OK, initial.status)
            val initialJson = Json.parseToJsonElement(initial.bodyAsText()).jsonObject
            assertEquals("*/5 * * * *", initialJson["cronExpression"]?.jsonPrimitive?.content)
            assertTrue(initialJson["timeZone"]?.jsonPrimitive?.content?.isNotBlank() == true)

            for (invalid in listOf("", "* * * *", "60 * * * *", "0 0 * * 8", "0 0 31 2 *")) {
                val rejected = writeSettings(invalid)
                assertEquals(HttpStatusCode.BadRequest, rejected.status, invalid)
                assertTrue(rejected.bodyAsText().contains("invalid_model_sync_cron"), invalid)
            }

            val updated = writeSettings("0 3 * * *")
            assertEquals(HttpStatusCode.OK, updated.status)
            val updatedJson = Json.parseToJsonElement(updated.bodyAsText()).jsonObject
            assertEquals("0 3 * * *", updatedJson["cronExpression"]?.jsonPrimitive?.content)
            assertEquals("0 3 * * *", app.upstreamModelSyncSettingsRepository.load().cronExpression)
        }
    }

    @Test
    fun `admin web search settings round trip without exposing the api key`() = runBlocking {
        // 共享测试数据库：无论断言在哪一步失败，finally 都会把开关恢复为关闭。
        testApplication {
            application { app.install(this) }
            val client = jsonClient()

            val unauthorized = client.get("/admin/api/web-search-settings")
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)

            val (sessionCookie, csrf) = client.loginAdmin()
            try {
                val initial = client.get("/admin/api/web-search-settings") {
                    header(HttpHeaders.Cookie, sessionCookie)
                }
                assertEquals(HttpStatusCode.OK, initial.status)
                assertEquals(
                    "environment",
                    Json.parseToJsonElement(initial.bodyAsText()).jsonObject["source"]?.jsonPrimitive?.content,
                )

                val updated = client.put("/admin/api/web-search-settings") {
                    header(HttpHeaders.Cookie, sessionCookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"enabled":true,"provider":"tavily","apiKey":"tvly-secret","baseUrl":null,"maxResults":8,"timeoutMs":10000,"maxRounds":4,"maxPageChars":1200}""",
                    )
                }
                assertEquals(HttpStatusCode.OK, updated.status)
                val body = updated.bodyAsText()
                val json = Json.parseToJsonElement(body).jsonObject
                assertEquals(true, json["enabled"]?.jsonPrimitive?.boolean)
                assertEquals("settings", json["source"]?.jsonPrimitive?.content)
                assertEquals("settings", json["apiKeySource"]?.jsonPrimitive?.content)
                assertEquals(true, json["apiKeySet"]?.jsonPrimitive?.boolean)
                assertEquals(8, json["maxResults"]?.jsonPrimitive?.int)
                assertEquals(1200, json["maxPageChars"]?.jsonPrimitive?.int)
                assertFalse(body.contains("tvly-secret"), "BODY=[$body]")

                // 切换后端时不能沿用旧后端的密钥。
                val switched = client.put("/admin/api/web-search-settings") {
                    header(HttpHeaders.Cookie, sessionCookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"enabled":true,"provider":"brave","baseUrl":null,"maxResults":6,"timeoutMs":15000,"maxRounds":6,"maxPageChars":1500}""",
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, switched.status)

                // 地址长度在保存前校验，避免数据库列宽错误变成 500。
                val tooLong = client.put("/admin/api/web-search-settings") {
                    header(HttpHeaders.Cookie, sessionCookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"enabled":true,"provider":"tavily","apiKey":"tvly-secret","baseUrl":"https://example.com/${"a".repeat(500)}","maxResults":6,"timeoutMs":15000,"maxRounds":6,"maxPageChars":1500}""",
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, tooLong.status)
            } finally {
                // 共享测试数据库：即使断言失败也把开关恢复为关闭，避免影响其它用例。
                val disabled = client.put("/admin/api/web-search-settings") {
                    header(HttpHeaders.Cookie, sessionCookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"enabled":false,"provider":"tavily","baseUrl":null,"maxResults":6,"timeoutMs":15000,"maxRounds":6,"maxPageChars":1500}""",
                    )
                }
                assertEquals(HttpStatusCode.OK, disabled.status)
            }
        }
    }

    @Test
    fun `admin runs candy iq test and reads history`() = runBlocking {
        val channel = createChannel("iq-test", "iq-json")
        val candyResponse =
            """{"answer":21,"reason":"先取完圆形苹果 7 颗、圆形桃子 9 颗、圆形西瓜 8 颗和五角星形西瓜 4 颗，再取一颗。"}"""

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            val definitions = client.get("/admin/api/iq-tests/benchmarks") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, definitions.status)
            assertEquals(2, Json.parseToJsonElement(definitions.bodyAsText()).jsonArray.size)
            // 超时口径由服务端下发，管理台不再写死 180/120 秒。
            val pelicanDefinition = Json.parseToJsonElement(definitions.bodyAsText()).jsonArray
                .map { it.jsonObject }
                .first { it["id"]?.jsonPrimitive?.content == "pelican" }
            assertEquals(180_000L, pelicanDefinition["defaultTimeoutMs"]?.jsonPrimitive?.long)
            // 测试配置未设置 IQ_TEST_TIMEOUT_MS，题目默认值即生效值。
            assertEquals(180_000L, pelicanDefinition["effectiveTimeoutMs"]?.jsonPrimitive?.long)
            assertEquals(600_000L, pelicanDefinition["maxTimeoutMs"]?.jsonPrimitive?.long)

            val judges = client.get("/admin/api/iq-tests/judges") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, judges.status)
            val judgesBody = Json.parseToJsonElement(judges.bodyAsText()).jsonObject
            val judgeIds = judgesBody["judges"]?.jsonArray?.map { it.jsonObject["id"]?.jsonPrimitive?.content }
            assertTrue(judgeIds?.contains("local") == true, judges.bodyAsText())
            assertTrue(judgeIds?.contains("manxue") == true, judges.bodyAsText())
            assertEquals("local", judgesBody["defaultJudgeId"]?.jsonPrimitive?.content)

            val targets = client.get("/admin/api/iq-tests/targets") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, targets.status)
            assertTrue(targets.bodyAsText().contains(channel.id), targets.bodyAsText())

            val run = client.runIqTestJob(
                sessionCookie,
                csrf,
                """{"channelId":"${channel.id}","model":"gpt-4o-mini","benchmark":"candy","judgeId":"local"}""",
            )
            assertEquals(HttpStatusCode.OK, run.status)
            val body = Json.parseToJsonElement(run.bodyAsText()).jsonObject
            assertEquals("candy", body["benchmark"]?.jsonPrimitive?.content)
            assertEquals("passed", body["verdict"]?.jsonPrimitive?.content)
            assertEquals(candyResponse, body["responseText"]?.jsonPrimitive?.content)
            assertEquals("21", body["expectedAnswer"]?.jsonPrimitive?.content)
            assertEquals("21", body["matchedAnswer"]?.jsonPrimitive?.content)
            assertEquals(2, body["checks"]?.jsonArray?.size)
            assertEquals("json", body["checks"]!!.jsonArray.first().jsonObject["id"]?.jsonPrimitive?.content)
            assertTrue(body["checks"]!!.jsonArray.all { it.jsonObject["passed"]?.jsonPrimitive?.boolean == true })
            val judgeResult = body["judgeResult"]
            assertTrue(judgeResult == null || judgeResult is JsonNull, run.bodyAsText())
            val html = body["html"]
            assertTrue(html == null || html is JsonNull, run.bodyAsText())
            assertTrue(body["prompt"]?.jsonPrimitive?.content?.contains("糖果") == true)
            val id = body["id"]?.jsonPrimitive?.content

            val history = client.get("/admin/api/iq-tests") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, history.status)
            val items = Json.parseToJsonElement(history.bodyAsText()).jsonArray
            assertEquals(1, items.size)
            assertEquals(id, items[0].jsonObject["id"]?.jsonPrimitive?.content)
            val historyPrompt = items[0].jsonObject["prompt"]
            assertTrue(historyPrompt == null || historyPrompt is JsonNull)

            val detail = client.get("/admin/api/iq-tests/$id") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, detail.status)
            val detailBody = Json.parseToJsonElement(detail.bodyAsText()).jsonObject
            assertEquals(candyResponse, detailBody["responseText"]?.jsonPrimitive?.content)
            assertEquals(2, detailBody["checks"]?.jsonArray?.size)
        }
    }

    @Test
    fun `admin can override iq test timeout per run and invalid values are rejected`() = runBlocking {
        val channel = createChannel("iq-test-timeout", "iq-json")
        val candyResponse =
            """{"answer":21,"reason":"先取完圆形苹果 7 颗、圆形桃子 9 颗、圆形西瓜 8 颗和五角星形西瓜 4 颗，再取一颗。"}"""

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            suspend fun runWithTimeout(payload: String) = client.post("/admin/api/iq-tests") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }

            // 单次覆盖放宽到 5 分钟：请求正常完成，题目默认值不受影响。
            val accepted = client.runIqTestJob(
                sessionCookie,
                csrf,
                """{"channelId":"${channel.id}","model":"gpt-4o-mini","benchmark":"candy","timeoutMs":300000}""",
            )
            assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
            assertEquals("passed", Json.parseToJsonElement(accepted.bodyAsText()).jsonObject["verdict"]?.jsonPrimitive?.content)
            assertEquals(candyResponse, Json.parseToJsonElement(accepted.bodyAsText()).jsonObject["responseText"]?.jsonPrimitive?.content)

            // 非正值和超过上限的值都直接拒绝，不能悄悄退化成立即超时。
            for (invalid in listOf(0, -1, 600_001)) {
                val rejected = runWithTimeout(
                    """{"channelId":"${channel.id}","model":"gpt-4o-mini","benchmark":"candy","timeoutMs":$invalid}""",
                )
                assertEquals(HttpStatusCode.BadRequest, rejected.status, "timeoutMs=$invalid: ${rejected.bodyAsText()}")
                assertTrue(rejected.bodyAsText().contains("invalid_iq_test_timeout"), rejected.bodyAsText())
            }
        }
    }

    @Test
    fun `admin keeps legacy candy html verdict in history detail`() = runBlocking {
        val channel = createChannel("iq-test-legacy", "ok")

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, _) = client.loginAdmin()
            val record = app.iqTestRunRepository.insert(
                NewIqTestRun(
                    benchmark = "candy",
                    channelId = channel.id,
                    channelName = channel.name,
                    channelKeyId = null,
                    channelKeyName = null,
                    model = "gpt-4o-mini",
                    upstreamModel = "gpt-4o-mini",
                    protocol = GatewayProtocol.CHAT_COMPLETIONS.value,
                    success = true,
                    statusCode = 200,
                    latencyMs = 10,
                    verdict = "passed",
                    prompt = "legacy prompt",
                    responseText = "<html><body><p>答案是 21 颗。</p></body></html>",
                    expectedAnswer = 21,
                    matchedAnswer = 21,
                    errorMessage = null,
                    usage = null,
                    upstreamReportedModel = "gpt-4o-mini",
                    judgeId = "local",
                    judgeLabel = "本地结构 + 人工",
                    judgeVerdict = "passed",
                    judgeResultLabel = "通过",
                    judgeReason = "旧版判分",
                    judgeScore = null,
                    judgeDetails = null,
                    judgeCheckedAt = 0L,
                ),
            )

            val detail = client.get("/admin/api/iq-tests/${record.id}") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, detail.status)
            val body = Json.parseToJsonElement(detail.bodyAsText()).jsonObject
            assertEquals("passed", body["verdict"]?.jsonPrimitive?.content)
            assertNotNull(body["html"]?.jsonPrimitive?.content, detail.bodyAsText())
            val checks = body["checks"]!!.jsonArray
            assertEquals(1, checks.size)
            assertTrue(
                checks.single().jsonObject["label"]!!.jsonPrimitive.content.contains("最终答案包含 21"),
                detail.bodyAsText(),
            )
        }
    }

    @Test
    fun `admin failed iq test omits fabricated judge result`() = runBlocking {
        val channel = createChannel("iq-fail", "500")

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            val response = client.runIqTestJob(
                sessionCookie,
                csrf,
                """{"channelId":"${channel.id}","model":"gpt-4o-mini","benchmark":"candy","judgeId":"local"}""",
            )
            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("failed", body["verdict"]?.jsonPrimitive?.content)
            val judgeResult = body["judgeResult"]
            assertTrue(judgeResult == null || judgeResult is JsonNull, response.bodyAsText())
        }
    }

    @Test
    fun `admin classifies pelican html with manxue`() = runBlocking {
        val channel = createChannelWithBaseUrl("iq-html", "${fake.baseUrl}/iq-html/v1")

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            suspend fun run(benchmark: String): kotlinx.serialization.json.JsonObject {
                val response = client.runIqTestJob(
                    sessionCookie,
                    csrf,
                    """{"channelId":"${channel.id}","model":"gpt-4o-mini","benchmark":"$benchmark","judgeId":"manxue"}""",
                )
                assertEquals(HttpStatusCode.OK, response.status)
                return Json.parseToJsonElement(response.bodyAsText()).jsonObject
            }

            val pelican = run("pelican")
            assertEquals("passed", pelican["verdict"]?.jsonPrimitive?.content)
            assertEquals("manxue", pelican["judgeResult"]?.jsonObject?.get("judgeId")?.jsonPrimitive?.content)
            assertEquals("passed", pelican["judgeResult"]?.jsonObject?.get("verdict")?.jsonPrimitive?.content)
            assertEquals(1, fake.manxueRequests.size)
            assertTrue(fake.manxueRequests.single().body.contains("<svg"))
        }
    }

    @Test
    fun `iq test job status requires admin and reports unknown jobs`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, _) = client.loginAdmin()

            val unauthenticated = client.get("/admin/api/iq-tests/jobs/unknown")
            assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)

            val missing = client.get("/admin/api/iq-tests/jobs/unknown") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.NotFound, missing.status)
            assertTrue(missing.bodyAsText().contains("iq_test_job_not_found"), missing.bodyAsText())
        }
    }

    @Test
    fun `admin rejects unknown iq judge`() = runBlocking {
        val channel = createChannel("iq-test", "ok")

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()
            val response = client.post("/admin/api/iq-tests") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"channelId":"${channel.id}","model":"gpt-4o-mini","benchmark":"pelican","judgeId":"missing"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("iq_judge_not_found"), response.bodyAsText())
        }
    }

    @Test
    fun `admin rejects oversized iq prompt`() = runBlocking {
        val channel = createChannel("iq-test", "ok")

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()
            val response = client.post("/admin/api/iq-tests") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"channelId":"${channel.id}","model":"gpt-4o-mini","benchmark":"pelican","prompt":"${"a".repeat(20_001)}"}""",
                )
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("提示词长度"), response.bodyAsText())
        }
    }

    @Test
    fun `model test returns upstream failure details`() = runBlocking {
        val channel = createChannel("model-test-fail", "500")

        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()
            val response = client.post("/admin/api/channels/${channel.id}/model-test") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-4o-mini","protocol":"chat_completions","prompt":"hi"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(false, json["success"]?.jsonPrimitive?.content?.toBoolean())
            assertEquals("500", json["statusCode"]?.jsonPrimitive?.content)
            assertEquals("upstream down", json["errorMessage"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `admin can update and clear avatar`() = runBlocking {
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()
            val avatar = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

            val updated = client.put("/admin/api/account/avatar") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"avatarDataUrl":"$avatar"}""")
            }
            assertEquals(HttpStatusCode.OK, updated.status)
            assertTrue(updated.bodyAsText().contains(avatar))

            val me = client.get("/admin/api/me") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, me.status)
            assertEquals(
                avatar,
                Json.parseToJsonElement(me.bodyAsText()).jsonObject["avatarDataUrl"]?.jsonPrimitive?.content,
            )

            val invalid = client.put("/admin/api/account/avatar") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"avatarDataUrl":"data:image/svg+xml;base64,PHN2Zz48L3N2Zz4="}""")
            }
            assertEquals(HttpStatusCode.BadRequest, invalid.status)
            assertTrue(invalid.bodyAsText().contains("invalid_avatar"))

            val cleared = client.put("/admin/api/account/avatar") {
                header(HttpHeaders.Cookie, sessionCookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"avatarDataUrl":null}""")
            }
            assertEquals(HttpStatusCode.OK, cleared.status)
            assertTrue(!cleared.bodyAsText().contains("avatarDataUrl"))
        }
    }

    @Test
    fun `admin password change revokes sessions and uses new password`() = runBlocking {
        // 共享测试数据库：无论断言在哪一步失败，finally 都会把密码还原。
        val initialPassword = initialAdminPassword
        val rotatedPassword = "new-password-123"
        testApplication {
            application { app.install(this) }
            val client = jsonClient()
            val (sessionCookie, csrf) = client.loginAdmin()

            suspend fun restoreAdminPassword() {
                // 修改成功后当前会话会被吊销，必须用新密码重新登录再改回初始密码；
                // 如果修改本身没有生效，则确认初始密码仍然可用即可。
                val rotatedLogin = client.post("/admin/api/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"admin","password":"$rotatedPassword"}""")
                }
                if (rotatedLogin.status == HttpStatusCode.OK) {
                    val (newSession, newCsrf) = client.loginAdmin(password = rotatedPassword)
                    val restored = client.put("/admin/api/account/password") {
                        header(HttpHeaders.Cookie, newSession)
                        header("X-CSRF-Token", newCsrf)
                        contentType(ContentType.Application.Json)
                        setBody("""{"currentPassword":"$rotatedPassword","newPassword":"$initialPassword"}""")
                    }
                    assertEquals(HttpStatusCode.NoContent, restored.status, "还原管理员密码失败")
                    return
                }
                val initialLogin = client.post("/admin/api/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"admin","password":"$initialPassword"}""")
                }
                assertEquals(HttpStatusCode.OK, initialLogin.status, "管理员密码既不是新密码也不是初始密码")
            }

            try {
                val wrongCurrent = client.put("/admin/api/account/password") {
                    header(HttpHeaders.Cookie, sessionCookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"wrong-password","newPassword":"$rotatedPassword"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, wrongCurrent.status)
                assertTrue(wrongCurrent.bodyAsText().contains("invalid_current_password"))

                val changed = client.put("/admin/api/account/password") {
                    header(HttpHeaders.Cookie, sessionCookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$initialPassword","newPassword":"$rotatedPassword"}""")
                }
                assertEquals(HttpStatusCode.NoContent, changed.status)

                val oldSession = client.get("/admin/api/me") {
                    header(HttpHeaders.Cookie, sessionCookie)
                }
                assertEquals(HttpStatusCode.Unauthorized, oldSession.status)

                val oldPassword = client.post("/admin/api/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"admin","password":"$initialPassword"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, oldPassword.status)

                val newPassword = client.post("/admin/api/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"admin","password":"$rotatedPassword"}""")
                }
                assertEquals(HttpStatusCode.OK, newPassword.status)
            } finally {
                // 共享测试数据库：无论断言是否失败都还原密码，避免影响同类中的后续用例。
                restoreAdminPassword()
            }
        }
    }
}
