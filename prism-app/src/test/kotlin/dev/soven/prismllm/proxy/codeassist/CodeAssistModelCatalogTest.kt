package dev.soven.prismllm.proxy.codeassist

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/** fetchAvailableModels 的解析与过滤：禁用、内部与隐藏模型都不进目录。 */
@Tag("unit")
class CodeAssistModelCatalogTest {
    private val catalog = CodeAssistModelCatalog(HttpClient())

    @Test
    fun parsesChatModelsAndSkipsDisabledInternalAndHidden() {
        val body = """
            {"models":{
              "gemini-3.7-flash-high":{"displayName":"Gemini 3.7 Flash (High)","maxTokens":128000,"maxOutputTokens":8192,"supportsImages":true},
              "gemini-3.7-flash-low":{"displayName":"Gemini 3.7 Flash (Low)"},
              "gemini-4-argon-disabled":{"displayName":"Gemini 4 Argon","disabled":true},
              "chat_20706":{"displayName":"internal"},
              "tab_flash_lite_preview":{"displayName":"tab"},
              "gemini-2.5-pro":{"displayName":"Gemini 2.5 Pro"}
            }}
        """.trimIndent()

        val models = catalog.parseModels(body)

        assertEquals(listOf("gemini-3.7-flash-high", "gemini-3.7-flash-low"), models.map { it.id })
        assertEquals("Gemini 3.7 Flash (High)", models.first().name)
        assertEquals(128000L, models.first().context)
        assertEquals(true, models.first().imageInput)
    }

    @Test
    fun returnsEmptyForMalformedBodies() {
        assertEquals(emptyList(), catalog.parseModels("not json"))
        assertEquals(emptyList(), catalog.parseModels("{}"))
    }

    @Test
    fun `strict fetch publishes snapshot only after remember and failure keeps the previous one`() = runBlocking {
        var body = """{"models":{"gemini-3.7-flash-high":{"displayName":"H"},"gemini-3.7-flash-low":{"displayName":"L"}}}"""
        var status = HttpStatusCode.OK
        val catalog = CodeAssistModelCatalog(
            HttpClient(MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) }),
        )
        catalog.fetchFor("token", "project", emptyList())
        assertEquals(
            listOf("gemini-3.7-flash-high", "gemini-3.7-flash-low"),
            catalog.snapshot("project").map { it.id },
        )

        // 严格拉取只返回目录，不发布快照：来源校验失败时数据面必须保留旧目录。
        body = """{"models":{"gemini-3.7-flash-low":{"displayName":"L"}}}"""
        val strict = catalog.fetchFor("token", "project", emptyList(), useCache = false)
        assertEquals(listOf("gemini-3.7-flash-low"), strict.models.map { it.id })
        assertEquals(
            listOf("gemini-3.7-flash-high", "gemini-3.7-flash-low"),
            catalog.snapshot("project").map { it.id },
            "严格拉取本身不应发布快照",
        )

        // 账号目录保存成功后再发布，变体选择立即使用新目录。
        catalog.remember("project", strict.tier, strict.raw)
        assertEquals(listOf("gemini-3.7-flash-low"), catalog.snapshot("project").map { it.id })
        assertEquals("gemini-3.7-flash-low", catalog.sentId("project", "gemini-3.7-flash", "high"))

        // 再次严格拉取失败时保留已发布快照。
        status = HttpStatusCode.InternalServerError
        catalog.fetchFor("token", "project", emptyList(), useCache = false)
        assertEquals(
            listOf("gemini-3.7-flash-low"),
            catalog.snapshot("project").map { it.id },
            "严格拉取失败时应保留旧快照",
        )
    }
}
