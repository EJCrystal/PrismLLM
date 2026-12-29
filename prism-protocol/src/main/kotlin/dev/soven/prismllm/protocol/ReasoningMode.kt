package dev.soven.prismllm.protocol

import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 请求明确表达的运行模式。仅凭 max、提示词、工具名或模型名无法判断客户端是否选了 Ultra。 */
enum class ReasoningMode(val value: String) {
    STANDARD("standard"),
    ULTRA("ultra"),
    PERSISTENT("persistent");

    companion object {
        /** 兼容部分客户端用 effort 传入模式名。仅用于识别，绝不改写原请求。 */
        internal fun effortAlias(effort: String?, protocol: GatewayProtocol): ReasoningMode? {
            if (protocol != GatewayProtocol.RESPONSES && protocol != GatewayProtocol.CHAT_COMPLETIONS) return null
            return when (effort?.lowercase()) {
                "ultra" -> ULTRA
                "persistent", "persistence" -> PERSISTENT
                // Codex 的 Persistent 预设在 Responses 请求中使用这个值。
                "disabled" -> PERSISTENT.takeIf { protocol == GatewayProtocol.RESPONSES }
                else -> null
            }
        }

        fun fromRequest(request: JsonObject, protocol: GatewayProtocol): ReasoningMode =
            resolve(request, protocol, if (protocol == GatewayProtocol.RESPONSES) request.responsesReasoning() else null)

        internal fun resolve(request: JsonObject, protocol: GatewayProtocol, reasoning: JsonObject?): ReasoningMode {
            if (protocol == GatewayProtocol.CHAT_COMPLETIONS) {
                return effortAlias(request.string("reasoning_effort"), protocol) ?: STANDARD
            }
            if (protocol != GatewayProtocol.RESPONSES) return STANDARD
            val experimental = reasoning?.get("experimental") as? JsonObject
            val persistent = experimental?.get("persistent") as? JsonObject
            val deadline = persistent?.get("deadline") as? JsonPrimitive
            if (deadline != null && deadline.isString && deadline.content.isNotBlank()) return PERSISTENT
            when (reasoning?.string("mode")?.lowercase()) {
                "persistent", "persistence" -> return PERSISTENT
                "ultra" -> return ULTRA
            }
            effortAlias(reasoning?.string("effort"), protocol)?.let { return it }
            val multiAgent = request["multi_agent"] as? JsonObject
            return if (multiAgent?.get("enabled") == JsonPrimitive(true)) ULTRA else STANDARD
        }
    }
}

/** Codex 可把首轮强度固定在顶层，通过 input 中的 configuration_update 切换后续推理设置。 */
internal fun JsonObject.responsesReasoning(): JsonObject? {
    val input = this["input"] as? JsonArray
    val update = input?.asReversed()?.firstNotNullOfOrNull { element ->
        val item = element as? JsonObject
        if (item?.string("type") == "configuration_update") item["reasoning"] as? JsonObject else null
    }
    return update ?: this["reasoning"] as? JsonObject
}
