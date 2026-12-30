<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import type { ClientKey, ClientKeyAccessPolicy, ClientKeyRequest, RuntimeOccupancy } from '../types/api'
import { useAutoRefresh } from '../composables/useAutoRefresh'
import CopyButton from './CopyButton.vue'
import Icon from './Icon.vue'
import ActionMenu from './ActionMenu.vue'
import { vScrollHint } from '../directives/scrollHint'
import Modal from './Modal.vue'
import TablePlaceholder from './TablePlaceholder.vue'
import ErrorState from './ErrorState.vue'
import ResponsesConnections from './ResponsesConnections.vue'
import RoutePreview from './RoutePreview.vue'
import ClientKeyAccessFields from './ClientKeyAccessFields.vue'
import { formatTime } from '../utils/format'
import { errorMessage } from '../utils/errorMessage'
import { buildClientKeyPayload, concurrencySummary, dailyResetSummary, quotaForecast, quotaSummary } from '../utils/clientKeyQuota'
import { useClientKeyActions } from '../utils/clientKeyActions'
import { revealIssuedSecret, useSecretReveal } from '../utils/secretReveal'
import { clientKeyAccessSummary, conflictingClientKeyAccessKeys, createUnrestrictedAccessPolicy, normalizeClientKeyAccessPolicy } from '../utils/clientKeyAccess'
import { emptyAccessDimensionLabels } from '../utils/clientKeyAccessTree'
import { buildClientKeyIpPolicy, clientKeyIpPolicySummary } from '../utils/clientKeyIpPolicy'

interface ClientKeyForm {
  name: string
  enabled: boolean
  expiresAt: string
  dailyTokenLimit: number | string | null
  dailyUsdLimit: number | string | null
  dailyRequestLimit: number | string | null
  dailyResetTimezone: string
  dailyResetTime: string
  maxConcurrentRequests: number | string | null
  requestsPerMinute: number | string | null
  accessPolicy: ClientKeyAccessPolicy
  ipAllowlist: string
  ipDenylist: string
}

const props = defineProps<{ loggingOut?: boolean }>()
const keys = ref<ClientKey[]>([])
const forecasts = computed(() => new Map(keys.value.map(key => [key.id, quotaForecast(key)])))
let listRevision = 0
const togglingKeyIds = reactive(new Set<string>())
const loading = ref(true)
const error = ref('')
// 实时占用独立轮询；计数只在网关单实例内存中，读取失败时保留上一次快照。
const occupancy = ref<RuntimeOccupancy | null>(null)
const occupancyRefreshMs = ref(5_000)
let occupancyRevision = 0
const liveConcurrent = computed(() => new Map((occupancy.value?.clientKeys ?? []).map((row) => [row.clientKeyId, row.concurrentRequests])))
function keyConcurrent(clientKeyId: string): number {
  return liveConcurrent.value.get(clientKeyId) ?? 0
}
async function loadOccupancy(): Promise<void> {
  const request = ++occupancyRevision
  try {
    const result = await api.getOccupancy()
    if (request === occupancyRevision) occupancy.value = result
  } catch {
    // 占用是辅助信息，保留上一次快照，避免把在途数误显示为 0。
  }
}
const showForm = ref(false)
const saving = ref(false)
const editingId = ref<string | null>(null)
const editingConfigVersion = ref<number | null>(null)
const { secret, secretMode, showSecret, closeSecret } = useSecretReveal()
const missingSecret = ref<{ name: string; id?: string } | null>(null)
const { pendingKeyId, pendingAction, rotate, revoke } = useClientKeyActions({
  confirmAction: (message) => window.confirm(message),
  rotateRequest: (id) => api.rotateClientKey(id),
  revokeRequest: (id) => api.revokeClientKey(id),
  notify,
  reload: load,
  showSecret,
  onMissingSecret: key => requireRotation(key.name, key.id),
})

const creating = ref(false)
const protectSecret = computed(() => Boolean(secret.value || missingSecret.value) || pendingAction.value === 'rotate' || creating.value)

function requireRotation(name: string, id?: string) {
  missingSecret.value = { name, id }
  closeSecret()
}

async function createKey(payload: ClientKeyRequest) {
  creating.value = true
  try {
    const revealed = await revealIssuedSecret(api.createClientKey(payload), record => showSecret(record, 'create'))
    if (!revealed) requireRotation(payload.name)
    showForm.value = false
    if (revealed) notify('调用方密钥已创建')
  } finally {
    creating.value = false
  }
}

