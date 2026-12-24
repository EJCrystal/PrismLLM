package dev.soven.prismllm.shared.redaction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.google.re2j.Pattern
import kotlinx.serialization.json.contentOrNull
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max

/**
 * 单次请求的脱敏会话。原值与占位符的映射只保存在内存中，请求结束即丢弃；
 * 统计只记录占位符、类型和次数，不记录原值。
 */
class RedactionSession(
    private val settings: RedactionSettings,
    key: ByteArray,
    priorMappings: Map<String, String> = emptyMap(),
) {
    private val hmacKey = key.copyOf()
    private val detectors: List<Detector> = buildDetectors(settings)
    private val valuePlaceholders = LinkedHashMap<String, String>()
    private val bodyToValue = LinkedHashMap<String, String>()
    private val bodyToFull = LinkedHashMap<String, String>()
    private val newlyCaptured = LinkedHashMap<String, String>()
    private val hits = LinkedHashMap<String, MutableHit>()
    private val restoredPlaceholders = LinkedHashSet<String>()
    private val unrecoveredPlaceholders = LinkedHashSet<String>()
    private val blockedKinds = LinkedHashSet<String>()
    private val allowExact: Set<String>
    private val allowPlaceholders: Set<String>
    private val allowWildcards: List<Wildcard>

    private var maskedCount = 0
    private var warnedCount = 0
    private var blocked = false
    private var restoredCount = 0
    private var unrecoveredCount = 0
    private var collectPreviewValues = false
    private var collectHitValues = false
    private val hitComparisonValues = LinkedHashMap<String, MutableHitComparison>()

    init {
        val exact = HashSet<String>()
        val placeholders = HashSet<String>()
        val wildcards = ArrayList<Wildcard>()
        for (raw in settings.allowlist) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (PLACEHOLDER_FULL_REGEX.matches(trimmed)) {
                normalizedBody(trimmed)?.let { placeholders += it }
            } else {
                exact += trimmed.lowercase()
                parseWildcard(trimmed)?.let { wildcards += it }
            }
        }
        allowExact = exact
        allowPlaceholders = placeholders
        allowWildcards = wildcards

        for ((placeholder, value) in priorMappings) {
            if (value.isEmpty() || !PLACEHOLDER_FULL_REGEX.matches(placeholder)) continue
            val body = normalizedBody(placeholder) ?: continue
            if (body in allowPlaceholders) continue
            val kind = body.substringBeforeLast('_')
            if (isAllowed(kind, value)) continue
            bodyToValue[body] = value
            bodyToFull[body] = placeholder
        }
    }

    fun maskRequest(request: JsonObject, captureHitValues: Boolean = false): RedactionRequestResult {
        collectHitValues = captureHitValues
        return try {
            val masked = maskElement(request, key = null, parentKey = null, context = WalkContext(), topLevel = true) as? JsonObject ?: request
            RedactionRequestResult(
                element = masked,
                hits = currentHits(),
                hitCount = hits.values.sumOf { it.requestCount },
                maskedCount = maskedCount,
                warnedCount = warnedCount,
                blocked = blocked,
                blockedKinds = blockedKinds.toSet(),
            )
        } finally {
            collectHitValues = false
        }
    }

    /** 仅当 maskRequest(..., captureHitValues = true) 时返回脱敏命中的原值对比（不含完整上下文，不含仅提醒项）。 */
    fun capturedHitComparisons(): List<RedactionHitComparison> = hitComparisonValues.values.map { entry ->
        RedactionHitComparison(
            placeholder = entry.placeholder,
            kind = entry.kind,
            values = entry.values.map { (before, truncated) -> RedactionHitComparisonValue(before, truncated) },
        )
    }

    fun preview(text: String): RedactionPreviewResult {
        collectPreviewValues = true
        return try {
            val maskedText = maskText(text)
            val previewHits = currentHits(includeValues = true)
            val wasBlocked = blocked
            val restoredText = restoreText(maskedText, escaped = false)
            RedactionPreviewResult(maskedText, restoredText, previewHits, wasBlocked, unrecoveredPlaceholders.toList())
        } finally {
            collectPreviewValues = false
        }
    }

    fun previewJson(request: JsonObject): RedactionPreviewResult {
        collectPreviewValues = true
        return try {
            val masked = maskRequest(request).element
            val previewHits = currentHits(includeValues = true)
            val wasBlocked = blocked
            val restored = restoreJsonElement(masked)
            val maskedText = PREVIEW_PRETTY_JSON.encodeToString(JsonElement.serializer(), masked)
            val restoredText = PREVIEW_PRETTY_JSON.encodeToString(JsonElement.serializer(), restored)
            val residual = LinkedHashSet(unrecoveredPlaceholders)
            for (match in PLACEHOLDER_MATCH_REGEX.findAll(restoredText)) {
                val rawBody = match.groups[1]?.value ?: match.groups[2]?.value ?: continue
                val body = normalizedBody(rawBody) ?: continue
                bodyToFull[body]?.let { residual += it }
            }
            RedactionPreviewResult(
                maskedText = maskedText,
                restoredText = restoredText,
                hits = previewHits,
                blocked = wasBlocked,
                unrecoveredPlaceholders = residual.toList(),
            )
        } finally {
            collectPreviewValues = false
        }
    }

    fun capturedMappings(): Map<String, String> = newlyCaptured.toMap()

    fun hasRestorableBindings(): Boolean = bodyToValue.isNotEmpty()

    fun restoreText(text: String, escaped: Boolean = false): String {
        if (text.isEmpty() || bodyToValue.isEmpty()) return text
        var result = text
        val matches = PLACEHOLDER_MATCH_REGEX.findAll(text).toList()
        if (matches.isNotEmpty()) {
            val builder = StringBuilder(text.length)
            var last = 0
            for (match in matches) {
                val rawBody = match.groups[1]?.value ?: match.groups[2]?.value ?: continue
                val body = normalizedBody(rawBody) ?: continue
                val value = bodyToValue[body] ?: continue
                val full = bodyToFull[body] ?: continue
                builder.append(text, last, match.range.first)
                builder.append(if (escaped) jsonEscape(value) else value)
                last = match.range.last + 1
                if (restoredPlaceholders.add(full)) {
                    restoredCount += 1
                    hits[full]?.let { it.restoredCount += 1 }
                }
            }
            if (last > 0) {
                builder.append(text, last, text.length)
                result = builder.toString()
            }
        }
        for (match in PLACEHOLDER_MATCH_REGEX.findAll(result)) {
            val rawBody = match.groups[1]?.value ?: match.groups[2]?.value ?: continue
            val body = normalizedBody(rawBody) ?: continue
            val full = bodyToFull[body] ?: continue
            if (unrecoveredPlaceholders.add(full)) {
                unrecoveredCount += 1
            }
        }
        return result
    }

    fun restoreJsonElement(element: JsonElement): JsonElement =
        restoreElement(element, key = null, parentKey = null, context = WalkContext(), topLevel = true)

    fun restoreJsonText(text: String): String {
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return restoreText(text)
        return restoreJsonElement(parsed).toString()
    }

    /** 工具调用参数既可能是完整 JSON，也可能是被切开的 JSON 片段。 */
    fun restoreJsonOrText(text: String, escapedIfText: Boolean = true): String {
        if (text.isEmpty()) return text
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            if (parsed != null) {
                return restoreElement(parsed, key = null, parentKey = null, context = WalkContext(inArgs = true), topLevel = true).toString()
            }
        }
        return restoreText(text, escaped = escapedIfText)
    }

    fun containsPlaceholderCandidate(text: String): Boolean =
        text.contains("{{") || PLACEHOLDER_BODY_REGEX.containsMatchIn(text)

    /**
     * 返回文本末尾可能是半个占位符的后缀；流式回填会把这段尾巴留给下一帧。
     */
    fun partialPlaceholderTail(text: String): String? {
        if (text.isEmpty()) return null
        val lastOpen = text.lastIndexOf("{{")
        val lastClose = text.lastIndexOf("}}")
        if (lastOpen > lastClose) {
            val candidate = text.substring(lastOpen)
            if (candidate.length in 2..80 && candidate.all { it.isLetterOrDigit() || it == '_' || it == '{' || it == '}' || it == ' ' || it == '\t' }) {
                return candidate
            }
        }
        if (text.endsWith("{") && !text.endsWith("{{")) return "{"
        if (bodyToValue.isNotEmpty()) {
            val maxBody = bodyToValue.keys.maxOf { it.length }.coerceAtMost(40)
            val from = max(0, text.length - maxBody)
            for (start in from until text.length) {
                val suffix = text.substring(start)
                if (suffix.length < 7 || !suffix.contains('_') || suffix.any { it == '{' || it == '}' }) continue
                if (bodyToValue.keys.any { it.length > suffix.length && it.startsWith(suffix, ignoreCase = true) }) return suffix
            }
        }
        return null
    }

    fun summary(): RedactionSessionSummary {
        val kindCounts = LinkedHashMap<String, Int>()
        for (hit in hits.values) {
            kindCounts[hit.kind] = (kindCounts[hit.kind] ?: 0) + hit.requestCount
        }
        return RedactionSessionSummary(
            hitCount = hits.values.sumOf { it.requestCount },
            maskedCount = maskedCount,
            warnedCount = warnedCount,
            blocked = blocked,
            restoredCount = restoredCount,
            unrecoveredCount = unrecoveredCount,
            kinds = kindCounts,
            hits = hits.values.map {
                RedactionHitSummary(
                    placeholder = it.placeholder,
                    kind = it.kind,
                    action = it.action.name.lowercase(),
                    requestCount = it.requestCount,
                    restoredCount = it.restoredCount,
                )
            },
        )
    }

    private fun currentHits(includeValues: Boolean = false): List<RedactionHit> = hits.values.map {
        RedactionHit(
            kind = it.kind,
            placeholder = it.placeholder,
            action = it.action,
            count = it.requestCount,
            values = if (includeValues) it.values.toList() else emptyList(),
        )
    }

    private fun recordHit(kind: String, placeholder: String, action: RedactionAction, rawValue: String? = null) {
        val existing = hits[placeholder]
        val hit = if (existing != null) {
            existing.requestCount += 1
            existing
        } else {
            MutableHit(placeholder, kind, action, requestCount = 1).also { hits[placeholder] = it }
        }
        if (collectPreviewValues && rawValue != null && rawValue.length <= 256 && hit.values.size < 10) {
            hit.values += rawValue
        }
        if (collectHitValues && rawValue != null && action == RedactionAction.MASK) {
            val entry = hitComparisonValues[placeholder] ?: if (hitComparisonValues.size < MAX_COMPARISON_HITS_PER_REQUEST) {
                MutableHitComparison(placeholder, kind).also { hitComparisonValues[placeholder] = it }
            } else {
                null
            }
            if (entry != null && entry.values.size < MAX_COMPARISON_VALUES_PER_HIT) {
                val truncated = rawValue.length > MAX_COMPARISON_VALUE_CHARS
                val end = if (truncated && rawValue[MAX_COMPARISON_VALUE_CHARS - 1].isHighSurrogate()) {
                    MAX_COMPARISON_VALUE_CHARS - 1
                } else {
                    minOf(rawValue.length, MAX_COMPARISON_VALUE_CHARS)
                }
                val snippet = rawValue.substring(0, end)
                entry.values.putIfAbsent(snippet, truncated)
            }
        }
        if (action == RedactionAction.WARN) {
            warnedCount += 1
        } else {
            maskedCount += 1
        }
        if (action == RedactionAction.BLOCK) {
            blocked = true
            blockedKinds += kind
        }
    }

    private fun tagFor(kind: String, value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
        val digest = mac.doFinal((kind + "\u0000" + value).toByteArray(Charsets.UTF_8))
        return "{{" + kind + "_" + base32(digest).take(8).lowercase() + "}}"
    }

    private fun placeholderFor(kind: String, value: String): String {
        valuePlaceholders[value]?.let { return it }
        val placeholder = tagFor(kind, value)
        valuePlaceholders[value] = placeholder
        val body = placeholder.removePrefix("{{").removeSuffix("}}")
        bodyToValue[body] = value
        bodyToFull[body] = placeholder
        newlyCaptured[placeholder] = value
        return placeholder
    }

    private fun isAllowed(kind: String, value: String): Boolean {
        val lower = value.lowercase()
        if (lower in allowExact) return true
        if (kind in WILDCARD_KINDS && allowWildcards.any { wildcardMatches(it, lower) }) return true
        if (allowPlaceholders.isNotEmpty() && normalizedBody(tagFor(kind, value)) in allowPlaceholders) return true
        return false
    }

    private fun maskWholeValue(value: String, kind: String): String {
        if (value.isEmpty() || PLACEHOLDER_FULL_REGEX.matches(value)) return value
        if (isAllowed(kind, value)) return value
        val minLength = if (kind == "PASSWORD") 4 else 8
        val action = settings.actionFor(kind)
        if (value.length < minLength || action == RedactionAction.WARN) {
            if (value.length >= minLength) recordHit(kind, tagFor(kind, value), action, value)
            return maskDetectedText(value)
        }
        recordForcedBlocks(value)
        val placeholder = placeholderFor(kind, value)
        recordHit(kind, placeholder, action, value)
        return placeholder
    }

    private fun recordForcedBlocks(value: String) {
        if (detectors.isEmpty()) return
        val (candidates, overflowKind) = detectCandidates(value)
        if (overflowKind != null) {
            blocked = true
            blockedKinds += overflowKind
        }
        if (candidates.isEmpty()) return
        val existingPlaceholders = PLACEHOLDER_FULL_REGEX.findAll(value).map { it.range.first to (it.range.last + 1) }.toList()
        val existingIndex = IntervalIndex(existingPlaceholders)
        val allowedRanges = candidates.filter { span ->
            !existingIndex.overlaps(span.start, span.end) && isAllowed(span.kind, span.value)
        }.map { it.start to it.end }
        val allowedIndex = IntervalIndex(allowedRanges)
        candidates.filter { span ->
            !existingIndex.overlaps(span.start, span.end) &&
                !allowedIndex.contains(span.start, span.end) &&
                settings.actionFor(span.kind) == RedactionAction.BLOCK
        }.forEach { span ->
            recordHit(span.kind, tagFor(span.kind, span.value), RedactionAction.BLOCK, span.value)
        }
    }

    private fun maskText(text: String, forcedKind: String? = null): String {
        if (text.isEmpty()) return text
        if (forcedKind != null) return maskWholeValue(text, forcedKind)
        return maskDetectedText(text)
    }

    private fun maskDetectedText(text: String): String {
        if (text.isEmpty() || detectors.isEmpty()) return text

        val (candidates, overflowKind) = detectCandidates(text)
        if (overflowKind != null) {
            blocked = true
            blockedKinds += overflowKind
        }
        if (candidates.isEmpty()) return text

        val existingPlaceholders = PLACEHOLDER_FULL_REGEX.findAll(text).map { it.range.first to (it.range.last + 1) }.toList()
        val existingIndex = IntervalIndex(existingPlaceholders)
        val allowedRanges = candidates.filter { span ->
            !existingIndex.overlaps(span.start, span.end) && isAllowed(span.kind, span.value)
        }.map { it.start to it.end }
        val allowedIndex = IntervalIndex(allowedRanges)
        val eligible = candidates.filter { span ->
            !existingIndex.overlaps(span.start, span.end) && !allowedIndex.contains(span.start, span.end)
        }
        val eligibleActions = eligible.map { it to settings.actionFor(it.kind) }

        val blockCandidates = eligibleActions.filter { it.second == RedactionAction.BLOCK }
        if (blockCandidates.isNotEmpty()) {
            blocked = true
            blockCandidates.forEach { blockedKinds += it.first.kind }
        }

        val replacementCandidates = eligibleActions
            .filter { it.second != RedactionAction.WARN }
            .map { it.first }
            .sortedWith(compareBy<Span> { it.start }.thenByDescending { it.end - it.start }.thenBy { it.priority })
        val selected = ArrayList<Span>()
        var index = 0
        while (index < replacementCandidates.size) {
            val first = replacementCandidates[index]
            var start = first.start
            var end = first.end
            var chosen = first
            index++
            while (index < replacementCandidates.size && replacementCandidates[index].start < end) {
                val nextSpan = replacementCandidates[index]
                if (nextSpan.end > end) end = nextSpan.end
                val nextLength = nextSpan.end - nextSpan.start
                val chosenLength = chosen.end - chosen.start
                if (nextLength > chosenLength || (nextLength == chosenLength && nextSpan.priority < chosen.priority)) {
                    chosen = nextSpan
                }
                index++
            }
            selected += if (start == chosen.start && end == chosen.end) {
                chosen
            } else {
                chosen.copy(start = start, end = end, value = text.substring(start, end))
            }
        }

        val warnCandidates = eligibleActions
            .filter { it.second == RedactionAction.WARN }
            .map { it.first }
            .sortedWith(compareBy<Span> { it.start }.thenByDescending { it.end - it.start }.thenBy { it.priority })
        var warnNext = 0
        var selectedIndex = 0
        for (span in warnCandidates) {
            if (span.start < warnNext) continue
            while (selectedIndex < selected.size && selected[selectedIndex].end <= span.start) selectedIndex++
            if (selectedIndex < selected.size && selected[selectedIndex].start < span.end) continue
            recordHit(span.kind, tagFor(span.kind, span.value), RedactionAction.WARN, span.value)
            warnNext = span.end
        }
        if (selected.isEmpty()) return text

        val builder = StringBuilder(text.length)
        var last = 0
        for (span in selected) {
            builder.append(text, last, span.start)
            val action = settings.actionFor(span.kind)
            val placeholder = placeholderFor(span.kind, span.value)
            recordHit(span.kind, placeholder, action, span.value)
            builder.append(placeholder)
            last = span.end
        }
        builder.append(text, last, text.length)
        return builder.toString()
    }

    private fun detectCandidates(text: String): Pair<List<Span>, String?> {
        val candidates = ArrayList<Span>()
        for (detector in detectors) {
            val remaining = MAX_TEXT_CANDIDATES - candidates.size
            val found = detector.find(text, remaining)
            val accepted = minOf(found.size, remaining)
            for (index in 0 until accepted) {
                val (start, end) = found[index]
                if (end <= start || end > text.length) continue
                candidates += Span(start, end, detector.kind, detector.priority, text.substring(start, end))
            }
            if (found.size > remaining) return candidates to detector.kind
        }
        return candidates to null
    }

    private fun maskElement(
        element: JsonElement,
        key: String?,
        parentKey: String?,
        context: WalkContext,
        topLevel: Boolean,
    ): JsonElement = when (element) {
        is JsonObject -> maskObject(element, key, parentKey, context, topLevel)
        is JsonArray -> JsonArray(element.map { maskElement(it, key, parentKey, context, topLevel = false) })
        is JsonPrimitive -> maskPrimitive(element, key, parentKey, context)
    }

    private fun maskObject(
        obj: JsonObject,
        key: String?,
        parentKey: String?,
        context: WalkContext,
        topLevel: Boolean,
    ): JsonObject {
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.lowercase()
        if (isSealed(obj, type)) return obj
        val result = LinkedHashMap<String, JsonElement>(obj.size)
        for ((childKey, childValue) in obj) {
            val defsChild = context.inDefs ||
                (topLevel && childKey in DEF_KEYS && (childKey != "text" || childValue is JsonObject)) ||
                ((type == "additional_tools" || type == "tool_search_output") && childKey == "tools")
            val argsChild = context.inArgs || isRedactionToolArgsKey(type, key, childKey)
            val directSensitive = if (!defsChild && settings.secretsEnabled) sensitiveKindFor(childKey) else null
            val forcedKind = when {
                context.forcedKind != null -> if (childValue is JsonPrimitive) context.forcedKind else null
                directSensitive != null && (childValue is JsonPrimitive || childValue is JsonArray) -> directSensitive
                else -> null
            }
            val childContext = WalkContext(inArgs = argsChild, inDefs = defsChild, forcedKind = forcedKind)
            result[childKey] = maskElement(childValue, childKey, key, childContext, topLevel = false)
        }
        return JsonObject(result)
    }

    private fun maskPrimitive(
        primitive: JsonPrimitive,
        key: String?,
        parentKey: String?,
        context: WalkContext,
    ): JsonElement {
        if (!primitive.isString) return primitive
        val value = primitive.content
        if (isRedactionMediaDataField(key, value)) return primitive
        if (context.inDefs) {
            if (key != "description") return primitive
            return JsonPrimitive(maskText(value))
        }
        if (context.inArgs) {
            val trimmed = value.trimStart()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                val parsed = runCatching { Json.parseToJsonElement(value) }.getOrNull()
                if (parsed != null) {
                    val masked = maskElement(parsed, key, parentKey, context.copy(inArgs = true, forcedKind = context.forcedKind), topLevel = false)
                    return JsonPrimitive(masked.toString())
                }
            }
            return JsonPrimitive(maskText(value, context.forcedKind))
        }
        if (context.forcedKind != null) {
            return JsonPrimitive(maskWholeValue(value, context.forcedKind))
        }
        if (!context.inArgs && key != null && (key in REQUEST_KEPT_KEYS || isIdKey(key))) return primitive
        return JsonPrimitive(maskText(value))
    }

    private fun restoreElement(
        element: JsonElement,
        key: String?,
        parentKey: String?,
        context: WalkContext,
        topLevel: Boolean,
    ): JsonElement = when (element) {
        is JsonObject -> restoreObject(element, key, parentKey, context, topLevel)
        is JsonArray -> JsonArray(element.map { restoreElement(it, key, parentKey, context, topLevel = false) })
        is JsonPrimitive -> restorePrimitive(element, key, context)
    }

    private fun restoreObject(
        obj: JsonObject,
        key: String?,
        parentKey: String?,
        context: WalkContext,
        topLevel: Boolean,
    ): JsonObject {
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.lowercase()
        if (isSealed(obj, type)) return obj
        val result = LinkedHashMap<String, JsonElement>(obj.size)
        for ((childKey, childValue) in obj) {
            val argsChild = context.inArgs || isRedactionToolArgsKey(type, key, childKey)
            result[childKey] = restoreElement(
                childValue,
                childKey,
                key,
                context.copy(inArgs = argsChild),
                topLevel = false,
            )
        }
        return JsonObject(result)
    }

    private fun restorePrimitive(
        primitive: JsonPrimitive,
        key: String?,
        context: WalkContext,
    ): JsonElement {
        if (!primitive.isString) return primitive
        val value = primitive.content
        if (isRedactionMediaDataField(key, value)) return primitive
        if (!context.inArgs && key != null && (key in RESPONSE_KEPT_KEYS || isIdKey(key))) return primitive
        if (key in JSON_TEXT_KEYS) {
            val trimmed = value.trimStart()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                val parsed = runCatching { Json.parseToJsonElement(value) }.getOrNull()
                if (parsed != null) {
                    val restored = restoreElement(parsed, key, null, context.copy(inArgs = true), topLevel = false)
                    return JsonPrimitive(restored.toString())
                }
            }
            return JsonPrimitive(restoreText(value, escaped = true))
        }
        return JsonPrimitive(restoreText(value, escaped = false))
    }

    private fun isSealed(obj: JsonObject, type: String?): Boolean {
        val hasSignature = SIGNATURE_KEYS.any { k -> (obj[k] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true }
        if (!hasSignature) return false
        return type == "thinking" || type == "reasoning" || type?.startsWith("reasoning.") == true ||
            obj.containsKey("thoughtSignature") || obj.containsKey("thought_signature")
    }

    private fun sensitiveKindFor(key: String): String? {
        val lower = key.lowercase()
        if (lower in NON_SECRET_KEYS || lower.endsWith("_count") || lower.endsWith("_tokens") || lower.endsWith("_token_count")) return null
        if (lower.contains("pass") || lower.contains("pwd")) return "PASSWORD"
        if (lower.contains("secret") || lower.contains("token") || lower.contains("api_key") || lower.contains("apikey") ||
            lower.contains("access_key") || lower.contains("private_key") || lower.contains("credential") ||
            lower == "authorization" || lower == "cookie"
        ) return "SECRET"
        return null
    }

    private fun privateKeyRanges(text: String, limit: Int): List<Pair<Int, Int>> {
        val ranges = ArrayList<Pair<Int, Int>>()
        var from = 0
        while (ranges.size <= limit) {
            val beginIndex = text.indexOf("-----BEGIN ", from)
            if (beginIndex < 0) break
            val beginMatch = PRIVATE_KEY_BEGIN_REGEX.matchAt(text, beginIndex)
            if (beginMatch == null) {
                from = beginIndex + "-----BEGIN ".length
                continue
            }
            val beginEnd = beginMatch.range.last + 1
            if (beginEnd >= text.length) break
            var search = beginEnd + 1
            var endIndex = -1
            while (true) {
                val candidate = text.indexOf("-----END ", search)
                if (candidate < 0) break
                val endMatch = PRIVATE_KEY_END_REGEX.matchAt(text, candidate)
                if (endMatch != null) {
                    endIndex = endMatch.range.last + 1
                    break
                }
                search = candidate + "-----END ".length
            }
            if (endIndex < 0) break
            ranges += beginIndex to endIndex
            from = endIndex
        }
        return ranges
    }

    private fun passwordUrlRanges(text: String, limit: Int): List<Pair<Int, Int>> {
        val ranges = ArrayList<Pair<Int, Int>>()
        var searchFrom = 0
        while (ranges.size <= limit) {
            val separator = text.indexOf("://", searchFrom)
            if (separator < 0) break
            searchFrom = separator + 3
            var schemeStart = separator - 1
            while (schemeStart >= 0 && isUrlSchemeChar(text[schemeStart])) schemeStart--
            schemeStart++
            if (!hasAsciiLetter(text, schemeStart, separator)) continue
            var cursor = separator + 3
            while (cursor < text.length && isUrlPrefixChar(text[cursor])) cursor++
            if (cursor >= text.length || text[cursor] != ':') continue
            val passwordStart = cursor + 1
            cursor = passwordStart
            while (cursor < text.length && isUrlPasswordChar(text[cursor])) cursor++
            if (cursor - passwordStart < 3 || cursor >= text.length || text[cursor] != '@') continue
            val value = text.substring(passwordStart, cursor)
            if (!notAVariable(value)) continue
            ranges += passwordStart to cursor
            searchFrom = cursor + 1
        }
        return ranges
    }

    private fun isUrlSchemeChar(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.'

    private fun hasAsciiLetter(text: String, start: Int, end: Int): Boolean {
        for (index in start until end) {
            val ch = text[index]
            if (ch in 'A'..'Z' || ch in 'a'..'z') return true
        }
        return false
    }

    private fun isUrlSpacingChar(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\u000B' || ch == '\u000C' || ch == '\r'

    private fun isUrlPrefixChar(ch: Char): Boolean =
        !isUrlSpacingChar(ch) && ch != ':' && ch != '@' && ch != '/' && ch != '?' && ch != '#' && ch != '"' && ch != '\''

    private fun isUrlPasswordChar(ch: Char): Boolean =
        !isUrlSpacingChar(ch) && ch != '@' && ch != '/' && ch != '?' && ch != '#' && ch != '"' && ch != '\''

    private fun buildDetectors(settings: RedactionSettings): List<Detector> {
        val result = ArrayList<Detector>()
        var priority = 1
        fun add(kind: String, regex: Regex, group: Int = 1, validate: Validator? = null, trim: Boolean = false) {
            result += Detector(kind, priority++, regexRanges(regex, group, validate, trim))
        }

        if (settings.secretsEnabled) {
            result += Detector("PRIVATE_KEY", priority++, { text, limit -> privateKeyRanges(text, limit) })
            add("API_KEY", API_KEY_REGEX, group = 0, validate = { _, value, _, _ -> notASlug(value) })
            add("PASSWORD", PASSWORD_FIELD_REGEX, group = 1, validate = { _, value, _, _ -> passwordValue(value) }, trim = true)
            result += Detector("PASSWORD", priority++, { text, limit -> passwordUrlRanges(text, limit) })
            add(
                "PASSWORD",
                CJK_PASSWORD_REGEX,
                group = 1,
                validate = { _, value, _, _ -> notAVariable(value) && !HAN_CHAR_REGEX.containsMatchIn(value) },
                trim = true,
            )
            add("SECRET", SECRET_FIELD_REGEX, group = 1, validate = { _, value, _, _ -> secretValue(value) }, trim = true)
            add("SECRET", AUTH_HEADER_REGEX, group = 1, validate = { _, value, _, _ -> notAVariable(value.trim()) }, trim = true)
            add("SECRET", JSON_KEY_REGEX, group = 1, validate = { _, value, _, _ -> secretValue(value) })
            add("SECRET", UPPER_ENV_SECRET_REGEX, group = 1, validate = { _, value, _, _ -> secretValue(value) }, trim = true)
            add("SECRET", CJK_KEY_REGEX, group = 1, validate = { _, value, _, _ -> keyValue(value) }, trim = true)
            add("SECRET", ENGLISH_COPULA_KEY_REGEX, group = 1, validate = { _, value, _, _ -> keyValue(value) }, trim = true)
        }

        if (settings.personalEnabled) {
            val emailRanges = regexRanges(
                EMAIL_REGEX,
                0,
                validate = { text, value, start, _ -> isRealEmail(text, value, start) },
            )
            result += Detector("EMAIL", priority++, { text, limit ->
                if (text.indexOf('@') < 0) emptyList() else emailRanges(text, limit)
            })
            add("PHONE", PHONE_REGEX, group = 0)
            add("ID_CARD", ID_CARD_REGEX, group = 0, validate = { _, value, _, _ -> chineseId(value) })
            add("BANK_CARD", BANK_CARD_REGEX, group = 0, validate = { _, value, _, _ -> luhn(value) })
            if (settings.categoryEnabled("ssn")) {
                add("SSN", SSN_REGEX, group = 0, validate = { _, value, _, _ -> ssnValid(value) })
                add("SSN", SSN_LABEL_REGEX, group = 1, validate = { _, value, _, _ -> ssnValid(value) })
            }
            if (settings.categoryEnabled("passport")) {
                add("PASSPORT", PASSPORT_REGEX, group = 1, validate = { _, value, _, _ -> passportValid(value) })
                add("PASSPORT", CJK_PASSPORT_REGEX, group = 1, validate = { _, value, _, _ -> passportValid(value) })
            }
            if (settings.categoryEnabled("iban")) {
                add("IBAN", IBAN_REGEX, group = 0, validate = { _, value, _, _ -> ibanValid(value) })
            }
            if (settings.categoryEnabled("birthday")) {
                add("BIRTHDAY", BIRTHDAY_REGEX, group = 1)
            }
            if (settings.categoryEnabled("mac")) {
                add("MAC", MAC_REGEX, group = 0)
            }
            if (settings.categoryEnabled("ip")) {
                add("IP", IPV4_REGEX, group = 0, validate = { text, value, start, _ -> isPublicIpv4(text, value, start) })
            }
        }

        for (rule in settings.rules) {
            val kind = normalizeRedactionKind(rule.kind)
            if (rule.prefix.isNotBlank()) {
                val regex = Regex("(?<![A-Za-z0-9_-])" + Regex.escape(rule.prefix) + "[A-Za-z0-9_-]{8,}")
                add(kind, regex, group = 0)
            } else if (rule.regex.isNotBlank()) {
                val pattern = runCatching { Pattern.compile(rule.regex) }.getOrNull() ?: continue
                val group = if (pattern.matcher("").groupCount() >= 1) 1 else 0
                val finder: (String, Int) -> List<Pair<Int, Int>> = { text, limit ->
                    val matcher = pattern.matcher(text)
                    val ranges = ArrayList<Pair<Int, Int>>()
                    while (ranges.size <= limit && matcher.find()) {
                        val start = matcher.start(group)
                        val end = matcher.end(group)
                        if (start >= 0 && end > start) ranges += start to end
                    }
                    ranges
                }
                result += Detector(kind, priority++, finder)
            }
        }

        for (word in settings.customWords) {
            val trimmed = word.trim()
            if (trimmed.length < 2) continue
            val literalPattern = if (settings.customWordsCaseInsensitive) {
                java.util.regex.Pattern.compile(
                    java.util.regex.Pattern.quote(trimmed),
                    java.util.regex.Pattern.CASE_INSENSITIVE or java.util.regex.Pattern.UNICODE_CASE,
                )
            } else {
                null
            }
            val finder: (String, Int) -> List<Pair<Int, Int>> = { text, limit ->
                val ranges = ArrayList<Pair<Int, Int>>()
                if (literalPattern != null) {
                    val matcher = literalPattern.matcher(text)
                    while (ranges.size <= limit && matcher.find()) {
                        val start = matcher.start()
                        val end = matcher.end()
                        if (!settings.customWordsWhole || wholeWordAt(text, start, end)) ranges += start to end
                    }
                } else {
                    var from = 0
                    while (ranges.size <= limit) {
                        val index = text.indexOf(trimmed, from)
                        if (index < 0) break
                        val end = index + trimmed.length
                        if (!settings.customWordsWhole || wholeWordAt(text, index, end)) ranges += index to end
                        from = index + 1
                    }
                }
                ranges
            }
            result += Detector("TERM", priority++, finder)
        }
        return result
    }

    private data class WalkContext(
        val inArgs: Boolean = false,
        val inDefs: Boolean = false,
        val forcedKind: String? = null,
    )

    private data class MutableHit(
        val placeholder: String,
        val kind: String,
        val action: RedactionAction,
        var requestCount: Int,
        var restoredCount: Int = 0,
        val values: LinkedHashSet<String> = LinkedHashSet(),
    )

    private data class MutableHitComparison(
        val placeholder: String,
        val kind: String,
        val values: LinkedHashMap<String, Boolean> = LinkedHashMap(),
    )

    private data class Span(
        val start: Int,
        val end: Int,
        val kind: String,
        val priority: Int,
        val value: String,
    )

    private class Detector(
        val kind: String,
        val priority: Int,
        val find: (String, Int) -> List<Pair<Int, Int>>,
    )

    private data class Wildcard(val parts: List<String>)

    private companion object {
        val PREVIEW_PRETTY_JSON = Json { prettyPrint = true }
        val WILDCARD_KINDS = setOf(
            "SECRET", "EMAIL", "PHONE", "ID_CARD", "BANK_CARD", "SSN", "PASSPORT", "IBAN", "BIRTHDAY", "MAC", "IP", "TERM",
        )
        val NON_SECRET_KEYS = setOf(
            "max_tokens", "max_output_tokens", "max_completion_tokens", "total_tokens", "prompt_tokens", "completion_tokens",
            "input_tokens", "output_tokens", "cached_tokens", "reasoning_tokens", "token_count", "tokenizer", "token_type",
            "stop_reason", "finish_reason", "object", "event", "model", "type", "role", "name", "status",
        )
        val REQUEST_KEPT_KEYS = setOf(
            "signature", "encrypted_content", "data", "thoughtSignature", "thought_signature", "model", "id", "tool_use_id",
            "call_id", "item_id", "type", "role", "name", "namespace", "server_label", "server_name",
            "previous_response_id", "prompt_cache_key", "media_type", "mime_type", "mimeType", "url", "image_url",
            "file_id", "reasoning_effort", "effort", "stop_reason", "finish_reason", "status", "object", "event",
            "tool_call_id", "approval_request_id",
        )
        val RESPONSE_KEPT_KEYS = setOf(
            "signature", "encrypted_content", "data", "thoughtSignature", "thought_signature", "model", "id", "tool_use_id",
            "call_id", "item_id", "type", "role", "name", "namespace", "server_label", "server_name", "previous_response_id",
            "prompt_cache_key", "media_type", "mime_type", "mimeType", "url", "image_url", "file_id", "reasoning_effort",
            "effort", "stop_reason", "finish_reason", "status", "object", "event", "obfuscation", "sequence_number",
            "created_at", "created", "service_tier", "logprobs", "approval_request_id",
        )
        const val MAX_TEXT_CANDIDATES = 512
        const val MAX_COMPARISON_HITS_PER_REQUEST = 128
        const val MAX_COMPARISON_VALUES_PER_HIT = 10
        const val MAX_COMPARISON_VALUE_CHARS = 512
        val JSON_TEXT_KEYS = setOf("arguments", "partial_json")
        val SIGNATURE_KEYS = listOf("signature", "encrypted_content", "thoughtSignature", "thought_signature")
        val DEF_KEYS = setOf(
            "tools", "tool_choice", "functions", "function_call", "toolConfig", "tool_config", "response_format", "text",
            "reasoning", "include", "output_format", "output_config", "generationConfig", "generation_config",
            "stream_options", "client_metadata",
        )

        val PRIVATE_KEY_BEGIN_REGEX = Regex("""-----BEGIN (?:[A-Z0-9 ]{1,64} )?PRIVATE KEY(?: BLOCK)?-----""")
        val PRIVATE_KEY_END_REGEX = Regex("""-----END (?:[A-Z0-9 ]{1,64} )?PRIVATE KEY(?: BLOCK)?-----""")
        val API_KEY_REGEX = Regex(
            """(?<![A-Za-z0-9_-])(?:""" +
                """sk-(?:ant-|proj-|or-|svcacct-|admin-)?[A-Za-z0-9_-]{20,}|""" +
                """[a-z]{2,4}_sk_[A-Za-z0-9_-]{20,}|""" +
                """ark-[A-Za-z0-9][A-Za-z0-9_-]{15,}|""" +
                """gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|glpat-[A-Za-z0-9_-]{20,}|""" +
                """AIza[0-9A-Za-z_-]{35}|xox[abposr]-[0-9A-Za-z-]{10,}|(?:sk|rk)_live_[0-9A-Za-z]{20,}|""" +
                """(?:AKIA|ASIA)[0-9A-Z]{16}|hf_[A-Za-z0-9]{30,}|gsk_[A-Za-z0-9]{40,}|xai-[A-Za-z0-9]{40,}|""" +
                """npm_[A-Za-z0-9]{36}|pypi-[A-Za-z0-9_-]{50,}|dop_v1_[a-f0-9]{64}|""" +
                """SG\.[A-Za-z0-9_-]{22}\.[A-Za-z0-9_-]{43}|cf(?:ut|at|k|oat)_[A-Za-z0-9_-]{40,}|""" +
                """v1\.0-[A-Za-z0-9]{16,}-[A-Za-z0-9]{40,}""" +
                """)(?![A-Za-z0-9_-])""",
        )
        val PASSWORD_FIELD_REGEX = Regex(
            """(?i)(?:^|[^A-Za-z0-9_.-])(?!(?:max|total|prompt|completion|cached|reasoning|input|output)_tokens?\b)""" +
                """(?:(?:[A-Za-z0-9_.-]*[_.-])?(?:pass(?:word|wd)?|passphrase|pwd)(?:[_.-][A-Za-z0-9_.-]*)?|[a-z][A-Za-z0-9]*Pass(?:word|wd)?)""" +
                """(?:\\?["'])?[ \t]*[:=][ \t]*(?:\\?["'])?([^\s"'`,;\\]{4,})""",
        )
        val CJK_PASSWORD_REGEX = Regex("""(?:密码|密碼|口令|PIN码|PIN碼|安全码|安全碼|パスワード|暗証番号|비밀번호|비번)[ \t]*(?:[:：=][ \t]*|[为為是][ \t]*[:：]?[ \t]*)?["'“「]?([^\s"'”」，。;；]{4,})""")
        val HAN_CHAR_REGEX = Regex("""\p{IsHan}""")
        val SECRET_FIELD_REGEX = Regex(
            """(?i)(?:^|[^A-Za-z0-9_.-])(?!(?:max|total|prompt|completion|cached|reasoning|input|output)_tokens?\b|token_count\b|tokenizer\b)""" +
                """(?:(?:[A-Za-z0-9_.-]*[_.-])?(?:secret|token|api[_-]?key|apikey|access[_-]?key|private[_-]?key|credential)(?:[_.-][A-Za-z0-9_.-]*)?|""" +
                """(?:api|access|private|secret|auth|refresh|session|client)[A-Z][A-Za-z0-9]*)""" +
                """(?:\\?["'])?[ \t]*[:=][ \t]*(?:\\?["'])?([^\s"'`,;\\]{8,})""",
        )
        val AUTH_HEADER_REGEX = Regex("""(?im)^[ \t]*(?:authorization|cookie)[ \t]*:[ \t]*(\S[^\r\n]{7,})""")
        val JSON_KEY_REGEX = Regex("""(?i)(?:^|[^A-Za-z0-9_.-])["']key["'][ \t]*[:=][ \t]*["']([A-Za-z0-9._-]{16,})["']""")
        val UPPER_ENV_SECRET_REGEX = Regex("""(?m)(?:^|[^A-Za-z0-9_.-])[A-Za-z0-9_.-]*_(?:KEY|PASS)[ \t]*[:=][ \t]*["']?([^\s"'`,;]{8,})""")
        val CJK_KEY_REGEX = Regex("""(?:密钥|密鑰|秘钥|秘鑰|私钥|私鑰|金钥|金鑰|令牌|授权码|授權碼|APIキー|アクセスキー|토큰|비밀키)[ \t]*(?:[:：=][ \t]*|[为為是][ \t]*[:：]?[ \t]*)?["'“「]?([A-Za-z0-9_\-/+=~!@#%^&*]{6,})""")
        val ENGLISH_COPULA_KEY_REGEX = Regex("""(?i)(?:api[ \t]*key|apikey|token|secret|key)[ \t]*(?:[为為是][ \t]*[:：]?|：)[ \t]*["'“「]?([A-Za-z0-9_\-/+=~!@#%^&*]{4,})""")
        val EMAIL_REGEX = Regex("""(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9-]{1,63}(?:\.[A-Za-z0-9-]{1,63}){0,8}\.[A-Za-z]{2,24}(?![A-Za-z0-9-])""")
        val PHONE_REGEX = Regex("""(?<!\d)(?:\+?86[- ]?)?1[3-9]\d{9}(?!\d)""")
        val ID_CARD_REGEX = Regex("""(?<![A-Za-z0-9])[1-9]\d{5}(?:18|19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?![A-Za-z0-9])""")
        val BANK_CARD_REGEX = Regex("""(?<!\d)[3-6]\d{3}(?:[ -]?\d{4}){2,3}(?:[ -]?\d{1,3})?(?!\d)""")
        val SSN_REGEX = Regex("""(?<![0-9-])\d{3}-\d{2}-\d{4}(?![0-9-])""")
        val SSN_LABEL_REGEX = Regex("""(?i:\bssn|\bsocial[ \t]+security(?:[ \t]+(?:number|no\.?|#))?)[ \t]*(?:[:#=：][ \t]*)?(?:is[ \t]+)?["']?(\d{9}|\d{3} \d{2} \d{4})""")
        val PASSPORT_REGEX = Regex("""(?i)\bpassport(?:[ \t]*(?:no\.?|number|num|#))?[ \t]*[:：=]?[ \t]*(?:is[ \t]+)?["']?([A-Z0-9]{6,9})\b""")
        val CJK_PASSPORT_REGEX = Regex("""(?:护照(?:号码|号)?|護照(?:號碼|号码|番号)?|パスポート(?:番号)?)[ \t]*[:：=]?[ \t]*(?:是[ \t]*)?["']?([A-Z0-9]{6,9})""")
        val IBAN_REGEX = Regex("""(?<![A-Z0-9])[A-Z]{2}\d{2}(?:[A-Z0-9]{11,30}|(?: [A-Z0-9]{4}){2,7}(?: [A-Z0-9]{1,3})?)(?![A-Z0-9])""")
        val BIRTHDAY_REGEX = Regex(
            """(?i)(?:\bdate[ \t]+of[ \t]+birth|\bbirth[ \t_-]?date|\bbirthday|\bdob\b|\bborn(?:[ \t]+on)?|生日|出生日期|出生年月日)""" +
                """[ \t]*[:：=]?[ \t]*(?:是|为|為)?[ \t]*["']?""" +
                """(\d{4}[-/.]\d{1,2}[-/.]\d{1,2}|\d{4}[ \t]*年[ \t]*\d{1,2}[ \t]*月[ \t]*\d{1,2}[ \t]*日?|\d{1,2}[-/.]\d{1,2}[-/.]\d{4})""",
        )
        val MAC_REGEX = Regex("""(?<![0-9A-Fa-f:-])(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f:-])""")
        val IPV4_REGEX = Regex("""(?<![\d.])(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}(?![\d.])""")

        val PLACEHOLDER_MATCH_REGEX = Regex(
            """(?i)(?:\{\{\s*([A-Za-z][A-Za-z0-9_]{0,23}_[A-Za-z2-7]{8})\s*\}\}""" +
                """|(?<![A-Za-z0-9_{}])([A-Za-z][A-Za-z0-9_]{0,23}_[a-z2-7]{8})(?![A-Za-z0-9_}]))""",
        )
        val PLACEHOLDER_FULL_REGEX = Regex("""\{\{\s*[A-Za-z][A-Za-z0-9_]{0,23}_[a-z2-7]{8}\s*\}\}""")
        val PLACEHOLDER_BODY_REGEX = Regex("""(?<![A-Za-z0-9_])[A-Za-z][A-Za-z0-9_]{0,23}_[a-z2-7]{8}(?![a-z2-7])""")
        fun regexRanges(
            regex: Regex,
            group: Int,
            validate: Validator? = null,
            trimPunctuation: Boolean = false,
        ): (String, Int) -> List<Pair<Int, Int>> = { text, limit ->
            regex.findAll(text).asSequence().mapNotNull { match ->
                val g = match.groups[group] ?: return@mapNotNull null
                var start = g.range.first
                var end = g.range.last + 1
                if (trimPunctuation) {
                    while (end > start && text[end - 1] in ".,;:!?" ) end--
                }
                if (end <= start) return@mapNotNull null
                val value = text.substring(start, end)
                if (validate != null && !validate(text, value, start, end)) return@mapNotNull null
                start to end
            }.take(limit + 1).toList()
        }

        fun normalizedBody(raw: String): String? {
            val body = raw.trim().removePrefix("{{").removeSuffix("}}").trim()
            if (body.length < 10) return null
            val hash = body.takeLast(8).lowercase()
            val kind = body.dropLast(9).uppercase()
            if (kind.isEmpty() || body[body.length - 9] != '_') return null
            return kind + "_" + hash
        }

        fun base32(bytes: ByteArray): String {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
            val out = StringBuilder()
            var buffer = 0
            var bits = 0
            for (byte in bytes) {
                buffer = (buffer shl 8) or (byte.toInt() and 0xff)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    out.append(alphabet[(buffer shr bits) and 31])
                }
            }
            if (bits > 0) out.append(alphabet[(buffer shl (5 - bits)) and 31])
            return out.toString()
        }

        fun jsonEscape(value: String): String {
            val quoted = JsonPrimitive(value).toString()
            return if (quoted.length >= 2 && quoted.first() == '"' && quoted.last() == '"') {
                quoted.substring(1, quoted.length - 1)
            } else value
        }

        fun isIdKey(key: String): Boolean =
            key == "id" || key == "ids" || key.endsWith("_id") || key.endsWith("_ids") || key.endsWith("Id") || key.endsWith("Ids")

        fun notAVariable(value: String): Boolean {
            if (value.isEmpty()) return false
            if (value.first() in "$%{<[*") return false
            if (value.trim('*', 'x', 'X', '.').isEmpty()) return false
            if (value.startsWith("process.env") || value.startsWith("os.")) return false
            if (value.contains('(')) return false
            return true
        }

        fun passwordValue(value: String): Boolean = notAVariable(value) && value.length >= 4 && !PLACEHOLDER_FULL_REGEX.matches(value)

        fun secretValue(value: String): Boolean {
            if (!notAVariable(value) || PLACEHOLDER_FULL_REGEX.matches(value)) return false
            val hasLetter = value.any { it in 'A'..'Z' || it in 'a'..'z' }
            val hasDigit = value.any { it.isDigit() }
            return hasLetter && hasDigit
        }

        fun keyValue(value: String): Boolean {
            if (!notAVariable(value) || PLACEHOLDER_FULL_REGEX.matches(value)) return false
            val hasLetter = value.any { it in 'A'..'Z' || it in 'a'..'z' }
            val hasDigit = value.any { it.isDigit() }
            if (hasLetter && (hasDigit || value.length >= 16)) return true
            return !hasLetter && value.length >= 6 && value.all { it.isDigit() }
        }

        fun notASlug(value: String): Boolean {
            if (PLACEHOLDER_FULL_REGEX.matches(value)) return false
            return value.any { it.isUpperCase() || it.isDigit() }
        }

        fun wholeWordAt(text: String, start: Int, end: Int): Boolean {
            fun wordChar(ch: Char) = ch.isLetterOrDigit() || ch == '_'
            if (start > 0 && wordChar(text[start - 1])) return false
            if (end < text.length && wordChar(text[end])) return false
            return true
        }

        fun inUrlUserinfo(text: String, at: Int): Boolean {
            var i = at
            while (i > 0 && text[i - 1] !in " \t\r\n/?#\"'<>@`") i--
            return i >= 3 && text[i - 1] == '/' && text[i - 2] == '/' && text[i - 3] == ':'
        }

        fun isKotlinLabeledReceiver(
            text: String,
            local: String,
            rawLabels: List<String>,
            tld: String,
            start: Int,
            end: Int,
        ): Boolean {
            if (local != "this" && local != "super") return false
            // Kotlin labels are identifiers (no hyphens, cannot start with a digit).
            if (rawLabels.size < 2 || rawLabels.any { '-' in it || it.first().isDigit() }) return false
            val commonEmailTlds = setOf(
                "com", "cn", "net", "org", "edu", "gov", "mil", "int", "co",
                "uk", "de", "jp", "hk", "tw", "sg", "fr", "au", "ca", "kr",
                "ru", "br", "nl", "ch", "es", "it", "pl", "eu", "us", "in",
                "se", "no", "fi", "dk", "be", "at", "nz", "mx",
                "internal", "local", "corp",
            )
            if (tld in commonEmailTlds) return false
            val receiverLabels = rawLabels.dropLast(1)
            val hasMixedCaseReceiver = receiverLabels.any { label ->
                label.any { it.isLowerCase() } && label.any { it.isUpperCase() }
            }
            if (hasMixedCaseReceiver) return true
            if (text.startsWith("?.", end) || text.startsWith("::", end) || text.startsWith("()", end) || text.startsWith("!!", end)) {
                return true
            }
            var i = start - 1
            while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) i--
            if (i >= 0 && text[i] == '(') {
                var j = i - 1
                while (j >= 0 && (text[j].isLetterOrDigit() || text[j] == '_')) j--
                if (j < i - 1 && j >= 0 && text[j] == '.') return true
            }
            return false
        }

        fun isRealEmail(text: String, value: String, start: Int): Boolean {
            val at = value.lastIndexOf('@')
            if (at <= 0) return false
            val local = value.substring(0, at)
            val rawHost = value.substring(at + 1)
            val host = rawHost.lowercase()
            if (local.equals("git", ignoreCase = true)) return false
            if (local.lowercase().contains("noreply")) return false
            if (!host.contains('.')) return false
            val rawLabels = rawHost.split('.')
            val labels = host.split('.')
            if (labels.any { it.isEmpty() || !it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '-' } }) return false
            val linker = setOf("plt", "got", "sec", "iplt", "igot")
            if (labels.all { it in linker }) return false
            val tld = labels.last()
            if (tld.length < 2 || !tld.all { it in 'a'..'z' }) return false
            val nonEmailTlds = setOf(
                "jpg", "jpeg", "png", "gif", "webp", "svg", "pdf", "json", "yaml", "yml", "toml", "xml",
                "txt", "csv", "log", "html", "htm", "css", "js", "ts", "tsx", "jsx", "md", "zip", "mov", "map",
                "kt", "kts", "vue", "svelte", "gradle", "properties", "graphql", "gql", "proto",
                "cpp", "hpp", "conf", "cfg", "ini", "env", "lock",
                "metadata", "checksum", "contentlength", "contenttype", "method", "headers",
                "example", "invalid", "test", "localhost",
            )
            if (tld in nonEmailTlds) return false
            if (isKotlinLabeledReceiver(text, local, rawLabels, tld, start, start + value.length)) return false
            if (host in setOf("example.com", "example.org", "example.net", "localhost")) return false
            if (host.endsWith(".example.com") || host.endsWith(".example.org") || host.endsWith(".example.net")) return false
            if (inUrlUserinfo(text, start)) return false
            return true
        }

        fun chineseId(value: String): Boolean {
            if (value.length != 18) return false
            val weights = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
            var sum = 0
            for (i in 0 until 17) {
                val digit = value[i].digitToIntOrNull() ?: return false
                sum += digit * weights[i]
            }
            return value[17].uppercaseChar() == "10X98765432"[sum % 11]
        }

        fun luhn(value: String): Boolean {
            val digits = value.filter { it.isDigit() }
            if (digits.length !in 15..19) return false
            var sum = 0
            for (i in digits.indices.reversed()) {
                var d = digits[i].digitToInt()
                if ((digits.length - 1 - i) % 2 == 1) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
            }
            return sum % 10 == 0
        }

        fun ssnValid(value: String): Boolean {
            val digits = value.filter { it.isDigit() }
            if (digits.length != 9) return false
            if (digits.startsWith("000") || digits.startsWith("666") || digits.startsWith("9")) return false
            if (digits.substring(3, 5) == "00" || digits.substring(5) == "0000") return false
            if (digits in setOf("123456789", "078051120", "219099999")) return false
            return digits.toSet().size > 1
        }

        fun passportValid(value: String): Boolean = value.length in 6..9 && value.any { it.isDigit() }

        fun ibanValid(value: String): Boolean {
            val compact = value.replace(" ", "").uppercase()
            if (compact.length !in 15..34) return false
            if (!compact.all { it in 'A'..'Z' || it in '0'..'9' }) return false
            val rearranged = compact.substring(4) + compact.substring(0, 4)
            val expanded = buildString {
                for (ch in rearranged) {
                    if (ch in 'A'..'Z') append((ch - 'A' + 10).toString()) else append(ch)
                }
            }
            var remainder = 0
            for (ch in expanded) {
                remainder = (remainder * 10 + (ch - '0')) % 97
            }
            return remainder == 1
        }

        fun isPublicIpv4(text: String, value: String, start: Int): Boolean {
            val parts = value.split('.').map { it.toIntOrNull() ?: return false }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            val a = parts[0]
            val b = parts[1]
            if (a == 0 || a == 10 || a == 127) return false
            if (a == 169 && b == 254) return false
            if (a == 172 && b in 16..31) return false
            if (a == 192 && b == 168) return false
            if (a == 100 && b in 64..127) return false
            if (a == 192 && b == 0 && parts[2] == 2) return false
            if (a == 198 && b == 51 && parts[2] == 100) return false
            if (a == 203 && b == 0 && parts[2] == 113) return false
            if (a >= 224) return false
            val before = text.substring(max(0, start - 12), start).lowercase()
            if (before.contains("version") || before.endsWith("chrome/") || before.endsWith("v")) return false
            return true
        }

        fun parseWildcard(raw: String): Wildcard? {
            val trimmed = raw.trim()
            if (!trimmed.contains('*')) return null
            if (trimmed.count { it != '*' } < 4) return null
            return Wildcard(trimmed.lowercase().split('*'))
        }

        fun wildcardMatches(pattern: Wildcard, value: String): Boolean {
            val parts = pattern.parts
            if (parts.isEmpty()) return false
            if (!value.startsWith(parts.first()) || !value.endsWith(parts.last())) return false
            var index = parts.first().length
            val limit = value.length - parts.last().length
            for (part in parts.subList(1, parts.size - 1)) {
                val found = value.indexOf(part, index)
                if (found < 0 || found > limit) return false
                index = found + part.length
            }
            return index <= limit
        }
    }
}

