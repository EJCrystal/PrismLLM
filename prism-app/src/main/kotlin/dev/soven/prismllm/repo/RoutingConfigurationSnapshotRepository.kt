package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.persistence.ChannelRepository
import dev.soven.prismllm.routing.readmodel.ModelRouteResolver
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationReader
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationSnapshot
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelSuspendTransaction
import java.sql.Connection

/** Reads channels and per-model pins from one PostgreSQL repeatable-read snapshot. */
class RoutingConfigurationSnapshotRepository(
    private val database: Database,
    private val channels: ChannelRepository,
    private val pins: ModelRoutePinRepository,
    private val resolver: ModelRouteResolver = ModelRouteResolver(),
) : RoutingConfigurationReader {
    override suspend fun read(modelId: String?): RoutingConfigurationSnapshot =
        inTopLevelSuspendTransaction(
            db = database,
            transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ,
            readOnly = true,
        ) {
            val pinRecords = if (modelId == null) {
                pins.listInTransaction()
            } else {
                listOfNotNull(pins.findInTransaction(modelId))
            }.associateBy { it.modelId }
            val pin = modelId?.let { pinRecords[it] }
            val channelRecords = channels.listInTransaction(
                modelId, pin?.preferredChannelIds.orEmpty().ifEmpty { listOfNotNull(pin?.pinnedChannelId) },
            )
            val modelIds = if (modelId == null) {
                (channelRecords.asSequence()
                    .flatMap { channel -> channel.modelMappings.asSequence().filter { it.catalogActive }.map { it.publicModelId } }
                    .toSet() + pinRecords.keys).toSet()
            } else {
                setOf(modelId)
            }
            val routes = modelIds.mapNotNull { id ->
                resolver.resolve(id, channelRecords, pinRecords[id])
            }
            RoutingConfigurationSnapshot(channelRecords, routes)
        }
}
