package dev.soven.prismllm.protocol

import kotlinx.serialization.json.JsonObject

public const val MAX_PROTOCOL_EVENT_BYTES = 1024 * 1024

internal class EventStreamConverter(
    private val decoder: StreamDecoder,
    private val encoder: StreamEncoder,
    private val carry: ReasoningCarryStore? = null,
) : ProtocolStreamConverter {
    override var failed: Boolean = false
        private set
    private val data = SseEventBuffer(MAX_PROTOCOL_EVENT_BYTES)
    private val pendingSealed = mutableListOf<JsonObject>()
    private var finished = false
    private var pendingFinish: StreamEvent? = null
    private var lastId = "response_"+System.currentTimeMillis()

    override fun feed(line: String): List<String> = feed(line, null)

    override fun feed(line: String, parsed: JsonObject?): List<String> {
        if (finished) return emptyList()
        var previous = emptyList<String>()
        val event = try {
            previous = data.finishBefore(line)?.let(::feedEvent).orEmpty()
            if (finished) return previous
            data.feed(line, parsed)
        } catch (_: SseEventTooLargeException) {
            return previous + fail(SSE_EVENT_TOO_LARGE)
        }
        if (event == null) return previous
        val current = feedEvent(event)
        return if (previous.isEmpty()) current else previous + current
    }

    override fun finish(): List<String> {
        if (finished) return emptyList()
        val event = try {
            data.finish()
        } catch (_: SseEventTooLargeException) {
            return fail(SSE_EVENT_TOO_LARGE)
        }
        val lines = event?.let(::feedEvent).orEmpty().toMutableList()
        if (!finished) {
            pendingFinish?.let { lines += complete(it) }
            finished = true
        }
        return lines
    }

    override fun feedEvent(event: SseEvent): List<String> {
        if (finished) return emptyList()
        if (event.sizeBytes > MAX_PROTOCOL_EVENT_BYTES) return fail(SSE_EVENT_TOO_LARGE)
        if (event.payload == "[DONE]") return complete(pendingFinish ?: StreamEvent(lastId, finishReason = FinishReason.STOP))
        val json = event.typedJson ?: return fail("上游流返回了无法解析的 JSON 帧")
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
        data.clear()
        return encoder.error(message, lastId)
    }
}