internal fun isRedactionToolArgsKey(type: String?, parentKey: String?, key: String): Boolean {
    if (type != null && type.endsWith("tool_use") && key == "input") return true
    if (type != null && type.endsWith("_call") && key in setOf("arguments", "input", "action", "operation")) return true
    if (parentKey in setOf("function", "functionCall", "function_call") && key in setOf("arguments", "args")) return true
    if (parentKey in setOf("functionResponse", "function_response") && key == "response") return true
    return false
}

typealias Validator = (text: String, value: String, start: Int, end: Int) -> Boolean

private val REDACTION_MEDIA_DATA_URL = Regex(
    """^data:(?:(?:image|audio|video|font)/[A-Za-z0-9.+-]+|application/(?:pdf|zip|octet-stream|msword|vnd\.[A-Za-z0-9.+-]+|x-[A-Za-z0-9.+-]+))(?:;[A-Za-z0-9=._-]+)*,""",
    RegexOption.IGNORE_CASE,
)

internal fun isRedactionMediaDataField(key: String?, value: String): Boolean =
    (key == "data" || key == "file_data" || key == "image_url") && REDACTION_MEDIA_DATA_URL.containsMatchIn(value)

private class IntervalIndex(ranges: List<Pair<Int, Int>>) {
    private val starts: IntArray
    private val maxEnds: IntArray

    init {
        val sorted = ranges.sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
        starts = IntArray(sorted.size) { sorted[it].first }
        maxEnds = IntArray(sorted.size)
        var maxEnd = Int.MIN_VALUE
        for (index in sorted.indices) {
            maxEnd = maxOf(maxEnd, sorted[index].second)
            maxEnds[index] = maxEnd
        }
    }

    fun overlaps(start: Int, end: Int): Boolean {
        if (starts.isEmpty() || end <= start) return false
        var low = 0
        var high = starts.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (starts[mid] < end) low = mid + 1 else high = mid
        }
        val index = low - 1
        return index >= 0 && maxEnds[index] > start
    }

    fun contains(start: Int, end: Int): Boolean {
        if (starts.isEmpty() || end <= start) return false
        var low = 0
        var high = starts.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= start) low = mid + 1 else high = mid
        }
        val index = low - 1
        return index >= 0 && maxEnds[index] >= end
    }
}
