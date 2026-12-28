<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { api } from '../api'
import type { UpstreamHeaderProfile, UpstreamRequestOverrides } from '../types/api'
import { errorMessage } from '../utils/errorMessage'
import {
  buildRequestOverrides,
  createRequestOverrideDrafts,
  normalizeRequestOverrides,
  requestOverrideDraftSnapshot,
  REQUEST_OVERRIDE_SCOPES,
  resolveEffectiveRequestOverrides,
  resolveInheritedGlobalPreview,
  resolveInheritedUserAgent,
} from '../utils/requestOverrides'
import type { RequestOverrideDrafts } from '../utils/requestOverrides'

const props = withDefaults(defineProps<{
  value?: Partial<UpstreamRequestOverrides>
  global?: boolean
  disabled?: boolean
  profiles?: UpstreamHeaderProfile[] | null
  globalOverrides?: Partial<UpstreamRequestOverrides> | null
}>(), {
  value: () => ({}),
  global: false,
  disabled: false,
  profiles: null,
  globalOverrides: null,
})
const emit = defineEmits<{
  (event: 'changed'): void
}>()
const scope = ref('common')
const inheritGlobal = ref(true)
const drafts = reactive<RequestOverrideDrafts>(createRequestOverrideDrafts(props.value))
const availableProfiles = ref<UpstreamHeaderProfile[]>(props.profiles || [])
const loadedGlobalOverrides = ref<UpstreamRequestOverrides | null>(
  props.globalOverrides ? normalizeRequestOverrides(props.globalOverrides) : null,
)
const profileError = ref('')

// 父组件在保存前会把 getValue() 回写到 value，即使内容没有变化也是新对象。
// 这次同步不是用户修改，不能触发 changed，否则父级会误判输入变化并清空密钥模型授权。
let syncingValue = false
watch(() => props.value, (value) => {
  syncingValue = true
  Object.assign(drafts, createRequestOverrideDrafts(value))
  inheritGlobal.value = value.inheritGlobal !== false
  void nextTick(() => { syncingValue = false })
}, { immediate: true })
watch(() => props.profiles, (profiles) => {
  if (profiles) availableProfiles.value = profiles
}, { deep: true })
watch(() => props.globalOverrides, (overrides) => {
  if (overrides) loadedGlobalOverrides.value = normalizeRequestOverrides(overrides)
}, { deep: true })
watch([drafts, inheritGlobal], () => {
  if (!syncingValue) emit('changed')
}, { deep: true })

if (props.profiles === null) {
  api.getUpstreamRequestSettings().then((settings) => {
    availableProfiles.value = settings.profiles
    if (props.globalOverrides === null) {
      loadedGlobalOverrides.value = normalizeRequestOverrides(settings.overrides)
    }
  }).catch((cause) => { profileError.value = errorMessage(cause) })
}

const current = computed(() => drafts[scope.value])
const effectiveGlobalOverrides = computed(() => props.global ? null : loadedGlobalOverrides.value)
const scopeHints: Record<string, string> = {
  common: '应用于全部出站协议、连通性测试和协议探测。通用请求头也用于模型发现；模型发现不应用 body 或 extraBody。',
  chat_completions: '仅作用于实际发往上游的 Chat Completions 请求；覆盖同层通用配置。',
  responses: '仅作用于实际发往上游的 Responses 请求；可单独设置 reasoning、store 等参数。',
  messages: '仅作用于实际发往上游的 Anthropic Messages 请求；可单独设置 anthropic-* 请求头。',
  gemini: '仅作用于实际发往上游的 Gemini 请求；可单独设置 generationConfig 等参数。',
}
const scopeHint = computed(() => scopeHints[scope.value] || '')
const scopeSummaries = computed(() => REQUEST_OVERRIDE_SCOPES.map(({ id, label, errorLabel }) => {
  const layer = drafts[id]
  const fields = []
  if (layer.headerProfile) {
    fields.push(layer.headerProfile === 'none' ? '无预设' : layer.headerProfile === 'auto' ? '自动预设' : layer.headerProfile)
  }
  if (layer.omitUserAgent) fields.push('清空 UA')
  else if (layer.userAgent?.trim()) fields.push('UA')
  if (layer.headersText?.trim() && layer.headersText.trim() !== '{}') fields.push('请求头')
  if (layer.bodyText?.trim() && layer.bodyText.trim() !== '{}') fields.push('请求体')
  if (layer.extraBodyText?.trim() && layer.extraBodyText.trim() !== '{}') fields.push('请求体补充')
  const inherited = (!props.global && inheritGlobal.value)
    ? resolveInheritedGlobalPreview(id, effectiveGlobalOverrides.value).fieldLabels
    : []
  let summary = fields.length ? fields.join(' · ') : '继承 / 未配置'
  if (fields.length > 0 && inherited.length > 0) summary = `${fields.join(' · ')} · 含全局`
  else if (fields.length === 0 && inherited.length > 0) summary = `继承全局：${inherited.join(' · ')}`
  else if (fields.length === 0 && !props.global && !inheritGlobal.value) summary = '未配置'
  return {
    id,
    label: errorLabel || label,
    summary,
    configured: fields.length > 0,
    inherited: fields.length === 0 && inherited.length > 0,
  }
}))
const inheritedPreview = computed(() => (!props.global && inheritGlobal.value)
  ? resolveInheritedGlobalPreview(scope.value, effectiveGlobalOverrides.value)
  : resolveInheritedGlobalPreview(scope.value, null))
