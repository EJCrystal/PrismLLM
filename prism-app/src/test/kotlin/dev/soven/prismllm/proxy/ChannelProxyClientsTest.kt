package dev.soven.prismllm.proxy

import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import java.net.InetSocketAddress
import java.net.Proxy
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** 只验证对象复用与回收，不连接外部代理。 */
@Tag("unit")
class ChannelProxyClientsTest {
    private fun proxy(port: Int, credentials: ProxyCredentials? = null, type: Proxy.Type = Proxy.Type.HTTP) =
        ChannelProxy(type, InetSocketAddress.createUnresolved("example.org", port), credentials)

    @Test
    fun evictionDoesNotCloseAnInFlightClient() = runBlocking {
        val clients = ChannelProxyClients(1000, capacity = 1)
        clients.use {
            val original = clients.useClient(proxy(1234)) { it }
            clients.useClient(proxy(1234)) { current ->
                assertSame(original, current)
                clients.useClient(proxy(2222)) { assertNotSame(original, it) }
                clients.useClient(proxy(1234)) { assertSame(original, it) }
            }
            clients.useClient(proxy(2222)) { assertNotSame(original, it) }
            withTimeout(2_000) { original.coroutineContext.job.join() }
            clients.useClient(proxy(1234)) { assertNotSame(original, it) }
        }
        assertFailsWith<IllegalStateException> { clients.useClient(proxy(1234)) { } }
        Unit
    }

    @Test
    fun credentialsNeverEnterThePoolAndProtocolsStaySeparate() = runBlocking {
        ChannelProxyClients(1000).use { clients ->
            val authenticated = proxy(1234, ProxyCredentials("test", "example"))
            val first = clients.useClient(authenticated) { it }
            withTimeout(2_000) { first.coroutineContext.job.join() }
            clients.useClient(authenticated) { assertNotSame(first, it) }
            val plain = clients.useClient(proxy(1234)) { it }
            clients.useClient(proxy(1234, type = Proxy.Type.SOCKS)) { assertNotSame(plain, it) }
            clients.useClient(proxy(1234)) { assertSame(plain, it) }
        }
    }
}
