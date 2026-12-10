package dev.soven.prismllm.proxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest
import java.util.UUID

/** Values shared by a request's configured headers and extraBody, across attempts and search rounds. */
data class UpstreamConversation(
    val sessionId: String,
    val threadId: String = sessionId,
    val subagentId: String = "",
    /** 是否有可复用的稳定标识；只有完全无线索的一次性会话为 false。 */
    val stable: Boolean = true,
) {
    fun expand(value: String, header: Boolean = false): String = PLACEHOLDERS.replace(value) { match ->
        val replacement = when (match.value) {
            "\${sessionId}" -> sessionId
            "\${threadId}" -> threadId
            else -> subagentId
        }
        if (header) replacement.filter { it in ' '..'~' } else replacement
    }

    fun expand(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (_, item) -> expand(item) })
        is JsonArray -> JsonArray(value.map(::expand))
        is JsonPrimitive -> if (value.isString) JsonPrimitive(expand(value.content)) else value
    }

    companion object {
        private val PLACEHOLDERS = Regex("\\$\\{(?:sessionId|threadId|subagentId)}")
        private val SESSION_HEADERS = listOf(
            "x-opencode-session", "x-session-affinity", "x-session-id", "session_id", "session-id",
            "x-claude-code-session-id", "x-conversation-id", "conversation-id", "x-deepseek-harness-session-id",
        )

        fun own(prefix: String = "prismllm-"): UpstreamConversation =
            UpstreamConversation(prefix + UUID.randomUUID(), stable = false)

        /** 调用方显式提供的会话标识；没有时返回 null，不在这里派生。 */
        fun explicitSessionId(header: (String) -> String?): String? =
            SESSION_HEADERS.firstNotNullOfOrNull { name ->
                header(name)?.trim()?.takeIf(String::isNotEmpty)?.take(128)
            }

        /** Like Magpie, prefer the agent's session; hash the first user turn only when none is named. */
        fun fromRequest(header: (String) -> String?, body: JsonObject, callerId: String): UpstreamConversation {
            fun named(name: String) = header(name)?.trim()?.takeIf(String::isNotEmpty)?.take(128)
            val explicitSession = explicitSessionId(header)
            val opening = firstUserTurn(body)
            val session = explicitSession ?: run {
                val first = opening ?: return@run own().sessionId
                // A shared gateway must not merge different callers with identical opening messages.
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(callerId.toByteArray(Charsets.UTF_8))
                digest.update(0.toByte())
                val hash = digest.digest(openingIdentity(first).toString().toByteArray(Charsets.UTF_8))
                "prismllm-" + hash.take(12).joinToString("") { "%02x".format(it) }
            }
            val clientMetadata = body["client_metadata"] as? JsonObject
            val turn = header("x-codex-turn-metadata")
                ?: (clientMetadata?.get("x-codex-turn-metadata") as? JsonPrimitive)?.contentOrNull
            val metadata = turn?.takeIf { it.length <= 8192 }?.let {
                runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
            }
            val metadataThread = (metadata?.get("thread_id") as? JsonPrimitive)
                ?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.length in 1..128 }
            val headerThread = named("thread-id")
            val thread = metadataThread ?: headerThread ?: session
            return UpstreamConversation(
                session,
                thread,
                named("x-claude-code-agent-id").orEmpty(),
                stable = explicitSession != null || metadataThread != null || headerThread != null || opening != null,
            )
        }

        /** Hash user content, not protocol-specific message envelopes or JSON member order. */
        private fun openingIdentity(opening: JsonElement): JsonElement {
            val content = (opening as? JsonObject)?.let { it["content"] ?: it["parts"] } ?: opening
            val parts = (content as? JsonArray)?.toList() ?: listOf(content)
            return JsonArray(parts.map { part ->
                val block = part as? JsonObject
                val text = block?.get("text") as? JsonPrimitive
                val type = (block?.get("type") as? JsonPrimitive)?.contentOrNull
                if (block != null && text?.isString == true && type in setOf(null, "text", "input_text") &&
                    block.keys.all { it == "type" || it == "text" }
                ) text else canonicalIdentity(part)
            })
        }

        /** Keep non-text data intact, including images, while making object ordering immaterial. */
        private fun canonicalIdentity(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.toSortedMap().mapValues { (_, item) -> canonicalIdentity(item) })
            is JsonArray -> JsonArray(value.map(::canonicalIdentity))
            else -> value
        }

        private fun firstUserTurn(body: JsonObject): JsonElement? {
            val turns = body["messages"] as? JsonArray ?: body["contents"] as? JsonArray
                ?: body["input"] as? JsonArray
            if (turns != null) {
                return turns.filterIsInstance<JsonObject>().firstOrNull {
                    (it["role"] as? JsonPrimitive)?.contentOrNull == "user" ||
                        (body["contents"] is JsonArray && "role" !in it)
                }
            }
            return (body["input"] as? JsonPrimitive)?.takeIf { it.isString }
        }
    }
}
