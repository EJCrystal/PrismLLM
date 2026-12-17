package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode
import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import com.google.re2j.Pattern
import dev.soven.prismllm.channel.domain.ChannelRecord
import java.security.MessageDigest

/**
 * Resolves a public model to one ordered credential list.
 *
 * The resolver is intentionally independent of persistence: the application reads channels,
 * manual routes, rules, profiles and settings from one database snapshot and passes them in.
 */
class ModelRouteResolver {
    fun resolve(
        model: String,
        channels: List<ChannelRecord>,
        manual: ModelCredentialRouteSnapshot?,
        settings: ModelRoutingSettings,
        rules: List<ModelRouteRule> = emptyList(),
        profiles: Map<String, ModelRouteProfile> = emptyMap(),
        now: Long = System.currentTimeMillis(),
    ): ResolvedModelRouteSnapshot? = resolveInternal(
        model, channels, manual, settings, rules, profiles, now, includeDecision = false,
    )
        ?.let { detailed ->
            ResolvedModelRouteSnapshot(
                modelId = detailed.modelId,
                routeFingerprint = detailed.effectiveRevision,
                entries = detailed.entries.map { it.identity },
                configured = detailed.configured,
                mode = detailed.mode,
                source = detailed.source,
            )
        }

    fun resolveDetailed(
        model: String,
        channels: List<ChannelRecord>,
        manual: ModelCredentialRouteSnapshot?,
        settings: ModelRoutingSettings,
        rules: List<ModelRouteRule> = emptyList(),
        profiles: Map<String, ModelRouteProfile> = emptyMap(),
        now: Long = System.currentTimeMillis(),
    ): ResolvedModelRoute? = resolveInternal(
        model, channels, manual, settings, rules, profiles, now, includeDecision = true,
    )

    private fun resolveInternal(
        model: String,
        channels: List<ChannelRecord>,
        manual: ModelCredentialRouteSnapshot?,
        settings: ModelRoutingSettings,
        rules: List<ModelRouteRule>,
        profiles: Map<String, ModelRouteProfile>,
        now: Long,
        includeDecision: Boolean,
    ): ResolvedModelRoute? {
        if (manual?.mode == ModelRouteMode.DISABLED) return null

        val matchingRules = matchingRules(model, rules)
        val ruleExpansion = expandRules(matchingRules, profiles, channels, model, now, includeDecision)
        val ruleEntries = ruleExpansion.entries
        val manualEntries = manual?.entries.orEmpty().map { ResolvedRouteEntry(it, ModelRouteSource.MANUAL) }
        val autoEntries = autoEntries(model, channels, now)
        val hasMapping = hasActiveMapping(model, channels)

        val mode = manual?.mode
        val selected = when (mode) {
            ModelRouteMode.MANUAL -> manualEntries
            ModelRouteMode.AUTO -> autoEntries
            ModelRouteMode.RULES -> ruleEntries
            ModelRouteMode.AUGMENT -> manualEntries + ruleEntries
            ModelRouteMode.DISABLED -> emptyList()
            null -> if (matchingRules.isNotEmpty()) ruleEntries else if (settings.autoRouteEnabled) autoEntries else emptyList()
        }
        val entries = dedupe(selected)
        val configured = when (mode) {
            null -> hasMapping && (settings.autoRouteEnabled || matchingRules.isNotEmpty())
            ModelRouteMode.MANUAL -> true
            ModelRouteMode.AUTO -> hasMapping
            ModelRouteMode.RULES -> hasMapping || manual != null
            ModelRouteMode.AUGMENT -> true
            ModelRouteMode.DISABLED -> false
        }
        if (manual == null && !configured && entries.isEmpty()) return null
        if (manual == null && mode == null && entries.isEmpty() && !hasMapping) return null

        val effectiveMode = mode ?: if (matchingRules.isNotEmpty()) ModelRouteMode.RULES else ModelRouteMode.AUTO
        val source = when {
            mode == ModelRouteMode.AUTO -> ModelRouteSource.AUTO
            mode == ModelRouteMode.RULES -> ModelRouteSource.RULE
            mode == ModelRouteMode.AUGMENT && manualEntries.isNotEmpty() -> ModelRouteSource.MANUAL
            mode == ModelRouteMode.AUGMENT -> ModelRouteSource.RULE
            mode == ModelRouteMode.MANUAL -> ModelRouteSource.MANUAL
            mode == null && matchingRules.isNotEmpty() -> ModelRouteSource.RULE
            mode == null && settings.autoRouteEnabled -> ModelRouteSource.AUTO
            else -> ModelRouteSource.MANUAL
        }
        val routeFingerprint = routeFingerprint(entries, manual, matchingRules, profiles)
        val decision = if (includeDecision) {
            val manualApplied = effectiveMode == ModelRouteMode.MANUAL || effectiveMode == ModelRouteMode.AUGMENT
            val rulesApplied = effectiveMode == ModelRouteMode.RULES || effectiveMode == ModelRouteMode.AUGMENT
            val autoApplied = effectiveMode == ModelRouteMode.AUTO
            ModelRouteDecisionRecord(
                modelId = model,
                mode = effectiveMode,
                source = source,
                configured = configured,
                explicitMode = manual != null,
                modeSource = when {
                    manual != null -> ModelRouteDecisionModeSource.EXPLICIT
                    matchingRules.isNotEmpty() -> ModelRouteDecisionModeSource.MATCHED_RULE
                    else -> ModelRouteDecisionModeSource.GLOBAL_AUTO
                },
                routeRevision = manual?.revision ?: 0,
                effectiveRevision = routeFingerprint,
                autoRouteEnabled = settings.autoRouteEnabled,
                manualApplied = manualApplied,
                rulesApplied = rulesApplied,
                autoApplied = autoApplied,
                manualEntryCount = if (manualApplied) manualEntries.size else 0,
                ruleEntryCount = if (rulesApplied) ruleEntries.size else 0,
                autoEntryCount = if (autoApplied) autoEntries.size else 0,
                finalEntryCount = entries.size,
                deduplicatedCount = selected.size - entries.size,
                matchedRules = ruleExpansion.rules,
                entries = entries,
            )
        } else null
        return ResolvedModelRoute(
            modelId = model,
            effectiveRevision = routeFingerprint,
            entries = entries,
            configured = configured,
            mode = effectiveMode,
            source = source,
            matchedRuleIds = matchingRules.map { it.id },
            decision = decision,
        )
    }

