package dev.soven.prismllm.shared.redaction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SseRestoreWriterTest {
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val secret = "sk-proj-abcdefghijklmnopqrstuvwx1234567890"

    private fun newSession(): RedactionSession {
        val session = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", secret) }) }
        })
        return session
    }

    private fun placeholder(): String = newSession().summary().hits.single().placeholder

    private fun chatChunk(content: String, index: Int = 0): String = buildJsonObject {
        putJsonArray("choices") {
            add(buildJsonObject {
                put("index", index)
                putJsonObject("delta") { put("content", content) }
            })
        }
    }.toString()

    private fun toolArgsChunk(arguments: String, index: Int = 0): String = buildJsonObject {
        putJsonArray("choices") {
            add(buildJsonObject {
                put("index", 0)
                putJsonObject("delta") {
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("index", index)
                            putJsonObject("function") { put("arguments", arguments) }
                        })
                    }
                }
            })
        }
    }.toString()

    private fun feed(writer: SseRestoreWriter, vararg lines: String): List<String> =
        lines.flatMap { writer.accept(it) }

    private fun dataPayloads(lines: List<String>): List<String> = lines.filter { it.startsWith("data: {") }
        .map { it.removePrefix("data: ") }

    @Test
    fun `restores placeholder split across two chat delta events`() {
        val placeholder = placeholder()
        val cut = placeholder.length / 2
        val writer = SseRestoreWriter(newSession())
        val output = ArrayList<String>()
        output += feed(writer, "data: " + chatChunk("前文 ${placeholder.take(cut)}"), "")
        output += feed(writer, "data: " + chatChunk(placeholder.drop(cut) + " 后文"), "")
        output += feed(writer, "data: [DONE]", "")
        output += writer.finish()
        val joined = dataPayloads(output).joinToString("") { payload ->
            Json.parseToJsonElement(payload).jsonObject["choices"].toString()
        }
        assertTrue(joined.contains(secret), joined)
        assertFalse(joined.contains(placeholder), joined)
        assertTrue(joined.contains("前文"), joined)
        assertTrue(joined.contains("后文"), joined)
    }

    @Test
    fun `keepalive between split events does not lose the tail`() {
        val placeholder = placeholder()
        val cut = placeholder.length / 2
        val writer = SseRestoreWriter(newSession())
        val first = feed(writer, "data: " + chatChunk(placeholder.take(cut)), "")
        assertTrue(first.isEmpty(), "event with partial placeholder should be held")
        assertEquals(listOf(": keepalive"), writer.accept(": keepalive"))
        val second = feed(writer, "data: " + chatChunk(placeholder.drop(cut)), "")
        val all = first + second + writer.finish()
        val joined = dataPayloads(all).joinToString("") { payload ->
            Json.parseToJsonElement(payload).jsonObject["choices"].toString()
        }
        assertTrue(joined.contains(secret), joined)
        assertFalse(joined.contains(placeholder), joined)
    }

    @Test
    fun `complete placeholder is restored immediately`() {
        val placeholder = placeholder()
        val writer = SseRestoreWriter(newSession())
        val output = feed(writer, "data: " + chatChunk(placeholder), "")
        val joined = output.joinToString("\n")
        assertTrue(joined.contains(secret), joined)
        assertFalse(joined.contains(placeholder), joined)
    }

    @Test
    fun `different stream paths are not merged`() {
        val placeholder = placeholder()
        val cut = placeholder.length / 2
        val writer = SseRestoreWriter(newSession())
        val out = ArrayList<String>()
        out += feed(writer, "data: " + chatChunk(placeholder.take(cut), index = 0), "")
        out += feed(writer, "data: " + chatChunk("其他内容", index = 1), "")
        out += feed(writer, "data: " + chatChunk(placeholder.drop(cut), index = 0), "")
        out += writer.finish()
        val payloads = dataPayloads(out)
        val contents = payloads.map { payload ->
            Json.parseToJsonElement(payload).jsonObject["choices"]!!.jsonArray[0].jsonObject["delta"]!!.jsonObject["content"]!!.jsonPrimitive.content
        }
        assertEquals(listOf(placeholder.take(cut), "其他内容", placeholder.drop(cut)), contents)
    }

    @Test
    fun `restores arguments fragments with json escaping`() {
        val session = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        session.maskRequest(buildJsonObject {
            putJsonObject("metadata") { put("password", "abc\"def") }
        })
        val placeholder = session.summary().hits.single().placeholder
        val cut = placeholder.length / 2
        val writer = SseRestoreWriter(session)
        val out = ArrayList<String>()
        out += feed(writer, "data: " + toolArgsChunk("{\"p\":\"" + placeholder.take(cut)), "")
        out += feed(writer, "data: " + toolArgsChunk(placeholder.drop(cut) + "\"}"), "")
        out += writer.finish()
        val arguments = dataPayloads(out).joinToString("") { payload ->
            Json.parseToJsonElement(payload).jsonObject["choices"]!!.jsonArray[0].jsonObject["delta"]!!
                .jsonObject["tool_calls"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        }
        val parsed = Json.parseToJsonElement(arguments).jsonObject
        assertEquals("abc\"def", parsed["p"]!!.jsonPrimitive.content)
        assertFalse(arguments.contains(placeholder), arguments)
    }

    @Test
    fun `flushes held event before done marker`() {
        val writer = SseRestoreWriter(newSession())
        val out = ArrayList<String>()
        out += feed(writer, "data: " + chatChunk("tail {{abc"), "")
        out += feed(writer, "data: [DONE]", "")
        out += writer.finish()
        val tailIndex = out.indexOfFirst { it.contains("tail {{abc") }
        val doneIndex = out.indexOf("data: [DONE]")
        assertTrue(tailIndex >= 0, out.joinToString("\n"))
        assertTrue(doneIndex > tailIndex, out.joinToString("\n"))
        assertTrue(out.drop(doneIndex + 1).none { it.contains("tail {{abc") }, out.joinToString("\n"))
    }
}
