<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import { ApiError } from '../types/api'
import type {
  ClientKey,
  ClientKeyAccessPolicy,
  ModelRouteCredential,
  ModelRouteDetail,
  ModelRouteIdentity,
  ModelRouteSummary,
  ModelRoutingPolicy,
  ModelRoutingSettings,
} from '../types/api'
import { channelAllowedByPolicy, staticKeyEffective } from '../utils/clientKeyAccessTree'
import {
  PRIORITY_MODE_OPTIONS,
  ROUTE_MODE_OPTIONS,
  ROUTING_STRATEGY_OPTIONS,
  credentialOriginLabel,
  modelRouteStatusTone,
  normalizePolicyDraft,
  normalizeTopK,
  policySnapshot,
  priorityModeLabel,
  routeModeHint,
  routingStrategyLabel,
  supportsSoftPriority,
  supportsTopK,
} from '../utils/modelRouting'
import { notify } from '../toast'
import ErrorState from './ErrorState.vue'
import Icon from './Icon.vue'
import InfoPopover from './InfoPopover.vue'
import ModelRouteRulesModal from './ModelRouteRulesModal.vue'
import ModelRouteDecisionModal from './ModelRouteDecisionModal.vue'
import type { RulesPanelTab } from './ModelRouteRulesPanel.vue'

const pageSize = 100
const models = ref<ModelRouteSummary[]>([])
const total = ref(0)
const offset = ref(0)
const query = ref('')
const listLoading = ref(true)
const listError = ref('')
const selectedModelId = ref('')
const detail = ref<ModelRouteDetail | null>(null)
const entries = ref<ModelRouteCredential[]>([])
const detailLoading = ref(false)
const detailError = ref('')
const saving = ref(false)
const saveError = ref('')
const savedNotice = ref('')
const mode = ref('manual')
const statusFilter = ref<'all' | 'active' | 'pending' | 'no_credentials' | 'disabled' | 'model_removed'>('all')
const routingSettings = ref<ModelRoutingSettings | null>(null)
const settingsSaving = ref(false)
const policyDraft = ref<ModelRoutingPolicy | null>(null)
const rulesModalOpen = ref(false)
const rulesModal = ref<InstanceType<typeof ModelRouteRulesModal> | null>(null)
const rulesModalTab = ref<RulesPanelTab>('rules')
const rulesModalFocusRuleId = ref('')
const decisionModalOpen = ref(false)
const ruleCounts = ref<{ profiles: number; rules: number } | null>(null)
const announcement = ref('')
const selectedQuery = ref('')
const credentialQuery = ref('')
const conflict = ref(false)
const conflictLatest = ref<ModelRouteDetail | null>(null)
const conflictLoading = ref(false)
const conflictError = ref('')
const policyConflict = ref(false)
const policyConflictLatest = ref<ModelRoutingPolicy | null>(null)
const policyConflictLoading = ref(false)
const policyConflictError = ref('')
const draggedEntryKey = ref('')
const dragOverEntryKey = ref('')
const editingPositionKey = ref('')
const editingPositionValue = ref<string | number>('')
const recentlyMovedKey = ref('')
const onlySelectableAvailable = ref(false)
const mobilePane = ref<'selected' | 'add'>('selected')
const clientKeys = ref<ClientKey[]>([])
const clientKeysLoading = ref(true)
const clientKeysError = ref('')
const perspectiveKeyId = ref('')
const now = ref(Date.now())
let expiryTimer: ReturnType<typeof setTimeout> | undefined
let highlightTimer: ReturnType<typeof setTimeout> | undefined
let listGeneration = 0
let detailGeneration = 0
let effectiveGeneration = 0
let disposed = false
let searchTimer: ReturnType<typeof setTimeout> | undefined
const root = ref<HTMLElement | null>(null)

function identity(entry: ModelRouteIdentity): ModelRouteIdentity {
  return { channelId: entry.channelId, credentialType: entry.credentialType, credentialId: entry.credentialId }
}
function entryKey(entry: ModelRouteIdentity): string {
  return JSON.stringify([entry.channelId, entry.credentialType, entry.credentialId])
}
function orderSnapshot(items: ModelRouteIdentity[]): string {
  return JSON.stringify(items.map(identity))
}
function cloneEntries(items: ModelRouteCredential[]): ModelRouteCredential[] {
  return items.map(entry => ({ ...entry, upstreamModels: [...entry.upstreamModels], protocols: [...entry.protocols] }))
}
function savedManualEntries(value: ModelRouteDetail): ModelRouteCredential[] {
  return cloneEntries(value.manualEntries ?? ((value.mode || 'manual') === 'manual' ? value.entries : []))
}
function errorMessage(cause: unknown): string {
  return cause instanceof Error ? cause.message : String(cause)
}
const ROUTE_PROTOCOL_LABELS: Record<string, string> = {
  chat_completions: 'Chat',
  responses: 'Responses',
  messages: 'Messages',
  gemini: 'Gemini',
}
function formatRouteProtocols(protocols: string[]): string {
  return protocols.length
    ? protocols.map(item => ROUTE_PROTOCOL_LABELS[item] || item).join(' / ')
    : '未配置'
}
function credentialLabel(entry: ModelRouteCredential): string {
  return `${entry.channelName || entry.channelId} / ${entry.credentialName || entry.credentialId}`
}
const unavailableReasons: Record<string, string> = {
  channel_missing: '渠道已删除或不存在。',
  credential_missing: '凭据已删除或不存在。',
  channel_disabled: '渠道已停用，请先启用渠道。',
  credential_disabled: '凭据已停用或需要重新授权。',
  model_unsupported: '凭据未授权此模型，或模型映射已变更。',
  protocol_unsupported: '渠道与凭据没有共同支持的协议。',
}
function unavailableReason(entry: ModelRouteCredential): string {
  return entry.reason ? unavailableReasons[entry.reason] || entry.reason : '凭据当前不可用，请在渠道中检查配置。'
}
function modelStatus(model: ModelRouteSummary): string {
  if (!model.status) return !model.configured ? '待配置' : model.entryCount ? '已配置' : '无路由凭据'
  if (model.status === 'disabled') return '已停用'
  if (model.status === 'model_removed') return '模型已移除'
  if (model.status === 'pending') return '待配置'
  if (model.status === 'no_credentials') return '无可用凭据'
  if (model.mode === 'auto') return '自动'
  if (model.mode === 'rules') return '规则'
  if (model.mode === 'augment') return '规则+手动'
  return '手动'
}

/** 调用方视角只影响展示，仍以全局模型路由为数据源。 */
const perspectiveKey = computed(() => {
  const key = clientKeys.value.find(item => item.id === perspectiveKeyId.value)
  return key && isPreviewableClientKey(key) ? key : null
})
const perspectivePolicy = computed<ClientKeyAccessPolicy | null>(() => perspectiveKey.value?.accessPolicy ?? null)
const perspectiveActive = computed(() => perspectivePolicy.value != null)
function isPreviewableClientKey(key: ClientKey, at: number = now.value): boolean {
  return key.revokedAt == null && key.enabled && (key.expiresAt == null || key.expiresAt > at)
}
const selectableClientKeys = computed(() => clientKeys.value
  .filter(key => isPreviewableClientKey(key))
  .sort((a, b) => a.name.localeCompare(b.name) || a.keyPrefix.localeCompare(b.keyPrefix)))

/** 到期不是响应式变化；在最近的密钥到期时刷新过滤并清除已失效视角。 */
function scheduleNextExpiry(): void {
  clearTimeout(expiryTimer)
  const current = Date.now()
  now.value = current
  const expiries = clientKeys.value
    .map(key => key.expiresAt)
    .filter((value): value is number => value != null && value > current)
  const next = expiries.length ? Math.min(...expiries) : null
  if (next == null) return
  expiryTimer = setTimeout(() => {
    now.value = Date.now()
    scheduleNextExpiry()
  }, Math.max(next - current + 20, 20))
}

function modelScopeReason(modelId: string): string {
  const policy = perspectivePolicy.value
  if (!policy) return ''
  if (policy.models.mode === 'allowlist' && !policy.models.ids.includes(modelId)) return '调用方未允许该模型'
  if (policy.models.mode === 'denylist' && policy.models.ids.includes(modelId)) return '调用方模型黑名单'
  return ''
}

function credentialScopeReason(entry: ModelRouteCredential): string {
  const policy = perspectivePolicy.value
  if (!policy) return ''
  const modelReason = modelScopeReason(selectedModelId.value)
  if (modelReason) return modelReason
  if (!channelAllowedByPolicy(policy, entry.channelId)) {
    return policy.channels.mode === 'allowlist' ? '调用方未允许该渠道' : '调用方渠道黑名单'
  }
  if (entry.credentialType === 'static') {
    if (staticKeyEffective(policy, { channelId: entry.channelId, keyId: entry.credentialId })) return ''
    return policy.channelKeys.mode === 'allowlist' ? '调用方未允许该静态密钥' : '调用方静态密钥黑名单'
  }
  return '路由凭据不可用'
}

/** 视角预览读取已保存路由；若已拉取冲突最新版则优先使用，避免把旧版本标成“全局”。 */
const viewEntries = computed(() => {
  if (perspectiveActive.value) {
    if (conflict.value && conflictLatest.value) return conflictLatest.value.entries
    return detail.value?.entries ?? []
  }
  return mode.value === 'manual' || mode.value === 'augment' ? entries.value : detail.value?.entries ?? []
})

const perspectiveUsableCount = computed(() =>
  viewEntries.value.filter(entry => entry.selectable && !credentialScopeReason(entry)).length)

function onPerspectiveSelect(event: Event): void {
  const select = event.target as HTMLSelectElement
  if (select.value) {
    const key = clientKeys.value.find(item => item.id === select.value)
    if (!key || !isPreviewableClientKey(key)) {
      select.value = perspectiveKeyId.value
      return
    }
  }
  perspectiveKeyId.value = select.value
}

async function loadClientKeys() {
  clientKeysLoading.value = true
  clientKeysError.value = ''
  try {
    const value = await api.listClientKeys()
    if (disposed) return
    clientKeys.value = value
    scheduleNextExpiry()
    if (perspectiveKeyId.value && !value.some(key => key.id === perspectiveKeyId.value && isPreviewableClientKey(key))) {
      perspectiveKeyId.value = ''
    }
  } catch (cause) {
    if (!disposed) clientKeysError.value = errorMessage(cause)
  } finally {
    if (!disposed) clientKeysLoading.value = false
  }
}

