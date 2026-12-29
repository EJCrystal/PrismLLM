package dev.soven.prismllm.proxy

import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.error.badRequest
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.shared.domain.UpstreamProtocolOverrides
import dev.soven.prismllm.channel.domain.UpstreamHeaderProfile
import dev.soven.prismllm.protocol.ChatReasoningContentNormalizer
import dev.soven.prismllm.protocol.DeveloperRoleNormalizer
import dev.soven.prismllm.protocol.MessagesThinkingNormalizer
import dev.soven.prismllm.protocol.ToolSchemaNormalizer
import dev.soven.prismllm.protocol.replaceSystemPrompt
import dev.soven.prismllm.shared.domain.UpstreamRequestOverrides
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Bundled header templates and protocol-based profile selection. */
object UpstreamHeaderProfiles {
    internal const val DEFAULT_CODEX_VERSION = "0.180.0"

    internal fun codexHeaders(version: String): Map<String, String> = linkedMapOf(
        "User-Agent" to "codex-tui/$version (Ubuntu 26.4.0; x86_64) VTE/8400 (codex-tui; $version)",
        "originator" to "codex-tui",
        "version" to version,
    )

    val defaults = listOf(
        UpstreamHeaderProfile(
            "claude", "Claude Code", "2.1.312", linkedMapOf(
                "User-Agent" to "claude-cli/2.1.312 (external, cli)",
                "x-app" to "cli",
                "x-stainless-lang" to "js",
                "x-stainless-package-version" to "0.94.0",
                "x-stainless-runtime" to "node",
                "x-stainless-retry-count" to "0",
            ), "npm:@anthropic-ai/claude-code",
        ),
        UpstreamHeaderProfile(
            "codex", "Codex", DEFAULT_CODEX_VERSION, codexHeaders(DEFAULT_CODEX_VERSION), "github:openai/codex",
        ),
        UpstreamHeaderProfile(
            "google", "Google Gen AI SDK", "2.32.0", linkedMapOf(
                "User-Agent" to "google-genai-sdk/2.32.0",
                "x-goog-api-client" to "google-genai-sdk/2.32.0",
            ), "npm:@google/genai",
        ),
    )
    val ids = defaults.map { it.id }.toSet() + setOf("auto", "none")

    fun headers(
        profile: String,
        protocol: GatewayProtocol?,
        authType: String,
        profiles: List<UpstreamHeaderProfile> = defaults,
    ): Map<String, String> {
        val selected = if (profile == "auto") {
            when (protocol) {
                GatewayProtocol.MESSAGES -> "claude"
                GatewayProtocol.GEMINI -> "google"
                GatewayProtocol.CHAT_COMPLETIONS, GatewayProtocol.RESPONSES -> "codex"
                null -> when (authType) {
                    "anthropic" -> "claude"
                    "google" -> "google"
                    else -> "codex"
                }
            }
        } else profile
        return profiles.firstOrNull { it.id == selected }?.headers.orEmpty()
    }
}

