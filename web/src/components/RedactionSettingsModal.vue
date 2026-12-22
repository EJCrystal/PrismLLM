<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import type {
  RedactionAction,
  RedactionPreview,
  RedactionSettings,
  UpdateRedactionSettingsRequest,
} from '../types/api'
import {
  DEFAULT_PREVIEW_TEXT,
  isPlaceholderEntry,
  normalizeRedactionKind,
  parseUniqueLines,
  REDACTION_LIMITS,
  type RedactionRuleDraft,
  validateRedactionDraft,
} from '../utils/redactionHelpers'
import Icon from './Icon.vue'
import Modal from './Modal.vue'

const props = defineProps<{ settings: RedactionSettings }>()
const emit = defineEmits<{
  (event: 'close'): void
  (event: 'saved'): void
}>()

let ruleUidCounter = 0
function createRuleDraft(kind = 'CUSTOM', prefix = '', regex = ''): RedactionRuleDraft {
  ruleUidCounter += 1
  const matchMode: 'prefix' | 'regex' = regex.trim() && !prefix.trim() ? 'regex' : 'prefix'
  return { uid: `rule-${ruleUidCounter}`, kind, prefix, regex, matchMode }
}

const enabled = ref(props.settings.enabled)
const secretsEnabled = ref(props.settings.secretsEnabled)
const personalEnabled = ref(props.settings.personalEnabled)
const action = ref<RedactionAction>(props.settings.action)
const actionOverrides = reactive<Record<string, RedactionAction | ''>>({})
for (const [kind, value] of Object.entries(props.settings.actions || {})) {
  actionOverrides[kind.toUpperCase()] = value
}
const categories = reactive<Record<string, boolean>>({ ...props.settings.categories })
const customWordsText = ref(props.settings.customWords.join('\n'))
const customWordsCaseInsensitive = ref(props.settings.customWordsCaseInsensitive)
const customWordsWhole = ref(props.settings.customWordsWhole)
const allowlistText = ref(props.settings.allowlist.join('\n'))
const rules = ref<RedactionRuleDraft[]>(
  props.settings.rules.map((rule) => createRuleDraft(rule.kind, rule.prefix, rule.regex)),
)
const showPerKindActions = ref(Object.keys(props.settings.actions || {}).length > 0)
const showDraftPreview = ref(false)
const draftPreviewText = ref(DEFAULT_PREVIEW_TEXT)
const draftPreviewResult = ref<RedactionPreview | null>(null)
const draftPreviewSnapshot = ref('')
const draftPreviewError = ref('')
const draftPreviewing = ref(false)
const saving = ref(false)
const saveError = ref('')

const actionLabels: Record<RedactionAction, string> = {
  mask: '脱敏',
  warn: '仅提醒',
  block: '拦截',
}

const customWordsList = computed(() =>
  parseUniqueLines(customWordsText.value, customWordsCaseInsensitive.value),
)
const allowlistList = computed(() => parseUniqueLines(allowlistText.value, true))
const activeRuleCount = computed(() =>
  rules.value.filter((rule) =>
    (rule.matchMode === 'prefix' ? rule.prefix.trim() : rule.regex.trim()).length > 0,
  ).length,
)

const validation = computed(() =>
  validateRedactionDraft({
    customWords: customWordsList.value,
    allowlist: allowlistList.value,
    rules: rules.value,
  }),
)
const hasValidationErrors = computed(
  () => validation.value.formErrors.length > 0 || Object.keys(validation.value.ruleErrors).length > 0,
)

const groupedKinds = computed(() => {
  const builtin = props.settings.kinds || []
  const seen = new Set(builtin.map((k) => k.id))
  const customKinds = rules.value
    .map((rule) => normalizeRedactionKind(rule.kind))
    .filter((id) => {
      if (seen.has(id)) return false
      seen.add(id)
      return true
    })
    .map((id) => ({ id, label: id, group: 'custom' }))

  const all = [...builtin, ...customKinds]
  return [
    { id: 'secret', label: '机密信息', items: all.filter((k) => k.group === 'secret') },
    { id: 'personal', label: '个人信息', items: all.filter((k) => k.group === 'personal') },
    { id: 'custom', label: '自定义', items: all.filter((k) => k.group === 'custom') },
  ].filter((group) => group.items.length > 0)
})