function matchesCredentialQuery(entry: ModelRouteCredential, search: string): boolean {
  if (!search) return true
  return [entry.channelName, entry.credentialName, entry.channelId, entry.credentialId, ...entry.upstreamModels, ...entry.protocols]
    .join(' ')
    .toLowerCase()
    .includes(search)
}

const sortedModels = computed(() => [...models.value].sort((a, b) => a.modelId.localeCompare(b.modelId)))
const modelIds = computed(() => sortedModels.value.map(item => item.modelId))
const manualEditable = computed(() => mode.value === 'manual' || mode.value === 'augment')
const orderDirty = computed(() => {
  if (!detail.value || !manualEditable.value) return false
  return orderSnapshot(entries.value) !== orderSnapshot(savedManualEntries(detail.value))
})
const routeDirty = computed(() => {
  if (!detail.value) return false
  const savedMode = detail.value.mode || 'manual'
  return mode.value !== savedMode || orderDirty.value
})
const policyDirty = computed(() =>
  !!detail.value?.policy && !!policyDraft.value && policySnapshot(policyDraft.value) !== policySnapshot(detail.value.policy),
)
const dirty = computed(() => routeDirty.value || policyDirty.value)
const editorBusy = computed(() => detailLoading.value || saving.value || conflictLoading.value)
const selectedKeys = computed(() => new Set(entries.value.map(entryKey)))
const selectedFilterActive = computed(() => selectedQuery.value.trim().length > 0)
const filteredViewEntries = computed(() => {
  const search = selectedQuery.value.trim().toLowerCase()
  return viewEntries.value
    .map((entry, index) => ({ entry, index }))
    .filter(({ entry }) => matchesCredentialQuery(entry, search))
})
const availableCredentials = computed(() => {
  const search = credentialQuery.value.trim().toLowerCase()
  return (detail.value?.availableCredentials ?? [])
    .filter(entry => !selectedKeys.value.has(entryKey(entry)))
    .filter(entry => !onlySelectableAvailable.value || entry.selectable)
    .filter(entry => matchesCredentialQuery(entry, search))
})
const remainingCount = computed(() => (detail.value?.availableCredentials ?? []).filter(entry => !selectedKeys.value.has(entryKey(entry))).length)
const unavailableRemainingCount = computed(() => (detail.value?.availableCredentials ?? []).filter(entry => !selectedKeys.value.has(entryKey(entry)) && !entry.selectable).length)
const canSave = computed(() => !!detail.value && !perspectiveActive.value && (dirty.value || !detail.value.configured) && !editorBusy.value && !conflict.value && !policyConflict.value)
const filteredModels = computed(() => sortedModels.value)
const matchingRules = computed(() => detail.value?.matchingRules ?? [])
const saveBarStatus = computed(() => {
  if (perspectiveActive.value) return '调用方视角为只读预览，切回全局视角后编辑'
  if (savedNotice.value) return savedNotice.value
  if (routeDirty.value && policyDirty.value) return '有未保存修改（路由配置与调度策略）'
  if (policyDirty.value) return '有未保存修改（调度策略）'
  if (routeDirty.value) return '有未保存修改'
  if (!detail.value?.configured) return '模型待配置，可添加凭据或保存空列表'
  return '当前配置未修改'
})

function clearDrag() {
  draggedEntryKey.value = ''
  dragOverEntryKey.value = ''
}

function clearPositionEdit() {
  editingPositionKey.value = ''
  editingPositionValue.value = ''
}

function clearSelectedQuery() {
  selectedQuery.value = ''
  void nextTick(() => {
    root.value?.querySelector<HTMLInputElement>('[aria-label="搜索已选凭据"]')?.focus()
  })
}

function markRecentlyMoved(key: string) {
  clearTimeout(highlightTimer)
  recentlyMovedKey.value = key
  highlightTimer = setTimeout(() => {
    recentlyMovedKey.value = ''
  }, 1400)
}

function clearPolicyConflict() {
  policyConflict.value = false
  policyConflictLatest.value = null
  policyConflictError.value = ''
  policyConflictLoading.value = false
}

function acceptDetail(value: ModelRouteDetail, preservedPolicy?: ModelRoutingPolicy | null) {
  clearDrag()
  clearPositionEdit()
  recentlyMovedKey.value = ''
  detail.value = value
  entries.value = savedManualEntries(value)
  mode.value = value.mode || 'manual'
  policyDraft.value = preservedPolicy
    ? { ...preservedPolicy }
    : value.policy
      ? { ...value.policy }
      : null
  conflict.value = false
  conflictLatest.value = null
  conflictError.value = ''
  clearPolicyConflict()
  saveError.value = ''
  savedNotice.value = ''
}

async function loadModels() {
  const generation = ++listGeneration
  listLoading.value = true
  listError.value = ''
  try {
    const page = await api.listModelRoutes({ q: query.value, offset: offset.value, limit: pageSize, status: statusFilter.value })
    if (disposed || generation !== listGeneration) return
    models.value = page.items
    total.value = page.total
    offset.value = page.offset
    if (!selectedModelId.value && page.items.length) {
      void selectModel(sortedModels.value[0].modelId)
    }
  } catch (cause) {
    if (!disposed && generation === listGeneration) listError.value = errorMessage(cause)
  } finally {
    if (!disposed && generation === listGeneration) listLoading.value = false
  }
}

async function loadDetail(modelId: string) {
  const generation = ++detailGeneration
  detailLoading.value = true
  detailError.value = ''
  try {
    const value = await api.getModelRoute(modelId)
    if (disposed || generation !== detailGeneration || modelId !== selectedModelId.value) return
    acceptDetail(value)
  } catch (cause) {
    if (!disposed && generation === detailGeneration) detailError.value = errorMessage(cause)
  } finally {
    if (!disposed && generation === detailGeneration) detailLoading.value = false
  }
}

async function selectModel(modelId: string) {
  if (saving.value || conflictLoading.value || selectedModelId.value === modelId) return
  if (dirty.value && !window.confirm('当前模型的路由或调度配置尚未保存，切换模型将丢弃修改。确定切换吗？')) return
  decisionModalOpen.value = false
  clearDrag()
  clearPositionEdit()
  recentlyMovedKey.value = ''
  mobilePane.value = 'selected'
  selectedModelId.value = modelId
  detail.value = null
  entries.value = []
  policyDraft.value = null
  selectedQuery.value = ''
  credentialQuery.value = ''
  conflict.value = false
  conflictLatest.value = null
  clearPolicyConflict()
  saveError.value = ''
  savedNotice.value = ''
  await loadDetail(modelId)
}

function changePage(delta: number) {
  if (listLoading.value) return
  offset.value = Math.max(0, offset.value + delta * pageSize)
  void loadModels()
}

function changed() {
  saveError.value = ''
  savedNotice.value = ''
}

async function focusEntry(key: string, action: string, scroll = false) {
  await nextTick()
  const row = [...(root.value?.querySelectorAll<HTMLElement>('[data-route-entry]') ?? [])].find(node => node.dataset.routeEntry === key)
  if (scroll) row?.scrollIntoView({ block: 'nearest' })
  const fallbackAction = action === 'down' ? 'up' : action === 'up' ? 'down' : ''
  const button = row?.querySelector<HTMLButtonElement>(`button[data-action="${action}"]:not(:disabled)`)
    ?? (fallbackAction ? row?.querySelector<HTMLButtonElement>(`button[data-action="${fallbackAction}"]:not(:disabled)`) : null)
    ?? row?.querySelector<HTMLButtonElement>('button:not(:disabled)')
  button?.focus()
}

function moveToPosition(target: ModelRouteIdentity, targetPosition: number, focusAction = 'up', scroll = false) {
  if (editorBusy.value || perspectiveActive.value || !manualEditable.value || entries.value.length < 2) return
  const key = entryKey(target)
  const index = entries.value.findIndex(entry => entryKey(entry) === key)
  if (index < 0) return
  const clampedPosition = Math.max(1, Math.min(entries.value.length, Math.trunc(targetPosition)))
  const destination = clampedPosition - 1
  if (destination === index) return
  const [entry] = entries.value.splice(index, 1)
  entries.value.splice(destination, 0, entry)
  changed()
  markRecentlyMoved(key)
  announcement.value = `${credentialLabel(entry)} 已移至第 ${clampedPosition} 位，共 ${entries.value.length} 个凭据。`
  void focusEntry(key, focusAction, scroll)
}

function moveEntry(target: ModelRouteIdentity, delta: -1 | 1) {
  const index = entries.value.findIndex(entry => entryKey(entry) === entryKey(target))
  if (index < 0) return
  moveToPosition(target, index + 1 + delta, delta === -1 ? 'up' : 'down')
}

async function startPositionEdit(target: ModelRouteIdentity, index: number) {
  if (editorBusy.value || perspectiveActive.value || !manualEditable.value || entries.value.length < 2) return
  const key = entryKey(target)
  editingPositionKey.value = key
  editingPositionValue.value = String(index + 1)
  await nextTick()
  const row = [...(root.value?.querySelectorAll<HTMLElement>('[data-route-entry]') ?? [])].find(node => node.dataset.routeEntry === key)
  const input = row?.querySelector<HTMLInputElement>('input[data-action="position-input"]')
  input?.focus()
  input?.select()
}

function cancelPositionEdit(target: ModelRouteIdentity) {
  if (editingPositionKey.value !== entryKey(target)) return
  clearPositionEdit()
  void focusEntry(entryKey(target), 'up')
}

function commitPositionEdit(target: ModelRouteIdentity, restoreFocus = false) {
  const key = entryKey(target)
  if (editingPositionKey.value !== key) return
  const parsed = Number.parseInt(String(editingPositionValue.value).trim(), 10)
  clearPositionEdit()
  if (!Number.isFinite(parsed)) {
    if (restoreFocus) void focusEntry(key, 'up')
    return
  }
  const clamped = Math.max(1, Math.min(entries.value.length, Math.trunc(parsed)))
  const currentIndex = entries.value.findIndex(entry => entryKey(entry) === key)
  if (currentIndex >= 0 && clamped - 1 === currentIndex) {
    if (restoreFocus) void focusEntry(key, 'up')
    return
  }
  moveToPosition(target, clamped, 'up', true)
}

