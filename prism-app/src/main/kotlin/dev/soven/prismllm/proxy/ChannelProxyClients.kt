package dev.soven.prismllm.proxy

import io.ktor.client.HttpClient
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * 无认证的出口按地址与协议复用 OkHttp 客户端。带认证的代理随操作关闭，避免缓存凭据。
 * 只淘汰空闲客户端，全部忙碌时临时超出容量；请求结束后立即回收超额实例。
 */
internal class ChannelProxyClients(private val connectTimeoutMs: Long, private val capacity: Int = 32) : AutoCloseable {
    private data class Key(val type: Proxy.Type, val address: InetSocketAddress)

    private class Entry(val client: HttpClient, var active: Int = 0)
    private val pool = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var closed = false

    /** 使用期间保持连接池存活，包括响应流的完整读取过程。 */
    suspend fun <T> useClient(proxy: ChannelProxy, block: suspend (HttpClient) -> T): T {
        if (proxy.credentials != null) {
            synchronized(pool) { check(!closed) { "Proxy client pool closed" } }
            return channelProxyClient(proxy, connectTimeoutMs).use { block(it) }
        }
        val key = Key(proxy.type(), proxy.address() as InetSocketAddress)
        val entry = synchronized(pool) {
            check(!closed) { "Proxy client pool closed" }
            pool.getOrPut(key) { Entry(channelProxyClient(proxy, connectTimeoutMs)) }.also { it.active++ }
        }
        try {
            return block(entry.client)
        } finally {
            val retired = synchronized(pool) {
                entry.active--
                retireIdle()
            }
            retired.forEach { it.close() }
        }
    }

    /** 在锁内摘除，锁外关闭，避免影响并发请求。 */
    private fun retireIdle(): List<HttpClient> = buildList {
        val iterator = pool.values.iterator()
        while (iterator.hasNext() && (closed || pool.size > capacity)) {
            val entry = iterator.next()
            if (entry.active == 0) {
                iterator.remove()
                add(entry.client)
            }
        }
    }

    override fun close() {
        val retired = synchronized(pool) {
            closed = true
            retireIdle()
        }
        retired.forEach { it.close() }
    }
}