const hasInheritedRules = computed(() => inheritedPreview.value.fieldLabels.length > 0)
const inheritedHeadersJson = computed(() => JSON.stringify(inheritedPreview.value.headers, null, 2))
const inheritedBodyJson = computed(() => JSON.stringify(inheritedPreview.value.body, null, 2))
const inheritedExtraBodyJson = computed(() => JSON.stringify(inheritedPreview.value.extraBody, null, 2))
const hasInheritedHeaders = computed(() => Object.keys(inheritedPreview.value.headers).length > 0)
const hasInheritedBody = computed(() => Object.keys(inheritedPreview.value.body).length > 0)
const hasInheritedExtraBody = computed(() => Object.keys(inheritedPreview.value.extraBody).length > 0)
const effectivePreview = computed(() => resolveEffectiveRequestOverrides(
  scope.value,
  drafts,
  effectiveGlobalOverrides.value,
  !props.global && inheritGlobal.value,
  availableProfiles.value,
))
const effectiveHeadersJson = computed(() => JSON.stringify(effectivePreview.value.headers, null, 2))
const effectiveBodyJson = computed(() => JSON.stringify(effectivePreview.value.body, null, 2))
const effectiveExtraBodyJson = computed(() => JSON.stringify(effectivePreview.value.extraBody, null, 2))
const hasEffectivePreview = computed(() => !props.global && (
  hasInheritedRules.value ||
  Object.keys(effectivePreview.value.headers).length > 0 ||
  Object.keys(effectivePreview.value.body).length > 0 ||
  Object.keys(effectivePreview.value.extraBody).length > 0
))
const previewProfile = computed(() => {
  const id = effectivePreview.value.resolvedProfileId
  return id ? availableProfiles.value.find((profile) => profile.id === id) : null
})
const inheritedUa = computed(() => resolveInheritedUserAgent(
  scope.value,
  drafts,
  effectiveGlobalOverrides.value,
  !props.global && inheritGlobal.value,
))
function formatProfileLabel(profile: string): string {
  if (profile === 'auto') return '按协议自动（Claude / Codex / Google SDK）'
  if (profile === 'none') return '不使用预设'
  return availableProfiles.value.find((item) => item.id === profile)?.name || profile
}
const uaPlaceholder = computed(() => {
  if (inheritedUa.value === '') return '已由全局或通用配置清空 UA'
  if (inheritedUa.value) return inheritedUa.value
  return previewProfile.value?.headers?.['User-Agent'] || '留空使用全局配置或协议预设'
})
const previewHeaders = computed(() => JSON.stringify(previewProfile.value?.headers || {}, null, 2))

function getValue(): UpstreamRequestOverrides {
  return buildRequestOverrides(drafts, props.global || inheritGlobal.value)
}

function getSnapshot(): string {
  return requestOverrideDraftSnapshot(drafts, props.global || inheritGlobal.value)
}

defineExpose({ getValue, getSnapshot })
</script>

