package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode

/** Where the effective route mode came from. */
enum class ModelRouteDecisionModeSource(val value: String) {
    EXPLICIT("explicit"),
    MATCHED_RULE("matched_rule"),
    GLOBAL_AUTO("global_auto"),
    ;
}

enum class ModelRouteSelectorType(val value: String) {
    CHANNEL("channel"),
    CHANNEL_KEY("channel_key"),
    CHANNEL_TAG("channel_tag"),
    ;
}

/** One selector inside a matched rule profile, with the number of entries it expanded. */
data class ModelRouteDecisionSelector(
    val type: ModelRouteSelectorType,
    val channelId: String? = null,
    val keyId: String? = null,
    val tag: String? = null,
    val expandedEntries: Int,
)

/** One matched rule and how its profile/selectors expanded. */
data class ModelRouteDecisionRule(
    val id: String,
    val name: String,
    val priority: Int,
    val matchType: ModelRouteMatchType,
    val modelPattern: String,
    val stop: Boolean,
    val stopped: Boolean,
    val profileId: String,
    val profileName: String? = null,
    val selectors: List<ModelRouteDecisionSelector> = emptyList(),
    val expandedEntries: Int,
)

/**
 * Explainable route resolution record for management APIs.
 *
 * This record intentionally contains only routing metadata: IDs, rule/profile labels,
 * selector references and counts. Credentials, request bodies/headers, session or cache
 * keys and client-key secrets must never be added here.
 */
data class ModelRouteDecisionRecord(
    val modelId: String,
    val mode: ModelRouteMode,
    val source: ModelRouteSource,
    val configured: Boolean,
    val explicitMode: Boolean,
    val modeSource: ModelRouteDecisionModeSource,
    val routeRevision: Long,
    val effectiveRevision: Long,
    val autoRouteEnabled: Boolean,
    val manualApplied: Boolean,
    val rulesApplied: Boolean,
    val autoApplied: Boolean,
    val manualEntryCount: Int,
    val ruleEntryCount: Int,
    val autoEntryCount: Int,
    val finalEntryCount: Int,
    val deduplicatedCount: Int,
    val matchedRules: List<ModelRouteDecisionRule> = emptyList(),
    val entries: List<ResolvedRouteEntry> = emptyList(),
)
