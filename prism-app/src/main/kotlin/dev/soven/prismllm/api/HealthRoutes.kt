package dev.soven.prismllm.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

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
        val storageReady = app.durableWriteOutbox.storageReady
        val databaseReady = !app.shuttingDown && storageReady && app.databaseFactory.ping()
        val shuttingDown = app.shuttingDown
        if (shuttingDown || storageReady) app.metrics.databaseReady(databaseReady && !shuttingDown)
        when {
            shuttingDown -> call.respondText("shutting down", status = HttpStatusCode.ServiceUnavailable)
            !storageReady || !app.durableWriteOutbox.storageReady ->
                call.respondText("durable storage unavailable", status = HttpStatusCode.ServiceUnavailable)
            !databaseReady -> call.respondText("database unavailable", status = HttpStatusCode.ServiceUnavailable)
            else -> call.respondText("ok")
        }
    }
    get("/metrics") {
        call.respondText(app.metrics.scrape(), ContentType.parse("text/plain; version=0.0.4"))
    }
}
