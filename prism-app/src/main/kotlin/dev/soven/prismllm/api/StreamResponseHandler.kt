package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.channel.domain.key.KeyRuleRequestAction
import dev.soven.prismllm.protocol.MAX_PROTOCOL_EVENT_BYTES
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.ProtocolConversionException
import dev.soven.prismllm.protocol.UsageParser
import dev.soven.prismllm.protocol.extractReportedModel
import dev.soven.prismllm.proxy.ChannelProxy
import dev.soven.prismllm.proxy.applyUpstreamCredential
import dev.soven.prismllm.proxy.parseRateLimitResetMs
import dev.soven.prismllm.proxy.search.addUsage
import dev.soven.prismllm.resilience.CandidateCooldown
import dev.soven.prismllm.resilience.CooldownPermit
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.domain.Usage
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.url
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 转发流式响应，提交前保留候选切换能力，提交后只完成当前流。 */
internal suspend fun proxyStream(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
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
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    clientKeyId: String? = null,
    preparedInput: PreparedUpstreamRequest? = null,
) {
    val prepared = preparedInput ?: prepareUpstreamRequest(
        app, call, requestJson, candidate, alias, state, protocol, upstreamProtocol,
        globalOverrides, headerProfiles, clientKeyId, stream = true,
    )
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
                state.upstreamCallStarted = true
                state.liveTrace?.attemptStarted(candidate, upstreamProtocol.value, null)
                egressClient.preparePost(prepared.upstreamUrl) {
                    applyPreparedRequest(prepared, call, upstreamProtocol, traceparent, stream = true)
                }.execute { response ->
                    state.upstreamStatus = response.status.value
                    if (!response.status.isSuccess()) {
                        val errorText = readBoundedBody(response.bodyAsChannel(), app.config.upstreamBodyLimitBytes)
                        val rawError = upstreamException(
                            response.status,
                            // Code Assist 的错误同样是 {"error": ...} 信封，解包后才能按 Gemini 错误识别。
                            errorText,
                            retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                            upstreamProtocol,
                            allowNativeMessagesError = protocol == upstreamProtocol,
                        )
                        throw applyRequestRuleAction(app, candidate, rawError, state)
                    }
                    val upstream = response.bodyAsChannel()
                    val maxLineBytes = if (converter == null) app.config.sseLineLimitBytes
                        else minOf(app.config.sseLineLimitBytes, MAX_PROTOCOL_EVENT_BYTES + 6)
                    val prefix = SsePrefix(app.config.ssePrefixLimitBytes)
                    val firstDataLine = try {
                        withTimeout(app.config.firstTokenTimeoutMs) {
                            var found: String? = null
                            while (found == null) {
                                val next = readProtocolLine(upstream, maxLineBytes) ?: break
                                recordReportedModel(next, state, upstreamProtocol)
                                if (upstreamProtocol == GatewayProtocol.RESPONSES) {
                                    responsesStreamPreCommitException(
                                        next,
                                        retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                                    )?.let { error ->
                                        val (resolvedError, matchedAction) = resolveRequestRuleAction(app, candidate, error, state)
                                        state.streamError = resolvedError
                                        val shouldAbortAndThrow = when (matchedAction) {
                                            KeyRuleRequestAction.FAILOVER -> true
                                            KeyRuleRequestAction.FAIL_FAST -> resolvedError.upstreamStatus == 429
                                            KeyRuleRequestAction.DEFAULT -> if (allowUpstreamErrorFailover) {
                                                resolvedError.retryable || resolvedError.upstreamStatus == 429
                                            } else {
                                                resolvedError.upstreamStatus == 429 && resolvedError.retryable
                                            }
                                        }
                                        if (shouldAbortAndThrow) {
                                            recordUsage(next, state, upstreamProtocol)
                                            upstream.cancel(resolvedError)
                                            throw resolvedError
                                        }
                                    }
                                }
                                if (
                                    ((upstreamProtocol == GatewayProtocol.MESSAGES && isAnthropicStreamError(next)) ||
                                        (upstreamProtocol == GatewayProtocol.GEMINI && isGeminiStreamError(next)))
                                ) {
                                    val rawError = if (upstreamProtocol == GatewayProtocol.GEMINI) geminiStreamException(next)
                                        else anthropicStreamException(next)
                                    val (error, matchedAction) = resolveRequestRuleAction(app, candidate, rawError, state)
                                    state.streamError = error
                                    val shouldAbort = when (matchedAction) {
                                        KeyRuleRequestAction.FAILOVER -> error.retryable
                                        KeyRuleRequestAction.FAIL_FAST -> false
                                        KeyRuleRequestAction.DEFAULT -> allowUpstreamErrorFailover && error.retryable
                                    }
                                    if (shouldAbort) {
                                        upstream.cancel(error)
                                        throw error
                                    }
                                }
                                if (next.trim().startsWith("data:") && isFirstStreamData(next, upstreamProtocol)) {
                                    found = next
                                } else {
                                    prefix.add(next)
                                }
                            }
                            found
                        }
                    } catch (e: TimeoutCancellationException) {
                        response.call.cancel(e)
                        upstream.cancel(e)
                        throw GatewayError(
                            HttpStatusCode.GatewayTimeout,
                            "upstream_timeout",
                            "上游首 token 超时",
                            "timeout_error",
                            retryable = true,
                        )
                    } ?: throw GatewayError(
                        HttpStatusCode.BadGateway,
                        "upstream_empty_stream",
                        "上游没有返回流式数据",
                        retryable = true,
                    )

                    state.committed = true
                    state.statusCode = HttpStatusCode.OK.value

                    val completion = CompletableDeferred<Unit>()
                    try {
                        if (state.streamError == null) {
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
                                suspend fun emitLine(line: String) {
                                    writeRawLine(line)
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
                                        var lastDataLine: String? = null
                                        for (line in prefix.lines + firstDataLine) {
                                            if (converter != null && line.trim().startsWith("data:")) lastDataLine = line
                                            converter?.feed(line)?.forEach { emitLine(it) } ?: emitLine(line)
                                            if (converter?.failed == true) {
                                                lastDataLine?.let { markTerminalStreamFailure(it, upstreamProtocol, state) }
                                                if (state.errorCode == null) state.errorCode = "protocol_conversion_failed"
                                                break
                                            }
                                            markFirstToken(line, upstreamProtocol, state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
                                            recordUsage(line, state, upstreamProtocol)
                                            if (isStreamDone(line, upstreamProtocol)) {
                                                markTerminalStreamFailure(line, upstreamProtocol, state)
                                                emitLine("")
                                                sawDone = true
                                                if (upstreamProtocol != GatewayProtocol.GEMINI) break
                                            }
                                        }
                                        prefix.clear()
                                        if (converter?.failed != true && (!sawDone || upstreamProtocol == GatewayProtocol.GEMINI)) {
                                            while (true) {
                                                val line = try {
                                                    withTimeout(app.config.idleTimeoutMs) {
                                                        readProtocolLine(upstream, maxLineBytes)
                                                    }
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
                                                    converter?.fail(e.message)?.forEach { emitLine(it) }
                                                    break
                                                } ?: break
                                                recordReportedModel(line, state, upstreamProtocol)
                                                if (converter != null && line.trim().startsWith("data:")) lastDataLine = line
                                                converter?.feed(line)?.forEach { emitLine(it) } ?: emitLine(line)
                                                if (converter?.failed == true) {
                                                    lastDataLine?.let { markTerminalStreamFailure(it, upstreamProtocol, state) }
                                                    if (state.errorCode == null) state.errorCode = "protocol_conversion_failed"
                                                    break
                                                }
                                                markFirstToken(line, upstreamProtocol, state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
                                                recordUsage(line, state, upstreamProtocol)
                                                if (isStreamDone(line, upstreamProtocol)) {
                                                    markTerminalStreamFailure(line, upstreamProtocol, state)
                                                    emitLine("")
                                                    sawDone = true
                                                    if (upstreamProtocol != GatewayProtocol.GEMINI) break
                                                }
                                            }
                                        }
                                        converter?.finish()?.forEach { emitLine(it) }
                                        if (converter?.failed == true && state.errorCode == null) {
                                            lastDataLine?.let { markTerminalStreamFailure(it, upstreamProtocol, state) }
                                            if (state.errorCode == null) state.errorCode = "protocol_conversion_failed"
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
            state.upstreamCallStarted = true
            state.liveTrace?.attemptStarted(candidate, GatewayProtocol.RESPONSES.value, null)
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
            }) { event ->
                state.committed = true
                state.upstreamStatus = HttpStatusCode.SwitchingProtocols.value
                val type = (event["type"] as? JsonPrimitive)?.content
                if (type in RESPONSES_END_EVENTS || type == "response.done" || type?.endsWith(".delta") == true) {
                    recordFirstToken(state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
                }
                extractReportedModel(GatewayProtocol.RESPONSES, event)?.let { state.upstreamReportedModel = it }
                UsageParser.fromResponsesJson(event)?.let { usage ->
                    state.attemptUsage = state.attemptUsage?.mergeWith(usage, GatewayProtocol.RESPONSES) ?: usage
                    state.liveTrace?.updateUsage(addUsage(state.usage, state.attemptUsage))
                }
                when (type) {
                    "response.cancelled", "response.canceled" -> state.errorCode = "responses_cancelled"
                    "error", "response.failed", "response.incomplete" -> {
                        state.errorCode = if (type == "response.incomplete") "responses_incomplete" else "responses_failed"
                        state.upstreamErrorBody = extractResponsesDiagnosticPayload(event.toString())
                    }
                }
            }
        }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw upstreamDeadlineExceeded()
    } finally {
        app.upstreamOccupancy.end(slot)
    }
}

private fun markFirstToken(
    line: String,
    protocol: GatewayProtocol,
    state: ProxyState,
    startedAt: Long,
    attemptStartedNanos: Long,
    app: GatewayApplication,
    alias: String,
    candidate: RouteCandidate,
    permit: CooldownPermit,
) {
    if (state.firstTokenMs != null) return
    val payload = ssePayload(line) ?: return
    if (payload == "[DONE]") return
    val isFirst = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> true
        GatewayProtocol.RESPONSES -> isFirstResponsesToken(line)
        GatewayProtocol.MESSAGES -> isFirstAnthropicToken(line)
        GatewayProtocol.GEMINI -> isFirstGeminiToken(line)
    }
    if (isFirst) recordFirstToken(state, startedAt, attemptStartedNanos, app, alias, candidate, permit)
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

private fun recordUsage(line: String, state: ProxyState, protocol: GatewayProtocol) {
    val payload = ssePayload(line) ?: return
    if (payload == "[DONE]") return
    val json = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
    val usage = when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> UsageParser.fromJson(json)
        GatewayProtocol.RESPONSES -> UsageParser.fromResponsesJson(json)
        GatewayProtocol.MESSAGES -> UsageParser.fromAnthropicJson(json)
        GatewayProtocol.GEMINI -> UsageParser.fromGeminiJson(json)
    }
    if (usage != null) {
        state.attemptUsage = state.attemptUsage?.mergeWith(usage, protocol) ?: usage
        state.liveTrace?.updateUsage(addUsage(state.usage, state.attemptUsage))
    }
}

private fun recordReportedModel(line: String, state: ProxyState, protocol: GatewayProtocol) {
    val payload = ssePayload(line) ?: return
    if (payload == "[DONE]") return
    // Metadata is best effort; do not catch cancellation or transport failures.
    val json = try {
        Json.parseToJsonElement(payload) as? JsonObject ?: return
    } catch (_: kotlinx.serialization.SerializationException) {
        return
    }
    extractReportedModel(protocol, json)?.let { state.upstreamReportedModel = it }
}

private fun isFirstStreamData(line: String, protocol: GatewayProtocol): Boolean = when (protocol) {
    GatewayProtocol.CHAT_COMPLETIONS -> true
    GatewayProtocol.RESPONSES -> isFirstResponsesToken(line)
    GatewayProtocol.MESSAGES -> isFirstAnthropicToken(line) || isStreamDone(line, protocol)
    GatewayProtocol.GEMINI -> isFirstGeminiToken(line) || isStreamDone(line, protocol)
}

private fun isFirstAnthropicToken(line: String): Boolean {
    val payload = ssePayload(line) ?: return false
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return type == "content_block_start" || type == "content_block_delta"
}

private fun isAnthropicStreamError(line: String): Boolean {
    val payload = ssePayload(line) ?: return false
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return type == "error"
}

private fun anthropicStreamException(line: String): GatewayError {
    val payload = ssePayload(line).orEmpty()
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["error"]
            ?.jsonObject?.get("type")?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    val status = when (type) {
        "invalid_request_error" -> HttpStatusCode.BadRequest
        "authentication_error" -> HttpStatusCode.Unauthorized
        "permission_error" -> HttpStatusCode.Forbidden
        "not_found_error" -> HttpStatusCode.NotFound
        "rate_limit_error" -> HttpStatusCode.TooManyRequests
        "overloaded_error" -> HttpStatusCode(529, "Overloaded")
        else -> HttpStatusCode.InternalServerError
    }
    return upstreamException(status, payload, retryAfterMs = null, protocol = GatewayProtocol.MESSAGES)
}

private fun responsesStreamPreCommitException(line: String, retryAfterMs: Long?): GatewayError? {
    val payload = ssePayload(line) ?: return null
    val root = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
    val eventType = (root["type"] as? JsonPrimitive)?.contentOrNull
    val error = when (eventType) {
        "response.failed" -> ((root["response"] as? JsonObject)?.get("error") as? JsonObject)
        "error" -> (root["error"] as? JsonObject) ?: root
        else -> null
    } ?: return null
    val code = (error["code"] as? JsonPrimitive)?.contentOrNull
    val type = (error["type"] as? JsonPrimitive)?.contentOrNull
    val upstreamCode = code?.takeIf { it.isNotBlank() } ?: type?.takeIf { it.isNotBlank() }
    val isRateLimit = sequenceOf(code, type)
        .filterNotNull()
        .any { it.lowercase() in RESPONSES_RATE_LIMIT_CODES }

    val diagnosticBody = extractResponsesDiagnosticPayload(payload)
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
            upstreamErrorBody = diagnosticBody,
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
        upstreamErrorBody = diagnosticBody,
    )
}

private val RESPONSES_RATE_LIMIT_CODES = setOf("rate_limit_exceeded", "rate_limit_error")

private fun isFirstResponsesToken(line: String): Boolean {
    val payload = ssePayload(line) ?: return false
    if (payload == "[DONE]") return false
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return type in RESPONSES_END_EVENTS || type == "error" || type?.endsWith(".delta") == true
}

private fun markTerminalStreamFailure(
    line: String,
    protocol: GatewayProtocol,
    state: ProxyState,
) {
    val payload = ssePayload(line) ?: return
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> Unit
        GatewayProtocol.RESPONSES -> when (type) {
            "response.failed", "error" -> {
                state.errorCode = "responses_failed"
                state.upstreamErrorBody = extractResponsesDiagnosticPayload(payload)
            }
            "response.incomplete" -> {
                state.errorCode = "responses_incomplete"
                state.upstreamErrorBody = extractResponsesDiagnosticPayload(payload)
            }
        }
        GatewayProtocol.MESSAGES -> if (type == "error") {
            state.errorCode = "messages_failed"
            state.upstreamErrorBody = payload
            state.streamError = anthropicStreamException(line)
        }
        GatewayProtocol.GEMINI -> if (isGeminiStreamError(line)) {
            state.errorCode = "gemini_failed"
            state.upstreamErrorBody = payload
            state.streamError = geminiStreamException(line)
        }
    }
}

private fun extractResponsesDiagnosticPayload(payload: String): String {
    return runCatching {
        val root = Json.parseToJsonElement(payload).jsonObject
        val response = root["response"] as? JsonObject
        if (response != null && "output" in response) {
            val sanitizedResponse = JsonObject(response.filterKeys { it != "output" })
            val sanitizedRoot = JsonObject(root.toMutableMap().apply { put("response", sanitizedResponse) })
            Json.encodeToString(JsonObject.serializer(), sanitizedRoot)
        } else {
            payload
        }
    }.getOrDefault(payload)
}

private fun isStreamDone(line: String, protocol: GatewayProtocol): Boolean {
    val payload = ssePayload(line) ?: return false
    if (payload == "[DONE]") return true
    val type = runCatching {
        Json.parseToJsonElement(payload).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return when (protocol) {
        GatewayProtocol.CHAT_COMPLETIONS -> false
        GatewayProtocol.RESPONSES -> type in RESPONSES_END_EVENTS || type == "error"
        GatewayProtocol.MESSAGES -> type == "message_stop" || type == "error"
        GatewayProtocol.GEMINI -> isGeminiStreamTerminal(line)
    }
}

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

private fun ssePayload(line: String): String? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("data:")) return null
    return trimmed.removePrefix("data:").trim().takeIf { it.isNotEmpty() }
}

