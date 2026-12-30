package dev.soven.prismllm.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

internal enum class Readiness(val description: String) {
    READY("ok"), SHUTTING_DOWN("shutting down"),
    STORAGE_UNAVAILABLE("durable storage unavailable"), DATABASE_UNAVAILABLE("database unavailable"),
}

internal suspend fun GatewayApplication.readiness(): Readiness {
    // 数据库探测可能挂起。返回后再取一次停机和存储快照，数据库指标只反映实际探测结果。
    val databaseReady = !shuttingDown && databaseFactory.ping()
    val storageReady = durableWriteOutbox.storageReady
    val stopping = shuttingDown
    metrics.databaseReady(databaseReady && !stopping)
    return when {
        stopping -> Readiness.SHUTTING_DOWN
        !storageReady -> Readiness.STORAGE_UNAVAILABLE
        !databaseReady -> Readiness.DATABASE_UNAVAILABLE
        else -> Readiness.READY
    }
}

/**
 * 健康检查与 Prometheus 指标端点。
 *
 * @author 文杰
 * @since 2026-10-21
 */
fun Route.healthRoutes(app: GatewayApplication) {
    get("/health/live") {
        call.respondText("ok")
    }
    get("/health/ready") {
        val readiness = app.readiness()
        val status = if (readiness == Readiness.READY) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
        call.respondText(readiness.description, status = status)
    }
    get("/metrics") {
        call.respondText(app.metrics.scrape(), ContentType.parse("text/plain; version=0.0.4"))
    }
}