function acknowledgeMissingSecret() {
  if (!missingSecret.value) return
  keyQuery.value = missingSecret.value.id || missingSecret.value.name
  keyStatusFilter.value = 'all'
  missingSecret.value = null
}

function closeForm() {
  if (!saving.value && !protectSecret.value) showForm.value = false
}

function canLeave() {
  if (!protectSecret.value) return true
  if (missingSecret.value) notify('请先确认密钥轮换提示。', 'error')
  else notify(secret.value ? '请先保存新密钥并确认。' : '正在生成新密钥，请稍候。', 'error')
  return false
}
defineExpose({ canLeave })

function preventSecretLoss(event: BeforeUnloadEvent) {
  event.preventDefault()
  event.returnValue = true
}
watch(protectSecret, (pending) => {
  if (pending) window.addEventListener('beforeunload', preventSecretLoss)
  else window.removeEventListener('beforeunload', preventSecretLoss)
}, { flush: 'sync' })
onBeforeUnmount(() => window.removeEventListener('beforeunload', preventSecretLoss))

function confirmSecretSaved(explicit = false) {
  if (explicit || window.confirm('我已保存新密钥，确认关闭？关闭后无法再次查看。')) closeSecret()
}

const form = reactive<ClientKeyForm>({
  name: '',
  enabled: true,
  expiresAt: '',
  dailyTokenLimit: '',
  dailyUsdLimit: '',
  dailyRequestLimit: '',
  dailyResetTimezone: 'UTC',
  dailyResetTime: '00:00',
  maxConcurrentRequests: '',
  requestsPerMinute: '',
  accessPolicy: createUnrestrictedAccessPolicy(),
  ipAllowlist: '',
  ipDenylist: '',
})

const timezoneOptions = computed(() => {
  const supported = (Intl as unknown as { supportedValuesOf?: (key: string) => string[] }).supportedValuesOf?.('timeZone') ?? []
  const current = (form.dailyResetTimezone ?? '').trim()
  return [...new Set(['UTC', ...supported, ...(current ? [current] : [])])]
})

const enabledCount = computed(() => keys.value.filter((item) => item.enabled && item.revokedAt == null).length)
const revokedCount = computed(() => keys.value.filter((item) => item.revokedAt != null).length)
const keyQuery = ref('')
const keyStatusFilter = ref<'all' | 'enabled' | 'disabled' | 'revoked'>('all')
const keyStatusOptions: Array<{ id: 'all' | 'enabled' | 'disabled' | 'revoked'; label: string }> = [
  { id: 'all', label: '全部状态' },
  { id: 'enabled', label: '启用中' },
  { id: 'disabled', label: '已停用' },
  { id: 'revoked', label: '已撤销' },
]
const hasKeyFilters = computed(() => keyQuery.value.trim().length > 0 || keyStatusFilter.value !== 'all')
const filteredKeys = computed(() => {
  const search = keyQuery.value.trim().toLowerCase()
  return keys.value.filter((item) => {
    if (keyStatusFilter.value === 'enabled' && (item.revokedAt != null || !item.enabled)) return false
    if (keyStatusFilter.value === 'disabled' && (item.revokedAt != null || item.enabled)) return false
    if (keyStatusFilter.value === 'revoked' && item.revokedAt == null) return false
    if (!search) return true
    return `${item.name} ${item.keyPrefix} ${item.id}`.toLowerCase().includes(search)
  })
})
// 密钥白名单与渠道范围冲突时禁止保存；后端同样校验，这里把失败前移到表单内。
const accessConflicts = computed(() => conflictingClientKeyAccessKeys(form.accessPolicy))
// 白/黑名单模式下没有任何目标时禁止保存，避免“空白名单拒绝全部”的线上误封锁。
const emptyAccessScopes = computed(() => emptyAccessDimensionLabels(form.accessPolicy))

async function load() {
  const request = ++listRevision
  loading.value = true
  error.value = ''
  try {
    const result = await api.listClientKeys()
    if (request === listRevision) keys.value = result
  } catch (cause) {
    if (request === listRevision) error.value = errorMessage(cause)
  } finally {
    if (request === listRevision) loading.value = false
  }
}

function keyBusy(key: ClientKey): boolean {
  return Boolean(props.loggingOut) || protectSecret.value || pendingKeyId.value != null || togglingKeyIds.has(key.id)
}