/** A per-request snapshot reused for every attempt; channel layers never mutate the original body. */
class UpstreamRequestPolicy(
    global: UpstreamRequestOverrides,
    channel: UpstreamRequestOverrides,
    private val protocol: GatewayProtocol?,
    private val authType: String,
    private val profiles: List<UpstreamHeaderProfile> = UpstreamHeaderProfiles.defaults,
    /** 目标渠道地址，仅用于判断上游是否需要回传 reasoning_content（看 host）。 */
    private val baseUrl: String = "",
    private val systemPrompt: String? = null,
    private val conversation: UpstreamConversation = UpstreamConversation.own(),
    nativeResponsesHeaders: Headers? = null,
) {
    private val layers: List<UpstreamProtocolOverrides> = buildList {
        if (channel.inheritGlobal) {
            add(global.common())
            global.protocols[protocol?.value]?.let(::add)
        }
        add(channel.common())
        channel.protocols[protocol?.value]?.let(::add)
    }
    internal val replacesPrompt: Boolean get() = systemPrompt != null && protocol != null
    internal val configuredOverrides: Boolean get() = layers.any {
        it.body.isNotEmpty() || it.extraBody.isNotEmpty() || it.headers.isNotEmpty() || it.headerProfile != null || it.userAgent != null
    }
    private val profile = layers.asReversed().firstNotNullOfOrNull { it.headerProfile } ?: "auto"
    private val clientHeaders = if (protocol == GatewayProtocol.RESPONSES && profile == "auto") {
        nativeResponsesHeaders?.let(::nativeCodexHeaders)
    } else null

    // Responses 多代理需要配套的 beta 标记。只复制已知能力，渠道显式覆盖仍优先。
    private val multiAgentBeta = protocol == GatewayProtocol.RESPONSES && nativeResponsesHeaders != null &&
        nativeResponsesHeaders.getAll("connection").orEmpty().none { line ->
            line.split(',').any { it.trim().equals("openai-beta", ignoreCase = true) }
        } && nativeResponsesHeaders.getAll("openai-beta").orEmpty().any { line ->
            line.split(',').any { it.trim() == MULTI_AGENT_BETA }
        }

    fun applyHeaders(builder: HttpRequestBuilder) {
        resolvedHeaders().forEach { (name, value) ->
            builder.headers.remove(name)
            // An explicit empty UA prevents the Java engine from supplying its own default identity.
            if (name == "user-agent" && value == null) builder.headers.append(name, "")
            else if (value != null) builder.headers.append(name, value)
        }
    }

    /** Resolve configured templates separately so client data never undergoes placeholder expansion. */
    fun resolvedHeaders(): Map<String, String?> {
        val result = linkedMapOf<String, String?>()
        if (multiAgentBeta) result["openai-beta"] = MULTI_AGENT_BETA
        val selectedHeaders = UpstreamHeaderProfiles.headers(profile, protocol, authType, profiles)
        selectedHeaders.forEach { (name, value) ->
            result[name.lowercase()] = value
        }
        if (clientHeaders != null) {
            // Keep the client's identity together. An absent version must not be inferred from its UA.
            result.keys.removeAll(clientHeaders.keys)
            result.remove("version")
        }
        layers.forEach { layer ->
            layer.userAgent?.let { result["user-agent"] = it.takeIf(String::isNotEmpty) }
            layer.headers.forEach { (name, value) -> result[name.lowercase()] = value }
        }
        // A custom Codex catalog may contain only a UA. In native mode result only holds an explicitly set UA.
        if (clientHeaders != null || selectedHeaders.keys.any { it.equals("originator", ignoreCase = true) }) {
            val identity = CODEX_USER_AGENT.find(result["user-agent"].orEmpty())
            if (identity != null) {
                val explicit = layers.flatMap { it.headers.keys }.map(String::lowercase).toSet()
                if ("originator" !in explicit) result["originator"] = identity.groupValues[1]
                if ("version" !in explicit) result["version"] = identity.groupValues[2]
            }
        }
        val configured = result.mapValues { (_, value) ->
            value?.let { conversation.expand(it, header = true) }?.also {
                if (!validHeaderValue(it)) throw badRequest("invalid_request_overrides", "展开后的请求头包含非法字符或超过 8192 字符")
            }
        }
        return if (clientHeaders == null) configured else clientHeaders + configured
    }

    fun body(original: JsonObject, upstreamModel: String, limitBytes: Long = Long.MAX_VALUE): JsonObject {
        val routed = if (protocol == GatewayProtocol.GEMINI) JsonObject(original - "model" - "stream")
            else JsonObject(original + ("model" to JsonPrimitive(upstreamModel)))
        val patched = layers.fold(routed) { current, layer -> mergePatch(current, layer.body) }
        // Resolve configuration precedence first; defaults must still defer to the caller's own fields.
        val extras = linkedMapOf<String, Pair<Boolean, JsonElement>>()
        layers.forEach { layer ->
            layer.extraBody.forEach { (key, value) ->
                val (name, forced) = extraBodyName(key)
                if (name.isNotEmpty() && name !in EXTRA_BODY_RESERVED) extras[name] = forced to value
            }
        }
        val supplemented = patched.toMutableMap()
        extras.forEach { (name, rule) ->
            val (forced, value) = rule
            if (forced || name !in supplemented) supplemented[name] = conversation.expand(value)
        }
        val merged = JsonObject(supplemented)
        val compatible = if (protocol == GatewayProtocol.CHAT_COMPLETIONS && hasCompletionTokenBudget(merged)) {
            JsonObject(merged - "max_tokens")
        } else {
            merged
        }
        val normalized = DeveloperRoleNormalizer.normalize(compatible, protocol)
        val compatibleBody = when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> ChatReasoningContentNormalizer.normalize(normalized, upstreamModel, baseUrl)
            GatewayProtocol.MESSAGES -> MessagesThinkingNormalizer.normalize(normalized, upstreamModel, baseUrl)
            else -> normalized
        }
        val withSystemPrompt = if (systemPrompt != null && protocol != null) {
            replaceSystemPrompt(compatibleBody, protocol, systemPrompt)
        } else compatibleBody
        // Native tool definitions can be matched exactly upstream, including an omitted required array.
        val preserveClientTools = clientHeaders != null && layers.none { "tools" in it.body }
        val result = if (preserveClientTools) withSystemPrompt else ToolSchemaNormalizer.normalize(withSystemPrompt, protocol)
        if (result.toString().toByteArray(Charsets.UTF_8).size.toLong() > limitBytes) {
            throw GatewayError(
                HttpStatusCode.PayloadTooLarge, "request_too_large",
                "改写后的上游请求体超过 $limitBytes 字节", "invalid_request_error",
            )
        }
        return result
    }
}