function dragStart(event: DragEvent, target: ModelRouteIdentity) {
  if (editorBusy.value || perspectiveActive.value || !manualEditable.value) {
    event.preventDefault()
    return
  }
  const key = entryKey(target)
  draggedEntryKey.value = key
  dragOverEntryKey.value = key
  if (event.dataTransfer) {
    event.dataTransfer.effectAllowed = 'move'
    event.dataTransfer.setData('text/plain', key)
  }
}

function dragOver(event: DragEvent, target: ModelRouteIdentity) {
  if (editorBusy.value || perspectiveActive.value || !manualEditable.value || !draggedEntryKey.value) return
  event.preventDefault()
  if (event.dataTransfer) event.dataTransfer.dropEffect = 'move'
  dragOverEntryKey.value = entryKey(target)
}

function dropEntry(event: DragEvent, target: ModelRouteIdentity) {
  if (editorBusy.value || perspectiveActive.value || !manualEditable.value) {
    clearDrag()
    return
  }
  event.preventDefault()
  const sourceKey = draggedEntryKey.value
  const targetKey = entryKey(target)
  clearDrag()
  if (!sourceKey || sourceKey === targetKey) return
  const sourceIndex = entries.value.findIndex(entry => entryKey(entry) === sourceKey)
  const targetIndex = entries.value.findIndex(entry => entryKey(entry) === targetKey)
  if (sourceIndex < 0 || targetIndex < 0) return
  const [entry] = entries.value.splice(sourceIndex, 1)
  entries.value.splice(targetIndex, 0, entry)
  changed()
  announcement.value = `${credentialLabel(entry)} 已移至第 ${targetIndex + 1} 位，共 ${entries.value.length} 个凭据。`
  void focusEntry(sourceKey, 'up')
}

function isCompactWorkspace(): boolean {
  return typeof window !== 'undefined' && typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 1180px)').matches
}

function addEntry(entry: ModelRouteCredential) {
  if (editorBusy.value || perspectiveActive.value || !manualEditable.value || !entry.selectable || selectedKeys.value.has(entryKey(entry))) return
  const addIndex = availableCredentials.value.findIndex(item => entryKey(item) === entryKey(entry))
  entries.value.push(...cloneEntries([entry]))
  changed()
  const hiddenBySelectedFilter = !matchesCredentialQuery(entry, selectedQuery.value.trim().toLowerCase())
  announcement.value = hiddenBySelectedFilter
    ? `已添加 ${credentialLabel(entry)}，位于第 ${entries.value.length} 位；未匹配当前已选搜索条件。`
    : `已添加 ${credentialLabel(entry)}，位于第 ${entries.value.length} 位。`
  if ((isCompactWorkspace() && mobilePane.value === 'add') || hiddenBySelectedFilter) {
    void nextTick(() => {
      const buttons = [...(root.value?.querySelectorAll<HTMLButtonElement>('[data-available-credential] button:not(:disabled)') ?? [])]
      const target = buttons[Math.min(Math.max(addIndex, 0), buttons.length - 1)]
        ?? root.value?.querySelector<HTMLInputElement>('[aria-label="搜索可添加凭据"]')
      target?.focus()
    })
    return
  }
  void focusEntry(entryKey(entry), 'up')
}

function removeEntry(target: ModelRouteIdentity) {
  if (editorBusy.value || perspectiveActive.value || !manualEditable.value) return
  const targetKey = entryKey(target)
  const visibleBefore = filteredViewEntries.value
  const visibleIndex = visibleBefore.findIndex(item => entryKey(item.entry) === targetKey)
  const index = entries.value.findIndex(entry => entryKey(entry) === targetKey)
  if (index < 0) return
  if (editingPositionKey.value === targetKey) clearPositionEdit()
  const [entry] = entries.value.splice(index, 1)
  changed()
  announcement.value = `已移除 ${credentialLabel(entry)}。`
  if (!entries.value.length) {
    void nextTick(() => {
      if (selectedFilterActive.value) {
        root.value?.querySelector<HTMLInputElement>('[aria-label="搜索已选凭据"]')?.focus()
        return
      }
      if (isCompactWorkspace() && mobilePane.value === 'selected') {
        root.value?.querySelectorAll<HTMLButtonElement>('.route-mobile-tab')[1]?.focus()
        return
      }
      root.value?.querySelector<HTMLInputElement>('[aria-label="搜索可添加凭据"]')?.focus()
    })
    return
  }
  const visibleAfter = filteredViewEntries.value
  const nextVisible = visibleAfter[Math.min(Math.max(visibleIndex, 0), visibleAfter.length - 1)]?.entry
  if (nextVisible) {
    void focusEntry(entryKey(nextVisible), 'remove')
    return
  }
  void nextTick(() => {
    root.value?.querySelector<HTMLInputElement>('[aria-label="搜索已选凭据"]')?.focus()
  })
}

function resetDraft() {
  if (!detail.value || editorBusy.value || perspectiveActive.value || conflict.value || policyConflict.value) return
  if (dirty.value && !window.confirm('丢弃当前未保存的路由与调度修改？')) return
  clearPositionEdit()
  entries.value = savedManualEntries(detail.value)
  mode.value = detail.value.mode || 'manual'
  policyDraft.value = detail.value.policy ? { ...detail.value.policy } : null
  changed()
  announcement.value = '已恢复读取时的路由与调度配置。'
}

async function loadConflictLatest() {
  if (conflictLoading.value || !detail.value) return
  const modelId = selectedModelId.value
  const generation = detailGeneration
  conflictLoading.value = true
  conflictError.value = ''
  try {
    const value = await api.getModelRoute(modelId)
    if (disposed || generation !== detailGeneration || modelId !== selectedModelId.value) return
    conflictLatest.value = value
  } catch (cause) {
    if (!disposed && generation === detailGeneration) conflictError.value = errorMessage(cause)
  } finally {
    if (!disposed && generation === detailGeneration) conflictLoading.value = false
  }
}

function useLatestOrder() {
  if (!conflictLatest.value || editorBusy.value) return
  acceptDetail(conflictLatest.value)
  announcement.value = '已载入服务器最新路由顺序，原草稿已丢弃。'
}

function keepDraftOnLatestRevision() {
  const latest = conflictLatest.value
  if (!latest || editorBusy.value) return
  const wasPolicyDirty = policyDirty.value
  // Preserve order and stored references; refresh availability metadata by identity.
  const metadata = new Map([...latest.entries, ...latest.manualEntries, ...latest.availableCredentials].map(entry => [entryKey(entry), entry]))
  entries.value = entries.value.map(entry => metadata.get(entryKey(entry)) ?? { ...entry, selectable: false, reason: '该凭据已不在最新目录中，可移除后保存。' })
  if (!wasPolicyDirty) {
    policyDraft.value = latest.policy ? { ...latest.policy } : null
  }
  detail.value = latest
  conflict.value = false
  conflictLatest.value = null
  conflictError.value = ''
  saveError.value = ''
  announcement.value = '已保留草稿并采用最新版本，请检查顺序后再次保存。'
}

async function loadPolicyConflictLatest() {
  if (policyConflictLoading.value || !detail.value) return
  const modelId = selectedModelId.value
  const generation = detailGeneration
  policyConflictLoading.value = true
  policyConflictError.value = ''
  try {
    const latest = await api.getModelRoutingPolicy(modelId)
    if (disposed || generation !== detailGeneration || modelId !== selectedModelId.value || !policyConflict.value) return
    policyConflictLatest.value = latest
    if (detail.value) detail.value = { ...detail.value, policy: { ...latest } }
  } catch (cause) {
    if (!disposed && generation === detailGeneration && modelId === selectedModelId.value && policyConflict.value) {
      policyConflictError.value = errorMessage(cause)
    }
  } finally {
    if (!disposed && generation === detailGeneration && modelId === selectedModelId.value) policyConflictLoading.value = false
  }
}

function adoptLatestPolicy() {
  const latest = policyConflictLatest.value
  if (!latest || editorBusy.value) return
  if (detail.value) detail.value = { ...detail.value, policy: { ...latest } }
  policyDraft.value = { ...latest }
  clearPolicyConflict()
  saveError.value = ''
  announcement.value = '已载入服务器最新调度策略，策略草稿已丢弃。'
}

function keepPolicyDraftOnLatestRevision() {
  const latest = policyConflictLatest.value
  if (!latest || !policyDraft.value || editorBusy.value) return
  if (detail.value) detail.value = { ...detail.value, policy: { ...latest } }
  policyDraft.value = { ...policyDraft.value, revision: latest.revision }
  clearPolicyConflict()
  saveError.value = ''
  announcement.value = '已保留策略草稿并采用最新版本，请核对策略后再次保存。'
}

