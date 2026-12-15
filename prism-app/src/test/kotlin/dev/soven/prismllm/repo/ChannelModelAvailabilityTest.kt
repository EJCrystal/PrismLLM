package dev.soven.prismllm.repo

import dev.soven.prismllm.channel.domain.ChannelModelRecord
import dev.soven.prismllm.channel.persistence.ChannelKeyModels
import dev.soven.prismllm.channel.persistence.ChannelRepository
import dev.soven.prismllm.channel.persistence.ChannelModels
import dev.soven.prismllm.channel.persistence.Channels
import dev.soven.prismllm.channel.persistence.NewChannelKey
import dev.soven.prismllm.routing.readmodel.CredentialRouteIdentity
import dev.soven.prismllm.routing.readmodel.CredentialRouteType
import dev.soven.prismllm.routing.readmodel.UpstreamModelCatalog
import dev.soven.prismllm.shared.crypto.CredentialCipher
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.testsupport.db.SharedPostgres
import dev.soven.prismllm.testsupport.db.TestDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.GlobalStatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("component")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChannelModelAvailabilityTest {
    private lateinit var factory: TestDatabase
    private lateinit var channels: ChannelRepository
    private lateinit var routes: ModelCredentialRouteRepository
    private lateinit var catalog: UpstreamModelCatalog
    private val cipher = CredentialCipher(ByteArray(32) { 13 })


    @BeforeAll
    fun start() {
        val postgres = SharedPostgres.container
        factory = TestDatabase(SharedPostgres.newDatabase(), postgres.username, postgres.password)
        channels = ChannelRepository(factory.database, cipher)
        routes = ModelCredentialRouteRepository(factory.database)
        catalog = UpstreamModelCatalog(
            RoutingConfigurationSnapshotRepository(
                factory.database,
                channels,
                routes,
                ModelRoutingSettingsRepository(factory.database),
                ModelRouteRuleRepository(factory.database),
            ),
        )
    }

    @AfterAll
    fun stop() {
        if (::factory.isInitialized) factory.close()
    }

    @BeforeEach
    fun clear() = runBlocking<Unit> {
        suspendTransaction(factory.database) {
            ModelCredentialRouteEntries.deleteAll()
            ModelCredentialRoutes.deleteAll()
            Channels.deleteAll()
        }
    }

    private suspend fun channel(
        mappings: List<ChannelModelRecord>,
        name: String = "provider-models",
        keys: List<NewChannelKey> = emptyList(),
        protocols: List<GatewayProtocol> = listOf(GatewayProtocol.RESPONSES),
    ) = channels.create(
        name = name,
        baseUrl = "https://example.invalid/v1",
        keys = keys,
        authType = "bearer",
        protocols = protocols,
        enabled = true,
        modelMappings = mappings,
    )

    @Test
    fun `one routed snapshot never mixes credential authorization with a later saved route`() = runBlocking {
        val model = "snapshot/static"
        val readers = listOf<suspend () -> List<String>>(
            { catalog.resolve(model, GatewayProtocol.CHAT_COMPLETIONS).candidates.map { it.upstreamModel } },
            { catalog.findCandidates(model, GatewayProtocol.CHAT_COMPLETIONS).map { it.upstreamModel } },
            { catalog.listDirectModels().filter { it.publicId == model }.map { it.upstreamModel } },
        )
        for (read in readers) {
            resetStorage()
            val channel = channel(
                mappings = listOf(
                    ChannelModelRecord("u1", model, "manual"),
                    ChannelModelRecord("u2", model, "manual"),
                ),
                name = "snapshot-static",
                keys = listOf(NewChannelKey("static", cipher.encrypt("snapshot-static-secret"), models = listOf("u1"))),
                protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
            )
            val key = channel.keys.single()
            routes.save(model, 0, emptyList())

            val old = pausedRead(
                writer = {
                    suspendTransaction(factory.database) {
                        ChannelKeyModels.deleteWhere { ChannelKeyModels.keyId eq key.id }
                        ChannelKeyModels.insert {
                            it[ChannelKeyModels.keyId] = key.id
                            it[ChannelKeyModels.upstreamModel] = "u2"
                            it[ChannelKeyModels.createdAt] = System.currentTimeMillis()
                        }
                        routes.save(
                            model,
                            routes.findInTransaction(model)!!.revision,
                            listOf(CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, key.id)),
                        )
                    }
                },
                read = read,
            )

            assertEquals(emptyList(), old, "a paused read must not combine old u1 authorization with the new route")
            assertEquals(listOf("u2"), read(), "the next read must observe the committed u2 authorization and route")
        }
    }



    @Test
    fun `many credentials on one channel resolve in saved order`() = runBlocking {
        resetStorage()
        val model = "scale/static"
        val keys = (0 until 300).map { index ->
            NewChannelKey("key-$index", cipher.encrypt("scale-static-secret"), models = listOf("u1"))
        }
        val channel = channel(
            mappings = listOf(ChannelModelRecord("u1", model, "manual")),
            name = "scale-static",
            keys = keys,
            protocols = listOf(GatewayProtocol.CHAT_COMPLETIONS),
        )
        val entries = channel.keys.map { CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, it.id) }
        routes.save(model, 0, entries)

        assertEquals(entries.map { it.credentialId }, catalog.resolve(model, GatewayProtocol.CHAT_COMPLETIONS).candidates.map { it.credential.id })
        assertEquals(entries.map { it.credentialId }, catalog.findCandidates(model, GatewayProtocol.CHAT_COMPLETIONS).map { it.credential.id })
    }

    private suspend fun resetStorage() = suspendTransaction(factory.database) {
        ModelCredentialRouteEntries.deleteAll()
        ModelCredentialRoutes.deleteAll()
        Channels.deleteAll()
    }

    /**
     * Pause the first routed SELECT after channel reads, let a separate writer commit, then
     * release the reader. The read must use one PostgreSQL snapshot, not rows assembled per query.
     */
    private suspend fun <T> pausedRead(writer: suspend () -> Unit, read: suspend () -> T): T {
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        val interceptor = object : GlobalStatementInterceptor {
            override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                if (!armed.get()) return
                val sql = context.sql(transaction).trimStart()
                if (sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("model_credential_routes", ignoreCase = true) &&
                    armed.compareAndSet(true, false)
                ) {
                    paused.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "paused routing reader was not released" }
                }
            }
        }
        JdbcTransaction.globalInterceptors.add(interceptor)
        try {
            return coroutineScope {
                val reader = async(Dispatchers.IO) { read() }
                assertTrue(paused.await(10, TimeUnit.SECONDS), "routing reader did not reach the saved-route query")
                writer()
                release.countDown()
                reader.await()
            }
        } finally {
            release.countDown()
            JdbcTransaction.globalInterceptors.remove(interceptor)
        }
    }
}