const overrideCount = computed(
  () => Object.values(actionOverrides).filter((val): val is RedactionAction => val === 'mask' || val === 'warn' || val === 'block').length,
)

function buildPayload(): UpdateRedactionSettingsRequest {
  const validKinds = new Set([
    ...(props.settings.kinds || []).map((k) => k.id.toUpperCase()),
    'TERM',
    ...rules.value
      .filter((r) => (r.matchMode === 'prefix' ? r.prefix.trim() : r.regex.trim()).length > 0)
      .map((r) => normalizeRedactionKind(r.kind)),
  ])
  const actions: Record<string, RedactionAction> = {}
  for (const [kind, value] of Object.entries(actionOverrides)) {
    const upper = kind.toUpperCase()
    if ((value === 'mask' || value === 'warn' || value === 'block') && validKinds.has(upper)) {
      actions[upper] = value
    }
  }
  return {
    enabled: enabled.value,
    secretsEnabled: secretsEnabled.value,
    personalEnabled: personalEnabled.value,
    categories: { ...categories },
    action: action.value,
    actions,
    customWords: customWordsList.value,
    customWordsCaseInsensitive: customWordsCaseInsensitive.value,
    customWordsWhole: customWordsWhole.value,
    allowlist: allowlistList.value,
    rules: rules.value
      .map((rule) => ({
        kind: normalizeRedactionKind(rule.kind),
        prefix: rule.matchMode === 'prefix' ? rule.prefix.trim() : '',
        regex: rule.matchMode === 'regex' ? rule.regex.trim() : '',
      }))
      .filter((rule) => rule.prefix || rule.regex),
  }
}

const initialSnapshot = JSON.stringify({
  enabled: props.settings.enabled,
  secretsEnabled: props.settings.secretsEnabled,
  personalEnabled: props.settings.personalEnabled,
  categories: props.settings.categories,
  action: props.settings.action,
  actions: props.settings.actions,
  customWords: props.settings.customWords,
  customWordsCaseInsensitive: props.settings.customWordsCaseInsensitive,
  customWordsWhole: props.settings.customWordsWhole,
  allowlist: props.settings.allowlist,
  rules: props.settings.rules.map((r) => ({
    kind: normalizeRedactionKind(r.kind),
    prefix: r.prefix.trim(),
    regex: r.regex.trim(),
  })),
})

const isDirty = computed(() => JSON.stringify(buildPayload()) !== initialSnapshot)
const currentDraftPreviewSnapshot = computed(() =>
  JSON.stringify({ settings: buildPayload(), text: draftPreviewText.value }),
)
const draftPreviewStale = computed(
  () => Boolean(draftPreviewResult.value && draftPreviewSnapshot.value !== currentDraftPreviewSnapshot.value),
)

function requestClose(): void {
  if (saving.value) return
  if (isDirty.value && !window.confirm('脱敏设置尚未保存，关闭将丢弃修改。')) return
  emit('close')
}

function categoryChecked(id: string, defaultOn: boolean): boolean {
  return categories[id] ?? defaultOn
}

function toggleCategory(id: string, defaultOn: boolean): void {
  categories[id] = !categoryChecked(id, defaultOn)
}

function kindOverride(kind: string): RedactionAction | '' {
  return actionOverrides[kind.toUpperCase()] ?? ''
}

function setKindOverride(kind: string, value: string): void {
  const key = kind.toUpperCase()
  if (value === 'mask' || value === 'warn' || value === 'block') {
    actionOverrides[key] = value
  } else {
    delete actionOverrides[key]
  }
}

function clearAllOverrides(): void {
  for (const key of Object.keys(actionOverrides)) delete actionOverrides[key]
}

function addRule(): void {
  if (rules.value.length >= REDACTION_LIMITS.maxRules) return
  rules.value.push(createRuleDraft())
}