async function save() {
  if (!canSave.value || !detail.value) return
  const modelId = selectedModelId.value
  const generation = detailGeneration
  // 未配置模型仅在显式保存路由（含空路由）时才创建路由；仅修改策略不创建空手动路由。
  const needRouteSave = routeDirty.value || (!detail.value.configured && !policyDirty.value)
  const needPolicySave = policyDirty.value && !!policyDraft.value
  const pendingPolicy = policyDraft.value ? normalizePolicyDraft(policyDraft.value) : null
  saving.value = true
  saveError.value = ''
  savedNotice.value = ''
  let routeSaved = false
  let failed = false
  try {
    if (needRouteSave) {
      const payload = {
        modelId,
        expectedRevision: detail.value.revision,
        // 模式切换保留手动基线；entries 为空只来自用户显式清空或从未保存。
        entries: entries.value.map(identity),
        ...(mode.value !== 'manual' || (detail.value.mode && detail.value.mode !== 'manual') ? { mode: mode.value } : {}),
      }
      try {
        const value = await api.updateModelRoute(payload)
        if (disposed || generation !== detailGeneration || modelId !== selectedModelId.value) return
        routeSaved = true
        // 保留脏策略草稿关联的原始 revision，避免静默采用路由响应中的新版本。
        acceptDetail(value, needPolicySave && pendingPolicy ? { ...pendingPolicy } : undefined)
        void loadModels()
      } catch (cause) {
        if (disposed || generation !== detailGeneration || modelId !== selectedModelId.value) return
        if (cause instanceof ApiError && cause.status === 409) {
          conflict.value = true
          await loadConflictLatest()
        } else {
          saveError.value = errorMessage(cause)
        }
        failed = true
      }
    }
    if (!failed && needPolicySave && pendingPolicy) {
      try {
        // 始终使用草稿对应的 revision；并发修改由后端版本检查拒绝。
        const savedPolicy = await api.updateModelRoutingPolicy(modelId, {
          strategy: pendingPolicy.strategy,
          priorityMode: pendingPolicy.priorityMode,
          topK: pendingPolicy.topK,
          expectedRevision: pendingPolicy.revision,
        })
        if (disposed || generation !== detailGeneration || modelId !== selectedModelId.value) return
        if (detail.value) {
          detail.value = { ...detail.value, policy: savedPolicy }
        }
        policyDraft.value = { ...savedPolicy }
        clearPolicyConflict()
      } catch (cause) {
        if (disposed || generation !== detailGeneration || modelId !== selectedModelId.value) return
        if (cause instanceof ApiError && cause.status === 409) {
          policyConflict.value = true
          await loadPolicyConflictLatest()
        } else {
          const reason = errorMessage(cause)
          saveError.value = routeSaved ? `路由配置已保存，但调度策略保存失败：${reason}` : reason
        }
        failed = true
      }
    }
    if (!failed) {
      const message = routeSaved ? '模型路由已保存' : '调度策略已保存'
      savedNotice.value = message
      notify(message)
    }
  } finally {
    if (!disposed && generation === detailGeneration) saving.value = false
  }
}

function setMode(next: string): boolean {
  if (perspectiveActive.value || editorBusy.value) return false
  if (next === mode.value) return true
  if (routeDirty.value && !window.confirm('切换路由模式会丢弃当前未保存的顺序，确定继续吗？')) return false
  mode.value = next
  if (detail.value) entries.value = savedManualEntries(detail.value)
  clearPositionEdit()
  clearDrag()
  changed()
  return true
}

function onModeSelect(event: Event) {
  const select = event.target as HTMLSelectElement
  if (!setMode(select.value)) select.value = mode.value
}

function onStrategySelect(event: Event) {
  if (!policyDraft.value || perspectiveActive.value || editorBusy.value) return
  const strategy = (event.target as HTMLSelectElement).value
  policyDraft.value = normalizePolicyDraft({
    ...policyDraft.value,
    strategy,
  })
  changed()
}

function onPriorityModeSelect(event: Event) {
  if (!policyDraft.value || perspectiveActive.value || editorBusy.value) return
  const priorityMode = (event.target as HTMLSelectElement).value
  policyDraft.value = normalizePolicyDraft({
    ...policyDraft.value,
    priorityMode,
  })
  changed()
}

function onTopKInput(event: Event) {
  if (!policyDraft.value || perspectiveActive.value || editorBusy.value) return
  const raw = (event.target as HTMLInputElement).value
  policyDraft.value = {
    ...policyDraft.value,
    topK: normalizeTopK(raw === '' ? 0 : Number(raw)),
  }
  changed()
}

function convertToManual() {
  if (!detail.value || perspectiveActive.value || editorBusy.value) return
  mode.value = 'manual'
  entries.value = cloneEntries(detail.value.entries)
  changed()
  announcement.value = '已复制当前有效顺序为手动草稿，保存后生效。'
}

async function loadRoutingSettings() {
  try {
    routingSettings.value = await api.getModelRoutingSettings()
  } catch {
    routingSettings.value = null
  }
}

async function loadRuleCounts() {
  try {
    const [profilesResp, rulesResp] = await Promise.all([
      api.listModelRouteProfiles(),
      api.listModelRouteRules(),
    ])
    if (disposed) return
    ruleCounts.value = { profiles: profilesResp.items.length, rules: rulesResp.items.length }
  } catch {
    // 规则统计为增强展示，不阻塞主路由加载。
  }
}

async function refreshEffectiveRoute() {
  void loadModels()
  const current = detail.value
  if (!current) return
  const generation = ++effectiveGeneration
  try {
    const latest = await api.getModelRoute(current.modelId)
    if (disposed || generation !== effectiveGeneration || current !== detail.value) return
    if (conflict.value || (routeDirty.value && latest.revision !== current.revision)) {
      conflict.value = true
      conflictLatest.value = latest
      return
    }
    const wasPolicyDirty = policyDirty.value
    if (!routeDirty.value) {
      entries.value = savedManualEntries(latest)
      mode.value = latest.mode || 'manual'
    }
    if (!wasPolicyDirty) {
      policyDraft.value = latest.policy ? { ...latest.policy } : null
    }
    detail.value = latest
    // 只有草稿值与最新策略一致（不再有未保存修改）时才同步 revision。
    if (wasPolicyDirty && policyDraft.value && latest.policy && policySnapshot(policyDraft.value) === policySnapshot(latest.policy)) {
      policyDraft.value = { ...policyDraft.value, revision: latest.policy.revision }
    }
  } catch (cause) {
    if (!disposed && generation === effectiveGeneration && current === detail.value) notify(errorMessage(cause), 'error')
  }
}

async function toggleAutoRoute() {
  if (perspectiveActive.value || !routingSettings.value || settingsSaving.value) return
  settingsSaving.value = true
  try {
    routingSettings.value = await api.updateModelRoutingSettings({ autoRouteEnabled: !routingSettings.value.autoRouteEnabled })
    notify(routingSettings.value.autoRouteEnabled ? '已开启自动路由' : '已关闭自动路由')
    await refreshEffectiveRoute()
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    settingsSaving.value = false
  }
}

function openRulesModal(tab: RulesPanelTab = 'rules', focusRuleId = '') {
  rulesModalTab.value = tab
  rulesModalFocusRuleId.value = focusRuleId
  rulesModalOpen.value = true
}

function closeRulesModal() {
  rulesModalOpen.value = false
  rulesModalFocusRuleId.value = ''
}

function openDecisionModal() {
  decisionModalOpen.value = true
}

function closeDecisionModal() {
  decisionModalOpen.value = false
}

const writePending = computed(() => saving.value || settingsSaving.value || !!rulesModal.value?.isBusy())

function canLeave(): boolean {
  if (editorBusy.value || writePending.value) return false
  return !dirty.value || window.confirm('当前模型的路由或调度配置尚未保存，离开页面将丢弃修改。确定离开吗？')
}

defineExpose({ canLeave })

function beforeUnload(event: BeforeUnloadEvent) {
  if (!dirty.value && !writePending.value) return
  event.preventDefault()
  event.returnValue = ''
}

watch(editorBusy, busy => {
  if (busy) {
    clearDrag()
    clearPositionEdit()
  }
})
watch(manualEditable, editable => {
  if (!editable) {
    clearDrag()
    clearPositionEdit()
    mobilePane.value = 'selected'
  }
})
watch(perspectiveKeyId, () => {
  clearDrag()
  clearPositionEdit()
  if (perspectiveKeyId.value) mobilePane.value = 'selected'
})
watch(selectedQuery, () => clearPositionEdit())
watch(perspectiveKey, key => {
  if (!key && perspectiveKeyId.value) perspectiveKeyId.value = ''
})
watch(statusFilter, () => {
  listGeneration++
  offset.value = 0
  void loadModels()
})
watch(query, () => {
  clearTimeout(searchTimer)
  // Invalidate a previous page immediately, including during the debounce interval.
  listGeneration++
  listLoading.value = true
  offset.value = 0
  searchTimer = setTimeout(() => { void loadModels() }, 250)
})
onMounted(() => {
  void loadModels()
  void loadClientKeys()
  void loadRoutingSettings()
  void loadRuleCounts()
  window.addEventListener('beforeunload', beforeUnload)
})
onBeforeUnmount(() => {
  disposed = true
  listGeneration++
  detailGeneration++
  clearTimeout(searchTimer)
  clearTimeout(expiryTimer)
  clearTimeout(highlightTimer)
  window.removeEventListener('beforeunload', beforeUnload)
})
</script>