function openCreate() {
  if (props.loggingOut || protectSecret.value || saving.value) return
  editingId.value = null
  editingConfigVersion.value = null
  Object.assign(form, {
    name: '',
    enabled: true,
    expiresAt: '',
    dailyTokenLimit: '',
    dailyUsdLimit: '',
    dailyRequestLimit: '',
    dailyResetTimezone: 'UTC',
    dailyResetTime: '00:00',
    maxConcurrentRequests: '',
    requestsPerMinute: '',
    accessPolicy: createUnrestrictedAccessPolicy(),
    ipAllowlist: '',
    ipDenylist: '',
  })
  showForm.value = true
}

function openEdit(key: ClientKey) {
  if (keyBusy(key) || key.revokedAt != null) return
  editingId.value = key.id
  editingConfigVersion.value = key.configVersion ?? null
  Object.assign(form, {
    name: key.name,
    enabled: key.enabled,
    expiresAt: toLocalInput(key.expiresAt),
    dailyTokenLimit: key.dailyTokenLimit ?? '',
    dailyUsdLimit: key.dailyUsdLimit ?? '',
    dailyRequestLimit: key.dailyRequestLimit ?? '',
    dailyResetTimezone: key.dailyResetTimezone || 'UTC',
    dailyResetTime: key.dailyResetTime || '00:00',
    maxConcurrentRequests: key.maxConcurrentRequests ?? '',
    requestsPerMinute: key.requestsPerMinute ?? '',
    accessPolicy: normalizeClientKeyAccessPolicy(key.accessPolicy),
    ipAllowlist: key.ipPolicy?.allowlist.join('\n') ?? '',
    ipDenylist: key.ipPolicy?.denylist.join('\n') ?? '',
  })
  showForm.value = true
}

async function save() {
  if (props.loggingOut || saving.value || protectSecret.value) return
  if (!form.name.trim()) {
    notify('请填写密钥名称', 'error')
    return
  }
  if (accessConflicts.value.length) {
    notify('已选渠道密钥与渠道访问范围冲突，请调整后保存', 'error')
    return
  }
  if (emptyAccessScopes.value.length) {
    notify('白名单/黑名单模式下请至少勾选 1 个目标；如需全部放行请选择「不限制」', 'error')
    return
  }
  saving.value = true
  try {
    const payload = {
      ...buildClientKeyPayload(form, fromLocalInput(form.expiresAt)),
      accessPolicy: normalizeClientKeyAccessPolicy(form.accessPolicy),
      ipPolicy: buildClientKeyIpPolicy(form.ipAllowlist, form.ipDenylist),
    }
    if (editingId.value) {
      await api.updateClientKey(editingId.value, {
        ...payload,
        ...(editingConfigVersion.value != null ? { configVersion: editingConfigVersion.value } : {}),
      })
      notify('调用方密钥已更新')
      showForm.value = false
    } else {
      await createKey(payload)
    }
    await load()
  } catch (cause) {
    if (isUpdateConflict(cause)) {
      await load()
      notify('密钥配置已变化，已刷新列表，请重新打开编辑后再保存', 'error')
    } else {
      notify(errorMessage(cause), 'error')
    }
  } finally {
    saving.value = false
  }
}

async function toggle(key: ClientKey) {
  if (keyBusy(key) || key.revokedAt != null) return
  togglingKeyIds.add(key.id)
  try {
    // 启停只提交生命周期字段与配置版本，不携带额度/重置规则快照，避免旧页面回滚他人修改。
    await api.updateClientKey(key.id, {
      name: key.name,
      enabled: !key.enabled,
      expiresAt: key.expiresAt,
      configVersion: key.configVersion,
    })
    notify(key.enabled ? '密钥已停用' : '密钥已启用')
    await load()
  } catch (cause) {
    if (isUpdateConflict(cause)) {
      await load()
      notify('密钥配置已变化，已刷新列表，请重新操作', 'error')
    } else {
      notify(errorMessage(cause), 'error')
    }
  } finally {
    togglingKeyIds.delete(key.id)
  }
}

function isUpdateConflict(cause: unknown): boolean {
  return typeof cause === 'object' && cause !== null && 'code' in cause &&
    (cause as { code?: unknown }).code === 'client_key_update_conflict'
}

async function remove(key: ClientKey) {
  if (keyBusy(key)) return
  if (!window.confirm(`确定删除调用方密钥「${key.name}」？已发出的请求会立即失效。`)) return
  try {
    await api.deleteClientKey(key.id)
    notify('调用方密钥已删除')
    await load()
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  }
}

function toLocalInput(value: number | null): string {
  if (!value) return ''
  const date = new Date(value)
  const local = new Date(date.getTime() - date.getTimezoneOffset() * 60_000)
  return local.toISOString().slice(0, 16)
}