function removeRule(uid: string): void {
  const index = rules.value.findIndex((rule) => rule.uid === uid)
  if (index >= 0) rules.value.splice(index, 1)
}

function setRuleMode(rule: RedactionRuleDraft, mode: 'prefix' | 'regex'): void {
  rule.matchMode = mode
  if (mode === 'prefix') rule.regex = ''
  else rule.prefix = ''
}

function allowlistEntryType(entry: string): 'placeholder' | 'wildcard' | 'exact' {
  if (isPlaceholderEntry(entry)) return 'placeholder'
  if (entry.includes('*')) return 'wildcard'
  return 'exact'
}

function allowlistTypeLabel(entry: string): string {
  const type = allowlistEntryType(entry)
  if (type === 'placeholder') return '占位符'
  if (type === 'wildcard') return '通配符'
  return '精确值'
}

function removeAllowlistEntry(target: string): void {
  const normalized = target.trim().toLowerCase()
  const next = allowlistList.value.filter((item) => item.trim().toLowerCase() !== normalized)
  allowlistText.value = next.join('\n')
}

async function runDraftPreview(): Promise<void> {
  if (draftPreviewing.value || !draftPreviewText.value.trim()) {
    draftPreviewResult.value = null
    draftPreviewSnapshot.value = ''
    return
  }
  const snapshot = currentDraftPreviewSnapshot.value
  draftPreviewing.value = true
  draftPreviewError.value = ''
  try {
    const result = await api.previewRedaction({
      text: draftPreviewText.value,
      mode: 'text',
      settings: buildPayload(),
    })
    draftPreviewResult.value = result
    draftPreviewSnapshot.value = snapshot
  } catch (cause) {
    draftPreviewResult.value = null
    draftPreviewSnapshot.value = ''
    draftPreviewError.value = cause instanceof Error ? cause.message : String(cause)
  } finally {
    draftPreviewing.value = false
  }
}

