package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.persistence.ChannelRepository
import dev.soven.prismllm.routing.readmodel.ModelRouteResolver
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationReader
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationSnapshot
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelSuspendTransaction
import java.sql.Connection

/** Reads all routing credentials and routes from one PostgreSQL repeatable-read snapshot. */
class RoutingConfigurationSnapshotRepository(
    private val database: Database,
    private val channels: ChannelRepository,
    private val modelRoutes: ModelCredentialRouteRepository,
    private val settings: ModelRoutingSettingsRepository,
    private val rules: ModelRouteRuleRepository,
    private val resolver: ModelRouteResolver = ModelRouteResolver(),
) : RoutingConfigurationReader {
    override suspend fun read(modelId: String?): RoutingConfigurationSnapshot =
        inTopLevelSuspendTransaction(
            db = database,
            transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ,
            readOnly = true,
        ) {
            val channelRecords = channels.listInTransaction()
            val routingSettings = settings.loadInTransaction()
            val profiles = rules.listProfilesInTransaction().associateBy { it.id }
            val routeRules = rules.listRulesInTransaction()
            val manualRoutes = if (modelId == null) {
                modelRoutes.listInTransaction()
            } else {
                listOfNotNull(modelRoutes.findInTransaction(modelId))
            }
            val modelIds = if (modelId == null) {
                (channelRecords.asSequence()
                    .flatMap { channel -> channel.modelMappings.asSequence().filter { it.catalogActive }.map { it.publicModelId } }
                    .toSet() + manualRoutes.map { it.modelId }).toSet()
            } else {
                setOf(modelId)
            }
            val routes = modelIds.mapNotNull { id ->
                resolver.resolve(
                    model = id,
                    channels = channelRecords,
                    manual = manualRoutes.firstOrNull { it.modelId == id },
                    settings = routingSettings,
                    rules = routeRules,
                    profiles = profiles,
                )
            }
            RoutingConfigurationSnapshot(channelRecords, routes)
        }
}
