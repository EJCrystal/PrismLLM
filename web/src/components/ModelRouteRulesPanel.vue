<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import { errorMessage } from '../utils/errorMessage'
import {
  RULE_MATCH_TYPE_OPTIONS,
  credentialOriginLabel,
  ruleMatchTypeLabel,
  rulePatternPlaceholder,
} from '../utils/modelRouting'
import type {
  Channel,
  ModelRouteCredential,
  ModelRouteProfile,
  ModelRouteRule,
  ModelRouteSelector,
} from '../types/api'
import ErrorState from './ErrorState.vue'
import Icon from './Icon.vue'

export type RulesPanelTab = 'rules' | 'profiles' | 'preview'

const props = withDefaults(defineProps<{
  modelId?: string
  modelIds?: string[]
  readOnly?: boolean
  initialTab?: RulesPanelTab
  focusRuleId?: string
}>(), {
  modelId: '',
  modelIds: () => [],
  readOnly: false,
  initialTab: 'rules',
  focusRuleId: '',
})

const emit = defineEmits<{
  (event: 'changed'): void
  (event: 'counts', payload: { profiles: number; rules: number }): void
}>()

const ROUTE_PROTOCOL_LABELS: Record<string, string> = {
  chat_completions: 'Chat',
  responses: 'Responses',
  messages: 'Messages',
  gemini: 'Gemini',
}

const activeTab = ref<RulesPanelTab>(props.initialTab)
const channels = ref<Channel[]>([])
const profiles = ref<ModelRouteProfile[]>([])
const rules = ref<ModelRouteRule[]>([])
const loading = ref(false)
const error = ref('')

// Profile editor state
const editingProfileId = ref('')
const editingProfileRevision = ref(0)
const profileName = ref('')
const profileSelectors = ref<ModelRouteSelector[]>([{ type: 'channel', channelId: '' }])
const profileSaving = ref(false)
const deletingProfileId = ref('')
const profileDeleting = ref(false)

// Rule editor state
const editingRuleId = ref('')
const editingRuleRevision = ref(0)
const ruleName = ref('')
const rulePattern = ref('')
const ruleMatchType = ref('exact')
const rulePriority = ref(10)
const ruleStop = ref(false)
const ruleEnabled = ref(true)
const ruleProfileId = ref('')
const ruleSaving = ref(false)
const togglingRuleId = ref('')
const deletingRuleId = ref('')
const ruleDeleting = ref(false)

// Preview state
const previewModelId = ref(props.modelId || '')
const previewLoading = ref(false)
const previewError = ref('')
const previewResult = ref<{ modelId: string; matchedRules: ModelRouteRule[]; entries: ModelRouteCredential[] } | null>(null)
let previewRequestId = 0
let focusRuleApplied = false

const channelOptions = computed(() =>
  channels.value.slice().sort((a, b) => a.name.localeCompare(b.name)),
)
const channelTags = computed(() => {
  const tags = new Set<string>()
  for (const channel of channels.value) {
    for (const tag of channel.tags ?? []) {
      const trimmed = tag.trim()
      if (trimmed) tags.add(trimmed)
    }
  }
  return [...tags].sort((a, b) => a.localeCompare(b))
})
const profileNameById = computed(() => new Map(profiles.value.map(profile => [profile.id, profile.name])))
const profileUsageCount = computed(() => {
  const counts = new Map<string, number>()
  for (const rule of rules.value) {
    counts.set(rule.profileId, (counts.get(rule.profileId) ?? 0) + 1)
  }
  return counts
})
const sortedRules = computed(() =>
  rules.value.slice().sort((a, b) => a.priority - b.priority || a.id.localeCompare(b.id)),
)
const sortedProfiles = computed(() =>
  profiles.value.slice().sort((a, b) => a.name.localeCompare(b.name) || a.id.localeCompare(b.id)),
)

function formatProtocols(protocols: string[]): string {
  return protocols.length
    ? protocols.map(item => ROUTE_PROTOCOL_LABELS[item] || item).join(' / ')
    : '未配置'
}

function selectorLabel(selector: ModelRouteSelector): string {
  if (selector.type === 'channel_tag') return `标签：${selector.tag || ''}`
  const channel = channels.value.find(item => item.id === selector.channelId)
  if (selector.type === 'channel_key') {
    const key = channel?.keys.find(item => item.id === selector.keyId)
    return `${channel?.name || selector.channelId} / ${key?.name || selector.keyId || ''}`
  }
  return channel?.name || selector.channelId || ''
}

function keysForChannel(channelId: string | null | undefined) {
  if (!channelId) return []
  return channels.value.find(item => item.id === channelId)?.keys ?? []
}