async function save(): Promise<void> {
  if (saving.value) return
  saveError.value = ''
  if (hasValidationErrors.value) {
    saveError.value = validation.value.formErrors[0] || Object.values(validation.value.ruleErrors)[0] || '请先修正标红的配置项。'
    return
  }
  saving.value = true
  try {
    const saved = await api.updateRedactionSettings(buildPayload())
    notify(saved.enabled ? '脱敏设置已保存并生效' : '脱敏已关闭，设置已保存')
    emit('saved')
    emit('close')
  } catch (cause) {
    const message = cause instanceof Error ? cause.message : String(cause)
    saveError.value = message
    notify(message, 'error')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal title="隐私脱敏设置" eyebrow="数据面隐私" wide @close="requestClose">
    <form id="redaction-settings-form" class="redaction-form" @submit.prevent="save">
      <div v-if="saveError || validation.formErrors.length" class="callout danger form-error" role="alert">
        <strong v-if="saveError">{{ saveError }}</strong>
        <ul v-if="validation.formErrors.length" class="error-list">
          <li v-for="err in validation.formErrors" :key="err">{{ err }}</li>
        </ul>
      </div>

      <label class="switch-row">
        <input v-model="enabled" type="checkbox" :disabled="saving" />
        <span class="switch"></span>
        <span>
          <strong>启用请求脱敏</strong>
          <small>请求离开网关前把敏感值替换为占位符，响应回来后再换回原值。不写入日志或数据库；进程内仅按会话维护最长 30 分钟的占位符映射缓存。</small>
        </span>
      </label>

      <section class="redaction-section">
        <div class="redaction-section-head">
          <h3>检测范围</h3>
          <p>选择要识别的敏感信息类型。</p>
        </div>

        <label class="switch-row">
          <input v-model="secretsEnabled" type="checkbox" :disabled="saving || !enabled" />
          <span class="switch"></span>
          <span>
            <strong>机密信息</strong>
            <small>API 密钥、私钥、密码、令牌，以及配置和连接串里的密钥字段。</small>
          </span>
        </label>

        <label class="switch-row">
          <input v-model="personalEnabled" type="checkbox" :disabled="saving || !enabled" />
          <span class="switch"></span>
          <span>
            <strong>个人信息</strong>
            <small>邮箱、手机号、身份证号、银行卡号，以及下方选中的细分类型。</small>
          </span>
        </label>

        <div class="category-grid" :class="{ 'is-disabled': !personalEnabled || !enabled }">
          <label v-for="category in settings.categoryOptions" :key="category.id" class="category-chip">
            <input
              type="checkbox"
              :checked="categoryChecked(category.id, category.defaultOn)"
              :disabled="saving || !enabled || !personalEnabled"
              @change="toggleCategory(category.id, category.defaultOn)"
            />
            <span>{{ category.label }}</span>
          </label>
        </div>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head">
          <h3>发现敏感信息时</h3>
          <p>默认把值换成占位符；也可以只记录提醒，或直接拦截请求。还可按类型单独覆盖处理方式。</p>
        </div>
        <label class="field">
          <span>默认处理方式</span>
          <select v-model="action" :disabled="saving || !enabled">
            <option value="mask">脱敏并继续发送</option>
            <option value="warn">仅提醒，原样发送</option>
            <option value="block">拦截请求，不发送上游</option>
          </select>
          <small>选择“拦截”时，命中的请求会返回 400，且不会调用上游模型。</small>
        </label>

        <div class="override-head">
          <button
            type="button"
            class="button ghost mini"
            :aria-expanded="showPerKindActions"
            @click="showPerKindActions = !showPerKindActions"
          >
            <Icon :name="showPerKindActions ? 'up' : 'down'" :size="13" />
            按类型覆盖动作{{ overrideCount ? `（已设 ${overrideCount} 项）` : '' }}
          </button>
          <button
            v-if="overrideCount > 0"
            type="button"
            class="button ghost mini"
            :disabled="saving || !enabled"
            @click="clearAllOverrides"
          >
            清除全部覆盖
          </button>
        </div>

        <div v-if="showPerKindActions" class="override-groups" :class="{ 'is-disabled': !enabled }">
          <div v-for="group in groupedKinds" :key="group.id" class="override-group">
            <h4>{{ group.label }}</h4>
            <div class="override-grid">
              <label
                v-for="item in group.items"
                :key="item.id"
                class="override-item"
                :class="{ 'is-overridden': Boolean(kindOverride(item.id)) }"
              >
                <span class="override-label">
                  <strong>{{ item.label }}</strong>
                  <small>{{ item.id }}</small>
                </span>
                <select
                  :value="kindOverride(item.id)"
                  :disabled="saving || !enabled"
                  :aria-label="`${item.label}处理方式`"
                  @change="setKindOverride(item.id, ($event.target as HTMLSelectElement).value)"
                >
                  <option value="">跟随默认（{{ actionLabels[action] }}）</option>
                  <option value="mask">脱敏</option>
                  <option value="warn">仅提醒</option>
                  <option value="block">拦截</option>
                </select>
              </label>
            </div>
          </div>
        </div>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head section-head-row">
          <div>
            <h3>自定义词</h3>
            <p>每行一个词（至少 2 个字符），命中后统一标记为 TERM。</p>
          </div>
          <span class="quota-pill" :class="{ 'is-over': customWordsList.length > REDACTION_LIMITS.maxWords }">
            {{ customWordsList.length }} / {{ REDACTION_LIMITS.maxWords }}
          </span>
        </div>
        <label class="field">
          <span>敏感词列表</span>
          <textarea v-model="customWordsText" rows="4" :disabled="saving || !enabled" placeholder="Project Nightjar&#10;内部项目代号"></textarea>
        </label>
        <div class="inline-options">
          <label class="check-row">
            <input v-model="customWordsCaseInsensitive" type="checkbox" :disabled="saving || !enabled" />
            <span>忽略大小写</span>
          </label>
          <label class="check-row">
            <input v-model="customWordsWhole" type="checkbox" :disabled="saving || !enabled" />
            <span>仅匹配整词</span>
          </label>
        </div>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head section-head-row">
          <div>
            <h3>自定义规则</h3>
            <p>按前缀（3–64 字符）或 RE2 正则（≤300 字符，不支持环视/反向引用；含捕获组时只脱敏第 1 组）识别额外密钥。单字符串超过 512 处命中将按拦截处理。</p>
          </div>
          <span class="quota-pill" :class="{ 'is-over': activeRuleCount > REDACTION_LIMITS.maxRules }">
            {{ activeRuleCount }} / {{ REDACTION_LIMITS.maxRules }}
          </span>
        </div>
        <div v-if="rules.length === 0" class="empty-rules">还没有自定义规则。</div>
        <div v-for="rule in rules" :key="rule.uid" class="rule-card">
          <div class="rule-row">
            <label class="field rule-kind">
              <span>类型</span>
              <input v-model="rule.kind" type="text" maxlength="24" placeholder="CUSTOM" :disabled="saving || !enabled" />
              <small v-if="rule.kind.trim() && normalizeRedactionKind(rule.kind) !== rule.kind.trim()" class="kind-normalized">
                将保存为 {{ normalizeRedactionKind(rule.kind) }}
              </small>
            </label>
            <div class="field rule-mode">
              <span>匹配方式</span>
              <div class="mode-switch" role="group" aria-label="规则匹配方式">
                <button
                  type="button"
                  :class="{ active: rule.matchMode === 'prefix' }"
                  :disabled="saving || !enabled"
                  @click="setRuleMode(rule, 'prefix')"
                >
                  前缀
                </button>
                <button
                  type="button"
                  :class="{ active: rule.matchMode === 'regex' }"
                  :disabled="saving || !enabled"
                  @click="setRuleMode(rule, 'regex')"
                >
                  正则
                </button>
              </div>
            </div>
            <label v-if="rule.matchMode === 'prefix'" class="field rule-pattern">
              <span>前缀</span>
              <input v-model="rule.prefix" type="text" maxlength="64" placeholder="acme-" :disabled="saving || !enabled" />
            </label>
            <label v-else class="field rule-pattern">
              <span>正则表达式（RE2）</span>
              <input v-model="rule.regex" type="text" maxlength="300" placeholder="acme_[A-Za-z0-9]{12,}" :disabled="saving || !enabled" />
            </label>
            <button type="button" class="icon-button rule-remove" aria-label="删除规则" :disabled="saving" @click="removeRule(rule.uid)">
              <Icon name="trash" :size="15" />
            </button>
          </div>
          <p v-if="validation.ruleErrors[rule.uid]" class="rule-error" role="alert">{{ validation.ruleErrors[rule.uid] }}</p>
        </div>
        <button
          type="button"
          class="button ghost mini"
          :disabled="saving || !enabled || rules.length >= REDACTION_LIMITS.maxRules"
          @click="addRule"
        >
          <Icon name="plus" :size="13" />
          {{ rules.length >= REDACTION_LIMITS.maxRules ? '已达规则上限' : '添加规则' }}
        </button>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head section-head-row">
          <div>
            <h3>从不脱敏</h3>
            <p>每行一个值，忽略大小写；可填历史占位符（如 <span v-pre>{{EMAIL_...}}</span>）免明文加白。通配符 * 至少需包含 4 个非 * 字符，且对 API 密钥、私钥和自定义规则类型不生效。</p>
          </div>
          <span class="quota-pill" :class="{ 'is-over': allowlistList.length > REDACTION_LIMITS.maxAllowlist }">
            {{ allowlistList.length }} / {{ REDACTION_LIMITS.maxAllowlist }}
          </span>
        </div>
        <label class="field">
          <span>白名单</span>
          <textarea v-model="allowlistText" rows="3" :disabled="saving || !enabled" placeholder="alice@acme-corp.cn&#10;staging-*.internal"></textarea>
        </label>
        <div v-if="allowlistList.length > 0" class="allowlist-tags" aria-label="已配置白名单项">
          <span
            v-for="entry in allowlistList"
            :key="entry.toLowerCase()"
            class="allowlist-tag"
            :class="`is-${allowlistEntryType(entry)}`"
          >
            <span class="allowlist-tag-kind">{{ allowlistTypeLabel(entry) }}</span>
            <code>{{ entry }}</code>
            <button
              type="button"
              class="allowlist-tag-remove"
              :aria-label="`移除 ${entry}`"
              :disabled="saving || !enabled"
              @click="removeAllowlistEntry(entry)"
            >
              <Icon name="close" :size="12" />
            </button>
          </span>
        </div>
      </section>

      <section class="redaction-section">
        <div class="override-head">
          <div class="redaction-section-head">
            <h3>草稿预览</h3>
            <p>使用当前尚未保存的规则直接测试，不会影响线上流量。</p>
          </div>
          <button
            type="button"
            class="button ghost mini"
            :aria-expanded="showDraftPreview"
            @click="showDraftPreview = !showDraftPreview"
          >
            <Icon :name="showDraftPreview ? 'up' : 'down'" :size="13" />
            {{ showDraftPreview ? '收起预览' : '展开预览' }}
          </button>
        </div>
        <div v-if="showDraftPreview" class="draft-preview-box">
          <label class="field">
            <span>测试文本</span>
            <textarea v-model="draftPreviewText" rows="3" :disabled="draftPreviewing"></textarea>
          </label>
          <div class="draft-preview-actions">
            <button type="button" class="button subtle mini" :disabled="draftPreviewing || hasValidationErrors" @click="runDraftPreview">
              <Icon name="shield-check" :size="13" />
              {{ draftPreviewing ? '检测中…' : '用当前草稿测试' }}
            </button>
            <span v-if="draftPreviewResult?.blocked" class="rule-error">命中拦截策略，真实请求会被拒绝。</span>
          </div>
          <p v-if="draftPreviewError" class="rule-error" role="alert">{{ draftPreviewError }}</p>
          <div v-if="draftPreviewResult" class="draft-preview-result">
            <p v-if="draftPreviewStale" class="draft-stale-note" role="status">
              策略草稿或测试文本已修改，下方结果为上次测试输出，请重新点击“用当前草稿测试”。
            </p>
            <pre :class="{ 'is-stale': draftPreviewStale }">{{ draftPreviewResult.maskedText }}</pre>
            <div class="draft-preview-hits">
              <span v-for="hit in draftPreviewResult.hits" :key="hit.placeholder" class="draft-hit-pill" :class="hit.action">
                {{ hit.kind }} ×{{ hit.count }}（{{ actionLabels[hit.action] || hit.action }}）
              </span>
              <span v-if="draftPreviewResult.hits.length === 0" class="muted small">无命中</span>
            </div>
            <p v-if="draftPreviewResult.unrecoveredPlaceholders?.length" class="rule-error" role="alert">
              未恢复占位符：{{ draftPreviewResult.unrecoveredPlaceholders.join('、') }}
            </p>
          </div>
        </div>
      </section>

      <div class="callout info">
        脱敏只作用于模型请求中的文本内容；工具定义、模型名、签名和媒体字段中的 data URL 保持原样。保存设置会立即清空进程内 30 分钟的会话占位符缓存；请求正文日志开启时，保存的也会是替换后的内容。
      </div>
    </form>

    <template #footer>
      <button type="button" class="button ghost" :disabled="saving" @click="requestClose">取消</button>
      <button type="submit" form="redaction-settings-form" class="button primary" :disabled="saving || hasValidationErrors">
        {{ saving ? '保存中…' : '保存设置' }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.redaction-form {
  display: grid;
  gap: 18px;
}

.form-error {
  display: grid;
  gap: 4px;
}

.error-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
}

.redaction-section {
  display: grid;
  gap: 12px;
  padding-top: 16px;
  border-top: 1px solid var(--glass-line);
}

.section-head-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.redaction-section-head h3 {
  margin: 0 0 4px;
  font-size: 14px;
  font-weight: 650;
}

.redaction-section-head p {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.55;
}

.quota-pill {
  flex: 0 0 auto;
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid var(--glass-line);
  background: var(--glass-field);
  color: var(--muted);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.quota-pill.is-over {
  border-color: color-mix(in srgb, var(--danger) 45%, var(--glass-line));
  background: var(--danger-soft);
  color: var(--danger);
  font-weight: 650;
}

.category-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 8px;
}

.category-grid.is-disabled,
.override-groups.is-disabled {
  opacity: 0.55;
}

.category-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 11px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  font-size: 13px;
  cursor: pointer;
}

.category-chip input,
.check-row input {
  accent-color: var(--brand);
}

.override-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.override-groups {
  display: grid;
  gap: 12px;
  padding: 12px;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
}

.override-group h4 {
  margin: 0 0 8px;
  color: var(--muted);
  font-size: 11px;
  font-weight: 650;
  letter-spacing: 0.02em;
}

.override-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 8px;
}