function fromLocalInput(value: string): number | null {
  return value ? new Date(value).getTime() : null
}

function keyMoreAction(id: string, key: ClientKey) {
  if (keyBusy(key)) return
  if (id === 'rotate') rotate(key)
  if (id === 'revoke') revoke(key)
  if (id === 'delete') remove(key)
}

useAutoRefresh(occupancyRefreshMs, () => { void loadOccupancy() }, () => loading.value || document.hidden)
onMounted(() => {
  void load()
  void loadOccupancy()
})
</script>

<template>
  <section class="page-stack page-compact">
    <div class="channel-page-head">
      <dl class="list-summary" aria-label="调用方密钥概况">
        <div><dt>密钥总数</dt><dd>{{ keys.length }}</dd></div>
        <div><dt>启用中</dt><dd class="text-success">{{ enabledCount }}</dd></div>
        <div v-if="revokedCount"><dt>已撤销</dt><dd class="text-danger">{{ revokedCount }}</dd></div>
      </dl>
      <div class="section-head-actions channel-page-actions">
        <button type="button" class="button primary" :disabled="loggingOut || protectSecret || saving" @click="openCreate">
          <Icon name="plus" :size="17" />
          新建密钥
        </button>
      </div>
    </div>

    <ResponsesConnections :keys="keys" />
    <ErrorState v-if="error" :message="error" :busy="loading" @retry="load" />

    <div class="panel table-panel">
      <div v-if="!loading && keys.length" class="channel-list-toolbar client-keys-toolbar">
        <label class="search-box channel-name-search">
          <Icon name="search" :size="15" />
          <input v-model="keyQuery" type="search" aria-label="按名称、前缀或 ID 筛选密钥" placeholder="按名称、前缀或 ID 筛选" autocomplete="off" />
        </label>
        <div class="client-keys-toolbar-right">
          <div class="client-keys-status-filter" role="group" aria-label="按密钥状态筛选">
            <button
              v-for="option in keyStatusOptions"
              :key="option.id"
              type="button"
              :class="{ active: keyStatusFilter === option.id }"
              :aria-pressed="keyStatusFilter === option.id"
              @click="keyStatusFilter = option.id"
            >{{ option.label }}</button>
          </div>
          <button v-if="hasKeyFilters" type="button" class="filter-reset" @click="keyQuery = ''; keyStatusFilter = 'all'">清除筛选</button>
        </div>
      </div>
      <TablePlaceholder
        v-if="loading || keys.length === 0"
        :loading="loading"
        loading-text="正在读取调用方密钥…"
        :empty="keys.length === 0"
        icon="keys"
        title="还没有调用方密钥"
        desc="创建一把密钥，交给需要调用模型的内部服务。"
        action-text="新建密钥"
        @action="openCreate"
      />
      <div v-else v-scroll-hint class="table-scroll client-keys-table-view">
        <table class="data-table client-keys-table">
          <thead>
            <tr>
              <th>名称</th>
              <th>展示前缀</th>
              <th>状态</th>
              <th>额度 / 限流</th>
              <th>过期时间</th>
              <th>创建时间</th>
              <th class="actions-col">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-if="!filteredKeys.length">
              <td colspan="7" class="channel-filter-empty muted">当前筛选条件下没有调用方密钥</td>
            </tr>
            <tr v-for="key in filteredKeys" :key="key.id">
              <td>
                <div class="primary-cell" :title="key.name">{{ key.name }}</div>
                <div class="channel-id-cell">
                  <span class="mono muted small" :title="key.id">{{ key.id }}</span>
                  <CopyButton :text="key.id" title="复制密钥 ID" :size="12" />
                </div>
                <div class="client-key-access-summary muted small">
                  <template v-for="(part, idx) in clientKeyAccessSummary(key.accessPolicy).split(' · ')" :key="idx">
                    <span class="access-summary-item">{{ part }}</span>
                  </template>
                  <span v-if="clientKeyIpPolicySummary(key.ipPolicy)" class="access-summary-item is-ip">{{ clientKeyIpPolicySummary(key.ipPolicy) }}</span>
                </div>
              </td>
              <td><code class="key-prefix" :title="key.keyPrefix">{{ key.keyPrefix }}…</code></td>
              <td>
                <span
                  class="badge"
                  :class="key.revokedAt ? 'danger' : key.enabled ? 'success' : 'neutral'"
                >
                  {{ key.revokedAt ? '已撤销' : key.enabled ? '启用' : '停用' }}
                </span>
              </td>
              <td class="muted small">
                <div>{{ quotaSummary(key) }}</div>
                <div v-if="forecasts.get(key.id)" class="text-warning">{{ forecasts.get(key.id) }}</div>
                <div v-if="dailyResetSummary(key)" class="client-key-reset-summary">{{ dailyResetSummary(key) }}</div>
                <div class="client-key-occupancy" :class="{ 'is-active': keyConcurrent(key.id) > 0 }">
                  <span class="client-key-occupancy-dot" aria-hidden="true"></span>
                  {{ concurrencySummary(key, keyConcurrent(key.id)) }}
                </div>
              </td>
              <td class="muted">{{ formatTime(key.expiresAt, { fallback: '永不过期' }) }}</td>
              <td class="muted">
                <div>{{ formatTime(key.createdAt) }}</div>
                <div v-if="key.rotatedAt" class="small">轮换于 {{ formatTime(key.rotatedAt) }}</div>
                <div v-if="key.revokedAt" class="small text-danger">撤销于 {{ formatTime(key.revokedAt) }}</div>
              </td>
              <td class="actions-col">
                <div class="row-actions">
                  <button
                    v-if="key.revokedAt == null"
                    type="button"
                    class="button mini"
                    :disabled="keyBusy(key)"
                    @click="toggle(key)"
                  >
                    {{ key.enabled ? '停用' : '启用' }}
                  </button>
                  <button
                    v-if="key.revokedAt == null"
                    type="button"
                    class="icon-button"
                    title="编辑"
                    aria-label="编辑调用方密钥"
                    :disabled="keyBusy(key)"
                    @click="openEdit(key)"
                  >
                    <Icon name="edit" :size="16" />
                  </button>
                  <ActionMenu :label="key.name + '的更多操作'" compact :disabled="keyBusy(key)" :items="key.revokedAt ? [{ id: 'delete', label: '删除密钥', icon: 'trash', danger: true }] : [{ id: 'rotate', label: pendingAction === 'rotate' && pendingKeyId === key.id ? '轮换中…' : '轮换密钥', icon: 'refresh' }, { id: 'revoke', label: '永久撤销', icon: 'shield', danger: true }, { id: 'delete', label: '删除密钥', icon: 'trash', danger: true }]" @select="keyMoreAction($event, key)" />
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="!loading && keys.length" class="client-keys-mobile-list" aria-label="调用方密钥列表">
        <p v-if="!filteredKeys.length" class="client-keys-mobile-empty muted">当前筛选条件下没有调用方密钥</p>
        <article v-for="key in filteredKeys" :key="'m-' + key.id" class="client-key-mobile-card">
          <header class="client-key-mobile-head">
            <div class="client-key-mobile-title">
              <strong :title="key.name">{{ key.name }}</strong>
              <span
                class="badge"
                :class="key.revokedAt ? 'danger' : key.enabled ? 'success' : 'neutral'"
              >
                {{ key.revokedAt ? '已撤销' : key.enabled ? '启用' : '停用' }}
              </span>
            </div>
            <div class="channel-id-cell client-key-mobile-id">
              <span class="mono muted small channel-id-text" :title="key.id">{{ key.id }}</span>
              <CopyButton :text="key.id" title="复制密钥 ID" :size="12" />
            </div>
          </header>

          <div class="client-key-mobile-prefix">
            <span class="client-key-mobile-label">前缀</span>
            <code class="key-prefix" :title="key.keyPrefix">{{ key.keyPrefix }}…</code>
          </div>

          <div class="client-key-access-summary muted small">
            <template v-for="(part, idx) in clientKeyAccessSummary(key.accessPolicy).split(' · ')" :key="idx">
              <span class="access-summary-item">{{ part }}</span>
            </template>
            <span v-if="clientKeyIpPolicySummary(key.ipPolicy)" class="access-summary-item is-ip">{{ clientKeyIpPolicySummary(key.ipPolicy) }}</span>
          </div>

          <div class="client-key-mobile-grid">
            <div class="client-key-mobile-metric">
              <span class="client-key-mobile-label">额度 / 限流</span>
              <span class="small">{{ quotaSummary(key) }}</span>
              <span v-if="forecasts.get(key.id)" class="small text-warning">{{ forecasts.get(key.id) }}</span>
              <span v-if="dailyResetSummary(key)" class="muted small client-key-reset-summary">{{ dailyResetSummary(key) }}</span>
              <span class="client-key-occupancy small" :class="{ 'is-active': keyConcurrent(key.id) > 0 }">
                <span class="client-key-occupancy-dot" aria-hidden="true"></span>
                {{ concurrencySummary(key, keyConcurrent(key.id)) }}
              </span>
            </div>
            <div class="client-key-mobile-metric">
              <span class="client-key-mobile-label">时间信息</span>
              <span class="small">过期：{{ formatTime(key.expiresAt, { fallback: '永不过期' }) }}</span>
              <span class="muted small">创建：{{ formatTime(key.createdAt) }}</span>
              <span v-if="key.rotatedAt" class="muted small">轮换：{{ formatTime(key.rotatedAt) }}</span>
              <span v-if="key.revokedAt" class="small text-danger">撤销：{{ formatTime(key.revokedAt) }}</span>
            </div>
          </div>

          <div class="client-key-mobile-actions">
            <button
              v-if="key.revokedAt == null"
              type="button"
              class="button ghost mini"
              :disabled="keyBusy(key)"
              @click="toggle(key)"
            >
              {{ key.enabled ? '停用' : '启用' }}
            </button>
            <button
              v-if="key.revokedAt == null"
              type="button"
              class="button ghost mini"
              aria-label="编辑调用方密钥"
              :disabled="keyBusy(key)"
              @click="openEdit(key)"
            >
              <Icon name="edit" :size="14" />
              编辑
            </button>
            <ActionMenu :label="key.name + '的更多操作'" compact :disabled="keyBusy(key)" :items="key.revokedAt ? [{ id: 'delete', label: '删除密钥', icon: 'trash', danger: true }] : [{ id: 'rotate', label: pendingAction === 'rotate' && pendingKeyId === key.id ? '轮换中…' : '轮换密钥', icon: 'refresh' }, { id: 'revoke', label: '永久撤销', icon: 'shield', danger: true }, { id: 'delete', label: '删除密钥', icon: 'trash', danger: true }]" @select="keyMoreAction($event, key)" />
          </div>
        </article>
      </div>
    </div>

    <Modal v-if="showForm" :title="editingId ? '编辑调用方密钥' : '新建调用方密钥'" wide @close="closeForm">
      <form class="form-grid" :inert="saving || protectSecret" @submit.prevent="save">
        <div class="form-grid-two">
          <label class="field">
            <span>名称</span>
            <input v-model="form.name" placeholder="例如 search-service" autocomplete="off" />
            <small>用于识别调用方，不会出现在密钥明文里。</small>
          </label>
          <label class="field">
            <span>过期时间</span>
            <input v-model="form.expiresAt" type="datetime-local" />
            <small>留空表示永不过期；到期后请求会直接返回 401。</small>
          </label>
        </div>
        <div class="form-grid-two">
          <label class="field" for="client-key-daily-token-limit">
            <span>每日 token 上限</span>
            <input id="client-key-daily-token-limit" v-model="form.dailyTokenLimit" type="number" min="0" step="1" placeholder="留空表示不限制" />
            <small>按每日重置周期累计上游返回的总 token；达到上限后返回 429。</small>
          </label>
          <label class="field" for="client-key-daily-request-limit">
            <span>每日请求上限</span>
            <input id="client-key-daily-request-limit" v-model="form.dailyRequestLimit" type="number" min="0" step="1" placeholder="留空表示不限制" />
            <small>按每日重置周期统计通过准入的请求数；达到上限后直接返回 429。</small>
          </label>
          <label class="field" for="client-key-daily-usd-limit">
            <span>每日费用上限 ($)</span>
            <input
              id="client-key-daily-usd-limit"
              v-model="form.dailyUsdLimit"
              type="text"
              inputmode="decimal"
              autocomplete="off"
              placeholder="留空表示不限制"
            />
            <small>按模型单价在每日重置周期内累计美元费用；达到上限后返回 429。</small>
          </label>
          <label class="field" for="client-key-max-concurrent">
            <span>最大并发请求数</span>
            <input id="client-key-max-concurrent" v-model="form.maxConcurrentRequests" type="number" min="1" step="1" placeholder="留空表示不限制" />
            <small>单实例内同时处理的请求数；响应结束或失败后自动释放。</small>
          </label>
          <label class="field" for="client-key-requests-per-minute">
            <span>每分钟请求上限</span>
            <input id="client-key-requests-per-minute" v-model="form.requestsPerMinute" type="number" min="0" step="1" placeholder="留空表示不限制" />
            <small>按 UTC 固定分钟窗口计算；0 表示暂停该密钥的新请求。</small>
          </label>
        </div>
        <section class="client-key-reset-policy" aria-labelledby="client-key-reset-policy-title">
          <h3 id="client-key-reset-policy-title">每日额度重置规则</h3>
          <p class="muted small">适用于每日 token、费用与请求上限；按所选时区的本地时刻重置，默认 UTC 00:00。修改后立即按新规则计算当前周期，周期改变时清空对应周期的已用额度。</p>
          <div class="form-grid-two">
            <label class="field" for="client-key-daily-reset-timezone">
              <span>每日重置时区</span>
              <input
                id="client-key-daily-reset-timezone"
                v-model="form.dailyResetTimezone"
                list="client-key-timezone-options"
                placeholder="UTC"
                autocomplete="off"
              />
              <datalist id="client-key-timezone-options">
                <option v-for="zone in timezoneOptions" :key="zone" :value="zone" />
              </datalist>
              <small>IANA 时区名，例如 Asia/Shanghai；留空按 UTC。</small>
            </label>
            <label class="field" for="client-key-daily-reset-time">
              <span>每日重置时间</span>
              <input id="client-key-daily-reset-time" v-model="form.dailyResetTime" type="time" />
              <small>按上述时区的本地时刻，默认 00:00。</small>
            </label>
          </div>
        </section>
        <label class="switch-row">
          <input v-model="form.enabled" type="checkbox" />
          <span class="switch"></span>
          <span>
            <strong>启用密钥</strong>
            <small>停用后立即拒绝新的请求。</small>
          </span>
        </label>
        <RoutePreview v-if="editingId" :key="editingId" :client-id="editingId" />
        <ClientKeyAccessFields :model-value="form.accessPolicy" @update:model-value="form.accessPolicy = { ...$event, strictPassthrough: form.accessPolicy.strictPassthrough }" />
        <label class="checkbox-field"><input v-model="form.accessPolicy.strictPassthrough" type="checkbox" /> 严格透传</label>
        <p class="muted small">仅使用已启用请求透传的同协议、同名模型渠道。重试同样受限，无匹配渠道时拒绝请求。</p>
        <section class="client-key-ip-policy" aria-labelledby="client-key-ip-policy-title">
          <h3 id="client-key-ip-policy-title">调用 IP 限制</h3>
          <p class="muted small">支持 IPv4、IPv6 和 CIDR 网段，每行一条或用逗号分隔，每份名单最多 256 条。两份名单同时生效，黑名单优先；拒绝的请求返回 403。</p>
          <div class="form-grid-two">
            <label class="field" for="client-key-ip-allowlist">
              <span>IP 白名单</span>
              <textarea id="client-key-ip-allowlist" v-model="form.ipAllowlist" rows="4" placeholder="203.0.113.10&#10;198.51.100.0/24&#10;2001:db8::/32" spellcheck="false" />
              <small>留空不限制来源；填写后只放行匹配的 IP 或网段。</small>
            </label>
            <label class="field" for="client-key-ip-denylist">
              <span>IP 黑名单</span>
              <textarea id="client-key-ip-denylist" v-model="form.ipDenylist" rows="4" placeholder="203.0.113.20&#10;192.0.2.0/24" spellcheck="false" />
              <small>匹配即拒绝，即使该地址也在白名单中；留空不额外拦截。</small>
            </label>
          </div>
          <p class="muted small">来源 IP 沿用网关的可信代理配置；仅信任来自可信代理的转发头。</p>
        </section>
      </form>
      <template #footer>
        <span class="access-footer-status" :class="{ 'is-error': emptyAccessScopes.length > 0 }" role="status">
          {{ emptyAccessScopes.length > 0 ? '存在未勾选的空名单，请先完成选择' : '最终可调用的模型与密钥取以上两个维度的交集' }}
        </span>
        <button type="button" class="button ghost" :disabled="saving || protectSecret" @click="closeForm">取消</button>
        <button type="button" class="button primary" :disabled="saving || protectSecret || accessConflicts.length > 0 || emptyAccessScopes.length > 0" @click="save">
          {{ saving ? '保存中…' : editingId ? '保存修改' : '创建密钥' }}
        </button>
      </template>
    </Modal>

    <Modal v-if="missingSecret" title="密钥明文显示失败" @close="canLeave">
      <p role="alert">
        {{ missingSecret.id ? '密钥已轮换，旧密钥已失效。' : '密钥已创建。' }}
        请在列表中核对「{{ missingSecret.name }}」，通过「更多操作」中的「轮换密钥」获取新明文。
      </p>
      <template #footer>
        <button type="button" class="button primary" @click="acknowledgeMissingSecret">我已知晓，返回列表</button>
      </template>
    </Modal>
    <Modal
      v-else-if="secret"
      :title="secretMode === 'rotate' ? '新密钥只显示这一次' : '密钥只显示这一次'"
      @close="confirmSecretSaved()"
    >
      <div class="secret-box">
        <p class="secret-warning">
          <template v-if="secretMode === 'rotate'">旧密钥已经立即失效。请现在复制并保存新密钥，关闭后服务端无法再次还原。</template>
          <template v-else>请现在复制并保存。关闭后服务端无法再次还原；如遗失，可在密钥列表轮换获取新明文。</template>
        </p>
        <div class="secret-value">
          <code>{{ secret.key }}</code>
          <CopyButton :text="secret.key" title="复制密钥" variant="subtle" :size="16" />
        </div>
        <p class="secret-usage">
          调用示例：<code>Authorization: Bearer {{ secret.key }}</code>
        </p>
      </div>
      <template #footer>
        <button type="button" class="button primary" @click="confirmSecretSaved(true)">我已保存</button>
      </template>
    </Modal>
  </section>
