package dev.soven.prismllm.channel.persistence

import dev.soven.prismllm.channel.domain.ChannelEgressConfigurationException
import dev.soven.prismllm.channel.domain.ChannelEgressProxy
import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.ChannelProxyAuthentication
import dev.soven.prismllm.channel.domain.validateChannelEgress
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID

data class ProxyKeyBinding(val channelId: String, val channelName: String, val keyId: String, val keyName: String, val state: String)

class EgressProxyPool(private val database: Database) {
    suspend fun list(): List<ChannelEgressProxy> = suspendTransaction(database) {
        ChannelEgressProxies.selectAll().orderBy(ChannelEgressProxies.name).orderBy(ChannelEgressProxies.id).map { it.toProxy() }
    }

    suspend fun bindings(): Map<String, List<ProxyKeyBinding>> = suspendTransaction(database) {
        (ChannelKeys innerJoin Channels)
            .select(ChannelKeys.egressProxyId, Channels.id, Channels.name, ChannelKeys.id, ChannelKeys.name, ChannelKeys.state)
            .where { ChannelKeys.egressProxyId.isNotNull() }
            .orderBy(Channels.name).orderBy(ChannelKeys.name)
            .groupBy({ it[ChannelKeys.egressProxyId]!! }) {
                ProxyKeyBinding(it[Channels.id], it[Channels.name], it[ChannelKeys.id], it[ChannelKeys.name], it[ChannelKeys.state])
            }
    }

    suspend fun find(id: String): ChannelEgressProxy? = suspendTransaction(database) {
        ChannelEgressProxies.selectAll().where { ChannelEgressProxies.id eq id }.singleOrNull()?.toProxy()
    }

    suspend fun create(proxy: ChannelEgressProxy): Boolean = suspendTransaction(database) {
        validateChannelEgress(listOf(proxy))
        insertProxy(proxy, null)
    }

    suspend fun update(proxy: ChannelEgressProxy): Boolean = suspendTransaction(database) {
        validateChannelEgress(listOf(proxy))
        ChannelEgressProxies.update({
            (ChannelEgressProxies.id eq proxy.id) and (ChannelEgressProxies.revision eq proxy.revision)
        }) {
            it.writeProxy(proxy)
            it[originChannelId] = null
            it[revision] = proxy.revision + 1
        } == 1
    }

    suspend fun delete(id: String): Boolean = suspendTransaction(database) {
        ChannelEgressProxies.select(ChannelEgressProxies.id).where { ChannelEgressProxies.id eq id }
            .forUpdate().singleOrNull() ?: return@suspendTransaction false
        if (!ChannelKeys.select(ChannelKeys.id).where { ChannelKeys.egressProxyId eq id }.empty()) {
            throw ChannelEgressConfigurationException("请先解除或更换所有关联密钥的出口代理")
        }
        ChannelEgressProxies.deleteWhere { ChannelEgressProxies.id eq id } == 1
    }
}

internal fun loadEgressByChannel(keys: Map<String, List<ChannelKeyRecord>>): Map<String, List<ChannelEgressProxy>> {
    if (keys.isEmpty()) return emptyMap()
    val ids = keys.values.flatten().mapNotNull { it.egressProxyId }.toSet()
    val rows = ChannelEgressProxies.selectAll().where {
        (ChannelEgressProxies.id inList ids) or (ChannelEgressProxies.originChannelId inList keys.keys)
    }.toList()
    val proxies = rows.associate { it[ChannelEgressProxies.id] to it.toProxy() }
    val legacy = rows.groupBy({ it[ChannelEgressProxies.originChannelId] }) { it[ChannelEgressProxies.id] }
    return keys.mapValues { (channelId, channelKeys) ->
        (channelKeys.mapNotNull { it.egressProxyId } + legacy[channelId].orEmpty()).distinct().sorted().mapNotNull(proxies::get)
    }
}

internal fun lockProxyUrls(ids: Set<String>): Map<String, String> {
    if (ids.isEmpty()) return emptyMap()
    val urls = ChannelEgressProxies.select(ChannelEgressProxies.id, ChannelEgressProxies.url)
        .where { ChannelEgressProxies.id inList ids }.orderBy(ChannelEgressProxies.id).forUpdate()
        .associate { it[ChannelEgressProxies.id] to it[ChannelEgressProxies.url] }
    if (urls.size != ids.size) throw ChannelEgressConfigurationException("密钥绑定的出口代理不存在，请重新选择")
    return urls
}

