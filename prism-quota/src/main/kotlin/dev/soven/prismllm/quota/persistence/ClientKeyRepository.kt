package dev.soven.prismllm.quota.persistence

import dev.soven.prismllm.quota.domain.ClientKeyRecord
import dev.soven.prismllm.quota.domain.ClientKeyQuotaLimits
import dev.soven.prismllm.quota.domain.ClientKeyAccessPolicy
import dev.soven.prismllm.quota.domain.ClientKeyAllowedChannelKey
import dev.soven.prismllm.quota.domain.ClientKeyCredentialType
import dev.soven.prismllm.quota.domain.ClientKeyIpPolicy
import dev.soven.prismllm.shared.domain.dailyQuotaPeriod
import dev.soven.prismllm.shared.domain.parseDailyResetSchedule
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID

/**
 * 调用方密钥持久化。数据面按哈希查找，管理面不回显明文。
 *
 * @author 文杰
 * @since 2026-10-21
 */
class ClientKeyRepository(
    private val database: Database,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** 根据凭据哈希读取密钥与访问范围的一致快照。 */
    suspend fun findByHash(hash: String): ClientKeyRecord? = suspendTransaction(database) {
        exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        toRecords(ClientKeys.selectAll().where { ClientKeys.keyHash eq hash }.toList()).singleOrNull()
    }

    /** 批量读取管理列表的访问关联，避免逐密钥查询。 */
    suspend fun list(): List<ClientKeyRecord> = suspendTransaction(database) {
        exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        toRecords(ClientKeys.selectAll().orderBy(ClientKeys.createdAt).toList())
    }

    /** 按 ID 读取密钥与访问范围的一致快照。 */
    suspend fun find(id: String): ClientKeyRecord? = suspendTransaction(database) {
        exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        toRecords(ClientKeys.selectAll().where { ClientKeys.id eq id }.toList()).singleOrNull()
    }

    /** 原子创建密钥及其完整访问范围，省略策略时保持不限制模式。 */
    suspend fun create(
        name: String,
        keyHash: String,
        keyPrefix: String,
        enabled: Boolean,
        expiresAt: Long?,
        quotas: ClientKeyQuotaLimits = ClientKeyQuotaLimits(),
        accessPolicy: ClientKeyAccessPolicy = ClientKeyAccessPolicy(),
        ipPolicy: ClientKeyIpPolicy = ClientKeyIpPolicy(),
    ): ClientKeyRecord = suspendTransaction(database) {
        exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        val policy = accessPolicy.normalized()
        val normalizedIpPolicy = ipPolicy.normalized()
        val createdAtMillis = now()
        val id = UUID.randomUUID().toString()
        ClientKeys.insert {
            it[ClientKeys.id] = id
            it[ClientKeys.name] = name
            it[ClientKeys.keyHash] = keyHash
            it[ClientKeys.keyPrefix] = keyPrefix
            it[ClientKeys.enabled] = enabled
            it[ClientKeys.expiresAt] = expiresAt
            it[ClientKeys.dailyTokenLimit] = quotas.dailyTokens
            it[ClientKeys.dailyUsdLimit] = quotas.dailyUsdLimit
            it[ClientKeys.dailyRequestLimit] = quotas.dailyRequestLimit
            it[ClientKeys.dailyResetTimezone] = quotas.resetSchedule.timezoneId
            it[ClientKeys.dailyResetTime] = quotas.resetSchedule.timeText
            it[ClientKeys.quotaResetRevision] = quotas.resetRevision
            it[ClientKeys.configVersion] = 0
            it[ClientKeys.maxConcurrentRequests] = quotas.maxConcurrentRequests
            it[ClientKeys.requestsPerMinute] = quotas.requestsPerMinute
            it[createdAt] = createdAtMillis
            setAccessModes(it, policy)
            it[ipAllowlist] = Json.encodeToString(normalizedIpPolicy.allowlist)
            it[ipDenylist] = Json.encodeToString(normalizedIpPolicy.denylist)
        }
        saveAccessPolicy(id, policy)
        toRecords(ClientKeys.selectAll().where { ClientKeys.id eq id }.toList()).single()
    }

    /** 更新可编辑密钥；省略或传入 `null` 策略参数时保留已有访问范围。 */
    suspend fun update(
        id: String,
        name: String,
        team: String? = null,
        enabled: Boolean,
        expiresAt: Long?,
        quotas: ClientKeyQuotaLimits = ClientKeyQuotaLimits(),
        accessPolicy: ClientKeyAccessPolicy? = null,
        ipPolicy: ClientKeyIpPolicy? = null,
        expectedConfigVersion: Long? = null,
        strictPassthrough: Boolean? = accessPolicy?.strictPassthrough,
    ): ClientKeyRecord? =
        suspendTransaction(database) {
            exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            val previous = ClientKeys.selectAll()
                .where { ClientKeys.id eq id }
                .forUpdate()
                .singleOrNull()
            if (previous == null) return@suspendTransaction null
            if (previous[ClientKeys.revokedAt] != null) return@suspendTransaction null
            if (expectedConfigVersion != null && previous[ClientKeys.configVersion] != expectedConfigVersion) {
                return@suspendTransaction null
            }
            val previousSchedule = previous?.let { row ->
                parseDailyResetSchedule(row[ClientKeys.dailyResetTimezone], row[ClientKeys.dailyResetTime])
            }
            val previousRevision = previous[ClientKeys.quotaResetRevision]
            val nextConfigVersion = previous[ClientKeys.configVersion] + 1
            val scheduleChanged = previousSchedule != null && previousSchedule != quotas.resetSchedule
            val resetRevision = if (scheduleChanged) {
                val current = now()
                val previousPeriod = dailyQuotaPeriod(current, previousSchedule)
                val nextPeriod = dailyQuotaPeriod(current, quotas.resetSchedule)
                if (previousPeriod != nextPeriod) previousRevision + 1 else previousRevision
            } else previousRevision
            // 旧客户端省略该字段时以当前锁定行合并，避免覆盖验证期间并发启用的限制。
            val policy = accessPolicy?.copy(
                strictPassthrough = strictPassthrough ?: previous[ClientKeys.strictPassthrough],
            )?.normalized()
            val normalizedIpPolicy = ipPolicy?.normalized()
            val updated = ClientKeys.update({
                (ClientKeys.id eq id) and ClientKeys.revokedAt.isNull() and
                    (ClientKeys.configVersion eq previous[ClientKeys.configVersion])
            }) {
                it[ClientKeys.name] = name
                it[ClientKeys.enabled] = enabled
                it[ClientKeys.expiresAt] = expiresAt
                it[ClientKeys.dailyTokenLimit] = quotas.dailyTokens
                it[ClientKeys.dailyUsdLimit] = quotas.dailyUsdLimit
                it[ClientKeys.dailyRequestLimit] = quotas.dailyRequestLimit
                it[ClientKeys.dailyResetTimezone] = quotas.resetSchedule.timezoneId
                it[ClientKeys.dailyResetTime] = quotas.resetSchedule.timeText
                it[ClientKeys.quotaResetRevision] = resetRevision
                it[ClientKeys.maxConcurrentRequests] = quotas.maxConcurrentRequests
                it[ClientKeys.requestsPerMinute] = quotas.requestsPerMinute
                it[ClientKeys.configVersion] = nextConfigVersion
                if (policy != null) setAccessModes(it, policy)
                if (normalizedIpPolicy != null) {
                    it[ipAllowlist] = Json.encodeToString(normalizedIpPolicy.allowlist)
                    it[ipDenylist] = Json.encodeToString(normalizedIpPolicy.denylist)
                }
            }
            if (updated == 0) {
                null
            } else {
                if (policy != null) saveAccessPolicy(id, policy)
                toRecords(ClientKeys.selectAll().where { ClientKeys.id eq id }.toList()).single()
            }
        }

    /** 仅更新启用状态与过期时间，不触碰额度规则、重置规则、访问范围或 IP 策略。 */
    suspend fun updateLifecycle(
        id: String,
        enabled: Boolean,
        expiresAt: Long?,
        expectedConfigVersion: Long? = null,
    ): ClientKeyRecord? = suspendTransaction(database) {
        exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        val previous = ClientKeys.selectAll()
            .where { ClientKeys.id eq id }
            .forUpdate()
            .singleOrNull() ?: return@suspendTransaction null
        if (previous[ClientKeys.revokedAt] != null) return@suspendTransaction null
        if (expectedConfigVersion != null && previous[ClientKeys.configVersion] != expectedConfigVersion) {
            return@suspendTransaction null
        }
        val updated = ClientKeys.update({
            (ClientKeys.id eq id) and ClientKeys.revokedAt.isNull() and
                (ClientKeys.configVersion eq previous[ClientKeys.configVersion])
        }) {
            it[ClientKeys.enabled] = enabled
            it[ClientKeys.expiresAt] = expiresAt
            it[ClientKeys.configVersion] = previous[ClientKeys.configVersion] + 1
        }
        if (updated == 0) null else toRecords(ClientKeys.selectAll().where { ClientKeys.id eq id }.toList()).single()
    }

    /**
     * 原子替换密钥哈希和展示前缀。撤销后的密钥不能轮换。
     */
    suspend fun rotate(id: String, keyHash: String, keyPrefix: String): ClientKeyRecord? =
        suspendTransaction(database) {
            exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            val rotatedAtMillis = now()
            val updated = ClientKeys.update({
                (ClientKeys.id eq id) and ClientKeys.revokedAt.isNull()
            }) {
                it[ClientKeys.keyHash] = keyHash
                it[ClientKeys.keyPrefix] = keyPrefix
                it[ClientKeys.rotatedAt] = rotatedAtMillis
            }
            if (updated == 0) {
                null
            } else {
                toRecords(ClientKeys.selectAll().where { ClientKeys.id eq id }.toList()).single()
            }
        }

    /**
     * 永久撤销密钥。重复撤销保持原有撤销时间，便于幂等调用。
     */
    suspend fun revoke(id: String): ClientKeyRecord? = suspendTransaction(database) {
        exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        val revokedAtMillis = now()
        ClientKeys.update({
            (ClientKeys.id eq id) and ClientKeys.revokedAt.isNull()
        }) {
            it[ClientKeys.enabled] = false
            it[ClientKeys.revokedAt] = revokedAtMillis
        }
        toRecords(ClientKeys.selectAll().where { ClientKeys.id eq id }.toList()).singleOrNull()
    }

    /** 删除调用方密钥，由数据库级联清理其访问范围与额度关联。 */
    suspend fun delete(id: String): Boolean = suspendTransaction(database) {
        ClientKeys.deleteWhere { ClientKeys.id eq id } > 0
    }

    /** 设置限制模式；此操作与授权关联替换始终在同一个事务内完成。 */
    private fun setAccessModes(statement: UpdateBuilder<*>, policy: ClientKeyAccessPolicy) {
        statement[ClientKeys.accessChannelsRestricted] = policy.allowedChannelIds != null
        statement[ClientKeys.accessChannelKeysRestricted] = policy.allowedChannelKeys != null
        statement[ClientKeys.accessModelsRestricted] = policy.allowedModelIds != null
        statement[ClientKeys.accessChannelsDenied] = policy.deniedChannelIds != null
        statement[ClientKeys.accessChannelKeysDenied] = policy.deniedChannelKeys != null
        statement[ClientKeys.strictPassthrough] = policy.strictPassthrough
        statement[ClientKeys.accessModelsDenied] = policy.deniedModelIds != null
    }

    /** 在当前事务中完整替换三维白名单与黑名单，模式切换不残留旧关联。 */
    private fun saveAccessPolicy(id: String, policy: ClientKeyAccessPolicy) {
        ClientKeyAllowedChannels.deleteWhere { clientKeyId eq id }
        ClientKeyAllowedChannelKeys.deleteWhere { clientKeyId eq id }
        ClientKeyAllowedModels.deleteWhere { clientKeyId eq id }
        ClientKeyDeniedChannels.deleteWhere { clientKeyId eq id }
        ClientKeyDeniedChannelKeys.deleteWhere { clientKeyId eq id }
        ClientKeyDeniedModels.deleteWhere { clientKeyId eq id }
        policy.allowedChannelIds.orEmpty().forEach { channel ->
            ClientKeyAllowedChannels.insert {
                it[clientKeyId] = id
                it[channelId] = channel
            }
        }
        policy.allowedChannelKeys.orEmpty().forEach { key ->
                ClientKeyAllowedChannelKeys.insert {
                    it[clientKeyId] = id
                    it[channelId] = key.channelId
                    it[keyId] = key.keyId
                }
        }
        policy.allowedModelIds.orEmpty().forEach { model ->
            ClientKeyAllowedModels.insert {
                it[clientKeyId] = id
                it[modelId] = model
            }
        }
        policy.deniedChannelIds.orEmpty().forEach { channel ->
            ClientKeyDeniedChannels.insert {
                it[clientKeyId] = id
                it[channelId] = channel
            }
        }
        policy.deniedChannelKeys.orEmpty().forEach { key ->
                ClientKeyDeniedChannelKeys.insert {
                    it[clientKeyId] = id
                    it[channelId] = key.channelId
                    it[keyId] = key.keyId
                }
        }
        policy.deniedModelIds.orEmpty().forEach { model ->
            ClientKeyDeniedModels.insert {
                it[clientKeyId] = id
                it[modelId] = model
            }
        }
    }

    /** 从当前事务快照批量读取受限维度，仅查存在限制标记的密钥。 */
    private fun toRecords(rows: List<ResultRow>): List<ClientKeyRecord> {
        val channelIds = rows.filter { it[ClientKeys.accessChannelsRestricted] }.map { it[ClientKeys.id] }
        val keyIds = rows.filter { it[ClientKeys.accessChannelKeysRestricted] }.map { it[ClientKeys.id] }
        val modelIds = rows.filter { it[ClientKeys.accessModelsRestricted] }.map { it[ClientKeys.id] }
        val deniedChannelIds = rows.filter { it[ClientKeys.accessChannelsDenied] }.map { it[ClientKeys.id] }
        val deniedKeyIds = rows.filter { it[ClientKeys.accessChannelKeysDenied] }.map { it[ClientKeys.id] }
        val deniedModelIds = rows.filter { it[ClientKeys.accessModelsDenied] }.map { it[ClientKeys.id] }
        val channels = if (channelIds.isEmpty()) emptyMap() else ClientKeyAllowedChannels.selectAll()
            .where { ClientKeyAllowedChannels.clientKeyId inList channelIds }
            .groupBy({ it[ClientKeyAllowedChannels.clientKeyId] }, { it[ClientKeyAllowedChannels.channelId] })
        val staticKeys = if (keyIds.isEmpty()) emptyMap() else ClientKeyAllowedChannelKeys.selectAll()
            .where { ClientKeyAllowedChannelKeys.clientKeyId inList keyIds }
            .groupBy({ it[ClientKeyAllowedChannelKeys.clientKeyId] }, {
                ClientKeyAllowedChannelKey(it[ClientKeyAllowedChannelKeys.channelId], it[ClientKeyAllowedChannelKeys.keyId])
            })
        val keys = staticKeys
        val models = if (modelIds.isEmpty()) emptyMap() else ClientKeyAllowedModels.selectAll()
            .where { ClientKeyAllowedModels.clientKeyId inList modelIds }
            .groupBy({ it[ClientKeyAllowedModels.clientKeyId] }, { it[ClientKeyAllowedModels.modelId] })
        val deniedChannels = if (deniedChannelIds.isEmpty()) emptyMap() else ClientKeyDeniedChannels.selectAll()
            .where { ClientKeyDeniedChannels.clientKeyId inList deniedChannelIds }
            .groupBy({ it[ClientKeyDeniedChannels.clientKeyId] }, { it[ClientKeyDeniedChannels.channelId] })
        val deniedStaticKeys = if (deniedKeyIds.isEmpty()) emptyMap() else ClientKeyDeniedChannelKeys.selectAll()
            .where { ClientKeyDeniedChannelKeys.clientKeyId inList deniedKeyIds }
            .groupBy({ it[ClientKeyDeniedChannelKeys.clientKeyId] }, {
                ClientKeyAllowedChannelKey(it[ClientKeyDeniedChannelKeys.channelId], it[ClientKeyDeniedChannelKeys.keyId])
            })
        val deniedKeys = deniedStaticKeys
        val deniedModels = if (deniedModelIds.isEmpty()) emptyMap() else ClientKeyDeniedModels.selectAll()
            .where { ClientKeyDeniedModels.clientKeyId inList deniedModelIds }
            .groupBy({ it[ClientKeyDeniedModels.clientKeyId] }, { it[ClientKeyDeniedModels.modelId] })
        return rows.map { row ->
            val id = row[ClientKeys.id]
            toRecord(row, ClientKeyAccessPolicy(
                strictPassthrough = row[ClientKeys.strictPassthrough],
                allowedChannelIds = if (row[ClientKeys.accessChannelsRestricted]) channels[id].orEmpty().toSet() else null,
                allowedChannelKeys = if (row[ClientKeys.accessChannelKeysRestricted]) keys[id].orEmpty().toSet() else null,
                allowedModelIds = if (row[ClientKeys.accessModelsRestricted]) models[id].orEmpty().toSet() else null,
                deniedChannelIds = if (row[ClientKeys.accessChannelsDenied]) deniedChannels[id].orEmpty().toSet() else null,
                deniedChannelKeys = if (row[ClientKeys.accessChannelKeysDenied]) deniedKeys[id].orEmpty().toSet() else null,
                deniedModelIds = if (row[ClientKeys.accessModelsDenied]) deniedModels[id].orEmpty().toSet() else null,
            ))
        }
    }

    /** 将基础字段与已读取的访问范围组合为领域记录。 */
    private fun toRecord(row: ResultRow, policy: ClientKeyAccessPolicy) = ClientKeyRecord(
        id = row[ClientKeys.id],
        name = row[ClientKeys.name],
        keyHash = row[ClientKeys.keyHash],
        keyPrefix = row[ClientKeys.keyPrefix],
        enabled = row[ClientKeys.enabled],
        expiresAt = row[ClientKeys.expiresAt],
        quotas = ClientKeyQuotaLimits(
            dailyTokens = row[ClientKeys.dailyTokenLimit],
            dailyUsdLimit = row[ClientKeys.dailyUsdLimit],
            maxConcurrentRequests = row[ClientKeys.maxConcurrentRequests],
            requestsPerMinute = row[ClientKeys.requestsPerMinute],
            dailyRequestLimit = row[ClientKeys.dailyRequestLimit],
            resetSchedule = parseDailyResetSchedule(
                row[ClientKeys.dailyResetTimezone],
                row[ClientKeys.dailyResetTime],
            ),
            resetRevision = row[ClientKeys.quotaResetRevision],
        ),
        createdAt = row[ClientKeys.createdAt],
        rotatedAt = row[ClientKeys.rotatedAt],
        revokedAt = row[ClientKeys.revokedAt],
        accessPolicy = policy,
        ipPolicy = ClientKeyIpPolicy(
            allowlist = Json.decodeFromString<Set<String>>(row[ClientKeys.ipAllowlist]),
            denylist = Json.decodeFromString<Set<String>>(row[ClientKeys.ipDenylist]),
        ),
        configVersion = row[ClientKeys.configVersion],
    )
}
