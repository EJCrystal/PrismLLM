package dev.soven.prismllm.api

import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.shared.error.badRequest
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** 当前周期与上一周期共用筛选条件，环比模式跳过分组和时序查询。 */
internal fun Route.usageReportRoutes(app: GatewayApplication) {
    get("/usage-report") {
        call.requireAdmin(app)
        val now = System.currentTimeMillis()
        val to = call.queryLongOrNull("to") ?: now
        val from = call.queryLongOrNull("from") ?: (to - 7 * 86_400_000L)
        if (from > to) throw badRequest("invalid_report_range", "报表开始时间不能晚于结束时间")
        if (to - from !in 0L..30 * 86_400_000L) throw badRequest("invalid_report_range", "报表时间范围不能超过 30 天")
        val summaryOnly = call.request.queryParameters["summaryOnly"]?.let {
            it.toBooleanStrictOrNull() ?: throw badRequest("invalid_summary_only", "summaryOnly 必须是 true 或 false")
        } ?: false
        val report = app.requestLogRepository.report(
            UsageReportQuery(
                from = from,
                to = to,
                clientKeyId = call.request.queryParameters["clientKeyId"]?.takeIf { it.isNotBlank() },
                channelId = call.request.queryParameters["channelId"]?.takeIf { it.isNotBlank() },
                model = call.request.queryParameters["model"]?.takeIf { it.isNotBlank() },
                protocol = call.request.queryParameters["protocol"]?.takeIf { it.isNotBlank() },
                timezoneOffsetMinutes = call.queryInt("timezoneOffsetMinutes", default = 0, min = -840, max = 840),
            ),
            summaryOnly = summaryOnly,
        )
        call.respond(report.toResponse())
    }
}
