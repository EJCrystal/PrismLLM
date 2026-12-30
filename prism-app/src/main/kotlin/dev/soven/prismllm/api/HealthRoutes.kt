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
    val storageReady = durableWriteOutbox.storageReady
    val databaseReady = !shuttingDown && storageReady && databaseFactory.ping()
    val stopping = shuttingDown
    if (stopping || storageReady) metrics.databaseReady(databaseReady && !stopping)
    return when {
        stopping -> Readiness.SHUTTING_DOWN
        !storageReady || !durableWriteOutbox.storageReady -> Readiness.STORAGE_UNAVAILABLE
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
