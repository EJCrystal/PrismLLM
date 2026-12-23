package dev.soven.prismllm.shared.redaction

import com.google.re2j.Pattern
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 请求出站脱敏的设置与领域模型。
 *
 * 设置只保存规则与开关，不保存任何被脱敏的原值。占位符由网关主密钥
 * 对原值做 HMAC 生成，同一原值在多次请求中保持稳定，避免破坏提示词缓存
 * 与思考签名；原值只存在于单次请求的内存映射中。
 */
@Serializable
enum class RedactionAction {
    @SerialName("mask") MASK,
    @SerialName("warn") WARN,
    @SerialName("block") BLOCK,
    ;

    companion object {
        fun parse(value: String?): RedactionAction? = when (value?.trim()?.lowercase()) {
            "mask" -> MASK
            "warn" -> WARN
            "block" -> BLOCK
            else -> null
        }
    }
}

@Serializable
data class RedactionRule(
    val kind: String = "CUSTOM",
    val prefix: String = "",
    val regex: String = "",
)

@Serializable
data class RedactionSettings(
    val enabled: Boolean = false,
    val secretsEnabled: Boolean = true,
    val personalEnabled: Boolean = false,
    val categories: Map<String, Boolean> = emptyMap(),
    val action: RedactionAction = RedactionAction.MASK,
    val actions: Map<String, RedactionAction> = emptyMap(),
    val customWords: List<String> = emptyList(),
    val customWordsCaseInsensitive: Boolean = true,
    val customWordsWhole: Boolean = false,
    val allowlist: List<String> = emptyList(),
    val rules: List<RedactionRule> = emptyList(),
    val updatedAt: Long = 0,
) {
    fun isActive(): Boolean = enabled && (
        secretsEnabled || personalEnabled || customWords.isNotEmpty() || rules.isNotEmpty()
    )

    fun categoryEnabled(id: String): Boolean = categories[id] ?: CATEGORY_DEFAULTS[id] ?: false

    fun actionFor(kind: String): RedactionAction = actions[kind.uppercase()] ?: action

    companion object {
        val CATEGORY_DEFAULTS: Map<String, Boolean> = mapOf(
            "ssn" to true,
            "passport" to true,
            "iban" to true,
            "birthday" to true,
            "mac" to true,
            "ip" to false,
        )
    }
}

data class RedactionCategoryInfo(
    val id: String,
    val label: String,
    val defaultOn: Boolean,
)

data class RedactionKindInfo(
    val id: String,
    val label: String,
    val group: String,
)

val REDACTION_CATEGORIES: List<RedactionCategoryInfo> = listOf(
    RedactionCategoryInfo("ssn", "美国 SSN", true),
    RedactionCategoryInfo("passport", "护照号", true),
    RedactionCategoryInfo("iban", "IBAN", true),
    RedactionCategoryInfo("birthday", "生日", true),
    RedactionCategoryInfo("mac", "MAC 地址", true),
    RedactionCategoryInfo("ip", "公网 IP", false),
)

val REDACTION_KINDS: List<RedactionKindInfo> = listOf(
    RedactionKindInfo("API_KEY", "API 密钥", "secret"),
    RedactionKindInfo("PRIVATE_KEY", "私钥", "secret"),
    RedactionKindInfo("SECRET", "令牌 / 密钥字段", "secret"),
    RedactionKindInfo("PASSWORD", "密码", "secret"),
    RedactionKindInfo("EMAIL", "邮箱", "personal"),
    RedactionKindInfo("PHONE", "手机号", "personal"),
    RedactionKindInfo("ID_CARD", "身份证号", "personal"),
    RedactionKindInfo("BANK_CARD", "银行卡号", "personal"),
    RedactionKindInfo("SSN", "美国 SSN", "personal"),
    RedactionKindInfo("PASSPORT", "护照号", "personal"),
    RedactionKindInfo("IBAN", "IBAN", "personal"),
    RedactionKindInfo("BIRTHDAY", "生日", "personal"),
    RedactionKindInfo("MAC", "MAC 地址", "personal"),
    RedactionKindInfo("IP", "公网 IP", "personal"),
    RedactionKindInfo("TERM", "自定义词", "custom"),
)

private val BUILTIN_KIND_IDS = REDACTION_KINDS.map { it.id }.toSet()

fun normalizeRedactionKind(raw: String): String {
    val normalized = raw.trim().uppercase().map { ch ->
        if (ch in 'A'..'Z' || ch in '0'..'9' || ch == '_') ch else '_'
    }.joinToString("").trim('_')
    if (normalized.isEmpty()) return "CUSTOM"
    val prefixed = if (normalized.first() in 'A'..'Z') normalized else "CUSTOM_$normalized"
    return prefixed.take(24).trimEnd('_')
}