function onSelectorTypeChange(selector: ModelRouteSelector) {
  if (selector.type === 'channel_tag') {
    selector.channelId = ''
    selector.keyId = ''
    selector.tag = selector.tag ?? ''
  } else if (selector.type === 'channel_key') {
    selector.tag = ''
    selector.channelId = selector.channelId ?? ''
    selector.keyId = ''
  } else {
    selector.tag = ''
    selector.keyId = ''
    selector.channelId = selector.channelId ?? ''
  }
}

function onSelectorChannelChange(selector: ModelRouteSelector) {
  if (selector.type === 'channel_key') {
    selector.keyId = ''
  }
}

function addSelector() {
  if (props.readOnly || profileSaving.value) return
  profileSelectors.value.push({ type: 'channel', channelId: '' })
}

function removeSelector(index: number) {
  if (props.readOnly || profileSaving.value) return
  profileSelectors.value.splice(index, 1)
  if (!profileSelectors.value.length) addSelector()
}

function moveSelector(index: number, delta: -1 | 1) {
  if (props.readOnly || profileSaving.value) return
  const next = index + delta
  if (next < 0 || next >= profileSelectors.value.length) return
  const [item] = profileSelectors.value.splice(index, 1)
  profileSelectors.value.splice(next, 0, item)
}

function resetProfileForm() {
  editingProfileId.value = ''
  editingProfileRevision.value = 0
  profileName.value = ''
  profileSelectors.value = [{ type: 'channel', channelId: '' }]
}

function startEditProfile(profile: ModelRouteProfile) {
  if (props.readOnly || profileSaving.value || profileDeleting.value) return
  editingProfileId.value = profile.id
  editingProfileRevision.value = profile.revision
  profileName.value = profile.name
  profileSelectors.value = profile.selectors.length
    ? profile.selectors.map(selector => ({
        type: selector.type,
        channelId: selector.channelId ?? '',
        keyId: selector.keyId ?? '',
        tag: selector.tag ?? '',
      }))
    : [{ type: 'channel', channelId: '' }]
  deletingProfileId.value = ''
}

function resetRuleForm() {
  editingRuleId.value = ''
  editingRuleRevision.value = 0
  ruleName.value = ''
  rulePattern.value = ''
  ruleMatchType.value = 'exact'
  rulePriority.value = 10
  ruleStop.value = false
  ruleEnabled.value = true
  ruleProfileId.value = profiles.value.length === 1 ? profiles.value[0].id : ''
}

function startEditRule(rule: ModelRouteRule) {
  if (props.readOnly || ruleSaving.value || ruleDeleting.value) return
  editingRuleId.value = rule.id
  editingRuleRevision.value = rule.revision
  ruleName.value = rule.name
  rulePattern.value = rule.modelPattern
  ruleMatchType.value = rule.matchType
  rulePriority.value = rule.priority
  ruleStop.value = rule.stop
  ruleEnabled.value = rule.enabled
  ruleProfileId.value = rule.profileId
  deletingRuleId.value = ''
}

function emitCounts() {
  emit('counts', { profiles: profiles.value.length, rules: rules.value.length })
}

function isBusy(): boolean {
  return profileSaving.value
    || ruleSaving.value
    || Boolean(togglingRuleId.value)
    || profileDeleting.value
    || ruleDeleting.value
}

