package dev.soven.prismllm.api

import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.error.notFound
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

/** 请求日志的查询、保留策略与正文压缩管理。 */
internal fun Route.requestLogRoutes(app: GatewayApplication) {
    get("/request-logs") {
        call.requireAdmin(app)
        val limit = call.queryInt("limit", default = 100, min = 1, max = 1000)
        val beforeId = call.queryLongOrNull("beforeId")
        call.respond(app.requestLogRepository.listForDisplay(limit, beforeId, call.requestLogQuery()).map { it.toResponse() })
    }

    get("/request-logs/{id}/body") {
        call.requireAdmin(app)
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw badRequest("invalid_request_log_id", "请求日志 ID 无效")
        val body = app.requestLogRepository.findRequestBody(id)
            ?: throw notFound("request_body_not_recorded", "该请求没有已保存的请求正文")
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(RequestLogBodyResponse(body))
    }

    get("/request-logs/filter-options") {
        call.requireAdmin(app)
        call.respond(app.requestLogRepository.filterOptions(call.requestLogQuery()))
    }

    get("/request-log-retention") {
        call.requireAdmin(app)
        call.respond(
            app.logRetentionService.currentPolicy().toResponse(
                System.currentTimeMillis(), app.retentionSettingsRepository.isRequestBodyLoggingEnabled(),
                app.retentionSettingsRepository.requestBodyLogLimitBytes() / 1024,
            ),
        )
    }

    put("/request-log-retention") {
        call.requireAdmin(app)
        val request = call.receive<UpdateRetentionPolicyRequest>()
        request.requestBodyLogLimitKiB?.let {
            if (it !in 64..2_048) throw badRequest("invalid_request_body_log_limit", "请求正文日志上限必须在 64..2048 KiB 之间")
        }
        request.retentionDays?.let {
            if (it !in 1..3650) throw badRequest("invalid_retention_days", "请求日志保留天数必须在 1 到 3650 之间")
        }
        app.updateLogCleanupEnabled(
            enabled = request.cleanupEnabled,
            requestBodyLoggingEnabled = request.requestBodyLoggingEnabled,
            requestBodyLogLimitKiB = request.requestBodyLogLimitKiB,
            retentionDays = request.retentionDays,
            dailyCleanupTime = request.dailyCleanupTime,
            dailyCleanupTimezone = request.dailyCleanupTimezone,
        )
        call.respond(
            app.logRetentionService.currentPolicy().toResponse(
                System.currentTimeMillis(), app.retentionSettingsRepository.isRequestBodyLoggingEnabled(),
                app.retentionSettingsRepository.requestBodyLogLimitBytes() / 1024,
            ),
        )
    }

    post("/request-log-retention/cleanup") {
        call.requireAdmin(app)
        val deleted = app.logRetentionService.cleanExpired()
        call.respond(deleted.toResponse())
    }

    get("/request-log-bodies/compression") {
        call.requireAdmin(app)
        call.response.headers.append("Cache-Control", "no-store")
        call.respond(app.requestBodyCompressionService.status().toResponse())
    }

    post("/request-log-bodies/compression/verify") {
        call.requireAdmin(app)
        val status = app.startRequestBodyCompression(
            RequestBodyCompressionMode.VERIFY,
            call.queryInt("batchSize", default = 10, min = 1, max = 100),
            call.queryLongOrNull("pauseMs")?.coerceIn(0, 5_000) ?: 50,
        )
        call.respond(HttpStatusCode.Accepted, status.toResponse())
    }

    post("/request-log-bodies/compression/start") {
        call.requireAdmin(app)
        val status = app.startRequestBodyCompression(
            RequestBodyCompressionMode.COMPRESS,
            call.queryInt("batchSize", default = 10, min = 1, max = 100),
            call.queryLongOrNull("pauseMs")?.coerceIn(0, 5_000) ?: 50,
        )
        call.respond(HttpStatusCode.Accepted, status.toResponse())
    }

    post("/request-log-bodies/compression/stop") {
        call.requireAdmin(app)
        call.respond(app.requestBodyCompressionService.stop().toResponse())
    }

    post("/request-log-bodies/compression/resume") {
        call.requireAdmin(app)
        val status = app.resumeRequestBodyCompression(
            call.queryInt("batchSize", default = 10, min = 1, max = 100),
            call.queryLongOrNull("pauseMs")?.coerceIn(0, 5_000) ?: 50,
        )
        call.respond(HttpStatusCode.Accepted, status.toResponse())
    }
}
