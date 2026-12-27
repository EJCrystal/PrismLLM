package dev.soven.prismllm.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory
import dev.soven.prismllm.config.GatewayConfig
import io.micrometer.core.instrument.MeterRegistry
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.flywaydb.core.api.callback.Callback
import org.flywaydb.core.api.callback.Context
import org.flywaydb.core.api.callback.Event
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

/**
 * 数据库连接与迁移入口。启动时执行 Flyway，运行期只暴露 DataSource 与 Exposed Database。
 *
 * @param poolRegistry 可选的连接池指标注册表，在 Hikari 启动前配置。
 * @author 文杰
 * @since 2026-10-21
 */
class DatabaseFactory @JvmOverloads constructor(
    config: GatewayConfig,
    poolRegistry: MeterRegistry? = null,
) : AutoCloseable {
    private val dataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = config.databaseUrl
            username = config.databaseUser
            password = config.databasePassword
            maximumPoolSize = config.databasePoolSize
            minimumIdle = minOf(2, config.databasePoolSize)
            connectionTimeout = 5_000
            validationTimeout = 3_000
            poolName = "PrismLLM"
            poolRegistry?.let { metricsTrackerFactory = MicrometerMetricsTrackerFactory(it) }
        },
    )

    private val readinessProbe = DatabaseReadinessProbe {
        dataSource.connection.use { connection ->
            connection.setNetworkTimeout({ command -> command.run() }, 1_000)
            connection.createStatement().use { statement ->
                statement.queryTimeout = 1
                statement.execute("select 1")
            }
        }
    }

    val database: Database = Database.connect(dataSource)

    /** Register one migration-scoped prerequisite, committed before its SQL script is run. */
    fun beforeMigration(version: String, action: () -> Unit) {
        require(MigrationVersion.fromVersion(version) >= MigrationVersion.fromVersion("1"))
        migrationCallbacks += MigrationPreparationCallback(MigrationVersion.fromVersion(version), action)
    }

    private val migrationCallbacks = java.util.concurrent.CopyOnWriteArrayList<Callback>()

    /** Executed only immediately before an unapplied migration with the requested version. */
    private class MigrationPreparationCallback(
        private val version: MigrationVersion,
        private val action: () -> Unit,
    ) : Callback {
        override fun supports(event: Event, context: Context?): Boolean =
            event == Event.BEFORE_EACH_MIGRATE && context?.migrationInfo?.version == version

        override fun canHandleInTransaction(event: Event, context: Context): Boolean = false

        override fun handle(event: Event, context: Context) {
            // Use another connection/transaction. The callback connection is not enlisted, so the
            // provisioning changes commit before V74 starts and never wait on Flyway history locks.
            action()
        }

        override fun getCallbackName(): String = "ModelCredentialRouteMigrationPreparation"
    }

    /** 执行迁移并返回本次真正应用的版本；并发合入的旧版本迁移会按版本顺序补齐。 */
    fun migrate(): Set<String> {
        val result = Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .failOnMissingLocations(true)
            .outOfOrder(true)
            .callbacks(*migrationCallbacks.toTypedArray())
            .load()
            .migrate()
        return result.migrations.mapNotNull { it.version }.toSet()
    }

    /** 只读池统计，读取状态时不额外占用数据库连接。 */
    internal val activeConnections: Int get() = dataSource.hikariPoolMXBean.activeConnections
    internal val waitingConnections: Int get() = dataSource.hikariPoolMXBean.threadsAwaitingConnection

    suspend fun ping(): Boolean = readinessProbe.ping()

    /** 解除 Exposed 全局注册，避免重启后旧连接池和关联的监控注册表仍被引用。 */
    override fun close() {
        readinessProbe.close()
        try {
            TransactionManager.closeAndUnregister(database)
        } finally {
            dataSource.close()
        }
    }
}
