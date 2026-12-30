package dev.soven.prismllm.api

import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files

/** 管理员按需读取单实例快照，不返回连接字符串、磁盘路径或补偿内容。 */
internal fun Route.runtimeStatusRoutes(app: GatewayApplication) {
    get("/readiness") {
        call.requireAdmin(app)
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(mapOf("status" to app.readiness().name))
    }

    get("/runtime-status") {
        call.requireAdmin(app)
        call.response.headers.append("Cache-Control", "no-store")
        val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
        val gc = ManagementFactory.getGarbageCollectorMXBeans()
        val outbox = app.durableWriteOutbox
        call.respond(RuntimeStatusResponse(
            sampledAt = System.currentTimeMillis(),
            uptimeMs = ManagementFactory.getRuntimeMXBean().uptime,
            heapUsedBytes = heap.used,
            heapMaxBytes = heap.max.takeIf { it > 0 },
            gcTimeMs = gc.map { it.collectionTime }.filter { it >= 0 }.takeIf { it.isNotEmpty() }?.sum(),
            activeConnections = app.databaseFactory.activeConnections,
            maxConnections = app.config.databasePoolSize,
            waitingConnections = app.databaseFactory.waitingConnections,
            activeStreams = app.metrics.activeStreams.get(),
            pendingWrites = outbox.pendingCount(),
            unpersistedWrites = outbox.unpersistedCount(),
            oldestPendingMs = outbox.oldestPendingMillis(),
            storageReady = outbox.storageReady,
            diskFreeBytes = withContext(Dispatchers.IO) {
                try {
                    Files.getFileStore(app.config.durableWriteDirectory).usableSpace
                } catch (_: IOException) {
                    null
                }
            },
        ))
    }
}

/** JVM 与网关状态的瞬时读数。GC 时间按 JVM 启动以来的累计毫秒数给出。 */
@Serializable
internal data class RuntimeStatusResponse(
    val sampledAt: Long,
    val uptimeMs: Long,
    val heapUsedBytes: Long,
    val heapMaxBytes: Long?,
    val gcTimeMs: Long?,
    val activeConnections: Int,
    val maxConnections: Int,
    val waitingConnections: Int,
    val activeStreams: Int,
    val pendingWrites: Int,
    val unpersistedWrites: Int,
    val oldestPendingMs: Long,
    val storageReady: Boolean,
    val diskFreeBytes: Long?,
)