<template>
  <section ref="root" class="model-routes-view" aria-label="模型路由配置">
    <div class="panel route-perspective" role="group" aria-label="调用方视角与全局路由设置">
      <div class="route-perspective-main">
        <label class="route-perspective-select">
          <span>查看视角</span>
          <select :value="perspectiveKeyId" aria-label="调用方视角" :disabled="clientKeysLoading" @change="onPerspectiveSelect">
            <option value="">全局模型路由（可编辑）</option>
            <option v-for="key in selectableClientKeys" :key="key.id" :value="key.id">
              {{ key.name }} · {{ key.keyPrefix }}
            </option>
          </select>
        </label>
        <button type="button" class="icon-button" aria-label="刷新调用方密钥" :disabled="clientKeysLoading" @click="loadClientKeys">
          <Icon name="refresh" :size="14" />
        </button>
        <span v-if="clientKeysLoading" class="muted small" role="status">正在读取调用方密钥…</span>
        <template v-else-if="clientKeysError">
          <span class="text-danger small">{{ clientKeysError }}</span>
          <button type="button" class="button ghost mini" @click="loadClientKeys">重试</button>
        </template>
        <template v-else-if="perspectiveActive">
          <span class="badge warning">只读视角</span>
          <span class="route-perspective-summary small" aria-live="polite">
            {{ selectedModelId
              ? `${selectedModelId}：全局 ${viewEntries.length} 条，当前视角可用 ${perspectiveUsableCount} 条`
              : '选择一个模型，查看该调用方实际可用的路由凭据' }}
          </span>
        </template>
        <span
          v-else
          class="route-perspective-summary muted small"
          title="全局模式：保存会修改所有调用方共用的模型路由。"
          aria-live="polite"
        >
          全局模式
        </span>
      </div>

      <div class="route-global-actions">
        <div class="route-auto-control">
          <label class="route-auto-toggle" :class="{ 'is-disabled': perspectiveActive || settingsSaving || !routingSettings }">
            <input
              type="checkbox"
              :checked="routingSettings?.autoRouteEnabled === true"
              :disabled="perspectiveActive || settingsSaving || !routingSettings"
              @change="toggleAutoRoute"
            />
            <span>自动路由</span>
          </label>
          <InfoPopover label="自动路由说明">
            <template #trigger><Icon name="info" :size="14" /></template>
            <p class="route-popover-copy">开启后，没有手动路由的模型会按渠道/密钥优先级自动生成候选；新模型和密钥自动生效。</p>
          </InfoPopover>
        </div>

        <button
          type="button"
          class="button ghost mini route-rules-trigger"
          @click="openRulesModal('rules')"
        >
          <Icon name="layers" :size="14" />
          <span>路由模板与规则</span>
          <span v-if="ruleCounts" class="route-rules-count" :title="`${ruleCounts.profiles} 个模板，${ruleCounts.rules} 条规则`">
            {{ ruleCounts.profiles }}/{{ ruleCounts.rules }}
          </span>
        </button>
      </div>
    </div>

    <aside class="panel route-models" aria-labelledby="route-models-heading">
      <div class="route-panel-head">
        <div><h2 id="route-models-heading">对外模型</h2><p class="muted small">规范 ID 与自定义对外 ID</p></div>
        <button type="button" class="icon-button" aria-label="刷新模型列表" :disabled="listLoading" @click="loadModels"><Icon name="refresh" :size="16" /></button>
      </div>
      <label class="search-box route-model-search">
        <Icon name="search" :size="16" />
        <input v-model="query" type="search" aria-label="搜索对外模型" placeholder="搜索对外模型 ID" autocomplete="off" />
      </label>
      <select v-model="statusFilter" class="route-status-filter" aria-label="筛选路由状态">
        <option value="all">全部状态</option>
        <option value="active">已配置</option>
        <option value="pending">待配置</option>
        <option value="no_credentials">无可用凭据</option>
        <option value="disabled">已停用</option>
        <option value="model_removed">模型已移除</option>
      </select>
      <ErrorState v-if="listError" :message="listError" title="模型列表读取失败" :busy="listLoading" @retry="loadModels" />
      <p v-if="listLoading" class="route-empty muted" role="status">正在读取模型…</p>
      <template v-else-if="!listError">
        <p v-if="!models.length" class="route-empty muted" role="status">
          {{ query.trim() || statusFilter !== 'all' ? '没有匹配的模型，请调整搜索或状态筛选。' : '还没有对外模型，请先在渠道中授权模型。' }}
        </p>
        <ul v-else class="route-model-list" aria-label="对外模型列表">
          <li v-for="model in filteredModels" :key="model.modelId">
            <button
              type="button"
              class="route-model"
              :class="{ 'is-selected': selectedModelId === model.modelId, 'is-scope-denied': !!modelScopeReason(model.modelId) }"
              :aria-current="selectedModelId === model.modelId ? 'true' : undefined"
              :disabled="saving || conflictLoading"
              :data-model-id="model.modelId"
              @click="selectModel(model.modelId)"
            >
              <strong>{{ model.modelId }}</strong>
              <span class="route-model-meta">
                <span class="badge" :class="modelRouteStatusTone(model)">{{ modelStatus(model) }}</span>
                <span v-if="modelScopeReason(model.modelId)" class="badge warning">调用方拒绝</span>
                <span>{{ model.entryCount }} 个已选 · {{ perspectiveActive ? `全局 ${model.availableCount} 个可选` : `${model.availableCount} 个可选` }}</span>
              </span>
            </button>
          </li>
        </ul>
        <div class="route-pagination">
          <span class="muted small">共 {{ total }} 个<span v-if="total"> · {{ offset + 1 }}–{{ offset + models.length }}</span></span>
          <div v-if="total > models.length || offset > 0">
            <button type="button" class="button ghost mini" aria-label="上一页模型" :disabled="offset === 0" @click="changePage(-1)">上一页</button>
            <button type="button" class="button ghost mini" aria-label="下一页模型" :disabled="offset + models.length >= total" @click="changePage(1)">下一页</button>
          </div>
        </div>
      </template>
    </aside>

    <section class="panel route-editor" aria-labelledby="route-editor-heading" :aria-busy="detailLoading || saving">
      <div class="route-panel-head">
        <div>
          <h2 id="route-editor-heading">{{ selectedModelId || '凭据顺序' }}</h2>
          <p class="muted small">{{ detail ? routeModeHint(mode) : '按列表顺序尝试凭据；同一凭据的多个上游模型一起排序。' }}</p>
        </div>
        <div v-if="detail" class="route-head-controls">
          <label class="route-compact-select route-mode-select">
            <span>路由模式</span>
            <select :value="mode" aria-label="路由模式" :disabled="perspectiveActive || editorBusy" @change="onModeSelect">
              <option v-for="option in ROUTE_MODE_OPTIONS" :key="option.value" :value="option.value">{{ option.label }}</option>
            </select>
          </label>
          <button
            v-if="mode !== 'manual'"
            type="button"
            class="button ghost mini"
            data-action="copy-manual"
            :disabled="perspectiveActive || editorBusy"
            @click="convertToManual"
          >
            复制为手动
          </button>
          <button type="button" class="button ghost mini route-decision-trigger" @click="openDecisionModal">
            <Icon name="eye" :size="14" />
            <span>路由决策</span>
          </button>
          <span class="badge neutral">版本 {{ detail.revision }}</span>
        </div>
      </div>

      <div v-if="detail && (policyDraft || matchingRules.length)" class="route-config-bar" role="group" aria-label="调度策略与命中规则">
        <div v-if="policyDraft" class="route-policy-controls" role="group" aria-label="调度策略">
          <label class="route-compact-select">
            <span>调度</span>
            <select :value="policyDraft.strategy" aria-label="调度策略" :disabled="perspectiveActive || editorBusy" @change="onStrategySelect">
              <option v-for="option in ROUTING_STRATEGY_OPTIONS" :key="option.value" :value="option.value" :title="option.hint">
                {{ option.label }}
              </option>
            </select>
          </label>
          <label class="route-compact-select">
            <span>优先级</span>
            <select :value="policyDraft.priorityMode" aria-label="优先级模式" :disabled="perspectiveActive || editorBusy" @change="onPriorityModeSelect">
              <option
                v-for="option in PRIORITY_MODE_OPTIONS"
                :key="option.value"
                :value="option.value"
                :disabled="option.value === 'soft' && !supportsSoftPriority(policyDraft.strategy)"
              >
                {{ option.label }}
              </option>
            </select>
          </label>
          <label v-if="supportsTopK(policyDraft.strategy)" class="route-compact-select" title="自适应评分前 K 个候选按分加权随机，0 表示仅选最高分">
            <span>Top-K</span>
            <input
              :value="policyDraft.topK"
              type="number"
              min="0"
              max="100"
              aria-label="自适应 Top-K"
              class="route-topk-input"
              :disabled="perspectiveActive || editorBusy"
              @input="onTopKInput"
            />
          </label>
          <InfoPopover label="调度策略说明">
            <template #trigger><Icon name="info" :size="14" /></template>
            <p class="route-popover-copy">调度策略仅在当前已授权候选内重排，不扩大候选范围。「软权重」仅支持加权与自适应；「Top-K」为 0 时按评分最高者优先。修改后随底部「保存路由」一并保存。</p>
          </InfoPopover>
        </div>

        <div v-if="matchingRules.length" class="route-matched-rules">
          <span class="muted small">命中规则</span>
          <button
            v-for="rule in matchingRules"
            :key="rule.id"
            type="button"
            class="route-rule-chip"
            :title="`点击查看或编辑规则「${rule.name}」（优先级 ${rule.priority}）`"
            @click="openRulesModal('rules', rule.id)"
          >
            <span>{{ rule.name }}</span>
            <small>P{{ rule.priority }}</small>
          </button>
        </div>
      </div>

      <p v-if="!selectedModelId" class="route-empty muted">选择一个对外模型，配置跨渠道的凭据顺序。</p>
      <p v-else-if="detailLoading" class="route-empty muted" role="status">正在读取路由配置…</p>
      <ErrorState v-else-if="detailError" title="路由配置读取失败" :message="detailError" @retry="loadDetail(selectedModelId)" />
      <template v-else-if="detail">
        <div v-if="perspectiveActive" class="callout route-perspective-note" role="status">
          <strong>调用方视角：只读预览</strong>
          <p>当前显示「{{ perspectiveKey?.name }}」的访问范围；被排除的凭据保留全局位置并标注原因。排序、添加、移除和保存已禁用，切回全局视角后编辑。</p>
          <p v-if="conflict" class="route-scope-reason">服务器已有更新版本 {{ conflictLatest?.revision ?? '未知' }}；当前预览使用{{ conflictLatest ? '已拉取的最新版本' : '本地旧版本' }}，请切回全局视角处理冲突。</p>
        </div>
        <div v-if="conflict && !perspectiveActive" class="callout warning route-conflict" role="alert">
          <strong>路由配置已被其他管理员更新，本次未保存。</strong>
          <p>你的草稿已保留。请核对服务器最新顺序，再选择载入最新配置或保留草稿后重试。</p>
          <p v-if="conflictLoading" role="status">正在读取最新版本…</p>
          <p v-if="conflictError" class="text-danger">{{ conflictError }}</p>
          <template v-if="conflictLatest">
            <p><strong>服务器版本 {{ conflictLatest.revision }}</strong></p>
            <ol v-if="conflictLatest.entries.length" class="route-conflict-order"><li v-for="entry in conflictLatest.entries" :key="entryKey(entry)">{{ credentialLabel(entry) }}</li></ol>
            <p v-else>服务器当前未选择凭据。</p>
            <div class="route-inline-actions"><button type="button" class="button subtle mini" :disabled="editorBusy" @click="useLatestOrder">载入最新顺序，丢弃草稿</button><button type="button" class="button ghost mini" :disabled="editorBusy" @click="keepDraftOnLatestRevision">已核对，保留草稿并采用版本 {{ conflictLatest.revision }}</button></div>
          </template>
          <button v-else-if="!conflictLoading" type="button" class="button ghost mini" @click="loadConflictLatest">重新读取最新版本</button>
        </div>
        <div v-if="policyConflict && !perspectiveActive" class="callout warning route-policy-conflict" role="alert">
          <strong>调度策略已被其他管理员更新，本次未保存。</strong>
          <p>你的策略草稿已保留。请核对服务器最新策略，再选择载入最新策略或保留草稿后重试。</p>
          <p v-if="policyConflictLoading" role="status">正在读取最新策略…</p>
          <p v-if="policyConflictError" class="text-danger">{{ policyConflictError }}</p>
          <template v-if="policyConflictLatest">
            <p><strong>服务器策略版本 {{ policyConflictLatest.revision }}：{{ routingStrategyLabel(policyConflictLatest.strategy) }} · {{ priorityModeLabel(policyConflictLatest.priorityMode) }} · Top-K {{ policyConflictLatest.topK }}</strong></p>
            <div class="route-inline-actions"><button type="button" class="button subtle mini" :disabled="editorBusy" @click="adoptLatestPolicy">载入最新策略，丢弃策略草稿</button><button type="button" class="button ghost mini" :disabled="editorBusy" @click="keepPolicyDraftOnLatestRevision">已核对，保留策略草稿并采用版本 {{ policyConflictLatest.revision }}</button></div>
          </template>
          <button v-else-if="!policyConflictLoading" type="button" class="button ghost mini" @click="loadPolicyConflictLatest">重新读取最新策略</button>
        </div>

        <div v-if="!perspectiveActive && manualEditable" class="route-mobile-tabs" role="tablist" aria-label="切换已选凭据与添加凭据">
          <button type="button" role="tab" :aria-selected="mobilePane === 'selected'" class="route-mobile-tab" :class="{ 'is-active': mobilePane === 'selected' }" @click="mobilePane = 'selected'">
            {{ mode === 'augment' ? '手动凭据' : '已选凭据' }} <span class="badge neutral">{{ viewEntries.length }}</span>
          </button>
          <button type="button" role="tab" :aria-selected="mobilePane === 'add'" class="route-mobile-tab" :class="{ 'is-active': mobilePane === 'add' }" @click="mobilePane = 'add'">
            添加凭据 <span class="badge neutral">{{ remainingCount }}</span>
          </button>
        </div>

        <div class="route-workspace" :class="{ 'is-readonly': perspectiveActive || !manualEditable }">
          <div class="route-selected-pane" :class="{ 'is-mobile-hidden': !perspectiveActive && manualEditable && mobilePane !== 'selected' }">
            <div class="route-section-head">
              <div class="route-section-title">
                <h3>{{ !perspectiveActive && mode === 'augment' ? '手动凭据' : '已选凭据' }}</h3>
                <span class="route-section-count muted small" role="status" aria-atomic="true">{{ selectedFilterActive ? `匹配 ${filteredViewEntries.length} / ${viewEntries.length} 个` : `${viewEntries.length} 个` }}</span>
              </div>
              <span v-if="dirty && !perspectiveActive" class="badge warning">未保存</span>
            </div>
            <label class="search-box route-credential-search"><Icon name="search" :size="16" /><input v-model="selectedQuery" type="search" aria-label="搜索已选凭据" placeholder="搜索渠道、凭据或上游模型" autocomplete="off" /></label>
            <p v-if="perspectiveActive" class="muted small">只读视角：全局路由共 {{ viewEntries.length }} 条，当前调用方可用 {{ perspectiveUsableCount }} 条。未保存草稿会保留，切回全局后可继续编辑。</p>
            <p v-else-if="manualEditable" id="route-order-help" class="muted small">支持拖动、上移/下移/置顶，或<strong>双击序号</strong>直接修改位次（其余自动顺延）。</p>
            <p v-else class="muted small">当前显示已保存的有效顺序，只读预览。点击上方「复制为手动」后可自定义此顺序。</p>
            <div v-if="!viewEntries.length" class="route-empty route-empty-order">
              <Icon name="list" :size="25" />
              <strong>{{ perspectiveActive
                ? (detail.configured ? '该模型没有全局路由凭据' : '该模型尚未配置路由')
                : mode === 'augment' ? '尚未添加手动凭据'
                : mode === 'disabled' ? '该模型已设为停用'
                : (!detail.configured ? '待配置，请添加凭据' : '尚未选择路由凭据') }}</strong>
              <p v-if="perspectiveActive">该模型当前没有全局路由凭据。</p>
              <p v-else-if="mode === 'augment'">手动列表为空时，仍会使用匹配规则生成的凭据。</p>
              <p v-else-if="mode === 'manual'">从右侧添加凭据。空列表不会自动使用其他凭据，模型将无法接收请求。</p>
              <p v-else-if="mode === 'disabled'">保存后该模型停止接收请求，也不会对外暴露。</p>
              <p v-else>当前没有已保存的有效凭据，可在顶部「路由模板与规则」中预览规则结果。</p>
              <template v-if="selectedFilterActive">
                <p class="small" role="status">当前搜索条件已生效{{ perspectiveActive ? '。' : '，新增不匹配的凭据会被隐藏。' }}</p>
                <button type="button" class="button ghost mini" @click="clearSelectedQuery">清除搜索</button>
              </template>
            </div>
            <div v-else-if="!filteredViewEntries.length" class="route-filter-empty muted small">
              <span role="status">没有匹配的已选凭据。</span>
              <button type="button" class="button ghost mini" @click="clearSelectedQuery">清除搜索</button>
            </div>
            <ol v-else class="route-entry-list" aria-label="已选凭据顺序" :aria-describedby="!perspectiveActive && manualEditable ? 'route-order-help' : undefined">
              <li
                v-for="{ entry, index } in filteredViewEntries"
                :key="entryKey(entry)"
                class="route-entry"
                :class="{
                  'is-unavailable': !entry.selectable,
                  'is-scope-denied': !!credentialScopeReason(entry),
                  'is-dragging': draggedEntryKey === entryKey(entry),
                  'is-drag-over': dragOverEntryKey === entryKey(entry) && draggedEntryKey !== entryKey(entry),
                  'is-just-moved': recentlyMovedKey === entryKey(entry),
                }"
                :data-route-entry="entryKey(entry)"
                :draggable="!editorBusy && !perspectiveActive && manualEditable && editingPositionKey !== entryKey(entry)"
                @dragstart="dragStart($event, entry)"
                @dragover="dragOver($event, entry)"
                @drop="dropEntry($event, entry)"
                @dragend="clearDrag"
              >
                <div class="route-position-rail">
                  <span v-if="!perspectiveActive && manualEditable && !editorBusy" class="route-drag-grip" aria-hidden="true"><Icon name="grip" :size="14" /></span>
                  <input
                    v-if="editingPositionKey === entryKey(entry)"
                    v-model="editingPositionValue"
                    type="number"
                    inputmode="numeric"
                    class="route-position-input"
                    data-action="position-input"
                    :min="1"
                    :max="entries.length"
                    :aria-label="'修改 ' + credentialLabel(entry) + ' 的位次'"
                    @keydown.enter.prevent="commitPositionEdit(entry, true)"
                    @keydown.escape.prevent="cancelPositionEdit(entry)"
                    @blur="editingPositionKey === entryKey(entry) && commitPositionEdit(entry, false)"
                  />
                  <span
                    v-else
                    class="route-position"
                    :class="{ 'is-editable': !perspectiveActive && manualEditable && !editorBusy && entries.length > 1 }"
                    :title="!perspectiveActive && manualEditable && entries.length > 1 ? '双击输入目标位次（按回车确认，其余顺延）' : undefined"
                    aria-hidden="true"
                    @dblclick.stop="startPositionEdit(entry, index)"
                  >{{ index + 1 }}</span>
                </div>
                <div class="route-credential-copy">
                  <div class="route-entry-head">
                    <div class="route-credential-title">
                      <strong>{{ entry.credentialName || entry.credentialId }}</strong>
                      <span class="route-channel-tag muted small">{{ entry.channelName || entry.channelId }}</span>
                      <span class="badge neutral">静态密钥</span>
                      <span v-if="credentialOriginLabel(entry.origin) && (mode !== 'manual' || entry.origin !== 'manual')" class="badge info">{{ credentialOriginLabel(entry.origin) }}</span>
                      <span class="badge" :class="entry.selectable ? 'success' : 'warning'">{{ entry.selectable ? '可用' : '不可用' }}</span>
                      <span v-if="perspectiveActive && credentialScopeReason(entry)" class="badge warning">调用方排除</span>
                    </div>
                    <div v-if="!perspectiveActive && manualEditable" class="route-entry-actions" :aria-label="credentialLabel(entry) + '的排序与移除操作'" role="group">
                      <button type="button" class="icon-button" data-action="top" :aria-label="'置顶 ' + credentialLabel(entry)" title="置顶" :disabled="editorBusy || index === 0" @click="moveToPosition(entry, 1, 'top', true)"><Icon name="to-top" :size="16" /></button>
                      <button type="button" class="icon-button" data-action="up" :aria-label="'上移 ' + credentialLabel(entry)" title="上移" :disabled="editorBusy || index === 0" @click="moveEntry(entry, -1)"><Icon name="up" :size="18" /></button>
                      <button type="button" class="icon-button" data-action="down" :aria-label="'下移 ' + credentialLabel(entry)" title="下移" :disabled="editorBusy || index === entries.length - 1" @click="moveEntry(entry, 1)"><Icon name="down" :size="18" /></button>
                      <button type="button" class="icon-button danger" data-action="remove" :aria-label="'移除 ' + credentialLabel(entry)" title="移除" :disabled="editorBusy" @click="removeEntry(entry)"><Icon name="trash" :size="16" /></button>
                    </div>
                  </div>
                  <div class="route-credential-meta">
                    <span class="route-upstream small" :title="entry.upstreamModels.join('、') || undefined">上游模型：{{ entry.upstreamModels.join('、') || '无授权模型' }}</span>
                    <span class="muted small" :title="entry.protocols.join(' / ') || undefined">协议：{{ formatRouteProtocols(entry.protocols) }}</span>
                  </div>
                  <p v-if="!entry.selectable" class="route-reason small">{{ unavailableReason(entry) }}</p>
                  <p v-if="perspectiveActive && credentialScopeReason(entry)" class="route-scope-reason small">调用方范围：{{ credentialScopeReason(entry) }}</p>
                </div>
              </li>
            </ol>
          </div>

          <div v-if="!perspectiveActive && manualEditable" class="route-add-section" :class="{ 'is-mobile-hidden': mobilePane !== 'add' }">
            <div class="route-section-head">
              <h3>添加凭据 <span class="muted small">{{ remainingCount }} 个未选择</span></h3>
              <label v-if="unavailableRemainingCount" class="route-available-filter small">
                <input v-model="onlySelectableAvailable" type="checkbox" />
                <span>仅看可用</span>
              </label>
            </div>
            <label class="search-box route-credential-search"><Icon name="search" :size="16" /><input v-model="credentialQuery" type="search" aria-label="搜索可添加凭据" placeholder="搜索渠道、凭据或上游模型" autocomplete="off" /></label>
            <p v-if="!availableCredentials.length" class="muted small" role="status">{{ credentialQuery.trim() || onlySelectableAvailable ? '没有匹配的凭据。' : remainingCount ? '没有匹配的凭据。' : '没有更多凭据。可在渠道中配置并授权此模型。' }}</p>
            <ul v-else class="route-available-list" aria-label="可添加凭据">
              <li v-for="entry in availableCredentials" :key="entryKey(entry)" class="route-available" :data-available-credential="entryKey(entry)">
                <div class="route-available-head">
                  <div class="route-credential-title">
                    <strong>{{ entry.credentialName || entry.credentialId }}</strong>
                    <span class="route-channel-tag muted small">{{ entry.channelName || entry.channelId }}</span>
                    <span class="badge neutral">静态密钥</span>
                    <span v-if="!entry.selectable" class="badge warning">不可用</span>
                  </div>
                  <button type="button" class="button subtle mini route-available-add" :aria-label="'添加 ' + credentialLabel(entry)" :title="entry.selectable ? '添加到顺序末尾' : unavailableReason(entry)" :disabled="editorBusy || !entry.selectable" @click="addEntry(entry)"><Icon name="plus" :size="14" />添加</button>
                </div>
                <div class="route-credential-meta">
                  <span class="route-upstream small" :title="entry.upstreamModels.join('、') || undefined">上游模型：{{ entry.upstreamModels.join('、') || '无授权模型' }}</span>
                  <span class="muted small" :title="entry.protocols.join(' / ') || undefined">协议：{{ formatRouteProtocols(entry.protocols) }}</span>
                </div>
                <p v-if="!entry.selectable" class="route-reason small">{{ unavailableReason(entry) }}</p>
              </li>
            </ul>
          </div>
        </div>

        <div v-if="saveError && !perspectiveActive" class="callout danger" role="alert">{{ saveError }} 草稿已保留，可重试保存。</div>
        <div v-if="!perspectiveActive && mode === 'manual' && !entries.length && (routeDirty || !detail.configured)" class="callout warning" role="status">保存空列表后，该模型将停止接收请求。请确认不选择任何凭据。</div>
        <div v-else-if="!perspectiveActive && mode === 'disabled' && routeDirty" class="callout warning" role="status">保存后该模型将停用并停止接收请求。</div>
        <div v-else-if="!perspectiveActive && (mode === 'auto' || mode === 'rules') && routeDirty" class="callout info" role="status">
          保存后将按{{ mode === 'auto' ? '自动顺序' : '匹配的路由规则' }}动态生成路由凭据。
        </div>
        <div class="route-save-bar">
          <span class="small" role="status">{{ saveBarStatus }}</span>
          <div class="route-inline-actions">
            <button type="button" class="button ghost" :disabled="perspectiveActive || !dirty || editorBusy || conflict || policyConflict" @click="resetDraft">撤销修改</button>
            <button type="button" class="button primary" :disabled="perspectiveActive || !canSave" @click="save">{{ saving ? '保存中…' : '保存路由' }}</button>
          </div>
        </div>
      </template>
    </section>

    <ModelRouteRulesModal
      v-if="rulesModalOpen"
      ref="rulesModal"
      :model-id="selectedModelId"
      :model-ids="modelIds"
      :read-only="perspectiveActive"
      :initial-tab="rulesModalTab"
      :focus-rule-id="rulesModalFocusRuleId"
      @close="closeRulesModal"
      @changed="refreshEffectiveRoute"
      @counts="ruleCounts = $event"
    />

    <ModelRouteDecisionModal
      v-if="decisionModalOpen && detail"
      :model-id="selectedModelId"
      :detail="detail"
      :perspective="perspectiveActive"
      :dirty="dirty"
      @close="closeDecisionModal"
    />

    <span class="sr-only" aria-live="polite" aria-atomic="true">{{ announcement }}</span>
  </section>