/** A null or malformed optional budget must never suppress the caller's legacy token limit. */
internal fun hasCompletionTokenBudget(body: JsonObject): Boolean =
    (body["max_completion_tokens"] as? JsonPrimitive)
        ?.takeUnless { it.isString }
        ?.longOrNull?.let { it > 0 } == true

/** RFC 7396: objects merge recursively; arrays/scalars replace; null deletes an object member. */
internal fun mergePatch(original: JsonObject, patch: JsonObject): JsonObject {
    val result = original.toMutableMap()
    patch.forEach { (name, value) ->
        when (value) {
            JsonNull -> result.remove(name)
            is JsonObject -> result[name] = mergePatch(result[name] as? JsonObject ?: JsonObject(emptyMap()), value)
            else -> result[name] = value
        }
    }
    return JsonObject(result)
}

/** Reject invalid rules when saving, before they can break routing or produce illegal HTTP headers. */
fun validateUpstreamRequestOverrides(overrides: UpstreamRequestOverrides) {
    fun invalid(message: String): Nothing = throw badRequest("invalid_request_overrides", message)
    if (overrides.protocols.keys.any { GatewayProtocol.fromValue(it) == null }) {
        invalid("按协议覆盖的键必须是 chat_completions、responses、messages 或 gemini")
    }
    val layers = listOf(overrides.common()) + overrides.protocols.values
    layers.forEach { layer ->
        if (layer.headerProfile != null && layer.headerProfile !in UpstreamHeaderProfiles.ids) {
            invalid("请求头预设无效")
        }
        val userAgent = layer.userAgent
        if (userAgent != null && !validHeaderValue(userAgent)) invalid("User-Agent 包含非法字符或超过 8192 字符")
        if (layer.headers.size > 64) invalid("每层自定义请求头不能超过 64 个")
        val names = mutableSetOf<String>()
        layer.headers.forEach { (name, value) ->
            if (name.length !in 1..128 || !HEADER_NAME.matches(name)) invalid("请求头名称无效")
            val lower = name.lowercase()
            if (!names.add(lower)) invalid("请求头名称不能重复（不区分大小写）")
            if (lower in MANAGED_HEADERS) invalid("请求头 $name 由网关管理，不能通过请求覆盖修改")
            if (value != null && !validHeaderValue(value)) invalid("请求头 $name 包含非法字符或超过 8192 字符")
        }
        if (layer.body.keys.any { it == "model" || it == "stream" }) {
            invalid("请求体覆盖不能修改 model 或 stream；模型映射和流式模式由网关管理")
        }
        if (jsonDepth(layer.body) > 32) invalid("请求体覆盖嵌套不能超过 32 层")
        val extraNames = mutableSetOf<String>()
        layer.extraBody.keys.forEach { key ->
            val (name, _) = extraBodyName(key)
            if (name.isEmpty()) invalid("请求体补充字段名称不能为空")
            if (name in EXTRA_BODY_RESERVED) invalid("请求体补充不能修改 $name；模型、流式模式和对话内容由网关管理")
            if (!extraNames.add(name)) invalid("请求体补充不能重复设置字段 $name（包括 ! 强制覆盖形式）")
        }
        if (jsonDepth(layer.extraBody) > 32) invalid("请求体补充嵌套不能超过 32 层")
    }
    if (Json.encodeToString(overrides).toByteArray(Charsets.UTF_8).size > 65_536) invalid("请求覆盖配置不能超过 64KB")
}