private val RESPONSES_END_EVENTS = setOf("response.completed", "response.failed", "response.incomplete")

private fun geminiSseJson(line: String): JsonObject? = ssePayload(line)?.let {
    runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
}

private fun isFirstGeminiToken(line: String): Boolean =
    (geminiSseJson(line)?.get("candidates") as? JsonArray)?.any { candidate ->
        val content = (candidate as? JsonObject)?.get("content") as? JsonObject
        (content?.get("parts") as? JsonArray)?.isNotEmpty() == true
    } == true

private fun isGeminiStreamError(line: String): Boolean = geminiSseJson(line)?.get("error") is JsonObject

private fun isGeminiStreamTerminal(line: String): Boolean {
    val json = geminiSseJson(line) ?: return false
    if (json["error"] is JsonObject) return true
    if ((json["promptFeedback"] as? JsonObject)?.get("blockReason") is JsonPrimitive) return true
    val candidates = json["candidates"] as? JsonArray ?: return false
    return candidates.isNotEmpty() && candidates.all {
        ((it as? JsonObject)?.get("finishReason") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
    }
}

private fun geminiStreamException(line: String): GatewayError {
    val status = ((geminiSseJson(line)?.get("error") as? JsonObject)?.get("code") as? JsonPrimitive)
        ?.intOrNull?.takeIf { it in 400..599 } ?: 500
    return upstreamException(HttpStatusCode.fromValue(status), ssePayload(line).orEmpty(), null, GatewayProtocol.GEMINI)
}