.override-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--panel);
}

.override-item.is-overridden {
  border-color: color-mix(in srgb, var(--brand) 42%, var(--glass-line));
  background: color-mix(in srgb, var(--brand) 5%, var(--panel));
}

.override-label {
  display: grid;
  min-width: 0;
}

.override-label strong {
  font-size: 12px;
  font-weight: 600;
}

.override-label small {
  color: var(--muted);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 10px;
}

.override-item select {
  height: 28px;
  padding: 0 6px;
  border: 1px solid var(--glass-line);
  border-radius: 6px;
  background: var(--glass-field);
  color: var(--ink);
  font-size: 11px;
}

.inline-options {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
}

.check-row {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  color: var(--ink-soft);
  cursor: pointer;
}

.empty-rules {
  color: var(--muted);
  font-size: 12px;
}

.rule-card {
  display: grid;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
}

.rule-row {
  display: grid;
  grid-template-columns: minmax(90px, 0.8fr) auto minmax(160px, 1.8fr) auto;
  align-items: end;
  gap: 8px;
}

.kind-normalized {
  color: var(--brand-deep);
  font-size: 11px;
}

.mode-switch {
  display: inline-flex;
  height: 36px;
  padding: 3px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--panel);
}

.mode-switch button {
  padding: 0 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 12px;
  cursor: pointer;
}