fun normalizeRedactionSettings(input: RedactionSettings): RedactionSettings {
    val words = normalizeList(input.customWords, maxItems = MAX_WORDS, maxLength = 256, minLength = 2, dedupeCaseInsensitive = input.customWordsCaseInsensitive, label = "自定义词")
    val allow = normalizeList(input.allowlist, maxItems = MAX_ALLOWLIST, maxLength = 256, minLength = 1, dedupeCaseInsensitive = true, label = "从不脱敏列表")
    val rules = normalizeRules(input.rules)
    val customKinds = rules.map { it.kind }.toSet()
    val categories = input.categories.filterKeys { it in RedactionSettings.CATEGORY_DEFAULTS }
    val actions = input.actions.entries.mapNotNull { (rawKind, action) ->
        val kind = normalizeRedactionKind(rawKind)
        if (kind in BUILTIN_KIND_IDS || kind in customKinds) kind to action else null
    }.toMap()
    return input.copy(
        categories = categories,
        actions = actions,
        customWords = words,
        allowlist = allow,
        rules = rules,
        updatedAt = 0,
    )
}

private fun normalizeList(
    values: List<String>,
    maxItems: Int,
    maxLength: Int,
    minLength: Int,
    dedupeCaseInsensitive: Boolean,
    label: String,
): List<String> {
    val result = LinkedHashSet<String>()
    val seen = HashSet<String>()
    for (raw in values) {
        val value = raw.trim()
        if (value.isEmpty()) continue
        require(value.length in minLength..maxLength) { "$label 中每一项长度必须在 $minLength..$maxLength 之间" }
        val key = if (dedupeCaseInsensitive) value.lowercase() else value
        if (seen.add(key)) result += value
    }
    require(result.size <= maxItems) { "$label 最多 $maxItems 项" }
    return result.toList()
}

private fun normalizeRules(input: List<RedactionRule>): List<RedactionRule> {
    val result = LinkedHashSet<RedactionRule>()
    for (raw in input) {
        val prefix = raw.prefix.trim()
        val regex = raw.regex.trim()
        if (prefix.isEmpty() && regex.isEmpty()) continue
        require(prefix.isEmpty() || regex.isEmpty()) { "自定义规则只能填写前缀或正则表达式之一" }
        val kind = normalizeRedactionKind(raw.kind)
        if (prefix.isNotEmpty()) {
            require(prefix.length in 3..64) { "自定义规则 $kind 的前缀长度必须在 3..64 之间" }
            require(prefix.length + 8 <= 128) { "自定义规则 $kind 的前缀过长" }
        }
        if (regex.isNotEmpty()) {
            require(regex.length <= 300) { "自定义规则 $kind 的正则表达式不能超过 300 个字符" }
            val compiled = runCatching { Pattern.compile(regex) }.getOrElse {
                throw IllegalArgumentException("自定义规则 $kind 的正则表达式不是受支持的 RE2 语法：${it.message}")
            }
            require(!compiled.matcher("").find()) { "自定义规则 $kind 的正则表达式会匹配空字符串" }
        }
        result += RedactionRule(kind = kind, prefix = prefix, regex = regex)
    }
    require(result.size <= MAX_RULES) { "自定义规则最多 $MAX_RULES 条" }
    return result.toList()
}

const val MAX_RULES = 32
const val MAX_WORDS = 200
const val MAX_ALLOWLIST = 200

/** 单次请求中命中的一个占位符，用于预览、审计与响应回填计数。 */
data class RedactionHit(
    val kind: String,
    val placeholder: String,
    val action: RedactionAction,
    val count: Int,
    /** 仅在管理员“试一试”预览场景收集的命中原值，从不持久化或进入请求日志。 */
    val values: List<String> = emptyList(),
)

data class RedactionRequestResult(
    val element: kotlinx.serialization.json.JsonObject,
    val hits: List<RedactionHit>,
    val hitCount: Int,
    val maskedCount: Int,
    val warnedCount: Int,
    val blocked: Boolean,
    val blockedKinds: Set<String>,
)

data class RedactionPreviewResult(
    val maskedText: String,
    val restoredText: String,
    val hits: List<RedactionHit>,
    val blocked: Boolean,
    val unrecoveredPlaceholders: List<String> = emptyList(),
)

data class RedactionHitSummary(
    val placeholder: String,
    val kind: String,
    val action: String,
    val requestCount: Int,
    val restoredCount: Int,
)

data class RedactionHitComparisonValue(
    val before: String,
    val truncated: Boolean = false,
)

data class RedactionHitComparison(
    val placeholder: String,
    val kind: String,
    val values: List<RedactionHitComparisonValue>,
)

data class RedactionSessionSummary(
    val hitCount: Int,
    val maskedCount: Int,
    val warnedCount: Int,
    val blocked: Boolean,
    val restoredCount: Int,
    val unrecoveredCount: Int,
    val kinds: Map<String, Int>,
    val hits: List<RedactionHitSummary>,
)
