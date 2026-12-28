package dev.soven.prismllm.protocol

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Responses 的生成结果。流式事件只有到达终止帧时才产生结果。 */
public enum class ResponsesOutcome {
    COMPLETED, FAILED, INCOMPLETE, CANCELLED;

    public companion object {
        /** 兼容仅提供输出、不带 status 的上游。显式错误不能被成功事件名覆盖。 */
        public fun fromBody(body: JsonObject): ResponsesOutcome = when (body.string("status")) {
            "cancelled", "canceled" -> CANCELLED
            "incomplete", "queued", "in_progress" -> INCOMPLETE
            null, "completed" -> if (body.hasError() || body.string("type") == "error") FAILED else COMPLETED
            else -> FAILED
        }

        public fun fromEvent(event: JsonObject): ResponsesOutcome? = when (event.string("type")) {
            "error", "response.failed" -> FAILED
            "response.incomplete" -> INCOMPLETE
            "response.cancelled", "response.canceled" -> CANCELLED
            "response.completed", "response.done" -> if (event.hasError()) FAILED
                else fromBody(event["response"] as? JsonObject ?: event)
            else -> null
        }

        private fun JsonObject.hasError() = this["error"]?.let { it != JsonNull } == true
    }
}