<template>
  <div class="request-overrides-editor">
    <label v-if="!global" class="check-row">
      <input v-model="inheritGlobal" type="checkbox" :disabled="disabled" />
      <span>继承全局请求配置</span>
    </label>
    <label class="field">
      <span>配置范围</span>
      <select v-model="scope" :disabled="disabled">
        <option v-for="item in REQUEST_OVERRIDE_SCOPES" :key="item.id" :value="item.id">{{ item.label }}</option>
      </select>
      <small>{{ scopeHint }}</small>
    </label>
    <div class="request-scope-summary" aria-label="各配置范围状态">
      <button
        v-for="item in scopeSummaries"
        :key="item.id"
        type="button"
        class="request-scope-chip"
        :class="{ active: scope === item.id, configured: item.configured, inherited: item.inherited }"
        :disabled="disabled"
        @click="scope = item.id"
      >
        <span>{{ item.label }}</span>
        <small>{{ item.summary }}</small>
      </button>
    </div>
    <div v-if="!global && inheritGlobal && hasInheritedRules" class="request-inherited-panel">
      <div class="request-inherited-head">
        <strong>已继承的全局配置（只读）</strong>
        <span class="badge neutral">{{ inheritedPreview.sources.join(' → ') }}</span>
      </div>
      <small class="muted">不会填入下方渠道输入框，也不会随当前渠道保存；实际发往上游时与渠道配置按优先级合并。</small>
      <div class="request-inherited-grid">
        <div v-if="inheritedPreview.headerProfile" class="request-inherited-item">
          <span class="request-inherited-label">预设</span>
          <span>{{ formatProfileLabel(inheritedPreview.headerProfile) }}</span>
        </div>
        <div v-if="inheritedPreview.userAgent !== null" class="request-inherited-item">
          <span class="request-inherited-label">UA</span>
          <code>{{ inheritedPreview.userAgent === '' ? '（清空 User-Agent）' : inheritedPreview.userAgent }}</code>
        </div>
        <div v-if="hasInheritedHeaders" class="request-inherited-item">
          <span class="request-inherited-label">请求头</span>
          <pre class="request-overrides-preview">{{ inheritedHeadersJson }}</pre>
        </div>
        <div v-if="hasInheritedBody" class="request-inherited-item">
          <span class="request-inherited-label">请求体（body）</span>
          <pre class="request-overrides-preview">{{ inheritedBodyJson }}</pre>
        </div>
        <div v-if="hasInheritedExtraBody" class="request-inherited-item">
          <span class="request-inherited-label">请求体补充（extraBody）</span>
          <pre class="request-overrides-preview">{{ inheritedExtraBodyJson }}</pre>
        </div>
      </div>
    </div>
    <p v-else-if="!global && !inheritGlobal" class="request-inherited-note">
      已关闭继承全局配置：当前渠道仅使用自身规则和协议默认预设。
    </p>
    <p v-else-if="!global && effectiveGlobalOverrides" class="request-inherited-note">
      已开启继承全局配置；全局在当前范围暂未设置规则。
    </p>
    <label class="field">
      <span>请求头预设</span>
      <select v-model="current.headerProfile" :disabled="disabled">
        <option v-if="global && scope === 'common' && !current.headerProfile" value="" disabled>请选择预设</option>
        <option v-if="!(global && scope === 'common')" value="">{{ global ? '跟随通用配置 / 下级配置' : '跟随全局 / 通用配置' }}</option>
        <option value="auto">按协议自动：Claude / Codex / Google SDK</option>
        <option value="none">不使用预设</option>
        <option v-for="profile in availableProfiles" :key="profile.id" :value="profile.id">{{ profile.name }}</option>
      </select>
      <small>“继承”表示不覆盖较低层；显式自动会按实际出站协议选择 Claude、Codex 或 Google SDK。</small>
      <small v-if="profileError" class="text-danger">全局配置与预设信息加载失败：{{ profileError }}。可关闭后重新打开。</small>
    </label>
    <label class="field">
      <span>自定义 User-Agent（UA）</span>
      <input v-model="current.userAgent" :placeholder="uaPlaceholder" :disabled="disabled || current.omitUserAgent" maxlength="8192" autocomplete="off" />
      <small>留空继承默认值。渠道配置优先于全局配置。</small>
    </label>
    <label class="check-row">
      <input v-model="current.omitUserAgent" type="checkbox" :disabled="disabled" />
      <span>清空 User-Agent</span>
    </label>
    <details class="request-overrides-details">
      <summary>更多请求头、请求体覆盖与补充</summary>
      <div class="request-overrides-fields">
        <label class="field">
          <span>请求头（JSON 对象）</span>
          <textarea v-model="current.headersText" rows="5" :disabled="disabled" spellcheck="false"></textarea>
          <small>值为字符串时设置请求头，为 null 时删除；名称不区分大小写。值支持 ${sessionId}、${threadId}、${subagentId}。上游鉴权仍使用渠道密钥。</small>
        </label>
        <div v-if="!global && inheritGlobal && hasInheritedHeaders" class="request-inherited-inline">
          <span class="request-inherited-label">已继承全局请求头（只读，{{ inheritedPreview.sources.join(' → ') }}）</span>
          <pre class="request-overrides-preview">{{ inheritedHeadersJson }}</pre>
        </div>
        <label class="field">
          <span>请求体（JSON 合并补丁）</span>
          <textarea v-model="current.bodyText" rows="6" :disabled="disabled" spellcheck="false"></textarea>
          <small>嵌套对象逐层合并，数组整体替换，null 删除字段。model 和 stream 由网关管理。</small>
        </label>
        <div v-if="!global && inheritGlobal && hasInheritedBody" class="request-inherited-inline">
          <span class="request-inherited-label">已继承全局请求体（只读，{{ inheritedPreview.sources.join(' → ') }}）</span>
          <pre class="request-overrides-preview">{{ inheritedBodyJson }}</pre>
        </div>
        <label class="field">
          <span>请求体补充（extraBody）</span>
          <textarea v-model="current.extraBodyText" rows="6" :disabled="disabled" spellcheck="false"></textarea>
          <small>普通顶层键仅补不存在的字段，已有空串或 null 也保留；!字段名强制替换整个顶层值，null 是显式值，不删除。</small>
          <small>全局通用 → 全局协议 → 渠道通用 → 渠道协议，按去除 ! 和首尾空格后的字段名合并，高层规则优先；所有 body 补丁完成后再应用 extraBody。</small>
          <small>对象、数组内的字符串值递归支持 ${sessionId}、${threadId}、${subagentId}；变量不会在管理面展开，无配置不补充字段。</small>
          <small>prompt_cache_key 是 body 字段，不是请求头。建议在 Responses 范围的 extraBody 配置 {"prompt_cache_key":"${sessionId}"}；显式请求体自带该字段时，网关也会用它做缓存亲和选路。</small>
          <small>字段名不能为空或规范化后重复；不能设置 model、stream、messages、input、contents、system、systemInstruction、system_instruction、instructions、tools。最多嵌套 32 层，整体请求覆盖配置最多 64KB。</small>
        </label>
        <div v-if="!global && inheritGlobal && hasInheritedExtraBody" class="request-inherited-inline">
          <span class="request-inherited-label">已继承全局 extraBody（只读，{{ inheritedPreview.sources.join(' → ') }}）</span>
          <pre class="request-overrides-preview">{{ inheritedExtraBodyJson }}</pre>
        </div>
      </div>
    </details>
    <details v-if="hasEffectivePreview" class="request-overrides-details">
      <summary>当前范围最终合并预览（只读）</summary>
      <div class="request-inherited-grid request-merged-preview">
        <small v-if="effectivePreview.invalidFields.length" class="text-danger">
          渠道中有未完成的 JSON 字段，预览暂跳过：{{ effectivePreview.invalidFields.join('、') }}。
        </small>
        <div class="request-inherited-item">
          <span class="request-inherited-label">生效预设</span>
          <span>{{ formatProfileLabel(effectivePreview.headerProfile) }}</span>
        </div>
        <div v-if="Object.keys(effectivePreview.headers).length" class="request-inherited-item">
          <span class="request-inherited-label">合并后请求头</span>
          <pre class="request-overrides-preview">{{ effectiveHeadersJson }}</pre>
        </div>
        <div v-if="Object.keys(effectivePreview.body).length" class="request-inherited-item">
          <span class="request-inherited-label">合并后请求体补丁（body）</span>
          <pre class="request-overrides-preview">{{ effectiveBodyJson }}</pre>
        </div>
        <div v-if="Object.keys(effectivePreview.extraBody).length" class="request-inherited-item">
          <span class="request-inherited-label">合并后请求体补充（extraBody）</span>
          <pre class="request-overrides-preview">{{ effectiveExtraBodyJson }}</pre>
        </div>
        <small class="muted">按“全局通用 → 全局协议（开启继承时）→ 渠道通用 → 渠道协议”合并；若渠道开启了「请求透传」，这些配置会被跳过。</small>
      </div>
    </details>
    <details v-if="previewProfile" class="request-overrides-details">
      <summary>{{ previewProfile.name }} 预设请求头</summary>
      <pre class="request-overrides-preview">{{ previewHeaders }}</pre>
      <small>此处展示当前缓存版本；完整版本历史、手动刷新和固定版本可在全局配置的「动态预设目录」中管理。</small>
    </details>
  </div>
</template>
