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
    val reachable = !shuttingDown && databaseFactory.ping()
    // 探测是挂起点，在它之后一次性采样。存储独立上报，数据库指标取同一快照中的实测值。
    val snapshot = ReadinessSnapshot(shuttingDown, durableWriteOutbox.storageReady, reachable)
    metrics.databaseReady(snapshot.databaseAvailable)
    return snapshot.status
}

private class ReadinessSnapshot(stopping: Boolean, storageAvailable: Boolean, databaseReachable: Boolean) {
    val databaseAvailable = databaseReachable && !stopping
    val status = when {
        stopping -> Readiness.SHUTTING_DOWN
        !storageAvailable -> Readiness.STORAGE_UNAVAILABLE
        !databaseAvailable -> Readiness.DATABASE_UNAVAILABLE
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