.mode-switch button.active {
  background: var(--brand-soft);
  color: var(--brand-deep);
  font-weight: 650;
}

.rule-remove {
  margin-bottom: 3px;
}

.rule-error {
  margin: 0;
  color: var(--danger);
  font-size: 12px;
}

.allowlist-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.allowlist-tag {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  padding: 3px 6px 3px 8px;
  border: 1px solid var(--glass-line);
  border-radius: 999px;
  background: var(--glass-field);
  font-size: 11px;
}

.allowlist-tag.is-placeholder {
  border-color: color-mix(in srgb, var(--brand) 32%, var(--glass-line));
  background: var(--brand-soft);
}

.allowlist-tag.is-wildcard {
  border-color: color-mix(in srgb, var(--warning) 35%, var(--glass-line));
  background: var(--warning-soft);
}

.allowlist-tag-kind {
  color: var(--muted);
  font-size: 10px;
  font-weight: 650;
}

.allowlist-tag code {
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.allowlist-tag-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}

.allowlist-tag-remove:hover:not(:disabled) {
  background: color-mix(in srgb, var(--danger) 14%, transparent);
  color: var(--danger);
}

.draft-preview-box {
  display: grid;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
}

.draft-preview-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}

.draft-preview-result {
  display: grid;
  gap: 8px;
}

.draft-preview-result pre {
  margin: 0;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--panel);
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.draft-preview-result pre.is-stale {
  opacity: 0.6;
}

.draft-stale-note {
  margin: 0;
  padding: 6px 10px;
  border: 1px solid color-mix(in srgb, var(--warning) 40%, var(--glass-line));
  border-radius: 8px;
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 12px;
}

.draft-preview-hits {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.draft-hit-pill {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--brand-soft);
  color: var(--brand-deep);
  font-size: 11px;
  font-weight: 600;
}

.draft-hit-pill.warn {
  background: var(--warning-soft);
  color: var(--warning);
}

.draft-hit-pill.block {
  background: var(--danger-soft);
  color: var(--danger);
}

@media (max-width: 720px) {
  .rule-row {
    grid-template-columns: 1fr;
  }

  .rule-remove {
    justify-self: end;
    margin-bottom: 0;
  }
}
</style>
