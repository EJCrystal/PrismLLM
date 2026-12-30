package dev.soven.prismllm.api

import dev.soven.prismllm.requestlog.domain.RequestLogQuery
import dev.soven.prismllm.shared.error.badRequest
import io.ktor.server.application.ApplicationCall

internal fun ApplicationCall.requestLogQuery(): RequestLogQuery {
    fun value(name: String) = request.queryParameters[name]?.trim()?.takeIf { it.isNotEmpty() }
    fun timestamp(name: String): Long? = value(name)?.let {
        it.toLongOrNull()?.takeIf { parsed -> parsed >= 0 }
            ?: throw badRequest("invalid_log_query", "日志时间参数无效")
    }
    val from = timestamp("from")
    val to = timestamp("to")
    if (from != null && to != null && from >= to) throw badRequest("invalid_log_query", "开始时间必须早于结束时间")
    val httpStatus = value("httpStatus")
    if (httpStatus != null && httpStatus !in setOf("2xx", "4xx_5xx") && httpStatus.toIntOrNull() !in 100..599) {
        throw badRequest("invalid_log_query", "HTTP 状态筛选无效")
    }
    val outcome = value("outcome")
    if (outcome != null && outcome !in setOf("success", "recovered", "failed", "cancelled", "other", "abnormal")) {
        throw badRequest("invalid_log_query", "请求结果筛选无效")
    }
    val keyword = value("q")
    if (keyword != null && keyword.length > 2000) throw badRequest("invalid_log_query", "搜索关键词不能超过 2000 个字符")
    fun identifier(name: String, limit: Int) = value(name)?.also {
        if (it.length > limit || '\u0000' in it) throw badRequest("invalid_log_query", "$name 参数无效")
    }
    val logId = value("logId")?.let {
        it.toLongOrNull()?.takeIf { id -> id > 0 } ?: throw badRequest("invalid_log_query", "日志 ID 无效")
    }
    val failedChannel = identifier("failedAttemptChannel", 36)
    if (failedChannel == null && listOf("attemptError", "attemptModel", "attemptKeyId").any { value(it) != null }) {
        throw badRequest("invalid_log_query", "筛选失败尝试需要指定渠道")
    }
    return RequestLogQuery(
        logId = logId, failedAttemptChannel = failedChannel, attemptError = identifier("attemptError", 200),
        attemptModel = identifier("attemptModel", 200), attemptKeyId = identifier("attemptKeyId", 36),
        from = from, to = to, keyword = keyword, channelId = value("channelId"), model = value("model"),
        httpStatus = httpStatus, outcome = outcome, requestId = identifier("requestId", 64), traceId = identifier("traceId", 32),
        clientKeyId = identifier("clientKeyId", 36), upstreamModel = identifier("upstreamModel", 200),
        protocol = identifier("protocol", 64), errorCode = identifier("errorCode", 100),
    )
}
