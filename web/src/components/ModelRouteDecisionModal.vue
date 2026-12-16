<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import type { ModelRouteCredential, ModelRouteDecisionEntry, ModelRouteDetail, SimulateModelRouteResponse } from '../types/api'
import {
  credentialOriginLabel,
  priorityModeLabel,
  routeModeLabel,
  routingStrategyLabel,
  ruleMatchTypeLabel,
  supportsTopK,
} from '../utils/modelRouting'
import ErrorState from './ErrorState.vue'
import Icon from './Icon.vue'
import Modal from './Modal.vue'

const props = withDefaults(defineProps<{
  modelId: string
  detail: ModelRouteDetail
  perspective?: boolean
  dirty?: boolean
}>(), {
  perspective: false,
  dirty: false,
})

defineEmits<{ (event: 'close'): void }>()

const decision = computed(() => props.detail.decision ?? null)
const simulation = ref<SimulateModelRouteResponse | null>(null)
const loading = ref(false)
const error = ref('')
const loadedSignature = ref('')
let generation = 0
let disposed = false

function detailSignature(): string {
  const value = props.detail.decision
  if (!value) return props.modelId + ':none'
  return JSON.stringify([
    props.modelId, value.mode, value.modeSource, value.routeRevision, value.effectiveRevision,
    value.manualApplied, value.rulesApplied, value.autoApplied,
    value.manualEntryCount, value.ruleEntryCount, value.autoEntryCount, value.finalEntryCount,
  ])
}

const allCredentials = computed<ModelRouteCredential[]>(() => [
  ...(props.detail.entries ?? []),
  ...(props.detail.manualEntries ?? []),
  ...(props.detail.availableCredentials ?? []),
])

function identityKey(item: { channelId: string; credentialType: string; credentialId: string }) {
  return `${item.channelId}:${item.credentialType}:${item.credentialId}`
}

const credentialsByKey = computed(() => new Map(allCredentials.value.map(item => [identityKey(item), item])))
const channelNames = computed(() => {
  const names = new Map<string, string>()
  for (const item of allCredentials.value) {
    if (!names.has(item.channelId)) names.set(item.channelId, item.channelName || item.channelId)
  }
  return names
})
const credentialNames = computed(() => {
  const names = new Map<string, string>()
  for (const item of allCredentials.value) {
    names.set(`${item.channelId}:${item.credentialId}`, item.credentialName || item.credentialId)
  }
  return names
})

const SELECTOR_TYPE_LABELS: Record<string, string> = {
  channel: '渠道',
  channel_key: '渠道密钥',
  channel_tag: '渠道标签',
}

function selectorTypeLabel(type: string | null | undefined): string {
  return type ? SELECTOR_TYPE_LABELS[type] || type : ''
}

function originLabel(origin: string): string {
  return credentialOriginLabel(origin) || origin || '—'
}

function selectorTarget(selector: { type: string; channelId?: string | null; keyId?: string | null; tag?: string | null }): string {
  if (selector.type === 'channel_tag') return `#${selector.tag || ''}`
  const channel = selector.channelId ? (channelNames.value.get(selector.channelId) || selector.channelId) : ''
  if (selector.type === 'channel_key') {
    const credential = selector.channelId && selector.keyId
      ? (credentialNames.value.get(`${selector.channelId}:${selector.keyId}`) || selector.keyId)
      : ''
    return [channel, credential].filter(Boolean).join(' / ')
  }
  return channel || '—'
}

function entryLabel(entry: { channelId: string; credentialType: string; credentialId: string }): string {
  const meta = credentialsByKey.value.get(identityKey(entry))
  return meta
    ? `${meta.channelName || entry.channelId} / ${meta.credentialName || entry.credentialId}`
    : `${entry.channelId} / ${entry.credentialId}`
}

function entrySelectorLabel(entry: ModelRouteDecisionEntry): string {
  if (!entry.selectorType) return ''
  if (entry.selectorType === 'channel_tag') return `标签：#${entry.selectorTag || ''}`
  const channel = entry.selectorChannelId
    ? (channelNames.value.get(entry.selectorChannelId) || entry.selectorChannelId)
    : (channelNames.value.get(entry.channelId) || entry.channelId)
  if (entry.selectorType === 'channel_key') {
    const credential = entry.selectorKeyId
      ? (credentialNames.value.get(`${entry.channelId}:${entry.selectorKeyId}`) || entry.selectorKeyId)
      : ''
    return `渠道密钥：${[channel, credential].filter(Boolean).join(' / ')}`
  }
  return `渠道：${channel}`
}

