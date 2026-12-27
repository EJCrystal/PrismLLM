package dev.soven.prismllm.proxy

import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Tag
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class RequestPassthroughTest {
    @Test
    fun forwardsRepeatedBusinessFieldsAndFiltersConnectionTokensAndCredentials() {
        val request = HttpRequestBuilder()
        request.applyUpstreamCredential("channel", "bearer")
        request.url.parameters.append("alt", "sse")
        val incoming = Headers.build {
            append("Connection", "keep-alive, Thread-Id")
            append("Connection", "X-CODEX-Turn-State")
            append("thread-id", "local")
            append("x-codex-turn-state", "local")
            append("Host", "client.invalid")
            append("Content-Length", "10")
            append("Transfer-Encoding", "chunked")
            append("Proxy-Authorization", "proxy")
            append("Authorization", "Bearer client")
            append("X-API-KEY", "client")
            append("X-Goog-Api-Key", "client")
            append("CoOkie", "client")
            append("X-Prism-Internal", "local")
            append("X-Forwarded-Host", "client.invalid")
            append("OpenAI-Beta", "one")
            append("OpenAI-Beta", "two")
        }
        val params = "KEY=client&access_token=client&%61lt=json&feature=a&feature=b"
        preparePassthroughFields(incoming, params, "https://example.org/?alt=sse", GatewayProtocol.RESPONSES).applyTo(request)
        assertEquals(listOf("Bearer channel"), request.headers.getAll("authorization"))
        assertEquals(listOf("one", "two"), request.headers.getAll("openai-beta"))
        assertEquals("application/json", request.headers[HttpHeaders.ContentType])
        assertEquals(3, request.headers.names().size)
        assertEquals("alt=sse&feature=a&feature=b", request.url.build().encodedQuery)
    }

    @Test
    fun onlyNamedBusinessHeadersForTheSelectedProtocolAreCopied() {
        val common = setOf("accept", "user-agent", "x-client-request-id", "idempotency-key")
        val openAi = common + setOf("session-id", "session_id", "thread-id", "openai-beta")
        val allowed = mapOf(
            GatewayProtocol.CHAT_COMPLETIONS to openAi,
            GatewayProtocol.RESPONSES to openAi + setOf(
                "originator", "version", "x-codex-beta-features", "x-codex-window-id", "x-codex-turn-metadata",
                "x-codex-turn-state", "x-codex-exclude", "x-codex-exclude-stream-fields",
            ),
            GatewayProtocol.MESSAGES to common + setOf("anthropic-version", "anthropic-beta"),
            GatewayProtocol.GEMINI to common + "x-goog-api-client",
        )
        val incoming = Headers.build {
            allowed.values.flatten().toSet().forEach { append(it.uppercase(), "business") }
            for (name in listOf(
                "X-Client-Secret", "X-Api-Secret", "X-Api-Token", "X-Auth-Token", "X-Amz-Security-Token",
                "Cf-Access-Jwt-Assertion", "X-Envoy-External-Address", "X-Real-IP", "Forwarded", "Origin", "Referer",
                "Baggage", "Tracestate", "Traceparent", "X-Codex-Private", "X-Client-Request-Id-Secret",
                "X-Google-Api-Key", "X-Goog-AuthUser", "X-Reasoning-Included", "X-Unknown", "Set-Cookie",
            )) append(name, "private")
        }
        for ((protocol, names) in allowed) {
            val request = HttpRequestBuilder()
            preparePassthroughFields(incoming, "", "", protocol).applyTo(request)
            assertEquals(names + "content-type", request.headers.names().map { it.lowercase() }.toSet(), protocol.value)
        }
    }

    @Test
    fun additionalHeadersAreExplicitAndCanNeverOverrideProtectedOrHopByHopHeaders() {
        val protected = listOf(
            "Host", "Content-Length", "Content-Type", "Content-Encoding", "Transfer-Encoding", "Accept-Encoding",
            "Connection", "Keep-Alive", "TE", "Trailer", "Upgrade", "Expect", "Proxy-Connection", "Proxy-Authorization",
            "Cookie", "Set-Cookie", "Authorization", "X-Api-Key", "X-Goog-Api-Key", "X-Api-Token", "X_Client_Secret",
            "X-Auth-Token", "X-Amz-Security-Token", "CF-Access-JWT-Assertion", "X-Envoy-External-Address", "X-Real-IP",
            "Forwarded", "X-Forwarded-For", "Origin", "Referer", "Baggage", "Tracestate", "Traceparent", "X-Request-Id",
            "X-Prism-Internal", "X-CSRF-Token", "X-Goog-AuthUser", "X-Codex-Private", "X-Client-Request-Id-Secret",
            "X-AccessToken", "X-ClientSecret", "X-SSL-Client-DN", "X-ApiKey", "X-SessionId",
        )
        for (name in protected + listOf("", "*", "X-Codex-*", "X Y", "Bad:Name", "X\nValue", "a".repeat(129))) {
            val error = assertFailsWith<GatewayError>(name) { normalizePassthroughHeaders(listOf(name)) }
            assertEquals("invalid_passthrough_headers", error.code)
        }
        assertFailsWith<GatewayError> { normalizePassthroughHeaders(List(65) { "x-name-$it" }) }
        val extras = normalizePassthroughHeaders(listOf(" X-Feature ", "x-feature", "X-Local", "X-Codex-Experiment"))
        assertEquals(listOf("x-feature", "x-local", "x-codex-experiment"), extras)
        val incoming = Headers.build {
            for (name in protected - setOf("Content-Type", "Connection")) append(name, "private")
            append("Connection", "keep-alive, X-LOCAL")
            append("X-Local", "private")
            append("X-FEATURE", "one")
            append("x-feature", "two")
            append("X-Codex-Experiment", "beta")
            append("X-Codex-Experiment-More", "private")
        }
        val request = HttpRequestBuilder()
        // 即使存量配置绕过管理 API 校验也不能恢复敏感头。
        preparePassthroughFields(incoming, "", "", GatewayProtocol.RESPONSES, extras + protected).applyTo(request)
        assertEquals(listOf("one", "two"), request.headers.getAll("x-feature"))
        assertEquals("beta", request.headers["x-codex-experiment"])
        assertNull(request.headers["x-local"])
        assertEquals(3, request.headers.names().size)
    }

    @Test
    fun filtersOnlyReservedQueryNamesAndRejectsInvalidRequestTargets() {
        fun query(raw: String): String {
            val request = HttpRequestBuilder()
            preparePassthroughFields(Headers.Empty, raw, "", GatewayProtocol.CHAT_COMPLETIONS).applyTo(request)
            return request.url.build().encodedQuery
        }
        val privateNames = listOf(
            "k%65Y", "%61pi_key", "APIKEY", "api-key", "Token", "ACCESS_TOKEN", "auth", "Authorization", "signature",
            "x-api-key", "X-Api-Key", "x%2Dapi-k%65y", "x-goog-api-key", "X-Goog-API-KEY", "%78-goog-api%2dkey",
        )
        val removed = privateNames.joinToString("&") { "$it=local" }
        assertEquals("", query(removed))
        assertEquals("", query("==%6bey=local"))
        assertEquals("", query("x-api-key&x-goog-api-key=&==X%2DAPI-KEY=local"))
        val lookalikes = "x-api-key-id=one&x-goog-api-key-label=two&hint=x-api-key%3Dtest"
        assertEquals(lookalikes, query("$lookalikes&$removed"))
        val public = "a&b=&a=3&=v&k%2Bey=1&x=%26key%3Dvalue&foo=a?b&flag&&"
        assertEquals(public, query("$removed&$public"))
        for (invalid in listOf("a=%", "bad=%z2", "a=1#fragment", "x=\r\n", "a=1 b")) {
            assertEquals("invalid_passthrough_query", assertFailsWith<GatewayError> { query(invalid) }.code)
        }
    }

    @Test
    fun quoteHandlingIsBoundToTheFilteredProxyTarget() {
        val upstream = "https://upstream.invalid/v1/responses"
        fun fields(raw: String, proxy: Boolean = true, endpoint: String = upstream) = preparePassthroughFields(
            Headers.Empty, raw, endpoint, GatewayProtocol.RESPONSES, channelProxy = proxy,
        )
        assertNull(fields("f='a'", proxy = false).proxyQueryInterceptor)
        assertNull(fields("f=%27a%27&%6bey='hidden'").proxyQueryInterceptor)
        for (invalid in listOf("f='x'#bad", "f='x'%", "f='x'\r\n")) {
            assertEquals("invalid_passthrough_query", assertFailsWith<GatewayError> { fields(invalid) }.code)
        }
        assertFailsWith<GatewayError> { fields("f='a'", endpoint = "$upstream#fragment") }

        // 在网络层前记录 HTTPS 请求，验证不会将本次原始查询串套用到其他目标或方法。
        val raw = "q='%27%2527'&empty=&name'&q=x%20y&"
        val interceptor = assertNotNull(fields("%6bey=drop&$raw").proxyQueryInterceptor)
        val seen = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor(interceptor).addInterceptor { chain ->
            seen.add(chain.request().url.toString())
            throw IOException("stop before network")
        }.build()
        val request = Request.Builder().url("$upstream?$raw").post(okhttp3.RequestBody.EMPTY).build()
        for (candidate in listOf(
            request,
            request.newBuilder().get().build(),
            request.newBuilder().url("$upstream?other=1").build(),
            request.newBuilder().url("https://other.invalid/v1/responses?$raw").build(),
        )) {
            assertFailsWith<IOException> { client.newCall(candidate).execute().close() }
        }
        assertEquals(listOf("$upstream?$raw"), seen)
    }

    @Test
    fun preservesContentTypeSpellingAndRejectsAmbiguousOrIncompatibleValues() {
        fun contentType(vararg values: String, hopByHop: Boolean = false): String? {
            val request = HttpRequestBuilder()
            val incoming = Headers.build {
                values.forEach { append(HttpHeaders.ContentType, it) }
                if (hopByHop) append(HttpHeaders.Connection, "Content-Type")
            }
            preparePassthroughFields(incoming, "", "", GatewayProtocol.RESPONSES).applyTo(request)
            return request.headers[HttpHeaders.ContentType]
        }
        val value = """Application/JSON;charset="UTF-8";  profile="foo, bar""""
        assertEquals(value, contentType(value))
        assertEquals("application/json", contentType(value, hopByHop = true))
        assertFailsWith<GatewayError> { contentType(value, value) }
        for (invalid in listOf("", "not-a-type", "text/html", "application/json, text/plain", "application/json; charset=GBK",
            "application/json; charset=utf-8; charset=UTF-16")) {
            assertEquals("invalid_passthrough_content_type", assertFailsWith<GatewayError> { contentType(invalid) }.code)
        }
    }

    @Test
    fun responseHeadersRejectAmbiguousAndHopByHopValues() {
        val headers = Headers.build {
            append("X-Codex-Turn-State", "one")
            append("x-codex-turn-state", "two")
            append("X-Reasoning-Included", "true")
            append("X-Reasoning-Included", "false")
        }
        assertTrue(headers.passthroughResponseHeaders().isEmpty())
        for (invalid in listOf("  ", "a".repeat(8193))) {
            assertTrue(Headers.build { append("X-Codex-Turn-State", invalid) }.passthroughResponseHeaders().isEmpty())
        }
        val local = Headers.build {
            append("Connection", "X-Codex-Turn-State, x-reasoning-included")
            append("X-Codex-Turn-State", "local")
            append("X-Reasoning-Included", "true")
        }
        assertTrue(local.passthroughResponseHeaders().isEmpty())
        val safe = Headers.build {
            append("X-Codex-Turn-State", "opaque==")
            append("X-Reasoning-Included", "TRUE")
            append("Set-Cookie", "private")
            append("Authorization", "private")
        }
        assertEquals(mapOf("x-codex-turn-state" to "opaque==", "x-reasoning-included" to "true"), safe.passthroughResponseHeaders())
    }
}