</template>

<style scoped>
.model-routes-view { display: grid; grid-template-columns: minmax(220px, 256px) minmax(0, 1fr); grid-template-rows: auto minmax(0, 1fr); align-items: stretch; gap: 12px 14px; height: 100%; min-height: 0; min-width: 0; }
.route-models, .route-editor { min-width: 0; min-height: 0; }
.route-models { position: static; display: flex; flex-direction: column; height: 100%; padding: 14px; overflow: hidden; }
.route-editor { display: flex; flex-direction: column; height: 100%; padding: 14px 16px; overflow: hidden; }
.route-perspective { grid-column: 1 / -1; display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px 14px; padding: 8px 12px; }
.route-perspective-main { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 10px; min-width: 0; flex: 1 1 auto; }
.route-global-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 10px; flex: 0 0 auto; }
.route-auto-control { display: inline-flex; align-items: center; gap: 4px; padding: 3px 8px 3px 10px; border: 1px solid var(--glass-line); border-radius: 9px; background: var(--glass-field); min-height: 30px; }
.route-auto-toggle { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 600; color: var(--ink); cursor: pointer; user-select: none; }
.route-auto-toggle.is-disabled { opacity: .6; cursor: not-allowed; }
.route-auto-toggle input { width: auto; min-height: 0; margin: 0; accent-color: var(--brand); }
.route-rules-trigger { display: inline-flex; align-items: center; gap: 6px; }
.route-rules-count { padding: 1px 6px; border-radius: 999px; background: var(--info-soft); color: var(--brand); font-size: 10.5px; font-weight: 700; font-variant-numeric: tabular-nums; }
.route-popover-copy { margin: 0; font-size: 12px; line-height: 1.6; color: var(--ink-soft); }
.route-status-filter { margin-top: 8px; min-height: 32px; padding: 4px 28px 4px 9px; border: 1px solid var(--glass-line); border-radius: 9px; background-color: var(--glass-field); color: var(--ink); font: inherit; }
.route-head-controls { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: 6px 8px; flex: 0 0 auto; }
.route-config-bar { display: flex; flex: 0 0 auto; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px 14px; margin-bottom: 10px; padding: 7px 10px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); }
.route-policy-controls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.route-compact-select { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 600; color: var(--muted); white-space: nowrap; }
.route-compact-select select { min-height: 28px; padding: 3px 26px 3px 9px; border: 1px solid var(--glass-line); border-radius: 8px; background-color: var(--panel); color: var(--ink); font: inherit; font-weight: 500; }
.route-topk-input { width: 58px; min-height: 28px; padding: 3px 7px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--panel); color: var(--ink); font: inherit; font-weight: 500; font-variant-numeric: tabular-nums; text-align: center; }
.route-topk-input:focus { outline: none; border-color: var(--brand); box-shadow: 0 0 0 2px color-mix(in srgb, var(--brand) 18%, transparent); }
.route-matched-rules { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; min-width: 0; }
.route-rule-chip { display: inline-flex; align-items: center; gap: 5px; padding: 3px 8px; border: 1px solid color-mix(in srgb, var(--brand) 25%, var(--glass-line)); border-radius: 999px; background: var(--info-soft); color: var(--brand); font: inherit; font-size: 11px; font-weight: 600; cursor: pointer; }
.route-rule-chip small { opacity: .8; font-size: 10px; font-variant-numeric: tabular-nums; }
.route-rule-chip:hover { background: color-mix(in srgb, var(--brand) 18%, transparent); }
.route-perspective-select { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--muted); }
.route-perspective-select select { min-width: 180px; max-width: min(300px, 56vw); min-height: 30px; padding: 4px 28px 4px 9px; border: 1px solid var(--glass-line); border-radius: 9px; background-color: var(--glass-field); color: var(--ink); font: inherit; }
.route-perspective-summary { overflow-wrap: anywhere; }
.route-perspective-note { margin-bottom: 10px; flex: 0 0 auto; }
.route-perspective-note p { margin: 4px 0 0; line-height: 1.6; }
.route-model.is-scope-denied { opacity: .7; }
.route-entry.is-scope-denied { border-left: 3px solid var(--warning); padding-left: 10px; }
.route-scope-reason { color: var(--danger); }
.route-panel-head { display: flex; flex: 0 0 auto; flex-wrap: wrap; align-items: flex-start; justify-content: space-between; gap: 8px 12px; min-width: 0; margin-bottom: 10px; }
.route-panel-head > div:first-child { min-width: 0; flex: 1 1 200px; }
.route-panel-head h2 { margin: 0 0 2px; font-size: 16px; line-height: 1.4; overflow-wrap: anywhere; }
.route-panel-head p, .route-credential-copy p { margin: 2px 0 0; line-height: 1.5; overflow-wrap: anywhere; }
.route-model-search, .route-credential-search { flex: 0 0 auto; width: 100%; min-width: 0; }
.route-model-search input, .route-credential-search input { width: 0; min-width: 0; flex: 1; }
.route-model-list, .route-entry-list, .route-available-list { list-style: none; padding: 0; }
.route-model-list { display: grid; flex: 1 1 auto; align-content: start; gap: 4px; min-height: 0; max-height: none; margin: 10px -4px; padding: 0 4px; overflow-y: auto; }
.route-model { display: grid; gap: 6px; width: 100%; padding: 9px 10px; border: 1px solid transparent; border-radius: 10px; background: transparent; color: var(--ink); font: inherit; text-align: left; cursor: pointer; }
.route-model strong { overflow-wrap: anywhere; font-size: 12px; font-weight: 650; }
.route-model:hover, .route-model.is-selected { background: var(--glass-field); border-color: var(--glass-line); }
.route-model.is-selected { border-color: color-mix(in srgb, var(--brand) 36%, var(--glass-line)); box-shadow: inset 3px 0 0 var(--brand); padding-left: 11px; }
.route-model-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 5px 8px; font-size: 11px; color: var(--muted); }
.route-model-meta .badge, .route-credential-title .badge { margin: 0; font-size: 10px; }
.route-pagination { display: flex; flex: 0 0 auto; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 8px; border-top: 1px solid var(--glass-line); padding-top: 10px; }
.route-pagination > div, .route-inline-actions, .route-entry-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.route-empty { padding: 24px 6px; font-size: 13px; line-height: 1.8; }
.route-empty-order { display: grid; justify-items: center; gap: 8px; margin: 14px 0; padding: 24px 14px; border: 1px dashed var(--line-strong); border-radius: 10px; color: var(--muted); text-align: center; }
.route-empty-order strong { color: var(--ink); }
.route-empty-order p { max-width: 44ch; margin: 0; }
.route-filter-empty { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 12px; border: 1px dashed var(--line-strong); border-radius: 10px; }
.route-section-head { display: flex; flex: 0 0 auto; justify-content: space-between; align-items: center; gap: 12px; min-height: 24px; }
.route-section-title { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; min-width: 0; }
.route-section-count { font-weight: 600; }
.route-section-head h3 { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 0; font-size: 14px; }
.route-selected-pane > p, .route-workspace > .route-selected-pane > p { flex: 0 0 auto; margin: 0; line-height: 1.5; }
.route-workspace { display: grid; flex: 1 1 auto; min-height: 0; grid-template-columns: minmax(0, 1.25fr) minmax(300px, 1fr); align-items: stretch; gap: 14px; min-width: 0; }
.route-workspace.is-readonly { grid-template-columns: minmax(0, 1fr); }
.route-mobile-tabs { display: none; flex: 0 0 auto; gap: 6px; padding: 4px; margin-bottom: 10px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); }
.route-mobile-tab { flex: 1; display: inline-flex; align-items: center; justify-content: center; gap: 6px; min-height: 36px; padding: 6px 10px; border: 0; border-radius: 7px; background: transparent; color: var(--muted); font: inherit; font-size: 13px; font-weight: 600; cursor: pointer; }
.route-mobile-tab .badge { margin: 0; font-size: 11px; }
.route-mobile-tab.is-active { background: var(--panel); color: var(--ink); box-shadow: 0 1px 4px rgba(0, 0, 0, .08); }
.route-selected-pane { display: flex; flex-direction: column; gap: 8px; min-height: 0; min-width: 0; }
.route-entry-list { display: grid; flex: 1 1 auto; align-content: start; gap: 6px; min-height: 0; max-height: none; overflow-y: auto; padding-right: 4px; margin: 0; }
.route-entry { display: grid; grid-template-columns: auto minmax(0, 1fr); align-items: start; gap: 9px; padding: 9px 11px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); cursor: grab; transition: border-color .2s ease, box-shadow .2s ease; }
.route-entry-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; min-width: 0; }
.route-entry:active { cursor: grabbing; }
.route-entry.is-dragging { opacity: .58; }
.route-entry.is-drag-over, .route-entry.is-just-moved { border-color: var(--brand); box-shadow: 0 0 0 2px color-mix(in srgb, var(--brand) 22%, transparent); }
.route-entry.is-unavailable:not(.is-scope-denied) { border-left: 3px solid var(--warning); padding-left: 10px; }
.route-position-rail { display: inline-flex; align-items: center; gap: 3px; min-height: 26px; }
.route-drag-grip { display: inline-flex; align-items: center; color: var(--muted); opacity: .42; transition: opacity .15s ease; }
.route-entry:hover .route-drag-grip { opacity: .88; }
.route-position { display: grid; place-items: center; width: 26px; height: 24px; border: 1px solid var(--glass-line); border-radius: 999px; color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; user-select: none; touch-action: manipulation; }
.route-position.is-editable { cursor: pointer; }
.route-position.is-editable:hover { border-color: var(--brand); color: var(--brand); background: color-mix(in srgb, var(--brand) 8%, transparent); }
.route-position-input { width: 36px; height: 24px; padding: 0 4px; border: 1px solid var(--brand); border-radius: 8px; background: var(--surface-solid, var(--panel)); color: var(--ink); font: inherit; font-size: 12px; font-variant-numeric: tabular-nums; text-align: center; outline: none; box-shadow: 0 0 0 2px color-mix(in srgb, var(--brand) 20%, transparent); }
.route-position-input::-webkit-inner-spin-button, .route-position-input::-webkit-outer-spin-button { -webkit-appearance: none; margin: 0; }
.route-credential-copy { min-width: 0; display: grid; gap: 5px; }
.route-credential-title { display: flex; flex: 1 1 auto; flex-wrap: wrap; align-items: center; gap: 4px 6px; min-width: 0; min-height: 24px; }
.route-credential-title strong { font-size: 13px; overflow-wrap: anywhere; }
.route-channel-tag { font-size: 12px; overflow-wrap: anywhere; }
.route-credential-meta { display: flex; flex-wrap: wrap; align-items: baseline; gap: 3px 12px; min-width: 0; line-height: 1.45; }
.route-credential-meta > span { min-width: 0; overflow-wrap: anywhere; }
.route-upstream { color: var(--ink); }
.route-reason { color: var(--warning); }
.route-entry-actions { flex: 0 0 auto; flex-wrap: nowrap; gap: 3px; }
.route-entry-actions .icon-button { width: 26px; height: 26px; touch-action: manipulation; }
.route-add-section { display: flex; flex-direction: column; gap: 8px; min-height: 0; min-width: 0; padding-left: 14px; border-left: 1px solid var(--glass-line); }
.route-available-filter { display: inline-flex; align-items: center; gap: 5px; color: var(--muted); cursor: pointer; user-select: none; }
.route-available-filter input { margin: 0; accent-color: var(--brand); }
.route-available-list { display: grid; flex: 1 1 auto; align-content: start; gap: 6px; min-height: 0; max-height: none; overflow-y: auto; padding-right: 4px; margin: 0; }
.route-available { display: grid; gap: 5px; padding: 9px 11px; border: 1px solid var(--glass-line); border-radius: 9px; background: var(--glass-field); }
.route-available-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; min-width: 0; }
.route-available-add { flex: 0 0 auto; min-height: 26px; padding: 3px 9px; }
.route-save-bar { position: static; flex: 0 0 auto; z-index: 4; display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; margin: 10px -16px -14px; padding: 10px 16px; border-top: 1px solid var(--glass-line); border-radius: 0 0 14px 14px; background: var(--popover-surface, var(--panel)); backdrop-filter: blur(18px); -webkit-backdrop-filter: blur(18px); }
.route-save-bar > span { color: var(--muted); }
.route-conflict, .route-policy-conflict { flex: 0 0 auto; margin-bottom: 12px; }
.route-conflict p, .route-policy-conflict p { line-height: 1.7; }
.route-conflict-order { padding-left: 22px; overflow-wrap: anywhere; line-height: 1.8; }
.route-model:focus-visible, .route-entry-actions button:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; }
.route-model:disabled { cursor: wait; opacity: .65; }
.route-entry-actions button:disabled { opacity: .4; cursor: not-allowed; }
.route-entry[draggable="false"] { cursor: default; }
.sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden; clip: rect(0, 0, 0, 0); white-space: nowrap; border: 0; }
@media (max-width: 1180px) { .route-mobile-tabs { display: flex; } .route-workspace { grid-template-columns: minmax(0, 1fr); } .route-selected-pane.is-mobile-hidden, .route-add-section.is-mobile-hidden { display: none; } .route-add-section { padding-left: 0; border-left: none; } .route-entry-list, .route-available-list { max-height: min(52dvh, 440px); } }
@media (max-width: 1000px) { .model-routes-view { grid-template-columns: minmax(210px, 250px) minmax(0, 1fr); gap: 12px; } .route-entry { grid-template-columns: auto minmax(0, 1fr); align-items: start; } .route-entry-actions { grid-column: 2; justify-self: end; } }
@media (max-width: 900px) { .model-routes-view { flex: 0 0 auto; height: auto; min-height: auto; } .route-models, .route-editor { height: auto; min-height: auto; overflow: visible; } .route-workspace, .route-selected-pane, .route-add-section { flex: 0 0 auto; min-height: auto; } .route-entry-list, .route-available-list { flex: 0 0 auto; min-height: auto; max-height: min(52dvh, 440px); } }
@media (max-width: 760px) { .model-routes-view { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto; height: auto; } .route-models, .route-editor { flex: 0 0 auto; height: auto; min-height: auto; overflow: visible; padding: 14px; } .route-model-list { flex: 0 0 auto; min-height: auto; max-height: 160px; } .route-panel-head { margin-bottom: 12px; } .route-perspective-select { flex: 1 1 200px; min-width: 0; } .route-perspective-select select { flex: 1; min-width: 0; max-width: none; min-height: 40px; font-size: 16px; } .route-perspective-summary { flex-basis: 100%; margin-left: 0; } .route-global-actions { width: 100%; justify-content: space-between; } .route-drag-grip { display: none; } .route-entry-list, .route-available-list { flex: 0 0 auto; min-height: auto; max-height: min(46dvh, 380px); } .route-entry { padding: 8px 10px; gap: 6px 8px; } .route-entry-actions .icon-button { width: 34px; height: 34px; } .route-save-bar { position: sticky; bottom: 0; align-items: stretch; margin: 12px -14px -14px; padding: 12px 14px calc(12px + env(safe-area-inset-bottom, 0px)); } .route-save-bar > .route-inline-actions { display: grid; grid-template-columns: 1fr 1fr; width: 100%; } .route-save-bar .button { min-height: 40px; } }
@media (max-width: 640px) { .route-mobile-tab { min-height: 40px; } .route-entry-head { flex-direction: column; align-items: stretch; gap: 6px; } .route-entry-actions { justify-content: flex-end; gap: 6px; } .route-entry-actions .icon-button { width: 36px; height: 36px; } .route-position { width: 30px; height: 28px; } .route-available-head { flex-wrap: wrap; align-items: center; } .route-available .button.route-available-add { margin-left: auto; min-height: 36px; padding: 5px 12px; } }
@media (prefers-reduced-transparency: reduce) { .route-model:hover, .route-model.is-selected, .route-entry, .route-available, .route-save-bar { background: var(--panel); } }
</style>