const modeSourceText = computed(() => {
  const source = decision.value?.modeSource
  if (source === 'explicit') return '显式保存'
  if (source === 'matched_rule') return '命中规则'
  if (source === 'global_auto') return '全局自动路由'
  return source || '—'
})

const appliedSourceText = computed(() => {
  const value = decision.value
  if (!value) return '无'
  const items: string[] = []
  if (value.manualApplied) items.push('手动')
  if (value.rulesApplied) items.push('规则')
  if (value.autoApplied) items.push('自动')
  return items.length ? items.join(' / ') : '无'
})

const ruleRows = computed(() => (decision.value?.matchedRules ?? []).map(rule => ({
  ...rule,
  matchLabel: ruleMatchTypeLabel(rule.matchType),
  profileLabel: rule.profileName || rule.profileId,
  selectors: rule.selectors.map((selector, index) => ({
    key: `${rule.id}-${index}`,
    typeLabel: selectorTypeLabel(selector.type),
    target: selectorTarget(selector),
    expandedEntries: selector.expandedEntries,
  })),
})))

const decisionRows = computed(() => (decision.value?.entries ?? []).map((entry, index) => ({
  key: `${identityKey(entry)}-${index}`,
  index: index + 1,
  label: entryLabel(entry),
  originLabel: originLabel(entry.origin),
  ruleLabel: entry.ruleName ? `规则：${entry.ruleName}` : '',
  profileLabel: entry.profileName ? `模板：${entry.profileName}` : '',
  selectorLabel: entrySelectorLabel(entry),
})))

const simulationRows = computed(() => {
  const data = simulation.value
  if (!data) return []
  const provenanceEntries = data.decision?.entries ?? decision.value?.entries ?? []
  const provenance = new Map(provenanceEntries.map(entry => [identityKey(entry), entry]))
  return data.entries.map((entry, index) => {
    const source = provenance.get(`${entry.channelId}:static:${entry.credentialId}`)
    return {
      key: `${entry.channelId}:${entry.credentialId}:${entry.upstreamModel}:${index}`,
      index: index + 1,
      label: `${entry.channelName || entry.channelId} / ${entry.credentialName || entry.credentialId}`,
      upstreamModel: entry.upstreamModel,
      originLabel: source ? originLabel(source.origin) : '',
      ruleLabel: source?.ruleName ? `规则：${source.ruleName}` : '',
      profileLabel: source?.profileName ? `模板：${source.profileName}` : '',
      selectorLabel: source ? entrySelectorLabel(source) : '',
      position: entry.position,
      historicalSamples: entry.historicalSamples,
      liveSamples: entry.liveSamples,
    }
  })
})

async function loadSimulation() {
  const current = ++generation
  loading.value = true
  error.value = ''
  const signature = detailSignature()
  try {
    const result = await api.simulateModelRoute({ modelId: props.modelId })
    if (disposed || current !== generation) return
    simulation.value = result
    loadedSignature.value = signature
  } catch (cause) {
    if (disposed || current !== generation) return
    error.value = cause instanceof Error ? cause.message : String(cause)
  } finally {
    if (!disposed && current === generation) loading.value = false
  }
}

onMounted(() => { void loadSimulation() })
watch(() => detailSignature(), signature => {
  if (signature === loadedSignature.value) return
  simulation.value = null
  void loadSimulation()
})
onBeforeUnmount(() => {
  disposed = true
  generation += 1
})
</script>

