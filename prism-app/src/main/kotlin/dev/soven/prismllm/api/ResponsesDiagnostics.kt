package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.ResponsesOutcome
import kotlinx.serialization.json.JsonObject

private val diagnosticFields = setOf(
    "type", "id", "status", "error", "incomplete_details", "code", "message", "param", "sequence_number",
)

internal fun ProxyState.recordResponsesOutcome(outcome: ResponsesOutcome, streamEvent: JsonObject? = null) {
    errorCode = when (outcome) {
        ResponsesOutcome.COMPLETED -> return
        ResponsesOutcome.CANCELLED -> "responses_cancelled"
        ResponsesOutcome.FAILED -> "responses_failed"
        ResponsesOutcome.INCOMPLETE -> "responses_incomplete"
    }
    if (streamEvent != null && outcome != ResponsesOutcome.CANCELLED) {
        upstreamErrorBody = responsesDiagnosticPayload(streamEvent)
    }
}

internal fun responsesDiagnosticPayload(root: JsonObject): String {
    // 流式错误事件可能携带生成输出与自定义元数据，只保留诊断所需字段。
    fun JsonObject.withoutContent() = JsonObject(filterKeys { it in diagnosticFields })
    val response = root["response"] as? JsonObject ?: return root.withoutContent().toString()
    return JsonObject(root.withoutContent() + ("response" to response.withoutContent())).toString()
}

/** 保留密钥规则原先可匹配的上游扩展字段，排除嵌套的正常生成输出。 */
internal fun responsesRulePayload(root: JsonObject, original: String): String {
    val response = root["response"] as? JsonObject ?: return original
    if ("output" !in response) return original
    return JsonObject(root + ("response" to JsonObject(response - "output"))).toString()
}
