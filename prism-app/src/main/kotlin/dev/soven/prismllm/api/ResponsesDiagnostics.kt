package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.ResponsesOutcome
import kotlinx.serialization.json.JsonObject

private val diagnosticFields = setOf(
    "type", "id", "status", "error", "incomplete_details", "code", "message", "param", "sequence_number",
)

internal fun ProxyState.recordResponsesOutcome(outcome: ResponsesOutcome, json: JsonObject) {
    errorCode = when (outcome) {
        ResponsesOutcome.COMPLETED -> return
        ResponsesOutcome.CANCELLED -> "responses_cancelled"
        ResponsesOutcome.FAILED -> "responses_failed"
        ResponsesOutcome.INCOMPLETE -> "responses_incomplete"
    }
    if (outcome != ResponsesOutcome.CANCELLED) upstreamErrorBody = responsesDiagnosticPayload(json)
}

internal fun responsesDiagnosticPayload(root: JsonObject): String {
    // 非流式响应可能回显提示词与自定义元数据，只保留诊断所需字段。
    fun JsonObject.withoutContent() = JsonObject(filterKeys { it in diagnosticFields })
    val response = root["response"] as? JsonObject ?: return root.withoutContent().toString()
    return JsonObject(root.withoutContent() + ("response" to response.withoutContent())).toString()
}
