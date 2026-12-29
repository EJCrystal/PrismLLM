package dev.soven.prismllm.proxy

import dev.soven.prismllm.protocol.ReasoningMode
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Codex 将本轮设置写入 client_metadata，并在请求头中提供兼容副本。 */
internal class CodexTurnMetadata(header: (String) -> String?, body: JsonObject) {
    val threadId: String?
    private val bodyEffort: String?
    private val headerEffort: String?

    init {
        val rawHeader = header(KEY)
        val rawBody = (body["client_metadata"] as? JsonObject)?.get(KEY)
        val text = rawBody.stringValue()
        val headerTurn = parse(rawHeader, HEADER_LIMIT)
        val bodyTurn = when {
            rawBody is JsonObject -> Fields(effort = rawBody["reasoning_effort"])
            text == rawHeader && headerTurn != null -> headerTurn
            else -> parse(text, BODY_LIMIT)
        }
        // 会话变量沿用原有的请求头优先级和长度限制。
        val identity = if (rawHeader == null && text != null && text.length <= HEADER_LIMIT) bodyTurn else headerTurn
        threadId = identity?.threadId.stringValue()?.trim()?.takeIf { it.length in 1..128 }
        bodyEffort = bodyTurn?.effort.stringValue()
        headerEffort = headerTurn?.effort.stringValue()
    }

    /** 客户端 Ultra 只影响日志。协议转换、超时和工具处理仍以原生请求字段为准。 */
    fun logMode(protocol: GatewayProtocol, mode: ReasoningMode, allowHeader: Boolean): ReasoningMode {
        if (protocol != GatewayProtocol.RESPONSES || mode != ReasoningMode.STANDARD) return mode
        val effort = bodyEffort ?: headerEffort.takeIf { allowHeader }
        return if (effort.equals(ReasoningMode.ULTRA.value, ignoreCase = true)) ReasoningMode.ULTRA else mode
    }

    @Serializable
    private class Fields(
        @SerialName("thread_id") val threadId: JsonElement? = null,
        @SerialName("reasoning_effort") val effort: JsonElement? = null,
    )

    private companion object {
        const val KEY = "x-codex-turn-metadata"
        const val HEADER_LIMIT = 8192
        // Codex 正文还可能带有超出请求头限制的工具清单。跳过无关字段，限制内嵌 JSON 的解析开销。
        const val BODY_LIMIT = 256 * 1024
        val json = Json { ignoreUnknownKeys = true }

        fun parse(raw: String?, limit: Int): Fields? {
            if (raw == null || raw.length > limit) return null
            return try {
                json.decodeFromString<Fields>(raw)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun JsonElement?.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
