package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.channel.persistence.ChannelKeyModels
import dev.soven.prismllm.channel.persistence.ChannelKeys
import dev.soven.prismllm.channel.persistence.ChannelModels
import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.requestlog.domain.ChannelHealthDirectory
import dev.soven.prismllm.requestlog.domain.HealthChannelKey
import dev.soven.prismllm.requestlog.domain.HealthChannelOverview
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction

/**
 *
 */
class ChannelHealthDirectoryRepository(private val database: Database) : ChannelHealthDirectory {
    /**
     * 与渠道仓储的 `listHealthChannels` 一样跳过完整渠道解析，额外带上密钥支持的模型供冷却概览使用，
     * 并按 [ChannelKeyState.isRoutableAt] 标出每个密钥当前是否参与路由。
     */
    override suspend fun overviews(now: Long): List<HealthChannelOverview> =
        suspendTransaction(database) {
            val rows = Channels.select(Channels.id, Channels.enabled).where { Channels.kind eq "custom" }.toList()
            val channelIds = rows.map { it[Channels.id] }
            if (channelIds.isEmpty()) return@suspendTransaction emptyList()
            // 只读健康概览需要的字段，不解析密钥额度/限流等无关 JSON。
            val keyRows = ChannelKeys
                .select(
                    ChannelKeys.id,
                    ChannelKeys.channelId,
                    ChannelKeys.state,
                    ChannelKeys.autoDisableUntil,
                    ChannelKeys.probeUntil,
                )
                .where { ChannelKeys.channelId inList channelIds }
                .toList()
            val modelsByKey = if (keyRows.isEmpty()) {
                emptyMap()
            } else {
                ChannelKeyModels
                    .select(ChannelKeyModels.keyId, ChannelKeyModels.upstreamModel)
                    .where { ChannelKeyModels.keyId inList keyRows.map { it[ChannelKeys.id] } }
                    .groupBy { it[ChannelKeyModels.keyId] }
                    .mapValues { (_, models) -> models.map { it[ChannelKeyModels.upstreamModel] }.sorted() }
            }
            val modelsByChannel = ChannelModels
                .select(ChannelModels.channelId, ChannelModels.upstreamModel)
                .where { (ChannelModels.channelId inList channelIds) and (ChannelModels.catalogActive eq true) }
                .groupBy { it[ChannelModels.channelId] }
                .mapValues { (_, models) -> models.map { it[ChannelModels.upstreamModel] }.toSet() }
            val keysByChannel = keyRows.groupBy { it[ChannelKeys.channelId] }.mapValues { (channelId, keys) ->
                val channelModels = modelsByChannel[channelId].orEmpty()
                keys.map { key ->
                    val models = modelsByKey[key[ChannelKeys.id]].orEmpty()
                    // 与详情页 routableCredentialCount 同口径：密钥必须支持渠道目录中的模型，
                    // 只有历史授权、渠道目录已移除这些模型时它接不到任何请求。
                    val authorized = models.any { it in channelModels }
                    val routable = authorized && ChannelKeyState.fromValue(key[ChannelKeys.state])
                        ?.isRoutableAt(key[ChannelKeys.autoDisableUntil], key[ChannelKeys.probeUntil], now) == true
                    HealthChannelKey(key[ChannelKeys.id], models.filter(channelModels::contains), routable)
                }
            }
            rows.map { row ->
                val keys = keysByChannel[row[Channels.id]].orEmpty()
                HealthChannelOverview(
                    id = row[Channels.id],
                    enabled = row[Channels.enabled],
                    keys = keys,
                    routableCredentials = keys.count { it.routable },
                )
            }
        }

}
