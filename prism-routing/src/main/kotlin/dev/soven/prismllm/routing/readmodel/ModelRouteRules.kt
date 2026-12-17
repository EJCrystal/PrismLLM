package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode

/** Model-id matcher used by a route rule. Regex is compiled with RE2 semantics. */
enum class ModelRouteMatchType(val value: String) {
    EXACT("exact"),
    PREFIX("prefix"),
    GLOB("glob"),
    REGEX("regex"),
    ;

    companion object {
        fun fromValue(value: String): ModelRouteMatchType? = entries.firstOrNull { it.value == value }
    }
}

/** One ordered selector inside a reusable route profile. */
sealed interface ModelRouteSelector {
    data class Channel(val channelId: String) : ModelRouteSelector

    data class ChannelKey(val channelId: String, val keyId: String) : ModelRouteSelector

    data class ChannelTag(val tag: String) : ModelRouteSelector
}

/** A named ordered list of channel/key/tag selectors. */
data class ModelRouteProfile(
    val id: String,
    val name: String,
    val selectors: List<ModelRouteSelector>,
    val revision: Long,
)

/** A model pattern mapped to a profile. Lower priority runs first; stop suppresses lower rules. */
data class ModelRouteRule(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val priority: Int,
    val matchType: ModelRouteMatchType,
    val modelPattern: String,
    val profileId: String,
    val stop: Boolean,
    val revision: Long,
)

/** Effective entry plus its provenance, used by the admin detail/preview APIs. */
data class ResolvedRouteEntry(
    val identity: CredentialRouteIdentity,
    val origin: ModelRouteSource,
    val ruleId: String? = null,
    val ruleName: String? = null,
    val profileId: String? = null,
    val profileName: String? = null,
    val selectorType: ModelRouteSelectorType? = null,
    val selectorChannelId: String? = null,
    val selectorKeyId: String? = null,
    val selectorTag: String? = null,
)

/** Effective route with provenance for the management plane. */
data class ResolvedModelRoute(
    val modelId: String,
    val effectiveRevision: Long,
    val entries: List<ResolvedRouteEntry>,
    val configured: Boolean,
    val mode: ModelRouteMode,
    val source: ModelRouteSource,
    val matchedRuleIds: List<String> = emptyList(),
    val decision: ModelRouteDecisionRecord? = null,
)