internal fun validHeaderValue(value: String): Boolean = value.length <= 8192 &&
    value.all { it == '\t' || it in ' '..'~' }

private const val MULTI_AGENT_BETA = "responses_multi_agent=v1"
private val CODEX_ORIGINATORS = setOf(
    "codex-tui", "codex_exec", "codex_cli_rs", "codex_vscode", "codex desktop", "codex_desktop", "codex-app-server",
)
private val CODEX_RESPONSE_HEADERS = listOf(
    "version", "session-id", "session_id", "thread-id", "x-client-request-id",
    "x-codex-window-id", "x-codex-turn-metadata", "x-codex-beta-features",
    "x-codex-exclude", "x-codex-exclude-stream-fields", "x-openai-internal-codex-responses-lite",
    "x-openai-subagent", "x-codex-parent-thread-id",
)

/** Protocol hints only. Never use these client-supplied fields for authentication or routing. */
private fun nativeCodexHeaders(headers: Headers): Map<String, String>? {
    val hopByHop = headers.getAll("connection").orEmpty().flatMap { it.split(',') }.map { it.trim().lowercase() }
    fun read(name: String): String? = if (name in hopByHop) null else headers.getAll(name)?.singleOrNull()
        ?.takeIf { it.isNotBlank() && validHeaderValue(it) }

    val originator = read("originator") ?: return null
    val agent = read("user-agent") ?: return null
    if (originator.lowercase() !in CODEX_ORIGINATORS || !agent.startsWith("codex", ignoreCase = true)) return null
    return buildMap {
        put("user-agent", agent)
        put("originator", originator)
        for (name in CODEX_RESPONSE_HEADERS) read(name)?.let { put(name, it) }
    }
}

private fun jsonDepth(value: JsonElement, depth: Int = 0): Int = when {
    depth > 32 -> depth
    value is JsonObject -> value.values.maxOfOrNull { jsonDepth(it, depth + 1) } ?: depth + 1
    value is JsonArray -> value.maxOfOrNull { jsonDepth(it, depth + 1) } ?: depth + 1
    else -> depth
}

private fun extraBodyName(key: String): Pair<String, Boolean> {
    val trimmed = key.trim()
    return trimmed.removePrefix("!").trim() to trimmed.startsWith("!")
}

private val EXTRA_BODY_RESERVED = setOf(
    "model", "stream", "messages", "input", "contents", "system", "systemInstruction", "system_instruction", "instructions", "tools",
)

private val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
private val CODEX_USER_AGENT = Regex("^(codex_cli_rs|codex_vscode|codex-tui)/([0-9]+(?:\\.[0-9]+){1,3}(?:-[0-9A-Za-z.]+)?)(?:\\s|$)")
internal val MANAGED_HEADERS = setOf(
    "authorization", "proxy-authorization", "x-api-key", "x-goog-api-key", "cookie", "set-cookie",
    "host", "content-length", "content-type", "content-encoding", "transfer-encoding", "connection", "te", "trailer",
    "accept-encoding", "upgrade", "expect", "traceparent",
)
