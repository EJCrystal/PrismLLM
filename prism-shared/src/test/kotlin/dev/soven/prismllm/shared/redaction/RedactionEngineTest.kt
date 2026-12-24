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
import kotlin.test.assertFailsWith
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
    fun `does not count client placeholders as unrecovered`() {
        val session = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", openAiKey) }) }
        })
        val localPlaceholder = session.summary().hits.single().placeholder
        val clientPlaceholder = "{{SECRET_abcde234}}"

        val restored = session.restoreText("$clientPlaceholder $localPlaceholder")

        assertEquals("$clientPlaceholder $openAiKey", restored)
        assertEquals(1, session.summary().restoredCount)
        assertEquals(0, session.summary().unrecoveredCount)
    }

    @Test
    fun `counts a restored placeholder only once per session`() {
        val session = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", openAiKey) }) }
        })
        val placeholder = session.summary().hits.single().placeholder

        assertEquals("$openAiKey $openAiKey", session.restoreText("$placeholder $placeholder"))
        assertEquals(openAiKey, session.restoreText(placeholder))
        assertEquals(1, session.summary().restoredCount)
        assertEquals(1, session.summary().hits.single().restoredCount)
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
            put("db_pass", "hunter2")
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
        val maskedPassword = maskedArgsObject["db_pass"]!!.jsonPrimitive.content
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
        assertEquals("hunter2", restoredArgsObject["db_pass"]!!.jsonPrimitive.content)
        assertEquals("alice@acme-corp.cn", restoredArgsObject["email"]!!.jsonPrimitive.content)
    }

    @Test
    fun `restores escaped value inside json tool arguments`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true)
        val session = RedactionSession(settings, key)
        val secret = "abc\"def"
        val request = buildJsonObject {
            putJsonObject("metadata") { put("db_pass", secret) }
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
            rules = listOf(
                RedactionRule(kind = "ACME", prefix = "acme-"),
                RedactionRule(kind = "REGEX", regex = "(rx-[A-Z0-9]{8})"),
            ),
            actions = mapOf("PHONE" to RedactionAction.WARN, "API_KEY" to RedactionAction.BLOCK),
        )
        val session = RedactionSession(settings, key)
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Project Nightjar acme-12345678 rx-AB12CD34 alice@acme-corp.cn 13800138000 $openAiKey")
                })
            }
        }
        val masked = session.maskRequest(request)
        val text = masked.element.toString()
        assertFalse(text.contains("Project Nightjar"))
        assertTrue(text.contains("{{TERM_"))
        assertFalse(text.contains("acme-12345678"))
        assertTrue(text.contains("{{ACME_"))
        assertFalse(text.contains("rx-AB12CD34"))
        assertTrue(text.contains("{{REGEX_"))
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

    @Test
    fun `chinese password labels ignore following chinese prose`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = false)
        val text = "首次使用前请在插件详情页输入 163 邮箱地址和客户端授权密码并完成连接测试。"

        val preview = RedactionSession(settings, key).preview(text)

        assertEquals(text, preview.maskedText)
        assertEquals(text, preview.restoredText)
        assertTrue(preview.hits.isEmpty())
    }

    @Test
    fun `chinese password labels mask non chinese values with optional separators`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = false)
        val password = "S3cret!pass"
        val cases = listOf(
            "密码：$password",
            "密码 $password",
            "密码$password",
            "密码为$password",
        )

        for (input in cases) {
            val preview = RedactionSession(settings, key).preview(input)
            assertEquals(input, preview.restoredText)
            assertFalse(preview.maskedText.contains(password))
            assertEquals(listOf("PASSWORD"), preview.hits.map { it.kind })
        }

        val chinesePassword = "密码：中文密码"
        val preview = RedactionSession(settings, key).preview(chinesePassword)
        assertEquals(chinesePassword, preview.maskedText)
        assertTrue(preview.hits.isEmpty())
    }

    @Test
    fun `chinese password labels skip mixed values containing chinese`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = false)
        val cases = listOf(
            "密码：abcd中文efgh",
            "密码：abcd中文",
        )

        for (input in cases) {
            val preview = RedactionSession(settings, key).preview(input)
            assertEquals(input, preview.maskedText)
            assertTrue(preview.hits.isEmpty())
        }
    }

    @Test
    fun `field name detection respects secrets switch`() {
        val request = buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("role", "user"); put("content", "hi") }) }
            putJsonObject("metadata") {
                put("db_password", "hunter2")
                put("api_key", "abc12345")
            }
        }
        val off = RedactionSession(
            RedactionSettings(enabled = true, secretsEnabled = false, personalEnabled = true, action = RedactionAction.BLOCK),
            key,
        )
        val maskedOff = off.maskRequest(request)
        assertFalse(maskedOff.blocked)
        assertTrue(maskedOff.element.toString().contains("hunter2"))

        val on = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true, action = RedactionAction.BLOCK), key)
        val maskedOn = on.maskRequest(request)
        assertTrue(maskedOn.blocked)
        assertFalse(maskedOn.element.toString().contains("hunter2"))
    }

    @Test
    fun `custom block rules apply inside sensitive field values`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = true,
            customWords = listOf("Project Nightjar"),
            customWordsWhole = true,
            actions = mapOf("TERM" to RedactionAction.BLOCK),
        )
        val request = buildJsonObject {
            putJsonObject("metadata") { put("password", "Project Nightjar") }
        }
        val masked = RedactionSession(settings, key).maskRequest(request)
        assertTrue(masked.blocked)
        assertTrue("TERM" in masked.blockedKinds)
        assertTrue(masked.hits.any { it.kind == "TERM" })
        assertFalse(masked.element.toString().contains("Project Nightjar"))
    }

    @Test
    fun `private keys are masked and restored`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true)
        val session = RedactionSession(settings, key)
        val privateKey = "-----BEGIN RSA PRIVATE KEY-----\\nMIIEowIBAAKCAQEA\\n-----END RSA PRIVATE KEY-----"
        val masked = session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "key=$privateKey") }) }
        })
        val text = masked.element.toString()
        assertFalse(text.contains("BEGIN RSA PRIVATE KEY"))
        assertTrue(text.contains("{{PRIVATE_KEY_"))
        val content = masked.element["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(session.restoreText(content).contains(privateKey))
    }

    @Test
    fun `unclosed private key markers stay fast`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true)
        val text = "-----BEGIN PRIVATE KEY-----".repeat(10_000)
        val started = System.nanoTime()
        val masked = RedactionSession(settings, key).maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", text) }) }
        })
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertFalse(masked.blocked)
        assertTrue(elapsedMs < 2_000, "private key scan took " + elapsedMs + "ms")
    }

    @Test
    fun `tool argument business ids and names are masked and blocked`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            personalEnabled = false,
            customWords = listOf("CUST-12345"),
            customWordsWhole = true,
            actions = mapOf("TERM" to RedactionAction.BLOCK),
        )
        val args = "{\"customer_id\":\"CUST-12345\",\"name\":\"CUST-12345\"}"
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", "lookup")
                                put("arguments", args)
                            }
                        })
                    }
                })
            }
        }
        val masked = RedactionSession(settings, key).maskRequest(request)
        assertTrue(masked.blocked)
        assertFalse(masked.element.toString().contains("CUST-12345"))
    }

    @Test
    fun `crossing redaction spans are fully covered and restored`() {
        val apiKey = "sk-proj-" + "A".repeat(24) + "12345"
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = true,
            personalEnabled = false,
            customWords = listOf("prefix sk-proj-"),
            customWordsWhole = false,
        )
        val session = RedactionSession(settings, key)
        val content = "prefix $apiKey tail"
        val masked = session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", content) }) }
        })
        val maskedContent = masked.element["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertFalse(maskedContent.contains(apiKey))
        assertFalse(maskedContent.contains(apiKey.takeLast(10)))
        assertEquals(content, session.restoreText(maskedContent))
    }

    @Test
    fun `long text with url separator stays fast`() {
        val session = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        val inputs = listOf("a".repeat(200_000) + " ://", "a".repeat(200_000) + "://")
        for (text in inputs) {
            val started = System.nanoTime()
            val masked = session.maskRequest(buildJsonObject {
                putJsonArray("messages") { add(buildJsonObject { put("content", text) }) }
            })
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertFalse(masked.blocked)
            assertTrue(elapsedMs < 2_000, "url scan took " + elapsedMs + "ms")
        }
    }

    @Test
    fun `restore json or text restores business ids in tool arguments`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            personalEnabled = false,
            customWords = listOf("CUST-12345"),
            customWordsWhole = true,
        )
        val session = RedactionSession(settings, key)
        val args = "{\"customer_id\":\"CUST-12345\",\"name\":\"CUST-12345\"}"
        val masked = session.maskRequest(buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", "lookup")
                                put("arguments", args)
                            }
                        })
                    }
                })
            }
        })
        val maskedArgs = masked.element["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        assertFalse(maskedArgs.contains("CUST-12345"))
        val restored = Json.parseToJsonElement(session.restoreJsonOrText(maskedArgs)).jsonObject
        assertEquals("CUST-12345", restored["customer_id"]!!.jsonPrimitive.content)
        assertEquals("CUST-12345", restored["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `short sensitive field still applies custom word masking`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = true,
            personalEnabled = false,
            customWords = listOf("ABCD"),
            customWordsWhole = true,
        )
        val masked = RedactionSession(settings, key).maskRequest(buildJsonObject {
            putJsonObject("metadata") { put("api_key", "ABCD") }
        })
        assertFalse(masked.element.toString().contains("ABCD"))
        assertTrue(masked.hits.any { it.kind == "TERM" })
    }

    @Test
    fun `warn sensitive field still masks nested custom word matches`() {
        val term = "Project Nightjar"
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = true,
            personalEnabled = false,
            customWords = listOf(term),
            customWordsWhole = true,
            actions = mapOf("SECRET" to RedactionAction.WARN),
        )
        val masked = RedactionSession(settings, key).maskRequest(buildJsonObject {
            putJsonObject("metadata") { put("api_key", term) }
        })
        val text = masked.element.toString()
        assertFalse(text.contains(term))
        assertTrue(masked.hits.any { it.kind == "TERM" && it.action == RedactionAction.MASK })
        assertTrue(masked.hits.any { it.kind == "SECRET" && it.action == RedactionAction.WARN })
        assertFalse(masked.blocked)
    }

    @Test
    fun `custom regex rules use re2 and reject unsupported syntax`() {
        assertFailsWith<IllegalArgumentException> {
            normalizeRedactionSettings(RedactionSettings(rules = listOf(RedactionRule(kind = "X", regex = "(?=a)"))))
        }
        val settings = normalizeRedactionSettings(
            RedactionSettings(enabled = true, secretsEnabled = false, rules = listOf(RedactionRule(kind = "LONG", regex = "(a+)+$"))),
        )
        val session = RedactionSession(settings, key)
        val text = "a".repeat(20_000) + "!"
        val started = System.nanoTime()
        val masked = session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", text) }) }
        })
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 2_000, "RE2 matching took ${elapsedMs}ms")
        assertTrue(masked.element.toString().contains("\"content\":\"$text\""))
    }

    @Test
    fun `overlapping warn does not suppress block`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            personalEnabled = false,
            customWords = listOf("Project Nightjar"),
            customWordsCaseInsensitive = true,
            rules = listOf(RedactionRule(kind = "BLOCKED", regex = "Nightjar")),
            actions = mapOf("TERM" to RedactionAction.WARN, "BLOCKED" to RedactionAction.BLOCK),
        )
        val request = buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "Project Nightjar") }) }
        }
        val masked = RedactionSession(settings, key).maskRequest(request)
        assertTrue(masked.blocked)
        assertTrue("BLOCKED" in masked.blockedKinds)
        assertFalse(masked.element.toString().contains("Nightjar"))

        val warnOnly = RedactionSession(settings.copy(rules = emptyList()), key).maskRequest(request)
        assertFalse(warnOnly.blocked)
        assertTrue(warnOnly.element.toString().contains("Project Nightjar"))
    }

    @Test
    fun `tool arguments keep parameter names and mask values`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            personalEnabled = false,
            customWords = listOf("customer_code"),
            customWordsCaseInsensitive = false,
        )
        val session = RedactionSession(settings, key)
        val args = "{\"customer_code\":\"customer_code\"}"
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", "lookup")
                                put("arguments", args)
                            }
                        })
                    }
                })
            }
        }
        val masked = session.maskRequest(request)
        val maskedArgs = masked.element["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        val parsed = Json.parseToJsonElement(maskedArgs).jsonObject
        assertTrue("customer_code" in parsed)
        assertTrue(parsed["customer_code"]!!.jsonPrimitive.content.startsWith("{{TERM_"))
    }

    @Test
    fun `custom rule match cap blocks instead of sending partial mask`() {
        val settings = normalizeRedactionSettings(
            RedactionSettings(enabled = true, secretsEnabled = false, rules = listOf(RedactionRule(kind = "MANY", regex = "x"))),
        )
        val content = "x".repeat(600)
        val masked = RedactionSession(settings, key).maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", content) }) }
        })
        assertTrue(masked.blocked)
        assertTrue("MANY" in masked.blockedKinds)
    }

    @Test
    fun `data prefix in message text is still masked and blocked`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, action = RedactionAction.BLOCK)
        val session = RedactionSession(settings, key)
        val sampleKey = "sk-1234567890abcdefghijKLMN"
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject { put("content", "data: $sampleKey") })
            }
        }
        val masked = session.maskRequest(request)
        assertTrue(masked.blocked)
        assertFalse(masked.element.toString().contains(sampleKey))
        val placeholder = session.summary().hits.single().placeholder
        val response = buildJsonObject {
            putJsonArray("choices") {
                add(buildJsonObject {
                    putJsonObject("delta") { put("content", "data: $placeholder") }
                })
            }
        }
        assertTrue(session.restoreJsonElement(response).toString().contains(sampleKey))
    }

    @Test
    fun `data uri exemption applies only to media data fields`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = true,
            customWords = listOf("AAAA"),
            customWordsCaseInsensitive = false,
        )
        val session = RedactionSession(settings, key)
        val sampleKey = "sk-1234567890abcdefghijKLMN"
        val args = buildJsonObject {
            put("data", "data:image/png;base64,AAAA")
            put("token", sampleKey)
        }.toString()
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", "upload")
                                put("arguments", args)
                            }
                        })
                    }
                })
            }
        }
        val masked = session.maskRequest(request)
        val maskedArgs = masked.element["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        val parsed = Json.parseToJsonElement(maskedArgs).jsonObject
        assertEquals("data:image/png;base64,AAAA", parsed["data"]!!.jsonPrimitive.content)
        assertFalse(parsed["token"]!!.jsonPrimitive.content.contains(sampleKey))
        assertTrue(parsed["token"]!!.jsonPrimitive.content.startsWith("{{SECRET_"))
    }

    @Test
    fun `many repeated custom word matches block quickly`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = false, customWords = listOf("aa"))
        val session = RedactionSession(settings, key)
        val text = "aa ".repeat(60_000)
        val started = System.nanoTime()
        val masked = session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", text) }) }
        })
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(masked.blocked)
        assertTrue(elapsedMs < 2_000, "repeated custom-word matching took ${elapsedMs}ms")
    }

    @Test
    fun `case insensitive custom words survive length changing unicode`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            customWords = listOf("Project Nightjar"),
            customWordsCaseInsensitive = true,
        )
        val masked = RedactionSession(settings, key).maskRequest(buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject { put("content", "İ project nightjar") })
            }
        })
        val text = masked.element.toString()
        assertFalse(text.contains("project nightjar"))
        assertTrue(text.contains("{{TERM_"))
    }

    @Test
    fun `short allowlist does not shield longer sensitive match`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            customWords = listOf("Project", "Project Nightjar"),
            customWordsCaseInsensitive = false,
            allowlist = listOf("Project"),
            action = RedactionAction.BLOCK,
        )
        val masked = RedactionSession(settings, key).maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "Project Nightjar") }) }
        })
        assertTrue(masked.blocked)
        assertFalse(masked.element.toString().contains("Project Nightjar"))
    }

    @Test
    fun `pdf file_data data uri remains intact`() {
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            customWords = listOf("AAAA"),
            customWordsCaseInsensitive = false,
        )
        val args = buildJsonObject {
            put("file_data", "data:application/pdf;base64,AAAA")
        }.toString()
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", "upload")
                                put("arguments", args)
                            }
                        })
                    }
                })
            }
        }
        val masked = RedactionSession(settings, key).maskRequest(request)
        val maskedArgs = masked.element["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content
        assertEquals(
            "data:application/pdf;base64,AAAA",
            Json.parseToJsonElement(maskedArgs).jsonObject["file_data"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `long text without at sign stays fast with personal detection enabled`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = false, personalEnabled = true)
        val text = "a".repeat(200_000)
        val started = System.nanoTime()
        val masked = RedactionSession(settings, key).maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", text) }) }
        })
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 2_000, "email scan took ${elapsedMs}ms")
        assertFalse(masked.blocked)
    }

    @Test
    fun `long request text without sensitive values stays fast with secrets enabled`() {
        val session = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        val text = "a".repeat(200_000)
        val started = System.nanoTime()
        val masked = session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", text) }) }
        })
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertFalse(masked.blocked)
        assertTrue(elapsedMs < 2_000, "secret scan took ${elapsedMs}ms")

        val urlSession = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        val urlMasked = urlSession.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "postgres://user:abc123@db.internal/app") }) }
        })
        val urlText = urlMasked.element.toString()
        assertTrue(urlText.contains("{{PASSWORD_"))
        assertFalse(urlText.contains("abc123"))
    }

    @Test
    fun `long response scan without placeholders stays fast after a hit`() {
        val session = RedactionSession(RedactionSettings(enabled = true, secretsEnabled = true), key)
        session.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "key=$openAiKey") }) }
        })
        val text = "a".repeat(200_000)
        val started = System.nanoTime()
        val restored = session.restoreText(text)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(text, restored)
        assertTrue(elapsedMs < 2_000, "response scan took ${elapsedMs}ms")
        assertFalse(session.containsPlaceholderCandidate(text))
    }

    @Test
    fun `preview exposes matched values and allowlist supports placeholder entries`() {
        val initialSettings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true)
        val preview = RedactionSession(initialSettings, key).preview("key=$openAiKey email=alice@acme-corp.cn")
        val apiHit = preview.hits.first { it.kind == "API_KEY" }
        val emailHit = preview.hits.first { it.kind == "EMAIL" }
        assertEquals(listOf(openAiKey), apiHit.values)
        assertEquals(listOf("alice@acme-corp.cn"), emailHit.values)

        val whitelistedSettings = initialSettings.copy(allowlist = listOf(emailHit.placeholder))
        val masked = RedactionSession(whitelistedSettings, key).maskRequest(buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject { put("content", "key=$openAiKey email=alice@acme-corp.cn") })
            }
        })
        val output = masked.element.toString()
        assertFalse(output.contains(openAiKey))
        assertTrue(output.contains("alice@acme-corp.cn"))
        assertEquals(1, masked.hitCount)
    }

    @Test
    fun `conversation cache preserves mappings within ttl and isolates callers`() {
        var now = 1_000L
        val cache = RedactionConversationCache(ttlMs = 60_000L, nowMs = { now })
        val settings = RedactionSettings(enabled = true, secretsEnabled = true)

        val turn1 = RedactionSession(settings, key)
        val masked1 = turn1.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "key=$openAiKey") }) }
        })
        val placeholder = masked1.hits.single().placeholder
        cache.put("caller-1", "sess-a", turn1.capturedMappings())

        assertTrue(cache.get("caller-2", "sess-a").isEmpty())
        val turn2 = RedactionSession(settings, key, cache.get("caller-1", "sess-a"))
        val masked2 = turn2.maskRequest(buildJsonObject {
            putJsonArray("messages") { add(buildJsonObject { put("content", "repeat $placeholder") }) }
        })
        assertEquals(0, masked2.hitCount)
        assertTrue(turn2.hasRestorableBindings())
        assertEquals("use $openAiKey", turn2.restoreText("use $placeholder"))

        now = 62_000L
        assertTrue(cache.get("caller-1", "sess-a").isEmpty())
    }

    @Test
    fun `previewJson masks and restores request json while preserving schema and model`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = true, personalEnabled = true)
        val request = buildJsonObject {
            put("model", "gpt-4.1-mini")
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "user"); put("content", "key=$openAiKey email=alice@acme-corp.cn") })
            }
            putJsonObject("metadata") {
                put("db_password", "hunter2")
            }
        }
        val preview = RedactionSession(settings, key).previewJson(request)
        assertFalse(preview.maskedText.contains(openAiKey))
        assertFalse(preview.maskedText.contains("alice@acme-corp.cn"))
        assertFalse(preview.maskedText.contains("hunter2"))
        assertTrue(preview.maskedText.contains("gpt-4.1-mini"))
        assertTrue(preview.restoredText.contains(openAiKey))
        assertTrue(preview.restoredText.contains("alice@acme-corp.cn"))
        assertTrue(preview.restoredText.contains("hunter2"))
        assertTrue(preview.unrecoveredPlaceholders.isEmpty())
    }

    @Test
    fun `previewJson reports residual bound placeholder inside response kept keys without affecting summary`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = false, personalEnabled = true)
        val request = buildJsonObject {
            putJsonObject("metadata") {
                put("obfuscation", "alice@acme-corp.cn")
            }
        }
        val session = RedactionSession(settings, key)
        val preview = session.previewJson(request)
        assertTrue(preview.restoredText.contains("{{EMAIL_"))
        assertEquals(1, preview.unrecoveredPlaceholders.size)
        assertTrue(preview.unrecoveredPlaceholders.single().startsWith("{{EMAIL_"))
        assertEquals(0, session.summary().unrecoveredCount)
    }

    @Test
    fun `maskRequest captures compact hit comparison values only when requested and skips warn`() {
        val longCustom = "A".repeat(600)
        val settings = RedactionSettings(
            enabled = true,
            secretsEnabled = false,
            personalEnabled = true,
            customWords = listOf(longCustom),
            actions = mapOf("EMAIL" to RedactionAction.WARN),
        )
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "mail=alice@acme-corp.cn ip=8.8.8.8 secret=$longCustom")
                })
            }
        }
        val withoutCapture = RedactionSession(settings, key)
        withoutCapture.maskRequest(request)
        assertTrue(withoutCapture.capturedHitComparisons().isEmpty())

        val withCapture = RedactionSession(settings.copy(categories = mapOf("ip" to true)), key)
        withCapture.maskRequest(request, captureHitValues = true)
        val captured = withCapture.capturedHitComparisons()
        assertTrue(captured.none { it.kind == "EMAIL" }, "WARN hits must not be captured")
        val ipEntry = captured.single { it.kind == "IP" }
        assertEquals("8.8.8.8", ipEntry.values.single().before)
        assertFalse(ipEntry.values.single().truncated)
        val termEntry = captured.single { it.kind == "TERM" }
        assertEquals(512, termEntry.values.single().before.length)
        assertTrue(termEntry.values.single().truncated)
    }

    @Test
    fun `kotlin labeled expressions and code property identifiers are not masked as email`() {
        val settings = RedactionSettings(enabled = true, secretsEnabled = false, personalEnabled = true)
        val session = RedactionSession(settings, key)
        val input = """
            .metadata(this@toS3PutObjectRequest.metadata)
            .contentLength(this@toS3PutObjectRequest.contentLength)
            this@toS3PutObjectRequest.contentType?.let { contentType(it) }
            this@toS3PutObjectRequest.checksum?.let { checksum -> }
            .id(this@outer.id)
            this@outer.id?.let { it }
            super@base.method()
            foo@bar.metadata
            foo@bar.contentLength
            foo@bar.kt
            real=alice@acme-corp.cn
            mixed=alice@MyCompany.com
            mixedTld=alice@acme.cOm
            upper=alice@acme.COM
            cap=alice@acme.Com
            kw1=this@acme-corp.cn
            kw2=return@acme-corp.cn
            kw3=break@acme-corp.cn
            kw4=continue@acme-corp.cn
            kw5=this@Acme.io
            kw6=super@MyCompany.dev
            admin1=super@acme-corp.cn(管理员)
            admin2=super@acme-corp.cn!!
        """.trimIndent()

        val preview = session.preview(input)

        assertTrue(preview.maskedText.contains("this@toS3PutObjectRequest.metadata"))
        assertTrue(preview.maskedText.contains("this@toS3PutObjectRequest.contentLength"))
        assertTrue(preview.maskedText.contains("this@toS3PutObjectRequest.contentType"))
        assertTrue(preview.maskedText.contains("this@toS3PutObjectRequest.checksum"))
        assertTrue(preview.maskedText.contains(".id(this@outer.id)"))
        assertTrue(preview.maskedText.contains("this@outer.id?.let"))
        assertTrue(preview.maskedText.contains("super@base.method()"))
        assertTrue(preview.maskedText.contains("foo@bar.metadata"))
        assertTrue(preview.maskedText.contains("foo@bar.contentLength"))
        assertTrue(preview.maskedText.contains("foo@bar.kt"))
        assertFalse(preview.maskedText.contains("alice@acme-corp.cn"))
        assertFalse(preview.maskedText.contains("alice@MyCompany.com"))
        assertFalse(preview.maskedText.contains("alice@acme.cOm"))
        assertFalse(preview.maskedText.contains("alice@acme.COM"))
        assertFalse(preview.maskedText.contains("alice@acme.Com"))
        assertFalse(preview.maskedText.contains("this@acme-corp.cn"))
        assertFalse(preview.maskedText.contains("return@acme-corp.cn"))
        assertFalse(preview.maskedText.contains("break@acme-corp.cn"))
        assertFalse(preview.maskedText.contains("continue@acme-corp.cn"))
        assertFalse(preview.maskedText.contains("this@Acme.io"))
        assertFalse(preview.maskedText.contains("super@MyCompany.dev"))
        assertFalse(preview.maskedText.contains("super@acme-corp.cn"))
        assertEquals(13, preview.hits.sumOf { it.count })
        assertEquals(input, preview.restoredText)
    }
}
