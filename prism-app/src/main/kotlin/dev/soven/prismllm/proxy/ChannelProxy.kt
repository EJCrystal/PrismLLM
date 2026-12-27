package dev.soven.prismllm.proxy

import dev.soven.prismllm.shared.error.badRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.http.Url
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest

internal class ProxyCredentials(val username: String, val password: String) {
    override fun toString(): String = "ProxyCredentials([REDACTED])"
}

internal class ChannelProxy(type: Type, address: InetSocketAddress, val credentials: ProxyCredentials?) : Proxy(type, address)

internal fun channelProxyClient(
    proxy: ChannelProxy,
    connectTimeoutMs: Long,
    queryInterceptor: Interceptor? = null,
): HttpClient = HttpClient(OkHttp) {
    engine {
        config {
            configureChannelProxy(proxy, connectTimeoutMs)
            if (queryInterceptor != null) addInterceptor(queryInterceptor)
        }
    }
    install(HttpTimeout) {
        connectTimeoutMillis = connectTimeoutMs
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
    }
}

/**
 * OkHttp 5 的 encodedQuery 仍把单引号编码为 %27。只对本次已过滤的完整目标做预检，
 * 保留原有代理、认证和 TLS 路径。不能反解所有 %27，客户端可能同时发送两种形式。
 */
internal fun quotedProxyQuery(target: Url, method: String = "POST"): Interceptor? {
    fun unsupported(): Nothing = throw badRequest("invalid_passthrough_query", "渠道代理无法原样转发查询串，请将单引号编码为 %27")
    val raw = target.encodedQuery
    val canonical = target.toString().toHttpUrlOrNull() ?: unsupported()
    if (canonical.fragment != null || canonical.encodedPath != target.encodedPath) unsupported()
    if (canonical.encodedQuery == raw) return null
    if (canonical.encodedQuery != raw.replace("'", "%27")) unsupported()

    // OkHttp 5.5 的 Builder 仅在 JVM 暴露该方法。只写入新的构造器，升级后缺失或结果不符时拒绝发送。
    val pairs = mutableListOf<String?>()
    for (part in raw.split('&')) {
        pairs.add(part.substringBefore('='))
        pairs.add(if ('=' in part) part.substringAfter('=') else null)
    }
    val builder = canonical.newBuilder()
    try {
        HttpUrl.Builder::class.java.getMethod("setEncodedQueryNamesAndValues\$okhttp", List::class.java)
            .invoke(builder, pairs)
    } catch (_: ReflectiveOperationException) {
        unsupported()
    } catch (_: SecurityException) {
        unsupported()
    }
    val exact = builder.build()
    val expected = canonical.toString().substringBefore('?') + "?" + raw
    if (exact.toString() != expected || exact.encodedQuery != raw || exact.query != canonical.query) unsupported()
    return Interceptor { chain ->
        val request = chain.request()
        if (request.method != method || request.url != canonical) throw IOException("透传目标不一致")
        chain.proceed(request.newBuilder().url(exact).build())
    }
}

internal fun OkHttpClient.Builder.configureChannelProxy(endpoint: ChannelProxy, connectTimeoutMs: Long) {
    proxy(if (endpoint.type() == Proxy.Type.SOCKS) Proxy.NO_PROXY else endpoint)
    connectionPool(ConnectionPool())
    retryOnConnectionFailure(false)
    val credentials = endpoint.credentials
    if (endpoint.type() == Proxy.Type.SOCKS) {
        socketFactory(ChannelSocks5SocketFactory(endpoint.address() as InetSocketAddress, credentials, connectTimeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()))
        dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val routeAddress = MessageDigest.getInstance("SHA-256").digest(hostname.toByteArray(Charsets.UTF_8)).copyOf(16)
                byteArrayOf(0x20, 0x01, 0x0d, 0xb8.toByte()).copyInto(routeAddress)
                return listOf(InetAddress.getByAddress(hostname, routeAddress))
            }
        })
    } else if (credentials != null) {
        proxyAuthenticator { _, response ->
            val request = response.request
            if (response.handshake != null || (request.url.isHttps && request.method != "CONNECT")) return@proxyAuthenticator null
            if (request.header("Proxy-Authorization") != null) throw IOException("HTTP 代理认证失败")
            request.newBuilder()
                .header("Proxy-Authorization", Credentials.basic(credentials.username, credentials.password, Charsets.UTF_8))
                .build()
        }
    }
}