<template>
  <Modal title="路由决策" eyebrow="模型路由解释" wide roomy mobile-fullscreen @close="$emit('close')">
    <template #subhead>
      <div class="route-decision-subhead">
        <p class="muted small">
          <strong>{{ modelId }}</strong> · 基于当前已保存的路由配置，只读说明，不改变路由。仅包含路由元数据，不含密钥、提示词或请求内容。
        </p>
        <p v-if="perspective" class="route-decision-note muted small">
          当前处于调用方视角：这里展示全局路由决策，实际调用还受调用方访问范围限制。
        </p>
        <p v-if="dirty" class="route-decision-note muted small">
          当前有未保存草稿；此记录反映已保存配置，保存后可重新打开查看。
        </p>
      </div>
    </template>

    <div class="route-decision">
      <template v-if="decision">
        <section class="route-decision-summary" aria-label="路由决策摘要">
          <div class="route-decision-summary-grid">
            <div><span>当前模式：</span><strong>{{ routeModeLabel(decision.mode) }}</strong></div>
            <div><span>模式来源：</span><strong>{{ modeSourceText }}</strong></div>
            <div><span>生效来源：</span><strong>{{ appliedSourceText }}</strong></div>
            <div><span>全局自动路由：</span><strong>{{ decision.autoRouteEnabled ? '开启' : '关闭' }}</strong></div>
            <div><span>最终候选：</span><strong>{{ decision.finalEntryCount }} 条</strong></div>
            <div><span>去重：</span><strong>{{ decision.deduplicatedCount }} 条</strong></div>
          </div>
          <div class="route-decision-counts">
            <span v-if="decision.manualApplied" class="badge neutral">手动候选 {{ decision.manualEntryCount }}</span>
            <span v-if="decision.rulesApplied" class="badge neutral">规则展开 {{ decision.ruleEntryCount }}</span>
            <span v-if="decision.autoApplied" class="badge neutral">自动展开 {{ decision.autoEntryCount }}</span>
            <span class="badge neutral">生效版本 {{ decision.effectiveRevision }}</span>
          </div>
        </section>

        <section class="route-decision-section" aria-label="规则匹配">
          <h3>规则匹配</h3>
          <p v-if="decision.matchedRules.length && !decision.rulesApplied" class="route-decision-note muted small">
            当前模式「{{ routeModeLabel(decision.mode) }}」不使用路由规则；以下仅列出命中结果，未参与最终候选。
          </p>
          <p v-if="!decision.matchedRules.length" class="muted small">未命中任何启用中的路由规则。</p>
          <ul v-else class="route-decision-rule-list">
            <li v-for="rule in ruleRows" :key="rule.id" class="route-decision-rule">
              <div class="route-decision-rule-head">
                <strong>{{ rule.name }}</strong>
                <span class="badge neutral">P{{ rule.priority }}</span>
                <span v-if="rule.stopped" class="badge warning">截断后续规则</span>
              </div>
              <p class="muted small route-decision-rule-match">
                {{ rule.matchLabel }} · <code>{{ rule.modelPattern }}</code> · 模板：{{ rule.profileLabel }}
              </p>
              <ul v-if="rule.selectors.length" class="route-decision-selector-list">
                <li v-for="selector in rule.selectors" :key="selector.key">
                  <span class="badge info">{{ selector.typeLabel }}</span>
                  <span class="route-decision-selector-target">{{ selector.target }}</span>
                  <span class="muted small">展开 {{ selector.expandedEntries }} 条</span>
                </li>
              </ul>
              <p v-else class="muted small">模板为空或没有可展开的渠道/密钥/标签。</p>
            </li>
          </ul>
        </section>

        <section class="route-decision-section" aria-label="基础候选顺序">
          <h3>基础候选顺序</h3>
          <p class="muted small">保存路由解析出的依赖顺序（调度前）；调度策略会在这些候选中重新排序。</p>
          <p v-if="!decisionRows.length" class="muted small">当前模式没有生成候选凭据。</p>
          <ol v-else class="route-decision-entry-list">
            <li v-for="entry in decisionRows" :key="entry.key">
              <span class="route-decision-index">{{ entry.index }}</span>
              <div class="route-decision-entry-main">
                <strong>{{ entry.label }}</strong>
                <div class="route-decision-tags">
                  <span class="badge info">{{ entry.originLabel }}</span>
                  <span v-if="entry.ruleLabel" class="badge neutral">{{ entry.ruleLabel }}</span>
                  <span v-if="entry.profileLabel" class="badge neutral">{{ entry.profileLabel }}</span>
                  <span v-if="entry.selectorLabel" class="badge neutral">{{ entry.selectorLabel }}</span>
                </div>
              </div>
            </li>
          </ol>
        </section>
      </template>

      <div v-else class="callout info">
        当前模型没有可解释的路由决策记录；可能是尚未配置路由、已停用或已从目录移除。
      </div>

      <section class="route-decision-section route-decision-simulation" aria-label="调度模拟">
        <div class="route-decision-section-head">
          <h3>调度模拟</h3>
          <button type="button" class="button ghost mini" :disabled="loading" @click="loadSimulation">
            <Icon name="refresh" :size="14" />{{ loading ? '模拟中…' : '重新模拟' }}
          </button>
        </div>
        <p v-if="loading && !simulation" class="muted small" role="status">正在按已保存策略模拟候选顺序…</p>
        <ErrorState v-else-if="error" title="调度模拟失败" :message="error" @retry="loadSimulation" />
        <template v-else-if="simulation">
          <div class="route-decision-counts">
            <span class="badge info">策略 {{ routingStrategyLabel(simulation.strategy) }}</span>
            <span class="badge neutral">优先级 {{ priorityModeLabel(simulation.priorityMode) }}</span>
            <span v-if="supportsTopK(simulation.strategy)" class="badge neutral">Top-K {{ simulation.topK }}</span>
            <span class="badge" :class="simulation.schedulerEnabled ? 'info' : 'neutral'">
              {{ simulation.schedulerEnabled ? '调度开启' : '调度关闭' }}
            </span>
            <span class="badge neutral">{{ simulation.respectPriority ? '按优先级分桶' : '忽略优先级分桶' }}</span>
          </div>
          <p class="muted small">按当前已保存策略模拟；实际请求还会受到缓存亲和、在途负载、冷却和随机因素影响。</p>
          <p v-if="!simulationRows.length" class="muted small">没有可模拟的候选凭据。</p>
          <ol v-else class="route-decision-entry-list">
            <li v-for="entry in simulationRows" :key="entry.key">
              <span class="route-decision-index">{{ entry.index }}</span>
              <div class="route-decision-entry-main">
                <strong>{{ entry.label }} · <code>{{ entry.upstreamModel }}</code></strong>
                <div class="route-decision-tags">
                  <span v-if="entry.originLabel" class="badge info">{{ entry.originLabel }}</span>
                  <span v-if="entry.ruleLabel" class="badge neutral">{{ entry.ruleLabel }}</span>
                  <span v-if="entry.profileLabel" class="badge neutral">{{ entry.profileLabel }}</span>
                  <span v-if="entry.selectorLabel" class="badge neutral">{{ entry.selectorLabel }}</span>
                  <span class="muted small">基础位次 #{{ entry.position }}</span>
                  <span class="muted small">历史样本 {{ entry.historicalSamples }} · 实时样本 {{ entry.liveSamples }}</span>
                </div>
              </div>
            </li>
          </ol>
        </template>
      </section>
    </div>

    <template #footer>
      <div class="route-decision-footer">
        <button type="button" class="button ghost" @click="$emit('close')">关闭</button>
      </div>
    </template>
  </Modal>
