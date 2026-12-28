package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.ResponsesOutcome
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.proxy.extractModelTestResponseText
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

internal class InvalidProbeResponse : Exception()

/** 只在管理员显式选择完整检测时多轮调用。固定工具仅回送常量，不解析或执行上游指令。 */
internal suspend fun probeSession(
    upstream: ResponsesUpstream, create: JsonObject, full: Boolean, phase: (String) -> Unit,
): JsonObject {
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun JsonObject.id(key: String) = text(key)?.takeIf { it.length in 1..512 } ?: throw InvalidProbeResponse()
    fun send(json: JsonObject) = upstream.send(json.toString().encodeToByteArray())
    var remaining = 4 * 1024 * 1024
    suspend fun turn(request: JsonObject, cancel: Boolean = false): JsonObject {
        send(request)
        var id: String? = null
        for (raw in upstream.events) {
            remaining -= raw.encodeToByteArray().size
            if (remaining < 0) throw InvalidProbeResponse()
            val frame = Json.parseToJsonElement(raw).jsonObject
            val response = frame["response"] as? JsonObject
            val type = frame.text("type") ?: throw InvalidProbeResponse()
            when (ResponsesOutcome.fromEvent(frame)) {
                null -> if (type == "response.created") {
                    if (id != null) throw InvalidProbeResponse()
                    id = response?.id("id") ?: throw InvalidProbeResponse()
                    if (cancel) send(buildJsonObject { put("type", "response.cancel"); put("response_id", id) })
                }
                ResponsesOutcome.COMPLETED -> {
                    if (cancel || response == null || (id != null && id != response.id("id")) ||
                        !validProbeResponse(GatewayProtocol.RESPONSES, response)) throw InvalidProbeResponse()
                    return response
                }
                ResponsesOutcome.CANCELLED -> {
                    if (!cancel || id == null || response == null || response.id("id") != id) throw InvalidProbeResponse()
                    return response
                }
                ResponsesOutcome.FAILED, ResponsesOutcome.INCOMPLETE -> throw InvalidProbeResponse()
            }
        }
        throw InvalidProbeResponse()
    }
    phase("单轮生成")
    val first = turn(create)
    if (!full) return first
    if (extractModelTestResponseText(GatewayProtocol.RESPONSES, first).isNullOrBlank()) throw InvalidProbeResponse()
    phase("空闲后续接与工具调用")
    delay(2_000)
    val tool = turn(buildJsonObject {
        create.forEach { (key, value) -> put(key, value) }
        put("previous_response_id", first.id("id"))
        put("input", "Call prism_probe once.")
        put("tool_choice", "required")
        put("parallel_tool_calls", false)
        putJsonArray("tools") {
            addJsonObject {
                put("type", "function")
                put("name", "prism_probe")
                putJsonObject("parameters") { put("type", "object"); putJsonObject("properties") {} }
            }
        }
    })
    val call = (tool["output"] as? JsonArray)?.filterIsInstance<JsonObject>()?.singleOrNull {
        it.text("type") == "function_call" && it.text("name") == "prism_probe"
    } ?: throw InvalidProbeResponse()
    phase("工具结果回传")
    turn(buildJsonObject {
        create.forEach { (key, value) -> put(key, value) }
        put("previous_response_id", tool.id("id"))
        putJsonArray("input") {
            addJsonObject {
                put("type", "function_call_output")
                put("call_id", call.id("call_id"))
                put("output", "OK")
            }
        }
    })
    phase("主动取消")
    turn(JsonObject(create + ("input" to JsonPrimitive("Count from 1 to 100."))), cancel = true)
    return first
}
