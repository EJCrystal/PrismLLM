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
    fun `duplicate Responses text events count a placeholder once`() {
        val session = newSession()
        val placeholder = session.summary().hits.single().placeholder
        val writer = SseRestoreWriter(session)
        val events = listOf(
            buildJsonObject {
                put("type", "response.output_text.delta")
                put("delta", placeholder)
            },
            buildJsonObject {
                put("type", "response.output_text.done")
                put("text", placeholder)
            },
            buildJsonObject {
                put("type", "response.completed")
                putJsonObject("response") {
                    putJsonArray("output") {
                        add(buildJsonObject {
                            put("type", "message")
                            putJsonArray("content") {
                                add(buildJsonObject {
                                    put("type", "output_text")
                                    put("text", placeholder)
                                })
                            }
                        })
                    }
                }
            },
        )
        val output = events.flatMap { feed(writer, "data: $it", "") } + writer.finish()

        assertEquals(3, dataPayloads(output).size)
        assertTrue(dataPayloads(output).all { it.contains(secret) })
        assertTrue(dataPayloads(output).none { it.contains(placeholder) })
        assertEquals(1, session.summary().restoredCount)
        assertEquals(1, session.summary().hits.single().restoredCount)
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

    @Test
    fun `complete bare placeholder is not duplicated into next event`() {
        val placeholder = placeholder()
        val bare = placeholder.removePrefix("{{").removeSuffix("}}")
        val writer = SseRestoreWriter(newSession())
        val out = ArrayList<String>()
        out += feed(writer, "data: " + chatChunk("value $bare"), "")
        out += feed(writer, "data: " + chatChunk("!"), "")
        out += writer.finish()
        val contents = dataPayloads(out).map { payload ->
            Json.parseToJsonElement(payload).jsonObject["choices"]!!.jsonArray[0].jsonObject["delta"]!!
                .jsonObject["content"]!!.jsonPrimitive.content
        }
        assertEquals(listOf("value $secret", "!"), contents)
    }

    @Test
    fun `joins multiple data lines before restoring json`() {
        val secretWithQuotes = "value\"with\"quotes"
        val session = RedactionSession(
            RedactionSettings(enabled = true, secretsEnabled = false, customWords = listOf(secretWithQuotes)),
            key,
        )
        session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", secretWithQuotes) }) }
        })
        val placeholder = session.summary().hits.single().placeholder
        val json = buildJsonObject {
            putJsonArray("choices") {
                add(buildJsonObject {
                    putJsonObject("delta") { put("content", "v $placeholder") }
                })
            }
        }.toString()
        val split = json.indexOf(':') + 1
        val writer = SseRestoreWriter(session)
        val out = feed(
            writer,
            "event: message",
            "data: " + json.substring(0, split),
            "data: " + json.substring(split),
            "",
        ) + writer.finish()
        assertTrue(out.contains("event: message"))
        val payload = out.first { it.startsWith("data:") }.removePrefix("data: ").trim()
        val content = Json.parseToJsonElement(payload).jsonObject["choices"]!!.jsonArray[0].jsonObject["delta"]!!
            .jsonObject["content"]!!.jsonPrimitive.content
        assertEquals("v $secretWithQuotes", content)
    }

    @Test
    fun `restores business ids inside tool arguments but keeps protocol ids`() {
        val session = RedactionSession(
            RedactionSettings(enabled = true, secretsEnabled = false, customWords = listOf("CUST-12345")),
            key,
        )
        session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "CUST-12345") }) }
        })
        val placeholder = session.summary().hits.single().placeholder
        val event = buildJsonObject {
            put("type", "content_block_start")
            put("index", 1)
            put("id", placeholder)
            putJsonObject("content_block") {
                put("type", "tool_use")
                put("id", "toolu_1")
                put("name", "get_customer")
                putJsonObject("input") { put("customer_id", placeholder) }
            }
        }
        val writer = SseRestoreWriter(session)
        val out = feed(writer, "data: " + event, "") + writer.finish()
        val restored = Json.parseToJsonElement(dataPayloads(out).single()).jsonObject
        assertEquals(placeholder, restored["id"]!!.jsonPrimitive.content)
        assertEquals(
            "CUST-12345",
            restored["content_block"]!!.jsonObject["input"]!!.jsonObject["customer_id"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `restores placeholder split at every boundary`() {
        val placeholder = placeholder()
        for (cut in 1 until placeholder.length) {
            val writer = SseRestoreWriter(newSession())
            val out = ArrayList<String>()
            out += feed(writer, "data: " + chatChunk("pre " + placeholder.take(cut)), "")
            out += feed(writer, "data: " + chatChunk(placeholder.drop(cut) + " post"), "")
            out += feed(writer, "data: [DONE]", "")
            out += writer.finish()
            val joined = dataPayloads(out).joinToString("") { payload ->
                Json.parseToJsonElement(payload).jsonObject["choices"].toString()
            }
            assertTrue(joined.contains(secret), "cut=" + cut + " output=" + joined)
            assertFalse(joined.contains(placeholder), "cut=" + cut + " output=" + joined)
        }
    }

    @Test
    fun `keeps dotted keys distinct from nested object paths`() {
        val session = RedactionSession(
            RedactionSettings(
                enabled = true,
                secretsEnabled = false,
                customWords = listOf("ALPHA", "BETA"),
                customWordsWhole = true,
            ),
            key,
        )
        session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "ALPHA BETA") }) }
        })
        val hits = session.summary().hits
        // 命中按请求中首次出现顺序写入：ALPHA 先于 BETA。
        val placeholders = hits.map { it.placeholder }
        assertEquals(2, placeholders.size)
        val event = buildJsonObject {
            put("a.b", placeholders[0])
            putJsonObject("a") { put("b", placeholders[1]) }
        }
        val writer = SseRestoreWriter(session)
        val out = feed(writer, "data: " + event, "") + writer.finish()
        val restored = Json.parseToJsonElement(dataPayloads(out).single()).jsonObject
        assertEquals("ALPHA", restored["a.b"]!!.jsonPrimitive.content)
        assertEquals("BETA", restored["a"]!!.jsonObject["b"]!!.jsonPrimitive.content)
    }

}
