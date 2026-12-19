package dev.soven.prismllm.integration

import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.shared.domain.GatewayProtocol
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
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 数据面转发按实际出站协议选择基础地址的回归测试。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
@Tag("shard-2")
@Tag("channel")
@Tag("protocol")
class ProtocolBaseUrlForwardingIntegrationTest : GatewayIntegrationTestBase() {

    @Test
    fun `native forwarding uses each protocol base URL override`() = runBlocking {
        createChannelWithBaseUrl(
            name = "protocol-base-url-native",
            baseUrl = "${fake.baseUrl}/legacy/v1",
            protocols = listOf(
                GatewayProtocol.CHAT_COMPLETIONS,
                GatewayProtocol.RESPONSES,
                GatewayProtocol.MESSAGES,
                GatewayProtocol.GEMINI,
            ),
            modelMappings = mappingsOf("m1"),
            protocolBaseUrls = mapOf(
                GatewayProtocol.CHAT_COMPLETIONS.value to "${fake.baseUrl}/chat/v1",
                GatewayProtocol.RESPONSES.value to "${fake.baseUrl}/responses/v1",
                GatewayProtocol.MESSAGES.value to "${fake.baseUrl}/messages/v1",
                GatewayProtocol.GEMINI.value to "${fake.baseUrl}/gemini/v1beta",
            ),
        )
        val key = createClientKey()

        testApplication {
            application { app.install(this) }

            val chat = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, chat.status, chat.bodyAsText())
            assertEquals("/chat/v1/chat/completions", fake.requests.last().path)

            val responses = client.post("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","stream":false,"input":"hi"}""")
            }
            assertEquals(HttpStatusCode.OK, responses.status, responses.bodyAsText())
            assertEquals("/responses/v1/responses", fake.requests.last().path)

            val messages = client.post("/v1/messages") {
                header("x-api-key", key)
                contentType(ContentType.Application.Json)
                setBody("""{"model":"m1","max_tokens":16,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, messages.status, messages.bodyAsText())
            assertEquals("/messages/v1/messages", fake.requests.last().path)

            val gemini = client.post("/v1beta/models/m1:generateContent") {
                header("x-goog-api-key", key)
                contentType(ContentType.Application.Json)
                setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
            }
            assertEquals(HttpStatusCode.OK, gemini.status, gemini.bodyAsText())
            assertEquals("/gemini/v1beta/models/m1:generateContent", fake.requests.last().path)

            assertEquals(4, fake.requests.size)
            assertTrue(fake.requests.none { it.path?.contains("/legacy/") == true })
        }
    }

    @Test
    fun `Gemini forwarding uses Gemini base URL override for streaming and non streaming`() = runBlocking {
        createChannelWithBaseUrl(
            name = "gemini-protocol-base-url",
            baseUrl = "${fake.baseUrl}/gemini-beta-only/v1",
            protocols = listOf(GatewayProtocol.GEMINI),
            modelMappings = mappingsOf("gemini-4-neon"),
            protocolBaseUrls = mapOf(
                GatewayProtocol.GEMINI.value to "${fake.baseUrl}/gemini-beta-only/v1beta",
            ),
        )
        val key = createClientKey()

        testApplication {
            application { app.install(this) }

            val nonStream = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gemini-4-neon","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, nonStream.status, nonStream.bodyAsText())
            assertEquals(
                "/gemini-beta-only/v1beta/models/gemini-4-neon:generateContent",
                fake.requests.last().path,
            )
            val firstLog = awaitRequestLog()
            assertEquals(GatewayProtocol.CHAT_COMPLETIONS, firstLog.protocol)
            assertEquals(GatewayProtocol.GEMINI, firstLog.upstreamProtocol)

            val streaming = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gemini-4-neon","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            }
            val streamBody = streaming.bodyAsText()
            assertEquals(HttpStatusCode.OK, streaming.status, streamBody)
            val last = fake.requests.last()
            assertEquals("/gemini-beta-only/v1beta/models/gemini-4-neon:streamGenerateContent", last.path)
            assertTrue(last.uri.orEmpty().contains("alt=sse"), "URI=${last.uri}")
            assertTrue(streamBody.contains("Hello!"), "BODY=$streamBody")
            val secondLog = awaitRequestLog()
            assertEquals(GatewayProtocol.GEMINI, secondLog.upstreamProtocol)
            assertEquals(2, fake.requests.size)
        }
    }

    @Test
    fun `cross protocol conversion uses upstream protocol base URL override`() = runBlocking {
        createChannelWithBaseUrl(
            name = "gemini-to-chat-base-url",
            baseUrl = "${fake.baseUrl}/legacy/v1",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            modelMappings = mappingsOf("gpt-4o-mini"),
            protocolBaseUrls = mapOf(
                GatewayProtocol.CHAT_COMPLETIONS.value to "${fake.baseUrl}/chat/v1",
                GatewayProtocol.GEMINI.value to "${fake.baseUrl}/gemini/v1beta",
            ),
        )
        val key = createClientKey()

        testApplication {
            application { app.install(this) }
            val response = client.post("/v1beta/models/gpt-4o-mini:generateContent") {
                header("x-goog-api-key", key)
                contentType(ContentType.Application.Json)
                setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals("/chat/v1/chat/completions", fake.requests.single().path)
            val log = awaitRequestLog()
            assertEquals(GatewayProtocol.GEMINI, log.protocol)
            assertEquals(GatewayProtocol.CHAT_COMPLETIONS, log.upstreamProtocol)
        }
    }

    @Test
    fun `legacy channels without protocol base URLs still forward to channel base URL`() = runBlocking {
        val chatChannel = createChannelWithBaseUrl(
            name = "legacy-chat-base-url",
            baseUrl = "${fake.baseUrl}/legacy/v1",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            modelMappings = mappingsOf("gpt-4o-mini"),
        )
        val geminiChannel = createChannelWithBaseUrl(
            name = "legacy-gemini-base-url",
            baseUrl = "${fake.baseUrl}/legacy-gemini/v1beta",
            protocols = listOf(GatewayProtocol.GEMINI),
            modelMappings = mappingsOf("gemini-2.5-pro"),
        )
        assertTrue(chatChannel.protocolBaseUrls.isEmpty())
        assertTrue(geminiChannel.protocolBaseUrls.isEmpty())
        val key = createClientKey()

        testApplication {
            application { app.install(this) }

            val chat = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-4o-mini","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, chat.status, chat.bodyAsText())
            assertEquals("/legacy/v1/chat/completions", fake.requests.last().path)

            val gemini = client.post("/v1beta/models/gemini-2.5-pro:generateContent") {
                header("x-goog-api-key", key)
                contentType(ContentType.Application.Json)
                setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
            }
            assertEquals(HttpStatusCode.OK, gemini.status, gemini.bodyAsText())
            assertEquals(
                "/legacy-gemini/v1beta/models/gemini-2.5-pro:generateContent",
                fake.requests.last().path,
            )
        }
    }

    @Test
    fun `model protocol override forces Gemini conversion and v1beta base URL on mixed protocol channel`() = runBlocking {
        createChannelWithBaseUrl(
            name = "mixed-model-protocol-override",
            baseUrl = "${fake.baseUrl}/mixed/v1",
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.GEMINI),
            modelMappings = listOf(
                ChannelModelRecord("gemini-4-neon", protocols = listOf(GatewayProtocol.GEMINI)),
                ChannelModelRecord("gpt-5", protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS)),
                ChannelModelRecord("shared-model"),
            ),
            protocolBaseUrls = mapOf(
                GatewayProtocol.GEMINI.value to "${fake.baseUrl}/mixed/v1beta",
            ),
        )
        val key = createClientKey()

        testApplication {
            application { app.install(this) }

            val geminiViaChat = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gemini-4-neon","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, geminiViaChat.status, geminiViaChat.bodyAsText())
            assertEquals("/mixed/v1beta/models/gemini-4-neon:generateContent", fake.requests.last().path)
            val geminiLog = awaitRequestLog()
            assertEquals(GatewayProtocol.CHAT_COMPLETIONS, geminiLog.protocol)
            assertEquals(GatewayProtocol.GEMINI, geminiLog.upstreamProtocol)

            val geminiViaChatStream = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gemini-4-neon","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, geminiViaChatStream.status, geminiViaChatStream.bodyAsText())
            assertEquals("/mixed/v1beta/models/gemini-4-neon:streamGenerateContent", fake.requests.last().path)

            val gptViaChat = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-5","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, gptViaChat.status, gptViaChat.bodyAsText())
            assertEquals("/mixed/v1/chat/completions", fake.requests.last().path)

            val sharedViaChat = client.post("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"shared-model","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(HttpStatusCode.OK, sharedViaChat.status, sharedViaChat.bodyAsText())
            assertEquals("/mixed/v1/chat/completions", fake.requests.last().path)

            val geminiModelsResp = client.get("/v1beta/models") {
                header("x-goog-api-key", key)
            }
            assertEquals(HttpStatusCode.OK, geminiModelsResp.status)
            val geminiModelsBody = geminiModelsResp.bodyAsText()
            assertTrue(geminiModelsBody.contains("models/gemini-4-neon"), geminiModelsBody)
            assertTrue(geminiModelsBody.contains("models/shared-model"), geminiModelsBody)
            assertTrue(!geminiModelsBody.contains("models/gpt-5"), geminiModelsBody)
        }
    }
}