</template>

<style scoped>
.client-key-access-summary { max-width: 280px; margin-top: 5px; white-space: normal; overflow-wrap: anywhere; }
.client-key-occupancy {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-top: 3px;
  font-variant-numeric: tabular-nums;
}

.client-key-occupancy-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--line-strong);
}

.client-key-occupancy.is-active { color: var(--success); font-weight: 600; }
.client-key-occupancy.is-active .client-key-occupancy-dot {
  background: var(--success-fill);
  box-shadow: 0 0 0 3px var(--success-soft);
}
/* 访问范围弹窗底部左侧状态：正常为灰色说明，空名单未完成时转红。 */
.access-footer-status {
  flex: 1 1 auto;
  margin-right: auto;
  font-size: 12px;
  color: var(--muted);
  overflow-wrap: anywhere;
}
.access-footer-status.is-error {
  color: var(--danger);
  font-weight: 500;
}
.client-keys-mobile-list { display: none; }
@media (max-width: 640px) {
  .client-keys-table-view { display: none; }
  :deep(.table-scroll-hint) { display: none !important; }
  .client-keys-mobile-list {
    display: grid;
    flex: 1 1 auto;
    align-content: start;
    gap: 10px;
    min-height: 0;
    padding: 12px;
    overflow: auto;
    overscroll-behavior: contain;
  }
  .client-keys-mobile-empty { margin: 0; padding: 28px 12px; text-align: center; }
  .client-key-mobile-card {
    display: grid;
    gap: 10px;
    padding: 13px;
    border: 1px solid var(--glass-border);
    border-radius: var(--radius-md);
    background: var(--glass-surface-strong);
    box-shadow: var(--shadow-soft), var(--glass-inset);
  }
  .client-key-mobile-head { display: grid; gap: 4px; min-width: 0; }
  .client-key-mobile-title { display: flex; align-items: center; justify-content: space-between; gap: 8px; min-width: 0; }
  .client-key-mobile-title strong { min-width: 0; font-size: 14.5px; font-weight: 650; overflow-wrap: anywhere; }
  .client-key-mobile-id { display: grid; grid-template-columns: minmax(0, 1fr) 36px; align-items: center; gap: 4px; width: 100%; min-width: 0; }
  .client-key-mobile-id :deep(.icon-button) { width: 36px; min-width: 36px; height: 36px; }
  .client-key-mobile-prefix { display: flex; align-items: center; gap: 8px; min-width: 0; }
  .client-key-mobile-prefix .key-prefix { min-width: 0; max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .client-key-mobile-label { color: var(--muted); font-size: 10.5px; font-weight: 600; flex: 0 0 auto; }
  .client-key-mobile-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px 12px; padding-top: 8px; border-top: 1px solid var(--glass-line); }
  .client-key-mobile-metric { display: grid; align-content: start; gap: 3px; min-width: 0; overflow-wrap: anywhere; }
  .client-key-mobile-actions { display: flex; align-items: center; gap: 6px; padding-top: 8px; border-top: 1px solid var(--glass-line); }
  .client-key-mobile-actions .button { min-height: 40px; padding: 6px 12px; }
  .client-key-mobile-actions :deep(.icon-button) { width: 40px; height: 40px; margin-left: auto; }
  /* 手机端状态文字独占一行，取消/保存按钮落到下一行，避免窄屏挤压。 */
  .access-footer-status {
    flex: 1 1 100%;
    margin-right: 0;
  }
}
@media (max-width: 360px) {
  .client-key-mobile-grid { grid-template-columns: 1fr; }
}
@media (prefers-reduced-transparency: reduce) {
  .client-key-mobile-card {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>