function clearPreviewCache() {
  previewRequestId += 1
  previewResult.value = null
  previewError.value = ''
  previewLoading.value = false
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    const [profileResponse, ruleResponse, channelResponse] = await Promise.all([
      api.listModelRouteProfiles(),
      api.listModelRouteRules(),
      api.listChannels(),
    ])
    profiles.value = profileResponse.items
    rules.value = ruleResponse.items
    channels.value = channelResponse
    clearPreviewCache()
    emitCounts()
    if (!editingRuleId.value && !ruleProfileId.value && profiles.value.length === 1) {
      ruleProfileId.value = profiles.value[0].id
    }
    if (!focusRuleApplied && props.focusRuleId && !props.readOnly) {
      focusRuleApplied = true
      const target = rules.value.find(item => item.id === props.focusRuleId)
      if (target) {
        activeTab.value = 'rules'
        startEditRule(target)
      }
    }
    if (activeTab.value === 'preview' && previewModelId.value.trim()) {
      void runPreview()
    }
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

function normalizeSelectors(): ModelRouteSelector[] | null {
  const result: ModelRouteSelector[] = []
  for (const selector of profileSelectors.value) {
    if (selector.type === 'channel_tag') {
      const tag = selector.tag?.trim() || ''
      if (!tag) return null
      result.push({ type: 'channel_tag', tag })
    } else if (selector.type === 'channel_key') {
      const channelId = selector.channelId?.trim() || ''
      const keyId = selector.keyId?.trim() || ''
      if (!channelId || !keyId) return null
      result.push({ type: 'channel_key', channelId, keyId })
    } else {
      const channelId = selector.channelId?.trim() || ''
      if (!channelId) return null
      result.push({ type: 'channel', channelId })
    }
  }
  return result.length ? result : null
}

async function submitProfile() {
  if (props.readOnly || profileSaving.value || profileDeleting.value) return
  const name = profileName.value.trim()
  const selectors = normalizeSelectors()
  if (!name) {
    notify('请填写模板名称', 'warning')
    return
  }
  if (!selectors) {
    notify('请补全所有选择器（渠道、密钥或标签不能为空）', 'warning')
    return
  }
  profileSaving.value = true
  try {
    if (editingProfileId.value) {
      await api.updateModelRouteProfile(editingProfileId.value, {
        name,
        selectors,
        expectedRevision: editingProfileRevision.value,
      })
      notify('路由模板已更新')
    } else {
      await api.createModelRouteProfile({ name, selectors })
      notify('路由模板已创建')
    }
    resetProfileForm()
    await load()
    emit('changed')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    profileSaving.value = false
  }
}

async function confirmDeleteProfile(profile: ModelRouteProfile) {
  if (props.readOnly || profileDeleting.value || profileSaving.value) return
  profileDeleting.value = true
  try {
    await api.deleteModelRouteProfile(profile.id, profile.revision)
    if (editingProfileId.value === profile.id) resetProfileForm()
    deletingProfileId.value = ''
    notify(`已删除路由模板「${profile.name}」`)
    await load()
    emit('changed')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    profileDeleting.value = false
  }
}

async function submitRule() {
  if (props.readOnly || ruleSaving.value || ruleDeleting.value) return
  const name = ruleName.value.trim()
  const pattern = rulePattern.value.trim()
  if (!name || !pattern || !ruleProfileId.value) {
    notify('请填写规则名称、模型表达式并选择目标模板', 'warning')
    return
  }
  const priority = Math.max(0, Math.trunc(Number(rulePriority.value) || 0))
  ruleSaving.value = true
  try {
    if (editingRuleId.value) {
      await api.updateModelRouteRule(editingRuleId.value, {
        name,
        enabled: ruleEnabled.value,
        priority,
        matchType: ruleMatchType.value,
        modelPattern: pattern,
        profileId: ruleProfileId.value,
        stop: ruleStop.value,
        expectedRevision: editingRuleRevision.value,
      })
      notify('路由规则已更新')
    } else {
      await api.createModelRouteRule({
        name,
        enabled: ruleEnabled.value,
        priority,
        matchType: ruleMatchType.value,
        modelPattern: pattern,
        profileId: ruleProfileId.value,
        stop: ruleStop.value,
      })
      notify('路由规则已创建')
    }
    resetRuleForm()
    await load()
    emit('changed')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    ruleSaving.value = false
  }
}

async function toggleRuleEnabled(rule: ModelRouteRule) {
  if (props.readOnly || togglingRuleId.value || ruleSaving.value || ruleDeleting.value || editingRuleId.value === rule.id) return
  togglingRuleId.value = rule.id
  try {
    await api.updateModelRouteRule(rule.id, {
      name: rule.name,
      enabled: !rule.enabled,
      priority: rule.priority,
      matchType: rule.matchType,
      modelPattern: rule.modelPattern,
      profileId: rule.profileId,
      stop: rule.stop,
      expectedRevision: rule.revision,
    })
    notify(rule.enabled ? `已停用规则「${rule.name}」` : `已启用规则「${rule.name}」`)
    await load()
    emit('changed')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    togglingRuleId.value = ''
  }
}

async function confirmDeleteRule(rule: ModelRouteRule) {
  if (props.readOnly || ruleDeleting.value || ruleSaving.value) return
  ruleDeleting.value = true
  try {
    await api.deleteModelRouteRule(rule.id, rule.revision)
    if (editingRuleId.value === rule.id) resetRuleForm()
    deletingRuleId.value = ''
    notify(`已删除路由规则「${rule.name}」`)
    await load()
    emit('changed')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    ruleDeleting.value = false
  }
}

async function runPreview() {
  const target = previewModelId.value.trim()
  if (!target) {
    notify('请输入要测试的对外模型 ID', 'warning')
    return
  }
  const requestId = ++previewRequestId
  previewLoading.value = true
  previewError.value = ''
  try {
    const result = await api.previewModelRouteRule(target)
    if (requestId !== previewRequestId) return
    previewResult.value = result
  } catch (cause) {
    if (requestId !== previewRequestId) return
    previewError.value = errorMessage(cause)
  } finally {
    if (requestId === previewRequestId) previewLoading.value = false
  }
}

function selectTab(tab: RulesPanelTab) {
  activeTab.value = tab
  if (tab === 'preview' && previewModelId.value.trim() && !previewResult.value && !previewLoading.value) {
    void runPreview()
  }
}

watch(() => props.modelId, next => {
  if (next && !previewModelId.value) previewModelId.value = next
})

watch(() => props.readOnly, isReadOnly => {
  if (isReadOnly) {
    resetRuleForm()
    resetProfileForm()
    deletingRuleId.value = ''
    deletingProfileId.value = ''
  }
})

watch(previewModelId, () => clearPreviewCache())

defineExpose({ reload: load, isBusy })
onMounted(load)
</script>

<template>
  <div class="route-rules-panel">
    <div v-if="readOnly" class="callout warning route-rules-readonly" role="status">
      当前处于调用方只读视角：仅可查看模板、规则与匹配预览；切回全局视角后可新建、编辑或删除。
    </div>

    <div class="route-rules-tabs" role="tablist" aria-label="路由模板与规则视图">
      <button
        type="button"
        role="tab"
        class="route-rules-tab"
        :class="{ 'is-active': activeTab === 'rules' }"
        :aria-selected="activeTab === 'rules'"
        @click="selectTab('rules')"
      >
        路由规则
        <span class="badge neutral">{{ rules.length }}</span>
      </button>
      <button
        type="button"
        role="tab"
        class="route-rules-tab"
        :class="{ 'is-active': activeTab === 'profiles' }"
        :aria-selected="activeTab === 'profiles'"
        @click="selectTab('profiles')"
      >
        路由模板
        <span class="badge neutral">{{ profiles.length }}</span>
      </button>
      <button
        type="button"
        role="tab"
        class="route-rules-tab"
        :class="{ 'is-active': activeTab === 'preview' }"
        :aria-selected="activeTab === 'preview'"
        @click="selectTab('preview')"
      >
        匹配预览
      </button>
    </div>

    <p v-if="loading" class="route-rules-status muted small" role="status">正在读取模板与规则…</p>
    <ErrorState v-else-if="error" title="模板与规则读取失败" :message="error" @retry="load" />

    <template v-else>
      <!-- 路由规则 Tab -->
      <div v-if="activeTab === 'rules'" class="route-rules-tab-panel" role="tabpanel" aria-label="路由规则">
        <div v-if="!profiles.length && !readOnly" class="callout info route-rules-callout">
          <div>
            <strong>先创建路由模板，再配置路由规则</strong>
            <p class="small muted">路由模板定义有序的渠道、密钥或标签组合；规则按模型 ID 匹配后引用对应模板。</p>
          </div>
          <button type="button" class="button subtle mini" @click="selectTab('profiles')">去创建模板</button>
        </div>

        <section class="route-rule-card">
          <div class="route-rule-card-head">
            <h3>已配置的路由规则</h3>
            <span class="muted small">按优先级升序依次匹配</span>
          </div>
          <p v-if="!sortedRules.length" class="route-rules-empty muted small">还没有路由规则{{ readOnly ? '。' : '，可在下方创建。' }}</p>
          <ul v-else class="route-rule-list" aria-label="路由规则列表">
            <li v-for="rule in sortedRules" :key="rule.id" class="route-rule-item" :class="{ 'is-disabled': !rule.enabled, 'is-editing': editingRuleId === rule.id }">
              <div class="route-rule-item-main">
                <div class="route-rule-item-title">
                  <span class="badge" :class="rule.enabled ? 'success' : 'neutral'">{{ rule.enabled ? '已启用' : '已停用' }}</span>
                  <strong>{{ rule.name }}</strong>
                  <span class="badge neutral">P{{ rule.priority }}</span>
                  <span v-if="rule.stop" class="badge info">命中即止</span>
                </div>
                <div class="route-rule-item-meta small muted">
                  <span>{{ ruleMatchTypeLabel(rule.matchType) }}</span>
                  <code class="route-rule-pattern">{{ rule.modelPattern }}</code>
                  <span aria-hidden="true">→</span>
                  <strong class="route-rule-target">{{ profileNameById.get(rule.profileId) || rule.profileId }}</strong>
                </div>
              </div>
              <div v-if="!readOnly" class="route-rule-item-actions">
                <template v-if="deletingRuleId === rule.id">
                  <span class="small muted">确认删除？</span>
                  <button type="button" class="button subtle mini" :disabled="ruleDeleting || ruleSaving" @click="confirmDeleteRule(rule)">确认删除</button>
                  <button type="button" class="button ghost mini" :disabled="ruleDeleting" @click="deletingRuleId = ''">取消</button>
                </template>
                <template v-else>
                  <button
                    type="button"
                    class="button ghost mini"
                    :disabled="togglingRuleId === rule.id || ruleSaving || ruleDeleting || editingRuleId === rule.id"
                    :title="editingRuleId === rule.id ? '正在编辑该规则，请使用表单中的启用选项' : undefined"
                    @click="toggleRuleEnabled(rule)"
                  >
                    {{ rule.enabled ? '停用' : '启用' }}
                  </button>
                  <button type="button" class="button ghost mini" :disabled="ruleSaving || ruleDeleting" @click="startEditRule(rule)">编辑</button>
                  <button type="button" class="button ghost mini" :disabled="ruleSaving || ruleDeleting" @click="deletingRuleId = rule.id">删除</button>
                </template>
              </div>
            </li>
          </ul>
        </section>

        <form v-if="!readOnly" class="route-rule-card route-rule-editor-card route-rule-form" @submit.prevent="submitRule">
          <div class="route-rule-card-head">
            <h3>{{ editingRuleId ? '编辑路由规则' : '新建路由规则' }}</h3>
            <button v-if="editingRuleId" type="button" class="button ghost mini" :disabled="ruleSaving" @click="resetRuleForm">取消编辑</button>
          </div>
          <div class="route-rule-form-grid">
            <label class="field">
              <span>规则名称</span>
              <input v-model="ruleName" placeholder="例如 Claude 系列优先" autocomplete="off" :disabled="ruleSaving" />
            </label>
            <label class="field">
              <span>目标路由模板</span>
              <select v-model="ruleProfileId" :disabled="!profiles.length || ruleSaving">
                <option value="">{{ profiles.length ? '选择路由模板' : '请先创建路由模板' }}</option>
                <option v-for="profile in sortedProfiles" :key="profile.id" :value="profile.id">{{ profile.name }}</option>
              </select>
            </label>
            <label class="field">
              <span>匹配方式</span>
              <select v-model="ruleMatchType" :disabled="ruleSaving">
                <option v-for="option in RULE_MATCH_TYPE_OPTIONS" :key="option.value" :value="option.value">
                  {{ option.label }}（{{ option.value }}）
                </option>
              </select>
            </label>
            <label class="field">
              <span>模型表达式</span>
              <input v-model="rulePattern" :placeholder="rulePatternPlaceholder(ruleMatchType)" autocomplete="off" spellcheck="false" :disabled="ruleSaving" />
            </label>
            <label class="field">
              <span>优先级</span>
              <input v-model.number="rulePriority" type="number" min="0" max="10000" :disabled="ruleSaving" />
              <small>数值越小越优先匹配。</small>
            </label>
            <div class="field route-rule-flags">
              <span>规则选项</span>
              <label class="route-check-label">
                <input v-model="ruleStop" type="checkbox" :disabled="ruleSaving" />
                <span>命中后停止继续匹配后续规则</span>
              </label>
              <label class="route-check-label">
                <input v-model="ruleEnabled" type="checkbox" :disabled="ruleSaving" />
                <span>创建/保存后保持启用</span>
              </label>
            </div>
          </div>
          <div class="route-rule-form-foot">
            <button type="submit" class="button primary mini" :disabled="ruleSaving || !profiles.length">
              {{ ruleSaving ? '保存中…' : editingRuleId ? '保存规则' : '创建规则' }}
            </button>
            <button v-if="editingRuleId" type="button" class="button ghost mini" :disabled="ruleSaving" @click="resetRuleForm">取消</button>
          </div>
        </form>
      </div>

      <!-- 路由模板 Tab -->
      <div v-else-if="activeTab === 'profiles'" class="route-rules-tab-panel" role="tabpanel" aria-label="路由模板">
        <section class="route-rule-card">
          <div class="route-rule-card-head">
            <h3>已配置的路由模板</h3>
            <span class="muted small">模板按选择器顺序展开渠道与密钥</span>
          </div>
          <p v-if="!sortedProfiles.length" class="route-rules-empty muted small">还没有路由模板{{ readOnly ? '。' : '，可在下方创建。' }}</p>
          <ul v-else class="route-rule-list" aria-label="路由模板列表">
            <li v-for="profile in sortedProfiles" :key="profile.id" class="route-rule-item" :class="{ 'is-editing': editingProfileId === profile.id }">
              <div class="route-rule-item-main">
                <div class="route-rule-item-title">
                  <strong>{{ profile.name }}</strong>
                  <span v-if="profileUsageCount.get(profile.id)" class="badge info">被 {{ profileUsageCount.get(profile.id) }} 条规则引用</span>
                  <span v-else class="badge neutral">未引用</span>
                </div>
                <div class="route-selector-chain">
                  <template v-for="(selector, idx) in profile.selectors" :key="idx">
                    <span class="route-selector-chip">{{ selectorLabel(selector) }}</span>
                    <span v-if="idx < profile.selectors.length - 1" class="muted small" aria-hidden="true">→</span>
                  </template>
                </div>
              </div>
              <div v-if="!readOnly" class="route-rule-item-actions">
                <template v-if="deletingProfileId === profile.id">
                  <span class="small muted">确认删除？</span>
                  <button type="button" class="button subtle mini" :disabled="profileDeleting || profileSaving" @click="confirmDeleteProfile(profile)">确认删除</button>
                  <button type="button" class="button ghost mini" :disabled="profileDeleting" @click="deletingProfileId = ''">取消</button>
                </template>
                <template v-else>
                  <button type="button" class="button ghost mini" :disabled="profileSaving || profileDeleting" @click="startEditProfile(profile)">编辑</button>
                  <button
                    type="button"
                    class="button ghost mini"
                    :disabled="Boolean(profileUsageCount.get(profile.id)) || profileSaving || profileDeleting"
                    :title="profileUsageCount.get(profile.id) ? '该模板仍被规则引用，请先修改或删除对应规则' : '删除路由模板'"
                    @click="deletingProfileId = profile.id"
                  >
                    删除
                  </button>
                </template>
              </div>
            </li>
          </ul>
        </section>

        <form v-if="!readOnly" class="route-rule-card route-rule-editor-card route-rule-form" @submit.prevent="submitProfile">
          <div class="route-rule-card-head">
            <h3>{{ editingProfileId ? '编辑路由模板' : '新建路由模板' }}</h3>
            <button v-if="editingProfileId" type="button" class="button ghost mini" :disabled="profileSaving" @click="resetProfileForm">取消编辑</button>
          </div>
          <label class="field">
            <span>模板名称</span>
            <input v-model="profileName" placeholder="例如 主力渠道组" autocomplete="off" :disabled="profileSaving" />
          </label>
          <div class="field">
            <span>凭据选择器（按展开顺序）</span>
            <div class="route-selector-editor-list">
              <div v-for="(selector, index) in profileSelectors" :key="index" class="route-selector-row">
                <span class="route-selector-index">{{ index + 1 }}</span>
                <select v-model="selector.type" aria-label="选择器类型" :disabled="profileSaving" @change="onSelectorTypeChange(selector)">
                  <option value="channel">渠道</option>
                  <option value="channel_key">渠道密钥</option>
                  <option value="channel_tag">渠道标签</option>
                </select>
                <select
                  v-if="selector.type !== 'channel_tag'"
                  v-model="selector.channelId"
                  aria-label="选择渠道"
                  :disabled="profileSaving"
                  @change="onSelectorChannelChange(selector)"
                >
                  <option value="">选择渠道</option>
                  <option v-for="channel in channelOptions" :key="channel.id" :value="channel.id">{{ channel.name }}</option>
                </select>
                <select v-if="selector.type === 'channel_key'" v-model="selector.keyId" aria-label="选择密钥" :disabled="!selector.channelId || profileSaving">
                  <option value="">选择密钥</option>
                  <option v-for="key in keysForChannel(selector.channelId)" :key="key.id" :value="key.id">{{ key.name }}</option>
                </select>
                <input
                  v-if="selector.type === 'channel_tag'"
                  v-model="selector.tag"
                  list="route-channel-tag-suggestions"
                  aria-label="渠道标签"
                  placeholder="输入或选择渠道标签"
                  autocomplete="off"
                  :disabled="profileSaving"
                />
                <div class="route-selector-row-actions">
                  <button type="button" class="icon-button" title="上移" aria-label="上移选择器" :disabled="index === 0 || profileSaving" @click="moveSelector(index, -1)">
                    <Icon name="up" :size="15" />
                  </button>
                  <button type="button" class="icon-button" title="下移" aria-label="下移选择器" :disabled="index === profileSelectors.length - 1 || profileSaving" @click="moveSelector(index, 1)">
                    <Icon name="down" :size="15" />
                  </button>
                  <button type="button" class="button ghost mini" :disabled="profileSaving" @click="removeSelector(index)">移除</button>
                </div>
              </div>
            </div>
            <datalist id="route-channel-tag-suggestions">
              <option v-for="tag in channelTags" :key="tag" :value="tag" />
            </datalist>
            <small v-if="channelTags.length">当前已有渠道标签：{{ channelTags.join('、') }}</small>
          </div>
          <div class="route-rule-form-foot">
            <button type="button" class="button ghost mini" :disabled="profileSaving" @click="addSelector">
              <Icon name="plus" :size="13" />添加选择器
            </button>
            <button type="submit" class="button primary mini" :disabled="profileSaving">
              {{ profileSaving ? '保存中…' : editingProfileId ? '保存模板' : '创建模板' }}
            </button>
          </div>
        </form>
      </div>

      <!-- 匹配预览 Tab -->
      <div v-else class="route-rules-tab-panel" role="tabpanel" aria-label="匹配预览">
        <form class="route-rule-card" @submit.prevent="runPreview">
          <div class="route-rule-card-head">
            <h3>测试对外模型规则匹配</h3>
            <span class="muted small">仅预览当前启用规则展开的凭据，不包含全局自动路由回退</span>
          </div>
          <div class="route-preview-bar">
            <input
              v-model="previewModelId"
              list="route-preview-model-options"
              aria-label="测试对外模型 ID"
              placeholder="输入对外模型 ID，例如 claude-sonnet-4-5"
              autocomplete="off"
              spellcheck="false"
            />
            <datalist id="route-preview-model-options">
              <option v-for="id in modelIds" :key="id" :value="id" />
            </datalist>
            <button type="submit" class="button primary mini" :disabled="previewLoading || !previewModelId.trim()">
              {{ previewLoading ? '模拟中…' : '预览匹配结果' }}
            </button>
          </div>
          <p v-if="previewError" class="text-danger small" role="alert">{{ previewError }}</p>
        </form>

        <template v-if="previewResult">
          <section class="route-rule-card">
            <div class="route-rule-card-head">
              <h3>命中规则（{{ previewResult.matchedRules.length }} 条）</h3>
              <span class="muted small">目标模型：{{ previewResult.modelId }}</span>
            </div>
            <p v-if="!previewResult.matchedRules.length" class="route-rules-empty muted small">
              未命中任何启用中的路由规则（预览仅展示规则结果，不包含全局自动路由回退）。
            </p>
            <ol v-else class="route-preview-rule-list">
              <li v-for="rule in previewResult.matchedRules" :key="rule.id" class="route-preview-rule">
                <strong>{{ rule.name }}</strong>
                <span class="badge neutral">P{{ rule.priority }}</span>
                <span class="small muted">{{ ruleMatchTypeLabel(rule.matchType) }}</span>
                <code class="route-rule-pattern">{{ rule.modelPattern }}</code>
                <span class="muted small" aria-hidden="true">→</span>
                <span class="small">{{ profileNameById.get(rule.profileId) || rule.profileId }}</span>
                <span v-if="rule.stop" class="badge info">命中即止</span>
              </li>
            </ol>
          </section>

          <section class="route-rule-card">
            <div class="route-rule-card-head">
              <h3>展开凭据顺序（{{ previewResult.entries.length }} 条）</h3>
              <span class="muted small">已按身份去重</span>
            </div>
            <p v-if="!previewResult.entries.length" class="route-rules-empty muted small">
              没有展开出任何有效凭据。请检查规则模板中的渠道/标签是否支持该模型。
            </p>
            <ol v-else class="route-preview-entry-list">
              <li v-for="(entry, index) in previewResult.entries" :key="`${entry.channelId}:${entry.credentialId}`" class="route-preview-entry">
                <span class="route-selector-index">{{ index + 1 }}</span>
                <div class="route-preview-entry-copy">
                  <div class="route-rule-item-title">
                    <strong>{{ entry.credentialName || entry.credentialId }}</strong>
                    <span class="muted small">{{ entry.channelName || entry.channelId }}</span>
                    <span v-if="credentialOriginLabel(entry.origin)" class="badge info">{{ credentialOriginLabel(entry.origin) }}</span>
                    <span class="badge" :class="entry.selectable ? 'success' : 'warning'">{{ entry.selectable ? '可用' : '不可用' }}</span>
                  </div>
                  <div class="small muted">
                    上游模型：{{ entry.upstreamModels.join('、') || '无授权模型' }} · 协议：{{ formatProtocols(entry.protocols) }}
                  </div>
                </div>
              </li>
            </ol>
          </section>
        </template>
      </div>
    </template>
  </div>
</template>

<style scoped>
.route-rules-panel { display: grid; gap: 14px; min-width: 0; }
.route-rules-readonly { margin: 0; font-size: 12.5px; line-height: 1.55; }
.route-rules-tabs { display: flex; flex-wrap: wrap; gap: 6px; padding: 4px; border: 1px solid var(--glass-line); border-radius: 11px; background: var(--glass-field); }
.route-rules-tab { flex: 1 1 120px; display: inline-flex; align-items: center; justify-content: center; gap: 6px; min-height: 34px; padding: 5px 12px; border: 0; border-radius: 8px; background: transparent; color: var(--muted); font: inherit; font-size: 12.5px; font-weight: 600; cursor: pointer; transition: background .15s ease, color .15s ease; }
.route-rules-tab .badge { margin: 0; font-size: 10.5px; padding: 2px 7px; }
.route-rules-tab.is-active { background: var(--panel); color: var(--ink); box-shadow: 0 1px 4px rgba(0, 0, 0, .08); }
.route-rules-tab-panel { display: grid; gap: 14px; min-width: 0; }
.route-rules-status, .route-rules-empty { margin: 0; }
.route-rules-callout { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px 14px; }
.route-rules-callout p { margin: 3px 0 0; }
.route-rule-card { display: grid; gap: 12px; padding: 14px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--glass-field); min-width: 0; }
.route-rule-editor-card { background: var(--glass-bg-soft); }
.route-rule-card-head { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 6px 12px; }
.route-rule-card-head h3 { margin: 0; font-size: 13.5px; font-weight: 650; }
.route-rule-list, .route-preview-rule-list, .route-preview-entry-list { display: grid; gap: 8px; margin: 0; padding: 0; list-style: none; }
.route-rule-item { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px 12px; padding: 10px 12px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--panel); }
.route-rule-item.is-disabled { opacity: .72; }
.route-rule-item.is-editing { border-color: var(--brand); box-shadow: 0 0 0 2px color-mix(in srgb, var(--brand) 16%, transparent); }
.route-rule-item-main { display: grid; gap: 5px; min-width: 0; flex: 1 1 260px; }
.route-rule-item-title { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; min-width: 0; }
.route-rule-item-title strong { font-size: 13px; overflow-wrap: anywhere; }
.route-rule-item-title .badge { margin: 0; font-size: 10px; }
.route-rule-item-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.route-rule-pattern { padding: 1px 6px; border: 1px solid var(--glass-line); border-radius: 6px; background: var(--glass-field); color: var(--ink); font-size: 11.5px; }
.route-rule-target { color: var(--ink); font-weight: 600; }
.route-rule-item-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; flex: 0 0 auto; }
.route-selector-chain { display: flex; flex-wrap: wrap; align-items: center; gap: 5px; }
.route-selector-chip { display: inline-flex; align-items: center; padding: 2px 8px; border: 1px solid var(--glass-line); border-radius: 999px; background: var(--glass-field); color: var(--ink-soft); font-size: 11.5px; }
.route-rule-form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.route-rule-flags { gap: 8px; }
.route-check-label { display: inline-flex; align-items: center; gap: 7px; font-size: 12.5px; color: var(--ink); cursor: pointer; user-select: none; }
.route-check-label input { width: auto; min-height: 0; margin: 0; accent-color: var(--brand); }
.route-rule-form-foot { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding-top: 2px; }
.route-selector-editor-list { display: grid; gap: 8px; }
.route-selector-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; padding: 8px 10px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--panel); }
.route-selector-row select, .route-selector-row input { flex: 1 1 140px; min-width: 110px; min-height: 32px; padding: 4px 9px; border: 1px solid var(--glass-line); border-radius: 8px; background-color: var(--glass-field); color: var(--ink); font: inherit; }
.route-selector-row select { padding-right: 28px; }
.route-selector-row select:first-of-type { flex: 0 0 116px; min-width: 116px; }
.route-selector-index { display: inline-grid; place-items: center; width: 22px; height: 22px; flex: 0 0 22px; border: 1px solid var(--glass-line); border-radius: 999px; color: var(--muted); font-size: 11px; font-variant-numeric: tabular-nums; }
.route-selector-row-actions { display: inline-flex; align-items: center; gap: 3px; margin-left: auto; }
.route-selector-row-actions .icon-button { width: 26px; height: 26px; }
.route-preview-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.route-preview-bar input { flex: 1 1 240px; min-width: 0; min-height: 34px; padding: 5px 10px; border: 1px solid var(--glass-line); border-radius: 9px; background: var(--panel); color: var(--ink); font: inherit; }
.route-preview-rule { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; padding: 8px 10px; border: 1px solid var(--glass-line); border-radius: 9px; background: var(--panel); }
.route-preview-entry { display: flex; align-items: flex-start; gap: 9px; padding: 9px 11px; border: 1px solid var(--glass-line); border-radius: 9px; background: var(--panel); }
.route-preview-entry-copy { display: grid; gap: 4px; min-width: 0; flex: 1; }
@media (max-width: 700px) {
  .route-rule-form-grid { grid-template-columns: 1fr; }
}
</style>
