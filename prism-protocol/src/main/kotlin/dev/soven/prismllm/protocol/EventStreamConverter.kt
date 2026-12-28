package dev.soven.prismllm.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

public const val MAX_PROTOCOL_EVENT_BYTES = 1024 * 1024

internal class EventStreamConverter(
    private val decoder: StreamDecoder,
    private val encoder: StreamEncoder,
    private val carry: ReasoningCarryStore? = null,
) : ProtocolStreamConverter {
    override var failed: Boolean = false
        private set
    private val dataLines = mutableListOf<String>()
    private val pendingSealed = mutableListOf<JsonObject>()
    private var pendingBytes = 0
    private var finished = false
    private var pendingFinish: StreamEvent? = null
    private var lastId = "response_"+System.currentTimeMillis()

    private var singleLineJson: JsonObject? = null

    override fun feed(line: String): List<String> = feed(line, null)

    override fun feed(line: String, parsed: JsonObject?): List<String> {
        if (finished) return emptyList()
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return flushEvent()
        if (trimmed.startsWith("data:")) {
            val data = trimmed.removePrefix("data:").trimStart()
            val separatorBytes = if (dataLines.isEmpty()) 0 else 1
            if (data.length > MAX_PROTOCOL_EVENT_BYTES - pendingBytes - separatorBytes) {
                return fail("上游流单个事件超过大小上限")
            }
            val nextBytes = data.toByteArray(Charsets.UTF_8).size + separatorBytes
            if (nextBytes > MAX_PROTOCOL_EVENT_BYTES - pendingBytes) {
                return fail("上游流单个事件超过大小上限")
            }
            pendingBytes += nextBytes
            singleLineJson = if (dataLines.isEmpty()) parsed else null
            dataLines += data
            if (dataLines.size == 1 && dataLines.first() == "[DONE]") return flushEvent()
        }
        return emptyList()
    }

    override fun finish(): List<String> {
        if (finished) return emptyList()
        val lines = flushEvent().toMutableList()
        if (!finished) {
            pendingFinish?.let { lines += complete(it) }
            finished = true
        }
        return lines
    }

    private fun flushEvent(): List<String> {
        if (dataLines.isEmpty()) return emptyList()
        val parsed = singleLineJson
        singleLineJson = null
        val payload = if (dataLines.size == 1) dataLines.first() else dataLines.joinToString("\n")
        dataLines.clear()
        pendingBytes = 0
        if (payload == "[DONE]") return complete(pendingFinish ?: StreamEvent(lastId, finishReason = FinishReason.STOP))
        val json = parsed ?: runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return fail("上游流返回了无法解析的 JSON 帧")
        return decoder.decode(json).flatMap { raw ->
            if (finished) return@flatMap emptyList()
            val event = carrySealedReasoning(raw)
            lastId = event.id
            when {
                event.error != null -> fail(event.error)
                event.done -> complete(pendingFinish ?: event)
                event.finishReason != null -> {
                    pendingFinish = event.copy(
                        content = null, refusal = null, thinking = null, thinkingSignature = null, thinkingStart = false,
                        sealedReasoning = null, toolCalls = emptyList(),
                    )
                    if (event.content != null || event.thinking != null || event.thinkingSignature != null || event.refusal != null || event.toolCalls.isNotEmpty()) {
                        encoder.emit(event.copy(finishReason = null), decoder.usage)
                    }
                    else emptyList()
                }
                else -> encoder.emit(event, decoder.usage)
            }
        }
    }

    /**
     * 密封推理与 Gemini thoughtSignature 的跨轮携带：
     * - Responses 密封推理先攒着，等下一个带 ID 的工具调用出现时挂到它的 ID 上（对齐 magpie 的 carryReasoning）；
     * - Gemini functionCall 自带的 thoughtSignature 单独挂在对应 tool call 的 ID 上，避免 Anthropic/Chat 协议丢失。
     */
    private fun carrySealedReasoning(event: StreamEvent): StreamEvent {
        event.sealedReasoning?.let { pendingSealed += it }
        if (event.toolCalls.isEmpty()) return event
        val hasPendingSealed = pendingSealed.isNotEmpty()
        val hasToolSignature = event.toolCalls.any { !it.thoughtSignature.isNullOrEmpty() }
        if (!hasPendingSealed && !hasToolSignature) return event
        val items = if (hasPendingSealed) pendingSealed.toList() else emptyList()
        var attachedSealed = false
        var changed = false
        val calls = event.toolCalls.map { call ->
            var nextId = call.id
            if (hasPendingSealed && !attachedSealed && !nextId.isNullOrEmpty()) {
                attachedSealed = true
                pendingSealed.clear()
                nextId = ReasoningCarry.attach(nextId, items, carry)
            }
            val sig = call.thoughtSignature
            if (!sig.isNullOrEmpty() && !nextId.isNullOrEmpty()) {
                nextId = ReasoningCarry.attachThoughtSignature(nextId, sig, carry)
            }
            if (nextId != call.id) {
                changed = true
                call.copy(id = nextId)
            } else {
                call
            }
        }
        return if (changed) event.copy(toolCalls = calls) else event
    }

    private fun complete(event: StreamEvent): List<String> {
        finished = true
        pendingFinish = null
        pendingSealed.clear()
        return encoder.emit(event.copy(finishReason = event.finishReason ?: FinishReason.STOP, done = false), decoder.usage) + encoder.terminalLines()
    }

    override fun fail(message: String): List<String> {
        if (finished) return emptyList()
        finished = true
        failed = true
        pendingFinish = null
        dataLines.clear()
        pendingBytes = 0
        return encoder.error(message, lastId)
    }
}
