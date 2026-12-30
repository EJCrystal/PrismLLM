package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.key.KeyRuleRequestAction
import dev.soven.prismllm.protocol.MAX_PROTOCOL_EVENT_BYTES
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.ProtocolConversionException
import dev.soven.prismllm.protocol.ResponsesOutcome
import dev.soven.prismllm.protocol.UsageParser
import dev.soven.prismllm.protocol.extractReportedModel
import dev.soven.prismllm.proxy.ChannelProxy
import dev.soven.prismllm.proxy.applyUpstreamCredential
import dev.soven.prismllm.proxy.parseRateLimitResetMs
import dev.soven.prismllm.resilience.CandidateCooldown
import dev.soven.prismllm.resilience.CooldownPermit
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.writeFully
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okio.utf8Size

/** 等待响应头和首数据共用一个超时。选中任一结果即解除计时，后续转发仍在 Ktor 回调内。 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun HttpStatement.executeStream(
    firstDataTimeoutMs: Long,
    handle: suspend (response: HttpResponse, firstDataReady: suspend () -> Unit) -> Unit,
) = supervisorScope {
    // 无缓冲交接保证超时获选后，读取方无法继续提交响应。
    val ready = Channel<Unit>()
    val request = async {
        execute { response ->
            try {
                handle(response) { ready.send(Unit) }
            } finally {
                // 读取失败时立即结束等待，保留 Ktor 清理连接前的原始错误。
                ready.close()
            }
        }
    }
    select<Unit> {
        ready.onReceiveCatching { }
        request.onJoin { } // 连接或响应头阶段失败，尚未进入回调。
        onTimeout(firstDataTimeoutMs) { throw upstreamDeadlineExceeded(retryable = true) }
    }
    request.await()
}

/** 转发流式响应，提交前保留候选切换能力，提交后只完成当前流。 */
internal suspend fun proxyStream(
    app: GatewayApplication,
    call: ApplicationCall,
    prepared: PreparedUpstreamRequest,
    candidate: RouteCandidate,
    permit: CooldownPermit,
    alias: String,
    startedAt: Long,
    attemptStartedNanos: Long,
    deadlineNanos: Long,
    state: ProxyState,
    protocol: GatewayProtocol,
    upstreamProtocol: GatewayProtocol,
    traceparent: String,
    allowUpstreamErrorFailover: Boolean,
) {
    val converter = ProtocolConversion.streamConverter(
        protocol,
        upstreamProtocol,
        alias,
        carry = app.reasoningCarryCache.scoped(candidate.channel.id),
    )

    val occupancySlot = app.upstreamOccupancy.begin(candidate.channel.id, candidate.credential.id, prepared.upstreamModel)
    try {
        withTimeout(remainingMs(deadlineNanos)) {
            withUpstreamClient(app, prepared.egressProxy, prepared.passthrough) { egressClient ->
                state.beginUpstreamCall(candidate, upstreamProtocol)
                egressClient.preparePost(prepared.upstreamUrl) {
                    applyPreparedRequest(prepared, call, upstreamProtocol, traceparent, stream = true)
                }.executeStream(app.config.firstTokenTimeoutMs) { response, firstDataReady ->
                    state.upstreamStatus = response.status.value
                    if (!response.status.isSuccess()) {
                        val errorText = readBoundedBody(response.bodyAsChannel(), app.config.upstreamBodyLimitBytes)
                        firstDataReady()
                        // 原始上游错误统一抛给 runAttempt 的外层处理，由它只执行一次密钥规则判定。
                        throw upstreamException(
                            response.status,
                            // Code Assist 的错误同样是 {"error": ...} 信封，解包后才能按 Gemini 错误识别。
                            errorText,
                            retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                            upstreamProtocol,
                            allowNativeMessagesError = protocol == upstreamProtocol,
                        )
                    }
                    val upstream = response.bodyAsChannel()
                    // 为 "data: " 预留 6 字节。转换器单独检查去掉前缀后的 1 MiB 正文上限。
                    val eventLimit = if (converter == null) {
                        maxOf(app.config.sseLineLimitBytes, app.config.upstreamBodyLimitBytes)
                    } else {
                        MAX_PROTOCOL_EVENT_BYTES + 6
                    }
                    val maxLineBytes = minOf(app.config.sseLineLimitBytes, eventLimit)
                    val reader = UpstreamSseReader(upstream, maxLineBytes, eventLimit)
                    val prefix = SsePrefix(app.config.ssePrefixLimitBytes)
                    val retryAfter = retryAfterMillis(response.headers[HttpHeaders.RetryAfter])
                    val firstData: StreamFrame
                    while (true) {
                        val next = reader.next() ?: throw GatewayError(
                            HttpStatusCode.BadGateway, "upstream_empty_stream", "上游没有返回流式数据", retryable = true,
                        )
                        val frame = StreamFrame(next, upstreamProtocol, retryAfter)
                        frame.recordMetadata(state)
                        if (frame.startsStream) {
                            firstData = frame
                            break
                        }
                        next.raw.lineSequence().forEach(prefix::add)
                        if (next.separator) prefix.add("")
                    }
                    firstDataReady()
                    firstData.checkBeforeCommit(app, candidate, state, allowUpstreamErrorFailover) { preserveBody ->
                        val body = if (preserveBody && converter == null) {
                            StringBuilder(": connected\n").apply {
                                prefix.lines.forEach { appendLine(it) }
                                appendLine(firstData.source.raw).appendLine()
                            }
                        } else null
                        reader.captureChatTail(state, deadlineNanos, body)
                        body?.toString()
                    }
                    state.committed = true
                    state.statusCode = HttpStatusCode.OK.value

                    val completion = CompletableDeferred<Unit>()
                    try {
                        if (state.streamError == null && !firstData.responsesFailed) {
                            call.forwardPassthroughResponseHeaders(candidate, protocol, response)
                        }
                        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                            try {
                                val writeLock = Mutex()
                                var lastWriteNanos = System.nanoTime()
                                suspend fun writeRawLine(line: String) {
                                    writeLock.withLock {
                                        val written = writeSseLine(line)
                                        state.liveTrace?.streamProgress(written.toLong())
                                        lastWriteNanos = System.nanoTime()
                                    }
                                }
                                coroutineScope {
                                    // 流提交后立刻写出一条 SSE 注释强制 flush 响应头，避免转换器过滤思考块期间
                                    // 长时间零字节输出触发 Netty 写超时或中间代理首包超时。
                                    writeRawLine(": connected")
                                    val keepaliveIntervalMs = sseKeepaliveIntervalMs
                                    val keepaliveJob = launch {
                                        while (isActive) {
                                            delay(keepaliveIntervalMs)
                                            val idleNs = System.nanoTime() - lastWriteNanos
                                            if (idleNs >= keepaliveIntervalMs * 1_000_000L) {
                                                writeLock.withLock {
                                                    if (System.nanoTime() - lastWriteNanos >= keepaliveIntervalMs * 1_000_000L) {
                                                        val written = writeSseLine(": keepalive")
                                                        state.liveTrace?.streamProgress(written.toLong(), markStreaming = false)
                                                        lastWriteNanos = System.nanoTime()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    try {
                                        var sawDone = false
                                        var streamFailure: GatewayError? = null
                                        // 前缀只保存原文，元数据已在提交前提取，避免重复解析或保留大量 JSON 对象。
                                        for (line in prefix.lines) {
                                            converter?.feed(line)?.forEach { writeRawLine(it) } ?: writeRawLine(line)
                                            if (converter?.failed == true) break
                                        }
                                        prefix.clear()
                                        suspend fun forward(frame: StreamFrame): Boolean {
                                            val event = frame.source.event
                                            if (converter == null) {
                                                writeRawLine(frame.source.raw)
                                                if (frame.source.separator) writeRawLine("")
                                            } else if (event != null) {
                                                converter.feedEvent(event).forEach { writeRawLine(it) }
                                            }
                                            if (frame.firstToken && converter?.failed != true) {
                                                recordFirstToken(state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
                                            }
                                            if (frame.done) {
                                                frame.markTerminalFailure(state)
                                                sawDone = true
                                            }
                                            return converter?.failed != true && (!frame.done || upstreamProtocol == GatewayProtocol.GEMINI)
                                        }
                                        if (converter?.failed != true && forward(firstData)) {
                                            while (true) {
                                                val next = try {
                                                    reader.next(app.config.idleTimeoutMs)
                                                } catch (e: TimeoutCancellationException) {
                                                    throw GatewayError(
                                                        HttpStatusCode.GatewayTimeout,
                                                        "upstream_timeout",
                                                        "上游流式响应空闲超时",
                                                        "timeout_error",
                                                    )
                                                } catch (e: GatewayError) {
                                                    if (e.code != "upstream_event_too_large") throw e
                                                    streamFailure = e
                                                    converter?.fail(e.message)?.forEach { writeRawLine(it) }
                                                    break
                                                } ?: break
                                                val frame = StreamFrame(next, upstreamProtocol, retryAfter)
                                                frame.recordMetadata(state)
                                                if (upstreamProtocol == GatewayProtocol.CHAT_COMPLETIONS && state.streamError == null) {
                                                    frame.error?.let(state::markChatFailed)
                                                }
                                                if (!forward(frame)) break
                                            }
                                        }
                                        converter?.finish()?.forEach { writeRawLine(it) }
                                        if (converter?.failed == true && state.errorCode == "chat_failed") {
                                            // 转换器已向调用方发出终止错误，只读取尾部用量，不能继续转发或重试。
                                            reader.captureChatTail(state, deadlineNanos)
                                        }
                                        if (converter?.failed == true && state.errorCode == null) {
                                            state.errorCode = "protocol_conversion_failed"
                                        }
                                        if (streamFailure != null) {
                                            completion.completeExceptionally(streamFailure)
                                        } else {
                                            if (!sawDone && state.errorCode == null) state.errorCode = "stream_interrupted"
                                            completion.complete(Unit)
                                        }
                                    } finally {
                                        keepaliveJob.cancel()
                                    }
                                }
                            } catch (e: Throwable) {
                                completion.completeExceptionally(e)
                                throw e
                            }
                        }
                        completion.await()
                    } catch (e: Throwable) {
                        upstream.cancel(e)
                        throw e
                    }
                }
            }
        }
    } catch (e: ChannelWriteException) {
        throw clientDisconnected()
    } catch (e: TimeoutCancellationException) {
        throw GatewayError(
            HttpStatusCode.GatewayTimeout,
            "upstream_timeout",
            "上游响应超时",
            "timeout_error",
            retryable = !state.committed,
        )
    } catch (e: ProtocolConversionException) {
        throw e
    } catch (e: GatewayError) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw transportFailure(state.committed)
    } finally {
        app.upstreamOccupancy.end(occupancySlot)
    }
}

internal suspend fun ByteWriteChannel.writeSseLine(line: String): Int {
    val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
    try {
        writeFully(bytes)
        flush()
    } catch (e: Exception) {
        if (e.isClientDisconnect()) throw clientDisconnected()
        throw e
    }
    return bytes.size
}

internal suspend fun proxyWebSocketTurn(
    app: GatewayApplication,
    turn: ResponsesWebSocketTurn,
    prepared: PreparedUpstreamRequest,
    candidate: RouteCandidate,
    permit: CooldownPermit,
    alias: String,
    startedAt: Long,
    attemptStartedNanos: Long,
    deadlineNanos: Long,
    state: ProxyState,
    traceparent: String,
) {
    val slot = app.upstreamOccupancy.begin(candidate.channel.id, candidate.credential.id, prepared.upstreamModel)
    try {
        withTimeout(remainingMs(deadlineNanos)) {
            state.beginUpstreamCall(candidate, GatewayProtocol.RESPONSES)
            turn.connection.exchange(turn, candidate, open = {
                val fields = checkNotNull(prepared.passthrough)
                val request = HttpRequestBuilder().apply {
                    url(prepared.upstreamUrl)
                    header("traceparent", traceparent)
                    applyUpstreamCredential(prepared.credential, prepared.authType)
                    fields.applyTo(this)
                }
                ResponsesUpstream(
                    request, prepared.egressProxy as ChannelProxy?, app.config.connectTimeoutMs,
                    fields.proxyQueryInterceptor, app.config.upstreamBodyLimitBytes,
                )
            }) { event, outcome ->
                state.committed = true
                state.upstreamStatus = HttpStatusCode.SwitchingProtocols.value
                val type = (event["type"] as? JsonPrimitive)?.content
                if (outcome != null || type?.endsWith(".delta") == true) {
                    recordFirstToken(state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
                }
                state.recordStreamMetadata(event, GatewayProtocol.RESPONSES)
                if (outcome != null) state.recordResponsesStreamOutcome(outcome, event, event.toString())
            }
        }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw upstreamDeadlineExceeded()
    } finally {
        app.upstreamOccupancy.end(slot)
    }
}

private fun recordFirstToken(
    state: ProxyState, startedAt: Long, attemptStartedNanos: Long, app: GatewayApplication,
    alias: String, candidate: RouteCandidate, permit: CooldownPermit,
) {
    if (state.firstTokenMs == null) {
        val nowNanos = System.nanoTime()
        state.firstTokenMs = (nowNanos - startedAt) / 1_000_000
        app.metrics.firstToken(alias, candidate.channel.name, state.firstTokenMs!!)
        // 首 token 软阈值按本次尝试计时：快速兜底不应继承前面候选撞掉的秒数。
        val attemptFirstTokenMs = (nowNanos - attemptStartedNanos) / 1_000_000
        state.attemptFirstTokenMs = attemptFirstTokenMs
        state.liveTrace?.firstToken(state.firstTokenMs ?: attemptFirstTokenMs, attemptFirstTokenMs)
        if (app.candidateCooldown.recordFirstToken(permit, attemptFirstTokenMs)) {
            app.metrics.upstreamCooldownStarted(
                candidate.channel.name,
                CandidateCooldown.REASON_TTFT_SLOW,
            )
        }
    }
}

/** 错误事件已完整读取。只短暂收取随后的用量和结束帧，避免心跳流拖住结算或下一候选。 */
private suspend fun UpstreamSseReader.captureChatTail(
    state: ProxyState,
    deadlineNanos: Long,
    body: StringBuilder? = null,
) {
    // 至多使用剩余预算的一成。心跳和空行只占用字节、时间预算，不挤占用量事件。
    withTimeoutOrNull(minOf(100L, remainingMs(deadlineNanos) / 10)) {
        var remainingBytes = 64 * 1024L
        while (remainingBytes > 0) {
            ensureActive()
            val frame = try {
                next()
            } catch (e: GatewayError) {
                if (e.code != "upstream_event_too_large") throw e
                break
            } catch (_: IOException) {
                break
            } ?: break
            remainingBytes -= frame.raw.utf8Size() + if (frame.separator) 2 else 1
            if (remainingBytes < 0) break
            body?.appendLine(frame.raw)
            if (frame.separator) body?.appendLine()
            val event = frame.event ?: continue
            if (event.payload == "[DONE]") break
            // Chat 失败已确定。后续错误或完成帧仅采纳其上报的 usage，不覆盖原始错误、模型或客户端结果。
            val usage = event.json?.let(UsageParser::fromJson) ?: continue
            state.recordStreamUsage(usage, GatewayProtocol.CHAT_COMPLETIONS)
        }
    }
}

private fun ProxyState.recordStreamMetadata(json: JsonObject, protocol: GatewayProtocol) {
    extractReportedModel(protocol, json)?.let { upstreamReportedModel = it }
    val reported = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> UsageParser.fromJson(json)
        GatewayProtocol.RESPONSES -> UsageParser.fromResponsesJson(json)
        GatewayProtocol.MESSAGES -> UsageParser.fromAnthropicJson(json)
        GatewayProtocol.GEMINI -> UsageParser.fromGeminiJson(json)
    }
    if (reported != null) recordStreamUsage(reported, protocol)
}

private fun ProxyState.recordStreamUsage(reported: Usage, protocol: GatewayProtocol) {
    attemptUsage = attemptUsage?.mergeWith(reported, protocol) ?: reported
    liveTrace?.updateUsage(addUsage(usage, attemptUsage))
}

/** 元数据与终态按完整事件判断，原生转发使用原文。 */
private class StreamFrame(
    val source: UpstreamSseReader.Frame,
    private val protocol: GatewayProtocol,
    retryAfterMs: Long?,
) {
    val payload = source.event?.payload
    val json = source.event?.typedJson
    val type = (json?.get("type") as? JsonPrimitive)?.contentOrNull
    val outcome = if (protocol == GatewayProtocol.RESPONSES) json?.let(ResponsesOutcome::fromEvent) else null
    val responsesFailed get() = outcome != null && outcome != ResponsesOutcome.COMPLETED
    val error = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> if (json != null && payload != null) chatEnvelopeError(json, retryAfterMs, payload) else null
        GatewayProtocol.RESPONSES -> responsesStreamException(this, retryAfterMs)
        GatewayProtocol.MESSAGES -> if (type == "error") anthropicStreamException(this, retryAfterMs) else null
        GatewayProtocol.GEMINI -> if (json?.get("error") is JsonObject) geminiStreamException(this, retryAfterMs) else null
    }
    val done = payload == "[DONE]" || when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> false
        GatewayProtocol.RESPONSES -> outcome != null
        GatewayProtocol.MESSAGES -> type == "message_stop" || type == "error"
        GatewayProtocol.GEMINI -> json != null && isGeminiStreamTerminal(json)
    }
    val firstToken = !payload.isNullOrEmpty() && payload != "[DONE]" && when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> true
        GatewayProtocol.RESPONSES -> outcome != null || type?.endsWith(".delta") == true
        GatewayProtocol.MESSAGES -> type == "content_block_start" || type == "content_block_delta"
        GatewayProtocol.GEMINI -> isFirstGeminiToken(json)
    }
    val startsStream = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> payload != null
        GatewayProtocol.RESPONSES -> firstToken
        else -> firstToken || done
    }

    fun recordMetadata(state: ProxyState) {
        if (json != null) state.recordStreamMetadata(json, protocol)
    }

    suspend fun checkBeforeCommit(
        app: GatewayApplication,
        candidate: RouteCandidate,
        state: ProxyState,
        canFailOver: Boolean,
        onChatRetry: suspend (preserveBody: Boolean) -> String?,
    ) {
        val raw = error ?: return
        if (protocol == GatewayProtocol.CHAT_COMPLETIONS) {
            handleChatError(app, candidate, state, raw, canFailOver, onRetry = onChatRetry)
            return
        }
        val (error, action) = resolveRequestRuleAction(app, candidate, raw, state)
        state.streamError = error
        val responsesLimit = protocol == GatewayProtocol.RESPONSES && error.upstreamStatus == 429
        val abort = when (action) {
            KeyRuleRequestAction.FAILOVER -> true
            KeyRuleRequestAction.FAIL_FAST -> responsesLimit
            KeyRuleRequestAction.DEFAULT -> (canFailOver || responsesLimit) && error.retryable
        }
        if (abort) throw error
    }

    fun markTerminalFailure(state: ProxyState) {
        // 首帧已应用请求级规则，后续失败帧仅供诊断与冷却，不再触发候选切换。
        if (state.streamError == null) state.streamError = error
        when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> Unit
            GatewayProtocol.RESPONSES -> if (outcome != null && json != null && payload != null) {
                state.recordResponsesStreamOutcome(outcome, json, payload)
            }
            GatewayProtocol.MESSAGES -> if (type == "error") {
                state.errorCode = "messages_failed"
                state.upstreamErrorBody = payload
            }
            GatewayProtocol.GEMINI -> if (error != null) {
                state.errorCode = "gemini_failed"
                state.upstreamErrorBody = payload
            }
        }
    }
}