internal data class LegacyProxyChanges(val ids: Map<String, String>, val changed: Boolean)

internal fun saveLegacyProxies(channelId: String, proxies: List<ChannelEgressProxy>, creating: Boolean): LegacyProxyChanges {
    var changed = false
    val imported = proxies.sortedBy { it.id }.associate { proxy ->
        val current = ChannelEgressProxies.selectAll().where { ChannelEgressProxies.id eq proxy.id }.forUpdate().singleOrNull()
        val id = when {
            current == null && proxy.id.matches(Regex("[a-zA-Z0-9_-]+")) && insertProxy(proxy, channelId) -> {
                changed = true
                proxy.id
            }
            creating || current == null -> {
                val newId = UUID.randomUUID().toString()
                val auth = proxy.authentication?.copy(passwordAadId = proxy.authentication.passwordAadId ?: proxy.id)
                check(insertProxy(proxy.copy(id = newId, authentication = auth), channelId))
                changed = true
                newId
            }
            current[ChannelEgressProxies.originChannelId] != channelId -> {
                // 归属只决定旧版配置的编辑权。新绑定由 saveKeys 写入，不能转移共享代理的归属。
                // 旧客户端首次引用池内代理时可能没有版本号，只允许复用内容一致的记录。
                val stored = current.toProxy()
                if (proxy.copy(revision = stored.revision) != stored) {
                    throw ChannelEgressConfigurationException("共享代理请在系统配置的出口代理池中修改")
                }
                proxy.id
            }
            current.toProxy() == proxy -> proxy.id
            else -> {
                if (current[ChannelEgressProxies.revision] != proxy.revision ||
                    !ChannelKeys.select(ChannelKeys.id).where { (ChannelKeys.egressProxyId eq proxy.id) and (ChannelKeys.channelId neq channelId) }.empty()
                ) throw ChannelEgressConfigurationException("共享代理请在系统配置的出口代理池中修改")
                ChannelEgressProxies.update({ ChannelEgressProxies.id eq proxy.id }) {
                    it.writeProxy(proxy)
                    it[revision] = proxy.revision + 1
                }
                changed = true
                proxy.id
            }
        }
        proxy.id to id
    }
    if (!creating) {
        val removed = ChannelEgressProxies.update({
            (ChannelEgressProxies.originChannelId eq channelId) and (ChannelEgressProxies.id notInList imported.values)
        }) { it[originChannelId] = null }
        if (removed > 0) changed = true
    }
    return LegacyProxyChanges(imported, changed)
}

private fun insertProxy(proxy: ChannelEgressProxy, origin: String?): Boolean = ChannelEgressProxies.insertIgnore {
    it[id] = proxy.id
    it[originChannelId] = origin
    it.writeProxy(proxy)
}.insertedCount == 1

private fun UpdateBuilder<*>.writeProxy(proxy: ChannelEgressProxy) {
    val auth = proxy.authentication
    this[ChannelEgressProxies.name] = proxy.name
    this[ChannelEgressProxies.url] = proxy.url
    this[ChannelEgressProxies.username] = auth?.username
    this[ChannelEgressProxies.passwordCiphertext] = auth?.passwordCiphertext.orEmpty()
    this[ChannelEgressProxies.passwordNonce] = auth?.passwordNonce.orEmpty()
    this[ChannelEgressProxies.passwordKeyVersion] = auth?.passwordKeyVersion ?: 1
    this[ChannelEgressProxies.passwordAadId] = auth?.passwordAadId ?: proxy.id
}

private fun ResultRow.toProxy(): ChannelEgressProxy = ChannelEgressProxy(
    this[ChannelEgressProxies.id], this[ChannelEgressProxies.name], this[ChannelEgressProxies.url],
    this[ChannelEgressProxies.username]?.let { username ->
        ChannelProxyAuthentication(
            username, this[ChannelEgressProxies.passwordCiphertext], this[ChannelEgressProxies.passwordNonce],
            this[ChannelEgressProxies.passwordKeyVersion], this[ChannelEgressProxies.passwordAadId].takeUnless { it == this[ChannelEgressProxies.id] },
        )
    },
    this[ChannelEgressProxies.revision],
)