</template>

<style scoped>
.route-decision-subhead { display: grid; gap: 6px; padding: 4px 0 10px; }
.route-decision-subhead p { margin: 0; line-height: 1.55; }
.route-decision-note { padding: 6px 8px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--glass-field); }
.route-decision { display: flex; flex-direction: column; gap: 12px; min-width: 0; }
.route-decision-summary, .route-decision-section { min-width: 0; padding: 10px 12px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); }
.route-decision-summary-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(145px, 1fr)); gap: 8px 12px; }
.route-decision-summary-grid div { min-width: 0; }
.route-decision-summary-grid span { display: block; margin-bottom: 2px; color: var(--muted); font-size: 11px; }
.route-decision-summary-grid strong { display: block; overflow-wrap: anywhere; font-size: 13px; }
.route-decision-counts { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin-top: 8px; }
.route-decision-section h3 { margin: 0 0 6px; font-size: 13px; }
.route-decision-section-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
.route-decision-section-head h3 { margin: 0; }
.route-decision-section > p { margin: 6px 0 0; line-height: 1.55; }
.route-decision-rule-list, .route-decision-entry-list, .route-decision-selector-list { list-style: none; margin: 0; padding: 0; }
.route-decision-rule-list, .route-decision-entry-list { display: flex; flex-direction: column; gap: 8px; margin-top: 8px; }
.route-decision-rule { min-width: 0; padding: 8px 10px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--panel); }
.route-decision-rule-head { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.route-decision-rule-head strong { overflow-wrap: anywhere; }
.route-decision-rule-match { margin: 4px 0 0 !important; overflow-wrap: anywhere; }
.route-decision-rule-match code, .route-decision-entry-main code { overflow-wrap: anywhere; }
.route-decision-selector-list { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 6px; }
.route-decision-selector-list li { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 5px; padding: 4px 7px; border: 1px solid var(--glass-line); border-radius: 7px; background: var(--glass-field); }
.route-decision-selector-target { overflow-wrap: anywhere; }
.route-decision-entry-list li { display: flex; align-items: flex-start; gap: 8px; min-width: 0; padding: 8px 10px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--panel); }
.route-decision-index { flex: 0 0 auto; display: inline-flex; align-items: center; justify-content: center; width: 22px; height: 22px; border-radius: 999px; background: var(--info-soft); color: var(--brand); font-size: 11px; font-weight: 700; font-variant-numeric: tabular-nums; }
.route-decision-entry-main { display: grid; gap: 5px; min-width: 0; }
.route-decision-entry-main strong { overflow-wrap: anywhere; }
.route-decision-tags { display: flex; flex-wrap: wrap; align-items: center; gap: 5px; }
.route-decision-footer { display: flex; justify-content: flex-end; width: 100%; }
@media (max-width: 600px) {
  .route-decision-summary-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .route-decision-entry-list li { padding: 7px 8px; }
}
</style>
