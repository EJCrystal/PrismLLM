package dev.soven.prismllm.api

import dev.soven.prismllm.protocol.ResponsesOutcome
import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.protocol.ProtocolConversion
import dev.soven.prismllm.protocol.ProtocolConversionException
import dev.soven.prismllm.protocol.UsageParser
import dev.soven.prismllm.protocol.extractReportedModel
import dev.soven.prismllm.proxy.search.addUsage
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import dev.soven.prismllm.shared.error.GatewayError
import io.ktor.client.request.preparePost
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** 在请求剩余预算内读取有界 JSON 响应并按需转换协议。 */
internal suspend fun proxyJson(
    app: GatewayApplication,
    call: ApplicationCall,
    requestJson: JsonObject,
    alias: String,
    candidate: RouteCandidate,
    deadlineNanos: Long,
    state: ProxyState,
    protocol: GatewayProtocol,
    upstreamProtocol: GatewayProtocol,
    traceparent: String,
    globalOverrides: UpstreamRequestOverrides,
    headerProfiles: List<UpstreamHeaderProfile>,
    clientKeyId: String? = null,
    preparedInput: PreparedUpstreamRequest? = null,
) {
    val prepared = preparedInput ?: prepareUpstreamRequest(
        app, call, requestJson, candidate, alias, state, protocol, upstreamProtocol,
        globalOverrides, headerProfiles, clientKeyId, stream = false,
    )
    val occupancySlot = app.upstreamOccupancy.begin(candidate.channel.id, candidate.credential.id, prepared.upstreamModel)
    try {
        withTimeout(remainingMs(deadlineNanos)) {
            withUpstreamClient(app, prepared.egressProxy, prepared.passthrough) { egressClient ->
                state.upstreamCallStarted = true
                state.liveTrace?.attemptStarted(candidate, upstreamProtocol.value, null)
                egressClient.preparePost(prepared.upstreamUrl) {
                    applyPreparedRequest(prepared, call, upstreamProtocol, traceparent, stream = false)
                }.execute { response ->
                    state.upstreamStatus = response.status.value
                    val text = readBoundedBody(response.bodyAsChannel(), app.config.upstreamBodyLimitBytes)
                    if (!response.status.isSuccess()) {
                        val rawError = upstreamException(
                            response.status,
                            // Code Assist 的错误同样是 {"error": ...} 信封，解包后才能按 Gemini 错误识别。
                            text,
                            retryAfterMillis(response.headers[HttpHeaders.RetryAfter]),
                            upstreamProtocol,
                            allowNativeMessagesError = protocol == upstreamProtocol,
                        )
                        throw applyRequestRuleAction(app, candidate, rawError, state)
                    }
                    val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                    if (upstreamProtocol == GatewayProtocol.RESPONSES && json != null) {
                        state.hasResponsesJsonOutcome = true
                        state.recordResponsesOutcome(ResponsesOutcome.fromEvent(json) ?: ResponsesOutcome.fromBody(json), json)
                    }
                    state.upstreamReportedModel = extractReportedModel(upstreamProtocol, json)
                    val parsedUsage = runCatching {
                        json ?: return@runCatching null
                        when (upstreamProtocol) {
                            GatewayProtocol.CHAT_COMPLETIONS -> UsageParser.fromJson(json)
                            GatewayProtocol.RESPONSES -> UsageParser.fromResponsesJson(json)
                            GatewayProtocol.MESSAGES -> UsageParser.fromAnthropicJson(json)
                            GatewayProtocol.GEMINI -> UsageParser.fromGeminiJson(json)
                        }
                    }.getOrNull()
                    state.attemptUsage = parsedUsage
                    state.liveTrace?.updateUsage(addUsage(state.usage, parsedUsage))
                    val clientBody = if (protocol == upstreamProtocol) {
                        text
                    } else {
                        val parsed = json ?: throw transportFailure(false)
                        ProtocolConversion.convertResponse(
                            protocol,
                            upstreamProtocol,
                            parsed,
                            model = alias,
                            carry = app.reasoningCarryCache.scoped(candidate.channel.id),
                        ).toString()
                    }
                    state.committed = true
                    state.statusCode = response.status.value
                    try {
                        if (state.errorCode == null && json != null && (json["error"] ?: JsonNull) == JsonNull &&
                            (json["status"] as? JsonPrimitive)?.contentOrNull != "failed"
                        ) {
                            call.forwardPassthroughResponseHeaders(candidate, protocol, response)
                        }
                        call.respondText(clientBody, ContentType.Application.Json, response.status)
                    } catch (e: ClosedByteChannelException) {
                        throw clientDisconnected()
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
