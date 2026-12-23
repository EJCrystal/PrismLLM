package dev.soven.prismllm.protocol

import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

class ToolSchemaNormalizerTest {
    private val emptyRequired = JsonArray(emptyList())

    @ParameterizedTest
    @EnumSource(GatewayProtocol::class)
    fun fillsMissingAndNullRequiredWithoutChangingTheOriginal(protocol: GatewayProtocol) {
        listOf(
            json("""{"type":"object","properties":{},"additionalProperties":false}"""),
            json("""{"type":"object","properties":{},"additionalProperties":false,"required":null}"""),
        ).forEach { schema ->
            val original = request(schema, protocol)
            val snapshot = original.toString()

            val normalized = ToolSchemaNormalizer.normalize(original, protocol)

            assertEquals(JsonObject(schema + ("required" to emptyRequired)), schemaOf(normalized, protocol))
            assertEquals(snapshot, original.toString())
            assertSame(normalized, ToolSchemaNormalizer.normalize(normalized, protocol))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["[]", """["name"]""", "[null]", """"name"""", "false", "42", "{}"])
    fun preservesExistingArraysAndMalformedNonNullValues(required: String) {
        val original = request(json("""{"type":"object","properties":{"name":{"type":"string"}},"required":$required}"""))

        assertSame(original, ToolSchemaNormalizer.normalize(original, GatewayProtocol.CHAT_COMPLETIONS))
    }

    @Test
    fun normalizesNestedObjectsButNotPropertyMapsOrAnnotationPayloads() {
        val schema = json(
            """
            {
                "type":"object",
                "properties":{
                    "required":{"type":"object","properties":{}},
                    "items":{"type":"array","items":{"type":"object","required":null}},
                    "nullable":{"type":["object","null"],"properties":{}},
                    "inferred":{"properties":{}}
                },
                "required":["required"],
                "additionalProperties":false,
                "default":{"type":"object","required":null},
                "examples":[{"type":"object"}],
                "enum":[{"type":"object","required":null}],
                "const":{"type":"object"},
                "x-metadata":{"type":"object","required":null}
            }
            """.trimIndent(),
        )

        val normalized = normalizeSchema(schema)
        val properties = normalized["properties"]!!.jsonObject

        assertEquals(schema["required"], normalized["required"])
        assertEquals(schema.keys, normalized.keys)
        assertFalse("required" in properties["required"]!!.jsonObject["properties"]!!.jsonObject)
        listOf("required", "nullable", "inferred").forEach { name ->
            assertEquals(emptyRequired, properties[name]!!.jsonObject["required"])
        }
        assertEquals(emptyRequired, properties["items"]!!.jsonObject["items"]!!.jsonObject["required"])
        listOf("default", "examples", "enum", "const", "x-metadata", "additionalProperties").forEach { keyword ->
            assertEquals(schema[keyword], normalized[keyword])
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["properties", "patternProperties", "\$defs", "definitions", "dependentSchemas", "dependencies"])
    fun visitsOnlySchemaValuesInSchemaMaps(keyword: String) {
        val schema = json("""{"type":"object","$keyword":{"required":{"type":"object"}}}""")

        val normalized = normalizeSchema(schema)

        assertEquals(emptyRequired, normalized["required"])
        assertEquals(setOf("required"), normalized[keyword]!!.jsonObject.keys)
        assertEquals(emptyRequired, normalized[keyword]!!.jsonObject["required"]!!.jsonObject["required"])
    }

    @ParameterizedTest
    @ValueSource(strings = ["allOf", "anyOf", "oneOf", "prefixItems", "items"])
    fun visitsSchemaArraysWithoutChangingNonObjectSchemas(keyword: String) {
        val schema = json("""{"$keyword":[{"type":"object","required":null},{"type":"string"},true,false]}""")

        val normalized = normalizeSchema(schema)
        val branches = normalized[keyword]!!.jsonArray

        assertEquals(emptyRequired, branches[0].jsonObject["required"])
        assertEquals(schema[keyword]!!.jsonArray.drop(1), branches.drop(1))
        assertFalse("required" in normalized)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "additionalProperties", "additionalItems", "unevaluatedProperties", "unevaluatedItems", "items",
        "contains", "propertyNames", "not", "if", "then", "else", "contentSchema",
    ])
    fun visitsSingleSchemaKeywords(keyword: String) {
        val normalized = normalizeSchema(json("""{"$keyword":{"type":"object"}}"""))

        assertEquals(emptyRequired, normalized[keyword]!!.jsonObject["required"])
    }

    @Test
    fun preservesPropertyDependenciesAndBooleanSchemas() {
        val schema = json("""{"type":"object","required":[],"dependencies":{"name":["other"]},"additionalProperties":false,"properties":{"flag":true}}""")
        val original = request(schema)

        assertSame(original, ToolSchemaNormalizer.normalize(original, GatewayProtocol.CHAT_COMPLETIONS))
    }

    @Test
    fun doesNotAlterMessagesArgumentsMetadataOrCustomToolPayloads() {
        val original = json(
            """
            {
                "tools":[
                    {"type":"function","function":{"name":"run","description":"keep","strict":true,"parameters":{"type":"object","additionalProperties":false}}},
                    {"type":"custom","custom":{"parameters":{"type":"object","required":null}}}
                ],
                "messages":[
                    {"role":"user","content":"keep the prompt"},
                    {"role":"assistant","tool_calls":[{"id":"call_1","type":"function","function":{"name":"run","arguments":"{\"type\":\"object\",\"required\":null}"}}]},
                    {"role":"tool","tool_call_id":"call_1","content":"{\"type\":\"object\"}"}
                ],
                "metadata":{"type":"object","required":null}
            }
            """.trimIndent(),
        )

        val normalized = ToolSchemaNormalizer.normalize(original, GatewayProtocol.CHAT_COMPLETIONS)
        val before = original["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject
        val after = normalized["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject
        val expectedParameters = JsonObject(before["parameters"]!!.jsonObject + ("required" to emptyRequired))

        assertEquals(JsonObject(before + ("parameters" to expectedParameters)), after)
        assertSame(original["messages"], normalized["messages"])
        assertSame(original["metadata"], normalized["metadata"])
        assertSame(original["tools"]!!.jsonArray[1], normalized["tools"]!!.jsonArray[1])
    }

    @Test
    fun normalizesResponsesNamespacesButNotBuiltInTools() {
        val original = json("""{"tools":[{"type":"namespace","name":"mqtt","tools":[{"type":"function","name":"list_connections","parameters":{"type":"object"}}]},{"type":"web_search","parameters":{"type":"object","required":null}}]}""")

        val normalized = ToolSchemaNormalizer.normalize(original, GatewayProtocol.RESPONSES)
        val tools = normalized["tools"]!!.jsonArray

        assertEquals(emptyRequired, tools[0].jsonObject["tools"]!!.jsonArray[0].jsonObject["parameters"]!!.jsonObject["required"])
        assertSame(original["tools"]!!.jsonArray[1], tools[1])
    }

    @Test
    fun preservesReservedResponsesNamespaceSchemasForExactUpstreamMatch() {
        val original = json(
            """
            {"tools":[
                {"type":"namespace","name":"collaboration","tools":[
                    {"type":"function","name":"list_agents","parameters":{"type":"object","additionalProperties":false,"properties":{"path_prefix":{"type":"string"},"filter":{"type":"object","properties":{"name":{"type":"string"}}}}}},
                    {"type":"function","name":"wait_agent","parameters":{"type":"object","additionalProperties":false,"properties":{"timeout_ms":{"type":"number"}}}}
                ]}
            ]}
            """.trimIndent(),
        )

        val normalized = ToolSchemaNormalizer.normalize(original, GatewayProtocol.RESPONSES)

        assertSame(original, normalized)
    }

    @Test
    fun normalizesLegacyChatFunctions() {
        val original = json("""{"functions":[{"name":"run","parameters":{"type":"object","required":null}}],"function_call":{"name":"run"}}""")

        val normalized = ToolSchemaNormalizer.normalize(original, GatewayProtocol.CHAT_COMPLETIONS)

        assertEquals(emptyRequired, normalized["functions"]!!.jsonArray[0].jsonObject["parameters"]!!.jsonObject["required"])
        assertSame(original["function_call"], normalized["function_call"])
    }

    @Test
    fun normalizesCustomMessagesToolsButNotServerTools() {
        val original = json("""{"tools":[{"type":"custom","name":"run","input_schema":{"type":"object","required":null}},{"type":"computer_20250124","name":"computer","input_schema":{"type":"object","required":null}}]}""")

        val normalized = ToolSchemaNormalizer.normalize(original, GatewayProtocol.MESSAGES)

        assertEquals(emptyRequired, normalized["tools"]!!.jsonArray[0].jsonObject["input_schema"]!!.jsonObject["required"])
        assertSame(original["tools"]!!.jsonArray[1], normalized["tools"]!!.jsonArray[1])
    }

    @Test
    fun supportsGeminiUppercaseTypesAndParametersJsonSchemaWithoutTouchingBuiltIns() {
        val original = json("""{"tools":[{"functionDeclarations":[{"name":"run","parameters":{"type":"OBJECT","properties":{"child":{"type":"OBJECT","required":null}}}},{"name":"other","parametersJsonSchema":{"type":"object","required":null}}]},{"googleSearch":{}}]}""")

        val normalized = ToolSchemaNormalizer.normalize(original, GatewayProtocol.GEMINI)
        val declarations = normalized["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray
        val parameters = declarations[0].jsonObject["parameters"]!!.jsonObject

        assertEquals(emptyRequired, parameters["required"])
        assertEquals(emptyRequired, parameters["properties"]!!.jsonObject["child"]!!.jsonObject["required"])
        assertEquals(emptyRequired, declarations[1].jsonObject["parametersJsonSchema"]!!.jsonObject["required"])
        assertSame(original["tools"]!!.jsonArray[1], normalized["tools"]!!.jsonArray[1])
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "http://json-schema.org/draft-03/schema#",
        "http://json-schema.org/draft-04/schema#",
        "https://json-schema.org/draft-04/schema",
        "http://json-schema.org/draft-04/hyper-schema#",
        "https://json-schema.org/draft-04/hyper-schema",
    ])
    fun respectsExplicitLegacyDialectsThatDoNotAllowEmptyRequiredArrays(dialect: String) {
        val legacy = JsonObject(
            json("""{"type":"object","properties":{"nested":{"type":"object"}}}""") +
                ("\$schema" to JsonPrimitive(dialect)),
        )
        val original = request(legacy)

        assertSame(original, ToolSchemaNormalizer.normalize(original, GatewayProtocol.CHAT_COMPLETIONS))

        val modern = JsonObject(legacy + ("\$schema" to JsonPrimitive("http://json-schema.org/draft-07/schema#")))
        assertEquals(emptyRequired, normalizeSchema(modern)["required"])
    }

    @Test
    fun keepsNestedLegacyDialectSubtreesUnchanged() {
        val legacy = JsonObject(
            json("""{"type":"object","properties":{"nested":{"type":"object"}}}""") +
                ("\$schema" to JsonPrimitive("http://json-schema.org/draft-04/hyper-schema#")),
        )
        val schema = JsonObject(
            json("""{"type":"object"}""") +
                ("properties" to JsonObject(mapOf("legacy" to legacy, "modern" to json("""{"type":"object"}""")))),
        )

        val normalized = normalizeSchema(schema)
        val properties = normalized["properties"]!!.jsonObject

        assertEquals(emptyRequired, normalized["required"])
        assertEquals(legacy, properties["legacy"])
        assertEquals(emptyRequired, properties["modern"]!!.jsonObject["required"])
    }

    @ParameterizedTest
    @ValueSource(strings = ["\$defs", "definitions"])
    fun normalizesReusableSchemaContainersAcrossModernDialectsWithoutResolvingReferences(container: String) {
        listOf("http://json-schema.org/draft-07/schema#", "https://json-schema.org/draft/2020-12/schema").forEach { dialect ->
            val definitions = json("""{"missing":{"type":"object"},"null":{"type":"object","required":null},"kept":{"type":"object","required":["name"]}}""")
            val reference = JsonObject(mapOf("\$ref" to JsonPrimitive("#/$container/missing")))
            val recursive = JsonObject(
                json("""{"type":"object"}""") +
                    ("properties" to JsonObject(mapOf("self" to JsonObject(mapOf("\$ref" to JsonPrimitive("#/$container/recursive")))))),
            )
            val schema = JsonObject(
                mapOf(
                    "\$schema" to JsonPrimitive(dialect),
                    "type" to JsonPrimitive("object"),
                    "properties" to JsonObject(mapOf("child" to reference)),
                    container to JsonObject(definitions + ("recursive" to recursive)),
                ),
            )
            val original = request(schema)
            val snapshot = original.toString()

            val normalized = schemaOf(ToolSchemaNormalizer.normalize(original, GatewayProtocol.CHAT_COMPLETIONS), GatewayProtocol.CHAT_COMPLETIONS)
            val normalizedDefinitions = normalized[container]!!.jsonObject

            assertEquals(emptyRequired, normalizedDefinitions["missing"]!!.jsonObject["required"])
            assertEquals(emptyRequired, normalizedDefinitions["null"]!!.jsonObject["required"])
            assertEquals(definitions["kept"], normalizedDefinitions["kept"])
            assertEquals(JsonObject(recursive + ("required" to emptyRequired)), normalizedDefinitions["recursive"])
            assertEquals(schema["properties"], normalized["properties"])
            assertEquals(schema["\$schema"], normalized["\$schema"])
            assertEquals(snapshot, original.toString())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["{}", """{"tools":null}""", """{"tools":{}}""", """{"tools":[null,42]}""", """{"tools":[{"type":"function","function":{"parameters":null}}]}"""])
    fun leavesAbsentOrMalformedToolDefinitionsAlone(raw: String) {
        val original = json(raw)
        assertSame(original, ToolSchemaNormalizer.normalize(original, GatewayProtocol.CHAT_COMPLETIONS))
    }

    @Test
    fun doesNotGuessEnvelopesWithoutAProtocol() {
        val original = request(json("""{"type":"object","required":null}"""))
        assertSame(original, ToolSchemaNormalizer.normalize(original, null))
        assertEquals(JsonNull, schemaOf(original, GatewayProtocol.CHAT_COMPLETIONS)["required"])
    }

    private fun normalizeSchema(schema: JsonObject): JsonObject =
        schemaOf(ToolSchemaNormalizer.normalize(request(schema), GatewayProtocol.CHAT_COMPLETIONS), GatewayProtocol.CHAT_COMPLETIONS)

    private fun request(schema: JsonObject, protocol: GatewayProtocol = GatewayProtocol.CHAT_COMPLETIONS): JsonObject {
        val tool = when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> """{"type":"function","function":{"name":"run","parameters":$schema}}"""
            GatewayProtocol.RESPONSES -> """{"type":"function","name":"run","parameters":$schema}"""
            GatewayProtocol.MESSAGES -> """{"name":"run","input_schema":$schema}"""
            GatewayProtocol.GEMINI -> """{"functionDeclarations":[{"name":"run","parameters":$schema}]}"""
        }
        return json("""{"tools":[$tool]}""")
    }

    private fun schemaOf(body: JsonObject, protocol: GatewayProtocol): JsonObject {
        val tool = body["tools"]!!.jsonArray[0].jsonObject
        return when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> tool["function"]!!.jsonObject["parameters"]!!.jsonObject
            GatewayProtocol.RESPONSES -> tool["parameters"]!!.jsonObject
            GatewayProtocol.MESSAGES -> tool["input_schema"]!!.jsonObject
            GatewayProtocol.GEMINI -> tool["functionDeclarations"]!!.jsonArray[0].jsonObject["parameters"]!!.jsonObject
        }
    }

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject
}