private fun anthropicStreamException(frame: StreamFrame, retryAfterMs: Long?): GatewayError {
    val payload = frame.payload.orEmpty()
    val type = ((frame.json?.get("error") as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
    val status = when (type) {
        "invalid_request_error" -> HttpStatusCode.BadRequest
        "authentication_error" -> HttpStatusCode.Unauthorized
        "permission_error" -> HttpStatusCode.Forbidden
        "not_found_error" -> HttpStatusCode.NotFound
        "rate_limit_error" -> HttpStatusCode.TooManyRequests
        "overloaded_error" -> HttpStatusCode(529, "Overloaded")
        else -> HttpStatusCode.InternalServerError
    }
    return upstreamException(status, payload, retryAfterMs, GatewayProtocol.MESSAGES)
}

private fun responsesStreamException(frame: StreamFrame, retryAfterMs: Long?): GatewayError? {
    if (frame.outcome != ResponsesOutcome.FAILED) return null
    val payload = frame.payload ?: return null
    val root = frame.json ?: return null
    val error = ((root["response"] as? JsonObject)?.get("error") as? JsonObject)
        ?: (root["error"] as? JsonObject) ?: root.takeIf { frame.type == "error" } ?: return null
    val code = (error["code"] as? JsonPrimitive)?.contentOrNull
    val type = (error["type"] as? JsonPrimitive)?.contentOrNull
    val upstreamCode = code?.takeIf { it.isNotBlank() } ?: type?.takeIf { it.isNotBlank() }
    val isRateLimit = sequenceOf(code, type)
        .filterNotNull()
        .any { it.lowercase() in RESPONSES_RATE_LIMIT_CODES }

    val ruleBody = responsesRulePayload(root, payload)
    val diagnosticBody = responsesDiagnosticPayload(root)
    if (isRateLimit) {
        val retryAfter = retryAfterMs ?: parseRateLimitResetMs(error.toString())
        val message = sanitizeUpstreamErrorBody(
            (error["message"] as? JsonPrimitive)?.contentOrNull,
        ) ?: "上游限流"
        return GatewayError(
            status = HttpStatusCode.TooManyRequests,
            code = "upstream_error",
            message = message,
            type = "api_error",
            upstreamCode = upstreamCode,
            retryable = true,
            retryAfterMs = retryAfter,
            upstreamStatus = HttpStatusCode.TooManyRequests.value,
            upstreamErrorBody = ruleBody,
            upstreamDiagnosticBody = diagnosticBody,
        )
    }

    val message = sanitizeUpstreamErrorBody(
        (error["message"] as? JsonPrimitive)?.contentOrNull,
    ) ?: "上游返回错误"
    return GatewayError(
        status = HttpStatusCode.BadGateway,
        code = "upstream_error",
        message = message,
        type = "api_error",
        upstreamCode = upstreamCode,
        retryable = false,
        retryAfterMs = retryAfterMs,
        upstreamStatus = HttpStatusCode.OK.value,
        nativeResponseBody = payload,
        upstreamErrorBody = ruleBody,
        upstreamDiagnosticBody = diagnosticBody,
    )
}

private val RESPONSES_RATE_LIMIT_CODES = setOf("rate_limit_exceeded", "rate_limit_error")

private fun Usage.mergeWith(next: Usage, protocol: GatewayProtocol): Usage {
    val mergedInput = next.input ?: input
    val mergedOutput = next.output ?: output
    val total = next.total
        ?: if (protocol == GatewayProtocol.MESSAGES && (next.input != null || next.output != null)) {
            if (mergedInput != null && mergedOutput != null) mergedInput + mergedOutput else this.total
        } else {
            this.total
        }
    return Usage(
        input = mergedInput,
        output = mergedOutput,
        cached = next.cached ?: cached,
        cacheWrite = next.cacheWrite ?: cacheWrite,
        reasoning = next.reasoning ?: reasoning,
        total = total,
    )
}

private fun isFirstGeminiToken(json: JsonObject?): Boolean =
    (json?.get("candidates") as? JsonArray)?.any { candidate ->
        val content = (candidate as? JsonObject)?.get("content") as? JsonObject
        (content?.get("parts") as? JsonArray)?.isNotEmpty() == true
    } == true

private fun isGeminiStreamTerminal(json: JsonObject): Boolean {
    if (json["error"] is JsonObject) return true
    if ((json["promptFeedback"] as? JsonObject)?.get("blockReason") is JsonPrimitive) return true
    val candidates = json["candidates"] as? JsonArray ?: return false
    return candidates.isNotEmpty() && candidates.all {
        ((it as? JsonObject)?.get("finishReason") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
    }
}

private fun geminiStreamException(frame: StreamFrame, retryAfterMs: Long?): GatewayError {
    val status = ((frame.json?.get("error") as? JsonObject)?.get("code") as? JsonPrimitive)
        ?.intOrNull?.takeIf { it in 400..599 } ?: 500
    return upstreamException(HttpStatusCode.fromValue(status), frame.payload.orEmpty(), retryAfterMs, GatewayProtocol.GEMINI)
}