    private fun autoEntries(model: String, channels: List<ChannelRecord>, now: Long): List<ResolvedRouteEntry> {
        val entries = mutableListOf<ResolvedRouteEntry>()
        channels.asSequence()
            .filter { it.enabled }
            .sortedWith(compareBy({ it.priority }, { it.name }, { it.id }))
            .forEach { channel ->
                val mappings = channel.modelMappings
                    .filter { it.catalogActive && it.publicModelId == model }
                if (mappings.isEmpty()) return@forEach
                channel.keys
                    .sortedWith(compareBy({ it.priority }, { it.name }, { it.id }))
                    .filter { key -> mappings.any { key.supports(it.upstreamModel) } }
                    .forEach { key ->
                        entries += ResolvedRouteEntry(
                            CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, key.id),
                            ModelRouteSource.AUTO,
                        )
                    }
            }
        return entries
    }

    private data class RuleExpansionResult(
        val entries: List<ResolvedRouteEntry>,
        val rules: List<ModelRouteDecisionRule>,
    )

    private fun expandRules(
        rules: List<ModelRouteRule>,
        profiles: Map<String, ModelRouteProfile>,
        channels: List<ChannelRecord>,
        model: String,
        now: Long,
        includeDecision: Boolean,
    ): RuleExpansionResult {
        val entries = mutableListOf<ResolvedRouteEntry>()
        val decisionRules = if (includeDecision) mutableListOf<ModelRouteDecisionRule>() else null
        val channelsById = channels.associateBy { it.id }
        for ((ruleIndex, rule) in rules.withIndex()) {
            val profile = profiles[rule.profileId]
            val ruleStart = entries.size
            val decisionSelectors = if (includeDecision) mutableListOf<ModelRouteDecisionSelector>() else null
            if (profile != null) {
                for (selector in profile.selectors) {
                    val selectorStart = entries.size
                    val type = when (selector) {
                        is ModelRouteSelector.Channel -> ModelRouteSelectorType.CHANNEL
                        is ModelRouteSelector.ChannelKey -> ModelRouteSelectorType.CHANNEL_KEY
                        is ModelRouteSelector.ChannelTag -> ModelRouteSelectorType.CHANNEL_TAG
                    }
                    when (selector) {
                        is ModelRouteSelector.Channel -> {
                            val channel = channelsById[selector.channelId]
                            if (channel?.enabled == true) {
                                addChannelEntries(entries, channel, model, rule, profile, type)
                            }
                        }
                        is ModelRouteSelector.ChannelKey -> {
                            val channel = channelsById[selector.channelId]
                            if (channel?.enabled == true) {
                                val key = channel.keys.firstOrNull { it.id == selector.keyId }
                                if (key != null && keySupportsModel(channel, key, model)) {
                                    entries += ResolvedRouteEntry(
                                        identity = CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, key.id),
                                        origin = ModelRouteSource.RULE,
                                        ruleId = rule.id,
                                        ruleName = rule.name,
                                        profileId = profile.id,
                                        profileName = profile.name,
                                        selectorType = type,
                                        selectorChannelId = channel.id,
                                        selectorKeyId = key.id,
                                    )
                                }
                            }
                        }
                        is ModelRouteSelector.ChannelTag -> {
                            channels.asSequence()
                                .filter { it.enabled && selector.tag in it.tags }
                                .sortedWith(compareBy({ it.priority }, { it.name }, { it.id }))
                                .forEach { channel ->
                                    addChannelEntries(entries, channel, model, rule, profile, type, selector.tag)
                                }
                        }
                    }
                    if (decisionSelectors != null) {
                        decisionSelectors += ModelRouteDecisionSelector(
                            type = type,
                            channelId = when (selector) {
                                is ModelRouteSelector.Channel -> selector.channelId
                                is ModelRouteSelector.ChannelKey -> selector.channelId
                                is ModelRouteSelector.ChannelTag -> null
                            },
                            keyId = (selector as? ModelRouteSelector.ChannelKey)?.keyId,
                            tag = (selector as? ModelRouteSelector.ChannelTag)?.tag,
                            expandedEntries = entries.size - selectorStart,
                        )
                    }
                }
            }
            if (decisionRules != null) {
                decisionRules += ModelRouteDecisionRule(
                    id = rule.id,
                    name = rule.name,
                    priority = rule.priority,
                    matchType = rule.matchType,
                    modelPattern = rule.modelPattern,
                    stop = rule.stop,
                    stopped = rule.stop && ruleIndex == rules.lastIndex,
                    profileId = rule.profileId,
                    profileName = profile?.name,
                    selectors = decisionSelectors.orEmpty(),
                    expandedEntries = entries.size - ruleStart,
                )
            }
        }
        return RuleExpansionResult(entries, decisionRules.orEmpty())
    }

    private fun addChannelEntries(
        entries: MutableList<ResolvedRouteEntry>,
        channel: ChannelRecord,
        model: String,
        rule: ModelRouteRule,
        profile: ModelRouteProfile,
        selectorType: ModelRouteSelectorType,
        selectorTag: String? = null,
    ) {
        channel.keys
            .sortedWith(compareBy({ it.priority }, { it.name }, { it.id }))
            .filter { keySupportsModel(channel, it, model) }
            .forEach { key ->
                entries += ResolvedRouteEntry(
                    identity = CredentialRouteIdentity(channel.id, CredentialRouteType.STATIC, key.id),
                    origin = ModelRouteSource.RULE,
                    ruleId = rule.id,
                    ruleName = rule.name,
                    profileId = profile.id,
                    profileName = profile.name,
                    selectorType = selectorType,
                    selectorChannelId = if (selectorType == ModelRouteSelectorType.CHANNEL) channel.id else null,
                    selectorTag = selectorTag,
                )
            }
    }

    private fun keySupportsModel(channel: ChannelRecord, key: dev.soven.prismllm.channel.domain.ChannelKeyRecord, model: String): Boolean =
        channel.modelMappings.any { it.catalogActive && it.publicModelId == model && key.supports(it.upstreamModel) }

    private fun matchingRules(model: String, rules: List<ModelRouteRule>): List<ModelRouteRule> {
        val matched = mutableListOf<ModelRouteRule>()
        for (rule in rules.filter { it.enabled }.sortedWith(compareBy({ it.priority }, { it.id }))) {
            if (!matches(model, rule.matchType, rule.modelPattern)) continue
            matched += rule
            if (rule.stop) break
        }
        return matched
    }

    private fun matches(model: String, type: ModelRouteMatchType, pattern: String): Boolean = when (type) {
        ModelRouteMatchType.EXACT -> model == pattern
        ModelRouteMatchType.PREFIX -> model.startsWith(pattern)
        ModelRouteMatchType.GLOB -> glob(pattern).matches(model)
        ModelRouteMatchType.REGEX -> runCatching { Pattern.compile(pattern).matcher(model).matches() }.getOrDefault(false)
    }

    private fun glob(pattern: String): Pattern {
        val regex = buildString {
            append('^')
            pattern.forEach { char ->
                if (char == '*') append(".*") else append(Pattern.quote(char.toString()))
            }
            append('$')
        }
        return Pattern.compile(regex)
    }

    private fun hasActiveMapping(model: String, channels: List<ChannelRecord>): Boolean =
        channels.any { channel ->
            channel.enabled && channel.modelMappings.any { it.catalogActive && it.publicModelId == model }
        }

    private fun dedupe(entries: List<ResolvedRouteEntry>): List<ResolvedRouteEntry> {
        val seen = HashSet<CredentialRouteIdentity>()
        return entries.filter { seen.add(it.identity) }
    }

    private fun routeFingerprint(
        entries: List<ResolvedRouteEntry>,
        manual: ModelCredentialRouteSnapshot?,
        rules: List<ModelRouteRule>,
        profiles: Map<String, ModelRouteProfile>,
    ): Long {
        val digest = MessageDigest.getInstance("SHA-256")
        entries.forEach { entry ->
            digest.updatePart(entry.identity.channelId)
            digest.updatePart(entry.identity.credentialType.value)
            digest.updatePart(entry.identity.credentialId)
        }
        digest.updatePart("manual:${manual?.revision ?: 0}")
        rules.forEach { rule ->
            digest.updatePart("rule:${rule.id}:${rule.revision}")
            profiles[rule.profileId]?.let { profile -> digest.updatePart("profile:${profile.id}:${profile.revision}") }
        }
        return digest.digest().take(8).fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xff) }
    }

    private fun MessageDigest.updatePart(value: String) {
        update(value.toByteArray(Charsets.UTF_8))
        update(0.toByte())
    }
}
