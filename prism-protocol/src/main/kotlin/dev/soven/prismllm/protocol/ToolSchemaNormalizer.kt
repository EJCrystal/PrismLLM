package dev.soven.prismllm.protocol

import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object ToolSchemaNormalizer {
    private val emptyRequired = JsonArray(emptyList())
    private val reservedNamespaces = setOf("collaboration")
    private val legacyDialect = Regex("https?://json-schema.org/draft-0[0-4]/(?:hyper-)?schema#?")
    private val schemaMaps = setOf("properties", "patternProperties", "\$defs", "definitions", "dependentSchemas", "dependencies")
    private val schemaArrays = setOf("allOf", "anyOf", "oneOf", "prefixItems")
    private val singleSchemas = setOf(
        "additionalProperties", "additionalItems", "unevaluatedProperties", "unevaluatedItems",
        "contains", "propertyNames", "not", "if", "then", "else", "contentSchema",
    )
    private val objectKeywords = setOf(
        "properties", "patternProperties", "additionalProperties", "unevaluatedProperties", "required",
        "minProperties", "maxProperties", "propertyNames", "dependencies", "dependentRequired", "dependentSchemas",
    )

    fun normalize(body: JsonObject, protocol: GatewayProtocol?): JsonObject {
        if (protocol == null) return body
        val normalized = rewriteField(body, "tools") { tools ->
            mapArray(tools) { normalizeTool(it, protocol) }
        }
        return if (protocol == GatewayProtocol.CHAT_COMPLETIONS) {
            rewriteField(normalized, "functions") { functions ->
                mapArray(functions) { rewriteField(it, "parameters") { schema -> normalizeSchema(schema) } }
            } as JsonObject
        } else normalized as JsonObject
    }

    private fun normalizeTool(element: JsonElement, protocol: GatewayProtocol): JsonElement {
        val tool = element as? JsonObject ?: return element
        return when (protocol) {
            GatewayProtocol.CHAT_COMPLETIONS -> if (tool.string("type") == "function") {
                rewriteField(tool, "function") { function ->
                    rewriteField(function, "parameters") { normalizeSchema(it) }
                }
            } else tool
            GatewayProtocol.RESPONSES -> when (tool.string("type")) {
                "function" -> rewriteField(tool, "parameters") { normalizeSchema(it) }
                "namespace" -> {
                    val namespace = tool.string("name")
                    if (namespace != null && namespace in reservedNamespaces) {
                        tool
                    } else {
                        rewriteField(tool, "tools") { tools ->
                            mapArray(tools) { normalizeTool(it, protocol) }
                        }
                    }
                }
                else -> tool
            }
            GatewayProtocol.MESSAGES -> if (tool.string("type") in setOf(null, "custom")) {
                rewriteField(tool, "input_schema") { normalizeSchema(it) }
            } else tool
            GatewayProtocol.GEMINI -> rewriteField(tool, "functionDeclarations") { declarations ->
                mapArray(declarations) { declaration ->
                    val normalized = rewriteField(declaration, "parameters") { normalizeSchema(it, gemini = true) }
                    rewriteField(normalized, "parametersJsonSchema") { normalizeSchema(it) }
                }
            }
        }
    }

    private fun normalizeSchema(element: JsonElement, gemini: Boolean = false): JsonElement {
        val schema = element as? JsonObject ?: return element
        if (schema.string("\$schema")?.let(legacyDialect::matches) == true) return schema
        val rewritten = schema.mapValues { (keyword, value) ->
            when (keyword) {
                in schemaMaps -> mapObject(value) { normalizeSchema(it, gemini) }
                in schemaArrays -> mapArray(value) { normalizeSchema(it, gemini) }
                in singleSchemas -> normalizeSchema(value, gemini)
                "items" -> if (value is JsonArray) mapArray(value) { normalizeSchema(it, gemini) }
                    else normalizeSchema(value, gemini)
                else -> value
            }
        }.toMutableMap()
        if (isObjectSchema(schema, gemini) && (schema["required"] == null || schema["required"] == JsonNull)) {
            rewritten["required"] = emptyRequired
        }
        return if (rewritten.all { (key, value) -> value === schema[key] }) schema else JsonObject(rewritten)
    }

    private fun isObjectSchema(schema: JsonObject, gemini: Boolean): Boolean {
        fun isObjectType(type: JsonElement): Boolean = type is JsonPrimitive && type.isString &&
            (type.content == "object" || gemini && type.content == "OBJECT")

        return when (val type = schema["type"]) {
            null -> schema.keys.any { it in objectKeywords }
            is JsonArray -> type.any(::isObjectType)
            else -> isObjectType(type)
        }
    }

    private fun rewriteField(element: JsonElement, name: String, rewrite: (JsonElement) -> JsonElement): JsonElement {
        val obj = element as? JsonObject ?: return element
        val value = obj[name] ?: return obj
        val normalized = rewrite(value)
        return if (normalized === value) obj else JsonObject(obj + (name to normalized))
    }

    private fun mapArray(element: JsonElement, rewrite: (JsonElement) -> JsonElement): JsonElement {
        val array = element as? JsonArray ?: return element
        val normalized = array.map(rewrite)
        return if (normalized.indices.all { normalized[it] === array[it] }) array else JsonArray(normalized)
    }

    private fun mapObject(element: JsonElement, rewrite: (JsonElement) -> JsonElement): JsonElement {
        val obj = element as? JsonObject ?: return element
        val normalized = obj.mapValues { (_, value) -> rewrite(value) }
        return if (normalized.all { (key, value) -> value === obj[key] }) obj else JsonObject(normalized)
    }
}
