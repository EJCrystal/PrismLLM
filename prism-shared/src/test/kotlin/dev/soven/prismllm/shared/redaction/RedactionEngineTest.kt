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

class RedactionEngineTest {
    private val key = ByteArray(32) { it.toByte() }
    private val openAiKey = "sk-proj-abcdefghijklmnopqrstuvwx1234567890"

    @Test
    fun `masks secrets and personal data and restores response`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true)
        val session = RedactionSession(settings, key)
        val request = buildJsonObject {
            put("model", "gpt-test")
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    put(
                        "content",
                        "key=$openAiKey email=alice@acme-corp.cn phone=13800138000 id=11010519491231002X card=4111 1111 1111 1111 password=hunter2",
                    )
                })
            }
        }
        val masked = session.maskRequest(request)
        val text = masked.element.toString()
        assertFalse(text.contains(openAiKey))
        assertFalse(text.contains("alice@acme-corp.cn"))
        assertFalse(text.contains("13800138000"))
        assertFalse(text.contains("11010519491231002X"))
        assertFalse(text.contains("4111 1111 1111 1111"))
        assertFalse(text.contains("hunter2"))
        assertTrue(text.contains("{{API_KEY_"))
        assertTrue(text.contains("{{EMAIL_"))
        assertTrue(text.contains("{{PHONE_"))
        assertTrue(text.contains("{{ID_CARD_"))
        assertTrue(text.contains("{{BANK_CARD_"))
        assertTrue(text.contains("{{PASSWORD_"))
        assertEquals(6, masked.hitCount)
        assertFalse(masked.blocked)

        val placeholder = masked.hits.first { it.kind == "API_KEY" }.placeholder
        val response = buildJsonObject {
            putJsonArray("choices") {
                add(buildJsonObject {
                    putJsonObject("message") {
                        put("role", "assistant")
                        put("content", "已收到 $placeholder 和 alice@acme-corp.cn")
                    }
                })
            }
        }
        val restored = session.restoreJsonElement(response).toString()
        assertTrue(restored.contains(openAiKey))
        assertTrue(restored.contains("alice@acme-corp.cn"))
        assertEquals(1, session.summary().restoredCount)
        assertEquals(0, session.summary().unrecoveredCount)
    }

    @Test
    fun `same value gets same placeholder across requests`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true)
        fun maskOnce(): String {
            val session = RedactionSession(settings, key)
            val request = buildJsonObject {
                putJsonArray("messages") { add(buildJsonObject { put("content", openAiKey) }) }
            }
            return session.maskRequest(request).hits.single().placeholder
        }
        val first = maskOnce()
        val second = maskOnce()
        assertEquals(first, second)
        assertTrue(Regex("""\{\{API_KEY_[a-z2-7]{8}\}\}""").matches(first))
    }

    @Test
    fun `keeps tool definitions while masking descriptions and tool arguments`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true)
        val session = RedactionSession(settings, key)
        val args = buildJsonObject {
            put("password", "hunter2")
            put("email", "alice@acme-corp.cn")
        }.toString()
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("id", "call_1")
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", "send")
                                put("arguments", args)
                            }
                        })
                    }
                })
            }
            putJsonArray("tools") {
                add(buildJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", "send")
                        put("description", "联系 alice@acme-corp.cn 发送消息")
                        putJsonObject("parameters") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("email") {
                                    put("type", "string")
                                    put("pattern", "^[a-z]+@acme-corp\\.cn$")
                                }
                            }
                        }
                    }
                })
            }
        }
        val masked = session.maskRequest(request)
        val toolsText = masked.element["tools"].toString()
        val pattern = masked.element["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["parameters"]!!
            .jsonObject["properties"]!!.jsonObject["email"]!!.jsonObject["pattern"]!!.jsonPrimitive.content
        assertEquals("^[a-z]+@acme-corp\\.cn$", pattern)
        assertFalse(toolsText.contains("alice@acme-corp.cn"))
        assertTrue(toolsText.contains("{{EMAIL_"))

        val maskedArgs = masked.element["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        assertFalse(maskedArgs.contains("hunter2"))
        assertFalse(maskedArgs.contains("alice@acme-corp.cn"))
        val maskedArgsObject = Json.parseToJsonElement(maskedArgs).jsonObject
        val maskedPassword = maskedArgsObject["password"]!!.jsonPrimitive.content
        val maskedEmail = maskedArgsObject["email"]!!.jsonPrimitive.content
        assertTrue(maskedPassword.startsWith("{{PASSWORD_"))
        assertTrue(maskedEmail.startsWith("{{EMAIL_"))

        val response = buildJsonObject {
            putJsonArray("choices") {
                add(buildJsonObject {
                    putJsonObject("message") {
                        putJsonArray("tool_calls") {
                            add(buildJsonObject {
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", "send")
                                    put("arguments", maskedArgs)
                                }
                            })
                        }
                    }
                })
            }
        }
        val restored = session.restoreJsonElement(response)
        val restoredArgs = restored.jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!
            .jsonObject["tool_calls"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        val restoredArgsObject = Json.parseToJsonElement(restoredArgs).jsonObject
        assertEquals("hunter2", restoredArgsObject["password"]!!.jsonPrimitive.content)
        assertEquals("alice@acme-corp.cn", restoredArgsObject["email"]!!.jsonPrimitive.content)
    }

    @Test
    fun `restores escaped value inside json tool arguments`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true)
        val session = RedactionSession(settings, key)
        val secret = "abc\"def"
        val request = buildJsonObject {
            putJsonObject("metadata") { put("password", secret) }
        }
        val masked = session.maskRequest(request)
        val placeholder = masked.hits.single().placeholder
        val response = buildJsonObject {
            putJsonArray("choices") {
                add(buildJsonObject {
                    putJsonObject("message") {
                        putJsonArray("tool_calls") {
                            add(buildJsonObject {
                                putJsonObject("function") {
                                    put("arguments", "{\"value\":\"$placeholder\"}")
                                }
                            })
                        }
                    }
                })
            }
        }
        val restored = session.restoreJsonElement(response)
        val arguments = restored.jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!
            .jsonObject["tool_calls"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        assertEquals(secret, Json.parseToJsonElement(arguments).jsonObject["value"]!!.jsonPrimitive.content)
    }

    @Test
    fun `custom words rules allowlist and actions`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = true,
            personalEnabled = true,
            customWords = listOf("Project Nightjar"),
            customWordsWhole = true,
            allowlist = listOf("alice@acme-corp.cn"),
            rules = listOf(RedactionRule(kind = "ACME", prefix = "acme-")),
            actions = mapOf("PHONE" to RedactionAction.WARN, "API_KEY" to RedactionAction.BLOCK),
        )
        val session = RedactionSession(settings, key)
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Project Nightjar acme-12345678 alice@acme-corp.cn 13800138000 $openAiKey")
                })
            }
        }
        val masked = session.maskRequest(request)
        val text = masked.element.toString()
        assertFalse(text.contains("Project Nightjar"))
        assertTrue(text.contains("{{TERM_"))
        assertFalse(text.contains("acme-12345678"))
        assertTrue(text.contains("{{ACME_"))
        assertTrue(text.contains("alice@acme-corp.cn"))
        assertTrue(text.contains("13800138000"))
        assertTrue(masked.blocked)
        assertEquals(setOf("API_KEY"), masked.blockedKinds)
        assertFalse(text.contains(openAiKey))
    }

    @Test
    fun `optional personal categories follow settings`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            personalEnabled = true,
            categories = mapOf("ip" to true),
        )
        val session = RedactionSession(settings, key)
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    put(
                        "content",
                        "ssn=456-78-9012 passport no: AB1234567 iban=DE89370400440532013000 生日：1990-05-20 mac=aa:bb:cc:dd:ee:ff ip=8.8.8.8 private=192.168.1.1",
                    )
                })
            }
        }
        val masked = session.maskRequest(request)
        val text = masked.element.toString()
        assertFalse(text.contains("456-78-9012"))
        assertTrue(text.contains("{{SSN_"))
        assertFalse(text.contains("AB1234567"))
        assertTrue(text.contains("{{PASSPORT_"))
        assertFalse(text.contains("DE89370400440532013000"))
        assertTrue(text.contains("{{IBAN_"))
        assertFalse(text.contains("1990-05-20"))
        assertTrue(text.contains("{{BIRTHDAY_"))
        assertFalse(text.contains("aa:bb:cc:dd:ee:ff"))
        assertTrue(text.contains("{{MAC_"))
        assertFalse(text.contains("8.8.8.8"))
        assertTrue(text.contains("{{IP_"))
        assertTrue(text.contains("192.168.1.1"))
    }

    @Test
    fun `preview round trips and leaves example domains alone`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true)
        val session = RedactionSession(settings, key)
        val input = "联系 alice@example.com 或 bob@acme-corp.cn，key=$openAiKey"
        val preview = session.preview(input)
        assertTrue(preview.maskedText.contains("alice@example.com"))
        assertFalse(preview.maskedText.contains("bob@acme-corp.cn"))
        assertFalse(preview.maskedText.contains(openAiKey))
        assertEquals(input, preview.restoredText)
    }
}
