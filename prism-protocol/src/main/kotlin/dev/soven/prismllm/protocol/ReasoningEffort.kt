package dev.soven.prismllm.protocol

import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class RequestReasoning(val mode: ReasoningMode, val effort: String?, val validEffort: Boolean)

/**
 * 从调用方请求中提取推理强度。
 *
 * Chat Completions 读取顶层 `reasoning_effort`；Responses API 读取最近一次配置更新或顶层 `reasoning.effort`；
 * Messages 协议读取 `output_config.effort`、`thinking.effort`，或根据 `thinking.budget_tokens` 换算；
 * Gemini 协议读取 `generationConfig.thinkingConfig.thinkingLevel`。
 *
 * 字段缺失时返回 null，由界面显示为未设置，不推测上游默认值。
 *
 * @author 文杰
 * @since 2026-10-22
 */
object ReasoningEffort {
    private const val MAX_LENGTH = 40
    val knownEfforts = setOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

    fun hasKnownRequestEffort(request: JsonObject, protocol: GatewayProtocol): Boolean =
        inspect(request, protocol).validEffort

    fun fromRequest(request: JsonObject, protocol: GatewayProtocol): String? = inspect(request, protocol).effort

    fun inspect(request: JsonObject, protocol: GatewayProtocol): RequestReasoning {
        val settings = if (protocol == GatewayProtocol.RESPONSES) request.responsesReasoning() else null
        val valid = explicitEffortFields(request, protocol, settings).all { value ->
            if (value == JsonNull) {
                true
            } else {
                val effort = (value as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.contentOrNull
                effort != null && effort == effort.trim() &&
                    (effort.lowercase() in knownEfforts || ReasoningMode.effortAlias(effort, protocol) != null)
            }
        }

        val raw = when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> request["reasoning_effort"]
            GatewayProtocol.RESPONSES -> settings?.get("effort")
            GatewayProtocol.MESSAGES -> request.thinkingEffort()?.let { JsonPrimitive(it) }
            GatewayProtocol.GEMINI -> ((request["generationConfig"] as? JsonObject)
                ?.get("thinkingConfig") as? JsonObject)?.get("thinkingLevel")
        }
        val effort = (raw as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?.takeUnless { ReasoningMode.effortAlias(it, protocol) != null }
            ?.trim()
            ?.take(MAX_LENGTH)
            ?.takeIf { it.isNotEmpty() }
        return RequestReasoning(ReasoningMode.resolve(request, protocol, settings), effort, valid)
    }

    private fun explicitEffortFields(
        request: JsonObject, protocol: GatewayProtocol, settings: JsonObject?,
    ): List<JsonElement> = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> listOfNotNull(request["reasoning_effort"])
        GatewayProtocol.RESPONSES -> listOfNotNull(
            (request["reasoning"] as? JsonObject)?.get("effort"),
            settings?.takeUnless { it === request["reasoning"] }?.get("effort"),
        )
        GatewayProtocol.MESSAGES -> listOfNotNull(
            (request["output_config"] as? JsonObject)?.get("effort"),
            (request["thinking"] as? JsonObject)?.get("effort"),
        )
        GatewayProtocol.GEMINI -> listOfNotNull(
            ((request["generationConfig"] as? JsonObject)?.get("thinkingConfig") as? JsonObject)
                ?.get("thinkingLevel"),
        )
    }
}
