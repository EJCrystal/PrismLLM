<script setup lang="ts">
import ChannelPassthroughFields from './ChannelPassthroughFields.vue'
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Menu, MenuButton, MenuItem, MenuItems } from '@headlessui/vue'
import { api } from '../api'
import { notify } from '../toast'
import { clearUpstreamModelCache } from '../upstreamModelCache'
import type { ChannelQuotaSettings, QuotaProvider } from '../types/api'
import { createQuotaDraft, quotaDraftSignature, validateQuotaDraft } from '../utils/channelQuota'
import type { Channel, ChannelHealthReport, ChannelKeyState, HealthWindow, ModelDefaultPrice, ModelPrice, ProtocolProbeResult, UpstreamRequestOverrides } from '../types/api'
import { useChannelOccupancy } from '../composables/useChannelOccupancy'
import { useAutoRefresh } from '../composables/useAutoRefresh'
import { useAnchoredPanel } from '../composables/useAnchoredPanel'
import { useMediaQuery } from '../composables/useMediaQuery'
import CopyButton from './CopyButton.vue'
import Icon from './Icon.vue'
import ActionMenu from './ActionMenu.vue'
import ChannelProtocols from './ChannelProtocols.vue'
import { vScrollHint } from '../directives/scrollHint'
import Modal from './Modal.vue'
import RequestOverridesEditor from './RequestOverridesEditor.vue'
import ChannelHealthSummary from './ChannelHealthSummary.vue'
import { healthPriority } from '../utils/channelHealth'
import type { HealthLogFilter } from '../types/api'
import ChannelModelPreview from './ChannelModelPreview.vue'
import ChannelKeyEditor from './ChannelKeyEditor.vue'

const PriceEditorModal = defineAsyncComponent(() => import('./PriceEditorModal.vue'))
const DefaultPriceModal = defineAsyncComponent(() => import('./DefaultPriceModal.vue'))
const ChannelTestDrawer = defineAsyncComponent(() => import('./ChannelTestDrawer.vue'))
const ChannelKeyDisablePolicyModal = defineAsyncComponent(() => import('./ChannelKeyDisablePolicyModal.vue'))
const ChannelKeyRateLimitModal = defineAsyncComponent(() => import('./ChannelKeyRateLimitModal.vue'))
const ChannelQuotaModal = defineAsyncComponent(() => import('./ChannelQuotaModal.vue'))
const ChannelOccupancyModal = defineAsyncComponent(() => import('./ChannelOccupancyModal.vue'))
const ChannelHealthModal = defineAsyncComponent(() => import('./ChannelHealthModal.vue'))
import type { ChannelEgressProxy, ModelRouteEditTarget, ProxyBinding } from '../types/api'
import { cooldownSummaryText } from '../utils/cooldown'
import TablePlaceholder from './TablePlaceholder.vue'
import TableColumnSettings from './TableColumnSettings.vue'
import { useTableColumns } from '../composables/useTableColumns'
import ErrorState from './ErrorState.vue'
import FilterSelect from './FilterSelect.vue'
import { formatTime, formatDuration, formatRelativeTime } from '../utils/format'
import { createLatestRequestGuard, refreshUntilCurrent } from '../utils/latestRequest'
import { useAdminEvents } from '../composables/useAdminEvents'
import type { AdminEvent } from '../utils/adminEvents'
import { channelLandingUrl } from '../utils/channelDisplay'
import {
  buildProviderListItems,
  providerMatchesFilters,
  providerModelFilterOptions,
  type ProviderListItem,
} from '../utils/providerDisplay'
import type { ChannelFormDraft, OriginalModelMapping } from '../utils/channelForm'
import { buildChannelPayload, buildChannelTogglePayload, canonicalModelSnapshot, channelRoutingHint, isKeyRoutable, mergeProbedProtocols, modelProtocolSnapshot, normalizeModelProtocolList, normalizeProtocolBaseUrls, pruneModelProtocolsToChannel, removeProbeAddedProtocols, toggleModelProtocolOverride } from '../utils/channelForm'
import { channelKeyRateLimitSummary, normalizeChannelKeyRateLimit, validateChannelKeyRateLimit } from '../utils/channelKeyRateLimit'
import {
  canProbeSavedChannel,
  createRequestTracker,
  hasCredentialDraft,
  sameProtocolSelection,
  watchChannelRequestInputs,
} from '../utils/channelRequestState'
import { createRequestOverrideDrafts, normalizeRequestOverrides, requestOverrideDraftSnapshot } from '../utils/requestOverrides'
import type { ChannelKeyRateLimitDraft } from '../utils/channelKeyRateLimit'
import type { ChannelKeyEditorDraft } from '../types/channelEditor'
import { keyStateBadge, keyStateTone } from '../utils/channelKey'
import { invalidateKeyModels, applyDiscoveredKeyModels, markKeyModelsStale, watchKeyCredentials } from '../utils/keyModels'
import {
  buildPricePrompt,
  channelPriceSummaries,
  createModelPriceIndex,
  findModelPrice,
  resolveDisplayPriceSource,
  resolveSavedChannel,
} from '../utils/modelPrice'

interface RequestOverridesEditorExpose {
  getValue: () => UpstreamRequestOverrides
  getSnapshot: () => string
}

type NewKeyOverrides = Partial<Pick<ChannelKeyEditorDraft, 'id' | 'name' | 'state' | 'stateVersion' | 'configVersion' | 'autoDisableReason' | 'autoDisableUntil' | 'probeUntil' | 'models' | 'egressProxyId' | 'autoSyncModels' | 'modelsSyncedAt' | 'dailyUsage'>> & {
  enabled?: boolean
  rateLimit?: unknown
  quota?: ChannelQuotaSettings | null
}

interface ChannelFormState extends Omit<ChannelFormDraft, 'requestOverrides' | 'authType' | 'protocolAuthTypes' | 'protocolBaseUrls'> {
  authType: string
  protocolAuthTypes: Record<string, string>
  protocolBaseUrls: Record<string, string>
  requestOverrides: UpstreamRequestOverrides
  requestPassthrough: boolean
  responsesWebSocket: boolean
  requestPassthroughHeadersText: string
}

interface ChannelTestTarget {
  channel: Channel
  model?: string
}

interface PriceEditorTarget {
  channels: Channel[]
  price: ModelPrice | null
  initialTarget: { channelId: string; modelId: string }
}

type ChannelStatusFilter = 'all' | 'enabled' | 'disabled'

interface RateLimitTarget {
  key: ChannelKeyEditorDraft
  rule: ChannelKeyRateLimitDraft & Record<string, unknown>
}

function canLeave(): boolean {
  if (saving.value || rateLimitTarget.value || defaultPriceEditor.value?.saving) return false
  return !isFormDirty.value || window.confirm('当前渠道配置尚未保存，确定放弃修改吗？')
}

function beforeUnload(event: BeforeUnloadEvent): void {
  if (!saving.value && !isFormDirty.value && !rateLimitTarget.value && !defaultPriceEditor.value?.saving) return
  event.preventDefault()
  event.returnValue = true
}
defineExpose({ canLeave })

const props = defineProps<{ pendingBinding?: ProxyBinding | ModelRouteEditTarget | null; initialHealthId?: string }>()
let pendingHealthId = props.initialHealthId
const emit = defineEmits<{ 'binding-opened': []; 'health-logs': [query: HealthLogFilter] }>()
const channels = ref<Channel[]>([])
const proxyPool = ref<ChannelEgressProxy[]>([])
const poolLoading = ref(false)
const poolError = ref('')

async function loadProxyPool() {
  const session = channelDraftSession
  poolLoading.value = true
  poolError.value = ''
  try {
    const proxies = await api.listEgressProxies()
    if (session === channelDraftSession) proxyPool.value = proxies
  } catch (cause) {
    if (session === channelDraftSession) poolError.value = errorMessage(cause)
  } finally {
    if (session === channelDraftSession) poolLoading.value = false
  }
}
const relativeNow = ref(Date.now())
const relativeRefreshMs = ref(60_000)
const autoRefreshOptions = [
  { label: '实时推送', value: -1 },
  { label: '关闭', value: 0 },
  { label: '每 5 秒', value: 5_000 },
  { label: '每 10 秒', value: 10_000 },
  { label: '每 30 秒', value: 30_000 },
] as const
const autoRefreshStorageKey = 'prism-llm.channels.autoRefreshIntervalMs'
function readAutoRefreshInterval(): number {
  try {
    const stored = localStorage.getItem(autoRefreshStorageKey)
    const interval = stored === null ? -1 : Number(stored)
    return autoRefreshOptions.some(option => option.value === interval) ? interval : -1
  } catch {
    return -1
  }
}
const autoRefreshInterval = ref(readAutoRefreshInterval())
const realtimeEnabled = computed(() => autoRefreshInterval.value === -1)
const { connected: realtimeConnected, active: realtimeActive } = useAdminEvents(realtimeEnabled, receiveAdminEvent)
const automaticRefreshEnabled = computed(() => autoRefreshInterval.value > 0 || (realtimeEnabled.value && realtimeActive.value))
const listRefreshMs = computed(() => realtimeEnabled.value ? (realtimeActive.value ? (realtimeConnected.value ? 30_000 : 5_000) : 0) : autoRefreshInterval.value)
const activeRelativeRefreshMs = computed(() => automaticRefreshEnabled.value ? relativeRefreshMs.value : 0)
const { anchor: refreshMenuAnchor, panelStyle: refreshMenuStyle, place: placeRefreshMenu } = useAnchoredPanel(220, 300)
function setAutoRefreshInterval(interval: number): void {
  autoRefreshInterval.value = interval
  try {
    localStorage.setItem(autoRefreshStorageKey, String(interval))
  } catch {}
}
const expandedModelChannelIds = ref<string[]>([])
function modelsExpanded(channelId: string): boolean {
  return expandedModelChannelIds.value.includes(channelId)
}
function toggleModels(channelId: string): void {
  expandedModelChannelIds.value = modelsExpanded(channelId)
    ? expandedModelChannelIds.value.filter(id => id !== channelId)
    : [...expandedModelChannelIds.value, channelId]
}
let listRevision = 0
let listDisposed = false
const healthWindow: HealthWindow = '24h'
const healthRefreshMs = ref(30_000)
const activeHealthRefreshMs = computed(() => automaticRefreshEnabled.value ? healthRefreshMs.value : 0)
const healthReport = ref<ChannelHealthReport | null>(null)
const healthDisplayReport = ref<ChannelHealthReport | null>(null)
const healthTarget = ref<Channel | null>(null)
const healthLoading = ref(false)
const healthError = ref('')
let healthRevision = 0
let nextEventRefreshAt = 0
let eventRefreshTimer: ReturnType<typeof setTimeout> | undefined
let healthController: AbortController | null = null
const healthByChannel = computed(() => new Map(healthReport.value?.window === healthWindow ? healthReport.value.channels.map(row => [row.channelId, row]) : []))
const healthDisplayByChannel = computed(() => new Map(healthDisplayReport.value?.window === healthWindow ? healthDisplayReport.value.channels.map(row => [row.channelId, row]) : []))
const {
  occupancy, occupancyTarget, occupancyLoading, occupancyError, occupancyByChannel,
  channelConcurrent, channelOccupancyLabel, channelKeyConcurrent, channelOccupancyTitle,
  loadOccupancy, openOccupancy, closeOccupancy, updateOccupancy,
} = useChannelOccupancy(automaticRefreshEnabled, realtimeConnected)
const cooldownNow = ref(Date.now())
let cooldownTimer: ReturnType<typeof setInterval> | null = null
let cooldownRefreshAt = 0
/** 只在报告变化时查找最近到期时间，忽略已恢复渠道残留的时间戳。 */
const nextCooldownExpiry = computed(() => {
  let next: number | null = null
  for (const row of healthReport.value?.channels ?? []) {
    if ((row.coolingCandidates ?? 0) <= 0 || row.cooldownUntil == null) continue
    if (next == null || row.cooldownUntil < next) next = row.cooldownUntil
  }
  return next
})
function syncCooldownTimer() {
  const cooling = automaticRefreshEnabled.value && nextCooldownExpiry.value != null
  if (cooling && cooldownTimer == null) {
    cooldownTimer = setInterval(() => {
      if (document.hidden || !automaticRefreshEnabled.value) return
      const now = Date.now()
      cooldownNow.value = now
      const nextExpiry = nextCooldownExpiry.value
      // 最近一次冷却到期后重新拉取报告，避免列表长期停留在旧状态；限制刷新频率避免时钟偏快时每秒重复请求。
      // 健康度读取失败时交给 30 秒轮询重试，避免按冷却到期节奏放大失败请求。
      if (nextExpiry != null && now >= nextExpiry && !healthLoading.value && !healthError.value && now - cooldownRefreshAt >= 10_000) {
        cooldownRefreshAt = now
        loadHealth()
      }
    }, 1000)
  } else if (!cooling && cooldownTimer != null) {
    clearInterval(cooldownTimer)
    cooldownTimer = null
  }
}
watch(automaticRefreshEnabled, () => syncCooldownTimer())
function channelCooldownText(channel: Channel): string {
  return cooldownSummaryText(healthByChannel.value.get(channel.id), cooldownNow.value)
}
function channelCooldownTitle(channel: Channel): string {
  const row = healthByChannel.value.get(channel.id)
  if (!row || (row.coolingCandidates ?? 0) <= 0) return ''
  const until = row.cooldownUntil ? `，最近恢复 ${formatTime(row.cooldownUntil)}` : ''
  return `${channel.name}：${row.coolingCandidates}/${row.totalCandidates ?? 0} 个候选冷却${until}；点击查看详情`
}
function channelP95Text(channel: Channel): string {
  const p95 = healthByChannel.value.get(channel.id)?.metrics.p95FirstTokenMs
  return p95 != null ? formatDuration(p95) : '暂无数据'
}
function channelAutoDisabledCount(channel: Channel): number {
  return (channel.keys ?? []).filter((key) => key.state === 'AUTO_PERMANENT' || key.state === 'AUTO_TEMPORARY').length
}
const expandedMobileChannelIds = ref<string[]>([])
function mobileDetailsOpen(channelId: string): boolean {
  return expandedMobileChannelIds.value.includes(channelId)
}
function toggleMobileDetails(channelId: string): void {
  expandedMobileChannelIds.value = mobileDetailsOpen(channelId)
    ? expandedMobileChannelIds.value.filter((id) => id !== channelId)
    : [...expandedMobileChannelIds.value, channelId]
}
function openHealthAction(action: 'test' | 'policy' | 'edit', keyId?: string) {
  const channel = healthTarget.value
  if (!channel) return
  onCloseHealthModal(true)
  if (action === 'test') openTestDrawer(channel)
  else if (action === 'policy') keyDisablePolicyTarget.value = channel
  else {
    openEdit(channel, keyId)
    activeFormSection.value = 'keys'
  }
}
function onCloseHealthModal(changed = false) {
  healthTarget.value = null
  if (changed) void loadHealth(true)
}
async function loadHealth(force = false) {
  healthController?.abort()
  const controller = new AbortController()
  healthController = controller
  const timer = setTimeout(() => { controller.abort() }, 15_000)
  const request = ++healthRevision
  healthLoading.value = true
  try {
    const result = await api.getChannelHealth(healthWindow, { signal: controller.signal }, force ? 'refresh' : 'compact')
    if (request === healthRevision) {
      healthReport.value = result
      healthDisplayReport.value = result
      healthError.value = ''
      // 关闭自动刷新时没有秒级计时器；报告加载后校准时钟，避免冷却倒计时停留在页面打开时刻。
      cooldownNow.value = Date.now()
      syncCooldownTimer()
    }
  } catch (cause) {
    if (request === healthRevision) {
      healthReport.value = null
      healthError.value = controller.signal.aborted ? '读取渠道健康度超时，请重试' : errorMessage(cause)
      syncCooldownTimer()
    }
  } finally {
    clearTimeout(timer)
    if (healthController === controller) healthController = null
    if (request === healthRevision) {
      nextEventRefreshAt = Date.now() + 5_000
      healthLoading.value = false
    }
  }
}
onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', beforeUnload)
  listDisposed = true
  clearTimeout(eventRefreshTimer)
  healthRevision++
  healthController?.abort()
  healthController = null
  listRevision++
  priceController?.abort()
  if (cooldownTimer != null) clearInterval(cooldownTimer)
})
const prices = ref<ModelPrice[]>([])
const defaultPriceEditor = ref<InstanceType<typeof DefaultPriceModal> | null>(null)
const defaultPrices = ref<ModelDefaultPrice[]>([])
let priceController: AbortController | null = null
let priceRead: Promise<void> | null = null
let defaultsValid = false
const pricesReady = ref(false)
const priceError = ref('')
const priceEditor = ref<PriceEditorTarget | null>(null)
const showDefaultPrices = ref(false)
const testTarget = ref<ChannelTestTarget | null>(null)
const overrideEditor = ref<RequestOverridesEditorExpose | null>(null)
const overrideRevision = ref(0)
const keyDisablePolicyTarget = ref<Channel | null>(null)
const rateLimitTarget = ref<RateLimitTarget | null>(null)
const quotaTarget = ref<Channel | null>(null)
const quotaProviders = ref<QuotaProvider[]>([])
const quotaProvidersLoading = ref(false)
const quotaProvidersError = ref('')
async function loadQuotaProviders() {
  if (quotaProvidersLoading.value) return
  quotaProvidersLoading.value = true
  quotaProvidersError.value = ''
  try { quotaProviders.value = await api.listQuotaProviders() }
  catch (cause) { quotaProvidersError.value = errorMessage(cause) }
  finally { quotaProvidersLoading.value = false }
}
const formSnapshot = ref('')
const isFormDirty = computed(() => {
  if (!showForm.value) return false
  overrideRevision.value
  return formSnapshot.value !== channelFormSnapshot()
})
function channelFormSnapshot(useEditor = true): string {
  return JSON.stringify({
    form: {
      name: form.name,
      baseUrl: form.baseUrl,
      authType: form.authType,
      protocolAuthTypes: form.protocolAuthTypes,
      protocolBaseUrls: normalizeProtocolBaseUrls(form.protocolBaseUrls),
      protocols: form.protocols,
      enabled: form.enabled,
      requestPassthrough: form.requestPassthrough,
      responsesWebSocket: form.responsesWebSocket,
      requestPassthroughHeadersText: form.requestPassthroughHeadersText,
      requestOverrides: useEditor && overrideEditor.value
        ? overrideEditor.value.getSnapshot()
        : requestOverrideDraftSnapshot(
            createRequestOverrideDrafts(form.requestOverrides),
            form.requestOverrides.inheritGlobal !== false,
          ),
    },
    keys: channelKeys.value.map(keyDirtySnapshot),
    canonicalModels: canonicalModelSnapshot(canonicalModels),
    modelProtocols: modelProtocolSnapshot(modelProtocols, authorizedModels.value, form.protocols),
  })
}

// 换过凭据后旧密钥的手动记录不再代表当前上游，不计入未保存修改；
// 没换凭据的密钥保留该字段，修改手动记录仍会提示未保存。
function keyDirtySnapshot(key: ChannelKeyEditorDraft) {
  return {
    id: key.id, name: key.name, credential: key.credential, state: key.state,
    stateVersion: key.stateVersion, configVersion: key.configVersion, models: key.models, rateLimit: key.rateLimit,
    autoSyncModels: key.autoSyncModels,
    egressProxyId: key.egressProxyId,
    quota: key.quota,
    ...(key.id && key.credential.trim() ? {} : { manualModels: key.manualModels }),
  }
}

function onQuotaSaved(channel: Channel) {
  const index = channels.value.findIndex((item) => item.id === channel.id)
  if (index >= 0) channels.value[index] = channel
  if (quotaTarget.value?.id === channel.id) quotaTarget.value = channel
  notify('额度查询设置已保存')
}
const pricePromptChannelId = ref<string | null>(null)
let pendingPricePromptId: string | null = null
const loading = ref(true)
const error = ref('')
const channelStatusFilter = ref<ChannelStatusFilter>('all')
const healthFilter = ref('')
const healthSortOptions = [
  { value: '', label: '默认' }, { value: 'severity', label: '异常优先' },
  { value: 'rate', label: '近 1h 成功率从低到高' }, { value: 'latency', label: '近 1h 首 token P95 从高到低' },
]
function readListPreference(key: string): string {
  try { return localStorage.getItem(key) ?? '' } catch { return '' }
}
const densityStorageKey = 'prism-llm.channels.density'
const sortStorageKey = 'prism-llm.channels.healthSort'
const compactList = ref(readListPreference(densityStorageKey) !== 'standard')
const compactColumns = useTableColumns('prism-llm.channels.compact', [
  { id: 'name', label: '提供商', width: 180, min: 174, max: 420, required: true },
  { id: 'pricing', label: '模型定价', width: 98, min: 94 },
  { id: 'health', label: '健康观测', width: 290, min: 284 },
], 130)
const standardColumns = useTableColumns('prism-llm.channels.standard', [
  { id: 'name', label: '提供商', width: 268, min: 236, max: 420, required: true },
  { id: 'protocols', label: '协议', width: 128 },
  { id: 'pricing', label: '授权模型', width: 240, min: 166 },
  { id: 'health', label: '健康观测', width: 224, min: 206 },
  { id: 'updated', label: '更新时间', width: 88, min: 82 },
], 140)
const providerColumns = computed(() => compactList.value ? compactColumns : standardColumns)
const savedSort = readListPreference(sortStorageKey)
const healthSort = ref(healthSortOptions.some(option => option.value === savedSort) ? savedSort : '')
watch(compactList, compact => {
  try { localStorage.setItem(densityStorageKey, compact ? 'compact' : 'standard') } catch {}
})
watch(healthSort, sort => {
  try { localStorage.setItem(sortStorageKey, sort) } catch {}
})
const channelModelFilter = ref('')
const channelNameFilter = ref('')
const hasChannelFilters = computed(() =>
  channelStatusFilter.value !== 'all' || !!healthFilter.value
  || !!channelModelFilter.value
  || !!channelNameFilter.value.trim(),
)
const showForm = ref(false)
const saving = ref(false)
const editingId = ref<string | null>(null)
const editingModelMappingRevision = ref<number>()
const syncingModelKeyId = ref<string | null>(null)
/** 每次打开、切换或关闭渠道草稿时递增；异步放行重试只允许作用于原草稿。 */
let channelDraftSession = 0
const probing = ref(false)
const probeResults = ref<ProtocolProbeResult[]>([])
const channelKeys = ref<ChannelKeyEditorDraft[]>([])
const selectedChannelKeyId = ref<string | null>(null)
const expandedChannelKeyId = ref<string | null>(null)
type ChannelFormSectionId = 'basic' | 'protocols' | 'keys' | 'models' | 'routing'
const activeFormSection = ref<ChannelFormSectionId>('basic')
const isMobile = useMediaQuery('(max-width: 640px)')
const mappingSearch = ref('')
const showAllMappings = ref(false)
let keyDraftSeq = 0
const canonicalModels = reactive<Record<string, string>>({})
const modelProtocols = reactive<Record<string, string[]>>({})
const originalMappings = reactive<Record<string, OriginalModelMapping>>({})
const selectedMappingModels = ref<string[]>([])
const batchProtocols = ref<string[]>([])
const probeRequests = createRequestTracker(() => {
  probing.value = false
})
const modelRequests = createRequestTracker()
let probeAddedProtocols: string[] = []

const form = reactive<ChannelFormState>({
  name: '',
  baseUrl: '',
  authType: 'bearer',
  protocolAuthTypes: {},
  protocolBaseUrls: {},
  protocols: ['chat_completions'],
  enabled: true,
  requestPassthrough: false,
  responsesWebSocket: false,
  requestPassthroughHeadersText: '',
  requestOverrides: normalizeRequestOverrides(),
})

const protocolOptions: Array<{ value: string; label: string; shortLabel: string }> = [
  { value: 'chat_completions', label: 'Chat Completions', shortLabel: 'Chat' },
  { value: 'responses', label: 'Responses', shortLabel: 'Responses' },
  { value: 'messages', label: 'Anthropic Messages', shortLabel: 'Messages' },
  { value: 'gemini', label: 'Gemini', shortLabel: 'Gemini' },
]

function authTypeLabel(value: string): string {
  if (value === 'anthropic') return 'Anthropic'
  if (value === 'google') return 'Google'
  return 'Bearer'
}

function setProtocolAuthType(protocol: string, value: string): void {
  if (value) form.protocolAuthTypes[protocol] = value
  else delete form.protocolAuthTypes[protocol]
}

function setProtocolAuthTypeFromEvent(protocol: string, event: Event): void {
  if (event.target instanceof HTMLSelectElement) setProtocolAuthType(protocol, event.target.value)
}

function setProtocolBaseUrl(protocol: string, value: string): void {
  keepProtocolAsManual(protocol)
  const trimmed = value.trim()
  if (trimmed) form.protocolBaseUrls[protocol] = trimmed
  else delete form.protocolBaseUrls[protocol]
}

function setProtocolBaseUrlFromEvent(protocol: string, event: Event): void {
  if (event.target instanceof HTMLInputElement) setProtocolBaseUrl(protocol, event.target.value)
}

function keepProtocolAsManual(protocol: string): void {
  probeAddedProtocols = probeAddedProtocols.filter((added) => added !== protocol)
}

function syncModelProtocolsWithChannel(protocols: readonly string[] = form.protocols): void {
  if (hydratingChannelForm) return
  if (batchProtocols.value.some((protocol) => !protocols.includes(protocol))) {
    batchProtocols.value = batchProtocols.value.filter((protocol) => protocols.includes(protocol))
  }
  const { prunedCount, resetCount } = pruneModelProtocolsToChannel(modelProtocols, protocols)
  if (prunedCount > 0 || resetCount > 0) {
    const total = prunedCount + resetCount
    const detail = resetCount > 0 ? `（其中 ${resetCount} 个已恢复继承渠道协议）` : ''
    notify(`已同步调整 ${total} 个模型的协议覆盖${detail}`, 'warning')
  }
}

function toggleChannelProtocol(protocol: string): void {
  const index = form.protocols.indexOf(protocol)
  if (index >= 0) form.protocols.splice(index, 1)
  else form.protocols.push(protocol)
  keepProtocolAsManual(protocol)
  syncModelProtocolsWithChannel()
}

function moveProtocol(index: number, delta: number): void {
  const next = index + delta
  if (next < 0 || next >= form.protocols.length) return
  const [item] = form.protocols.splice(index, 1)
  form.protocols.splice(next, 0, item)
  syncModelProtocolsWithChannel()
}

// 打开或切换渠道时会批量回填 Base URL、认证方式、协议与密钥，
// 这些赋值不是用户修改上游，不能触发“上游变化清空模型授权”的失效逻辑。
let hydratingChannelForm = false
watchChannelRequestInputs(form, {
  modelRequests,
  probeRequests,
  credentialSource: () => undefined,
  settingsSource: () => overrideRevision.value,
  shouldInvalidate: () => !hydratingChannelForm,
  onInputsChanged: ({ upstreamIdentityChanged }) => {
    // 只有 baseUrl / 凭据才是换上游，才清空模型授权；
    // 改协议、鉴权方式或请求配置时上游不变，已授权模型保留，仅作废进行中的读取。
    channelKeys.value.forEach(upstreamIdentityChanged ? invalidateKeyModels : markKeyModelsStale)
    if (!probeResults.value.length && !probeAddedProtocols.length) return
    probeResults.value = []
    if (probeAddedProtocols.length) form.protocols = removeProbeAddedProtocols(form.protocols, probeAddedProtocols)
    probeAddedProtocols = []
  },
})

watchKeyCredentials(() => channelKeys.value, () => !hydratingChannelForm, () => {
  probeRequests.invalidate()
  probeResults.value = []
  if (probeAddedProtocols.length) form.protocols = removeProbeAddedProtocols(form.protocols, probeAddedProtocols)
  probeAddedProtocols = []
})

watch(
  () => JSON.stringify(channelKeys.value.map(key => [key.localId, key.egressProxyId])),
  () => {
    if (hydratingChannelForm) return
    channelKeys.value.forEach(key => {
      key.modelsRequestId += 1
      key.modelsLoading = false
      key.modelsError = ''
    })
    probeRequests.invalidate()
    probeResults.value = []
  },
  { flush: 'sync' },
)

const providerItems = computed(() =>
  buildProviderListItems(channels.value),
)
const enabledCount = computed(() => providerItems.value.filter((item) => item.enabled).length)
const totalStaticKeyCount = computed(() =>
  channels.value.reduce((sum, channel) => sum + (channel.keys?.length ?? 0), 0),
)
const routableStaticKeyCount = computed(() =>
  channels.value

    .reduce((sum, channel) => sum + (channel.keys?.filter((key) => isKeyRoutable(key)).length ?? 0), 0),
)
const channelStatusOptions = computed(() => [
  { id: 'all' as const, label: '全部', count: providerItems.value.length },
  { id: 'enabled' as const, label: '启用', count: enabledCount.value },
  { id: 'disabled' as const, label: '停用', count: providerItems.value.length - enabledCount.value },
])
const channelModelOptions = computed(() => providerModelFilterOptions(providerItems.value))
watch(channelModelOptions, (models) => {
  if (channelModelFilter.value && !models.includes(channelModelFilter.value)) channelModelFilter.value = ''
})
const displayedProviders = computed(() => {
  const matched = providerItems.value.filter(item => {
    if (!providerMatchesFilters(item, channelStatusFilter.value, channelModelFilter.value, channelNameFilter.value)) return false
    if (!healthFilter.value) return true
    if (!item.channel?.enabled) return false
    const row = healthByChannel.value.get(item.channel.id)
    if (healthFilter.value === 'cooling') return (row?.coolingCandidates ?? 0) > 0
    if (healthFilter.value === 'credentials') return row?.state === 'NO_CREDENTIALS'
    return healthPriority(row) <= 3
  })
  const customs = matched
    .sort((left, right) => left.displayName.localeCompare(right.displayName))
  return customs.sort((left, right) => {
    if (healthSort.value) {
      const a = left.channel && healthByChannel.value.get(left.channel.id)
      const b = right.channel && healthByChannel.value.get(right.channel.id)
      if (healthSort.value === 'severity') return healthPriority(a ?? undefined) - healthPriority(b ?? undefined)
      const slow = healthSort.value === 'latency'
      const first = a?.recent?.metrics
      const second = b?.recent?.metrics
      return slow ? (second?.p95FirstTokenMs ?? -1) - (first?.p95FirstTokenMs ?? -1)
        : (first?.successRate ?? 2) - (second?.successRate ?? 2)
    }
    const occupancyDifference = (right.channel ? channelConcurrent(right.channel.id) : 0)
      - (left.channel ? channelConcurrent(left.channel.id) : 0)
    if (occupancyDifference !== 0) return occupancyDifference

    const leftLastObservedAt = left.channel
      ? healthByChannel.value.get(left.channel.id)?.metrics.lastObservedAt ?? 0
      : 0
    const rightLastObservedAt = right.channel
      ? healthByChannel.value.get(right.channel.id)?.metrics.lastObservedAt ?? 0
      : 0
    return rightLastObservedAt - leftLastObservedAt
  })
})
const priceIndex = computed(() => createModelPriceIndex(prices.value, defaultPrices.value, channels.value))
const priceSummaries = computed(() => pricesReady.value ? channelPriceSummaries(channels.value, priceIndex.value) : null)
const pricePrompt = computed(() => {
  const channelId = pricePromptChannelId.value
  if (!channelId) return null
  const channel = channels.value.find((item) => item.id === channelId)
  const summary = priceSummaries.value?.get(channelId)
  return buildPricePrompt(channel, summary?.count ?? 0)
})
watch(pricePrompt, (value) => {
  if (pricesReady.value && !value && pricePromptChannelId.value) pricePromptChannelId.value = null
})
const authorizedModels = computed(() => {
  const models = new Set<string>()
  channelKeys.value.forEach((key) => key.models.forEach((model) => models.add(model)))
  return [...models].sort()
})
const enabledProtocolOptions = computed(() =>
  form.protocols
    .map((protocol) => protocolOptions.find((option) => option.value === protocol))
    .filter((option): option is { value: string; label: string; shortLabel: string } => Boolean(option)),
)
const canonicalMappingCount = computed(() => authorizedModels.value.filter((modelId) => canonicalModels[modelId]?.trim()).length)
const protocolOverrideCount = computed(() => authorizedModels.value.filter((modelId) => Boolean(modelProtocols[modelId]?.length)).length)
const mappingCount = computed(() =>
  authorizedModels.value.filter((modelId) => Boolean(canonicalModels[modelId]?.trim() || modelProtocols[modelId]?.length)).length,
)
const formSectionTabs = computed<Array<{ id: ChannelFormSectionId; label: string; count: string }>>(() => [
  { id: 'basic', label: '基础', count: '' },
  { id: 'protocols', label: '协议', count: String(form.protocols.length) },
  { id: 'keys', label: '密钥', count: String(channelKeys.value.length) },
  { id: 'models', label: '模型', count: String(authorizedModels.value.length) },
  { id: 'routing', label: '路由', count: form.enabled ? '启用' : '停用' },
])

const protocolRows = computed(() => {
  const resultByProtocol = new Map(probeResults.value.map((result) => [result.protocol, result]))
  const enabled = form.protocols
    .map((protocol) => protocolOptions.find((option) => option.value === protocol))
    .filter((option): option is { value: string; label: string; shortLabel: string } => Boolean(option))
  const disabled = protocolOptions.filter((option) => !form.protocols.includes(option.value))
  return [...enabled, ...disabled].map((option) => {
    const result = resultByProtocol.get(option.value)
    const state = result ? probeState(result) : null
    return {
      ...option,
      enabled: form.protocols.includes(option.value),
      index: form.protocols.indexOf(option.value),
      probe: result && state
        ? {
            className: state.className,
            title: result.message,
            detail: `${state.label}${result.statusCode ? ` (${result.statusCode})` : ''}`,
          }
        : null,
    }
  })
})

const selectedChannelKey = computed(() => (
  channelKeys.value.find((key) => key.localId === selectedChannelKeyId.value)
  || channelKeys.value[0]
  || null
))

const defaultChannelKey = computed(() => channelKeys.value[0] || null)

const visibleMappingModels = computed(() => {
  const query = mappingSearch.value.trim().toLowerCase()
  const source = query || showAllMappings.value
    ? authorizedModels.value
    : authorizedModels.value.filter((modelId) => Boolean(canonicalModels[modelId]?.trim() || modelProtocols[modelId]?.length))
  return query
    ? source.filter((modelId) =>
        modelId.toLowerCase().includes(query)
        || (canonicalModels[modelId] || '').toLowerCase().includes(query),
      )
    : source
})

const selectedMappingSet = computed(() => new Set(selectedMappingModels.value))
const selectedMappingCount = computed(() => selectedMappingModels.value.length)
const allVisibleMappingsSelected = computed(() =>
  visibleMappingModels.value.length > 0
  && visibleMappingModels.value.every((modelId) => selectedMappingSet.value.has(modelId)),
)
const someVisibleMappingsSelected = computed(() =>
  !allVisibleMappingsSelected.value
  && visibleMappingModels.value.some((modelId) => selectedMappingSet.value.has(modelId)),
)

watch(mappingCount, (count) => {
  if (count === 0) showAllMappings.value = true
})

watch(authorizedModels, (models) => {
  const allowed = new Set(models)
  if (selectedMappingModels.value.some((modelId) => !allowed.has(modelId))) {
    selectedMappingModels.value = selectedMappingModels.value.filter((modelId) => allowed.has(modelId))
  }
})

watch(
  () => [...form.protocols],
  (nextProtocols) => syncModelProtocolsWithChannel(nextProtocols),
)

const canProbeProtocols = computed(() => {
  const savedChannel = channels.value.find((channel) => channel.id === editingId.value)
  if (!savedChannel?.keys?.length) return false
  if (channelKeys.value.some(key => (key.egressProxyId || null) !== (savedChannel.keys.find(saved => saved.id === key.id)?.egressProxyId || null))) return false
  let requestOverrides: UpstreamRequestOverrides
  try {
    requestOverrides = overrideEditor.value?.getValue() || form.requestOverrides
  } catch {
    return false
  }
  return canProbeSavedChannel(savedChannel, {
    baseUrl: form.baseUrl,
    credential: hasCredentialDraft(channelKeys.value) ? 'draft' : '',
    authType: form.authType,
    protocolAuthTypes: form.protocolAuthTypes,
    protocolBaseUrls: form.protocolBaseUrls,
    requestOverrides,
  })
})

function errorMessage(cause: unknown): string {
  return cause instanceof Error && cause.message ? cause.message : String(cause)
}

function formSectionTabId(section: ChannelFormSectionId): string {
  return `channel-form-tab-${section}`
}

function scrollFormToTop(): void {
  nextTick(() => {
    const body = document.querySelector('.channel-form')?.closest('.modal-body')
    if (body instanceof HTMLElement) body.scrollTop = 0
  })
}

function setActiveFormSection(section: ChannelFormSectionId): void {
  if (activeFormSection.value === section) return
  activeFormSection.value = section
  scrollFormToTop()
}

function focusFormSection(section: ChannelFormSectionId, fieldId?: string): void {
  if (activeFormSection.value !== section) {
    activeFormSection.value = section
    scrollFormToTop()
  }
  nextTick(() => {
    const field = fieldId && document.getElementById(fieldId)
    if (field) {
      field.scrollIntoView?.({ block: 'center' })
      field.focus({ preventScroll: true })
    } else {
      document.getElementById(formSectionTabId(section))?.focus()
    }
  })
}

function handleFormSectionKeydown(event: KeyboardEvent, index: number): void {
  let nextIndex = index
  if (event.key === 'ArrowRight') nextIndex = (index + 1) % formSectionTabs.value.length
  else if (event.key === 'ArrowLeft') nextIndex = (index - 1 + formSectionTabs.value.length) % formSectionTabs.value.length
  else if (event.key === 'Home') nextIndex = 0
  else if (event.key === 'End') nextIndex = formSectionTabs.value.length - 1
  else return

  event.preventDefault()
  focusFormSection(formSectionTabs.value[nextIndex].id)
}

function toggleKeyAccordion(key: ChannelKeyEditorDraft): void {
  if (expandedChannelKeyId.value === key.localId) {
    expandedChannelKeyId.value = null
    return
  }
  expandedChannelKeyId.value = key.localId
  selectedChannelKeyId.value = key.localId
}

function removeSelectedKey(): void {
  const key = selectedChannelKey.value
  if (!key) return
  removeKey(channelKeys.value.indexOf(key))
}

function focusChannelKeyInForm(key: ChannelKeyEditorDraft, field?: 'name' | 'credential'): void {
  selectedChannelKeyId.value = key.localId
  expandedChannelKeyId.value = key.localId
  focusFormSection('keys', field ? 'channel-key-' + field + '-' + key.localId : channelKeyTabId(key.localId))
}

watch(isMobile, (mobile) => {
  if (!selectedChannelKeyId.value) {
    selectedChannelKeyId.value = defaultChannelKey.value?.localId || null
  }
  if (mobile && !expandedChannelKeyId.value) {
    expandedChannelKeyId.value = selectedChannelKeyId.value
  }
})

function newKeyDraft(overrides: NewKeyOverrides = {}): ChannelKeyEditorDraft {
  const state: ChannelKeyState = overrides.state || (overrides.enabled === false ? 'MANUAL_DISABLED' : 'ACTIVE')
  return {
    localId: `key-${++keyDraftSeq}`,
    id: overrides.id || null,
    name: overrides.name || '',
    credential: '',
    state,
    originalState: overrides.state || state,
    stateVersion: overrides.stateVersion ?? null,
    configVersion: overrides.configVersion ?? null,
    egressProxyId: overrides.egressProxyId ?? null,
    autoDisableReason: overrides.autoDisableReason ?? null,
    autoDisableUntil: overrides.autoDisableUntil ?? null,
    probeUntil: overrides.probeUntil ?? null,
    rateLimit: normalizeChannelKeyRateLimit(overrides.rateLimit),
    dailyUsage: overrides.dailyUsage,
    quota: createQuotaDraft(overrides.quota),
    models: [...(overrides.models || [])],
    autoSyncModels: overrides.autoSyncModels ?? false,
    modelsSyncedAt: overrides.modelsSyncedAt ?? null,
    availableModels: [],
    manualModels: [...(overrides.models || [])],
    showManualModels: false,
    manualModelsText: '',
    manualModelsError: '',
    modelsLoading: false,
    modelsError: '',
    modelsRequestId: 0,
    modelsSourceChanged: !overrides.id,
  }
}

function addKey() {
  const names = new Set(channelKeys.value.map((key) => key.name.trim()))
  let index = channelKeys.value.length + 1
  while (names.has(`密钥 ${index}`)) index += 1
  const key = newKeyDraft({ name: `密钥 ${index}` })
  channelKeys.value.push(key)
  selectedChannelKeyId.value = key.localId
  expandedChannelKeyId.value = key.localId
  focusChannelKeyTab(key.localId)
}

function removeKey(index: number): void {
  if (saving.value || channelKeys.value.length <= 1 || !channelKeys.value[index]) return
  const [removed] = channelKeys.value.splice(index, 1)
  if (selectedChannelKeyId.value === removed.localId) {
    const nextKey = channelKeys.value[Math.min(index, channelKeys.value.length - 1)]
    selectedChannelKeyId.value = nextKey?.localId ?? null
    if (expandedChannelKeyId.value === removed.localId) expandedChannelKeyId.value = nextKey?.localId ?? null
    if (nextKey) focusChannelKeyTab(nextKey.localId)
  }
}

function channelKeyTabId(localId: string): string {
  return `channel-key-tab-${localId}`
}

function focusChannelKeyTab(localId: string): void {
  nextTick(() => document.getElementById(channelKeyTabId(localId))?.focus())
}

function handleChannelKeyTabKeydown(event: KeyboardEvent, index: number): void {
  let nextIndex = index
  if (event.key === 'ArrowRight' || event.key === 'ArrowDown') nextIndex = (index + 1) % channelKeys.value.length
  else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') nextIndex = (index - 1 + channelKeys.value.length) % channelKeys.value.length
  else if (event.key === 'Home') nextIndex = 0
  else if (event.key === 'End') nextIndex = channelKeys.value.length - 1
  else return

  event.preventDefault()
  const nextKey = channelKeys.value[nextIndex]
  selectedChannelKeyId.value = nextKey.localId
  focusChannelKeyTab(nextKey.localId)
}

function openRateLimitEditor(key: ChannelKeyEditorDraft): void {
  rateLimitTarget.value = {
    key,
    rule: normalizeChannelKeyRateLimit(key.rateLimit),
  }
}

function applyRateLimit(rule: unknown): void {
  if (!rateLimitTarget.value) return
  const target = rateLimitTarget.value
  // 立即同步完成会重建密钥草稿：按 id 落到当前对象，避免修改旧对象导致设置丢失。
  const key = (target.key.id && channelKeys.value.find(item => item.id === target.key.id)) || target.key
  key.rateLimit = normalizeChannelKeyRateLimit(rule)
  rateLimitTarget.value = null
}

async function loadKeyModels(key: ChannelKeyEditorDraft): Promise<void> {
  const baseUrl = form.baseUrl.trim()
  const credential = key.credential.trim()
  const authType = form.authType
  const protocolAuthTypes = { ...form.protocolAuthTypes }
  const protocolBaseUrls = { ...form.protocolBaseUrls }
  const protocols = [...form.protocols]
  if (!baseUrl) {
    notify('请先填写基础地址', 'warning')
    return
  }
  if (!key.id && !credential) {
    notify('新建密钥需要填写上游凭据才能加载模型', 'warning')
    return
  }
  const requestId = ++key.modelsRequestId
  key.modelsLoading = true
  key.modelsError = ''
  try {
    const response = await api.discoverChannelModels({
      baseUrl,
      credential: credential || null,
      authType,
      protocolAuthTypes,
      protocolBaseUrls,
      channelId: editingId.value,
      keyId: credential ? null : (key.id || null),
      protocols,
      requestOverrides: overrideEditor.value?.getValue() || form.requestOverrides,
      egressProxyId: key.egressProxyId,
      clearEgressProxy: !key.egressProxyId,
    })
    if (
      requestId !== key.modelsRequestId ||
      form.baseUrl.trim() !== baseUrl ||
      form.authType !== authType ||
      JSON.stringify(form.protocolAuthTypes || {}) !== JSON.stringify(protocolAuthTypes) ||
      JSON.stringify(form.protocolBaseUrls || {}) !== JSON.stringify(protocolBaseUrls) ||
      key.credential.trim() !== credential ||
      !sameProtocolSelection(form.protocols, protocols)
    ) return
    // 读取成功说明当前上游可用；之前的读取失败不应再阻止保存
    key.modelsError = ''
    applyDiscoveredKeyModels(key, response?.data || [])
  } catch (cause) {
    if (
      requestId === key.modelsRequestId &&
      sameProtocolSelection(form.protocols, protocols)
    ) key.modelsError = errorMessage(cause)
  } finally {
    if (requestId === key.modelsRequestId) key.modelsLoading = false
  }
}

function savedEditingChannel(): Channel | null {
  return channels.value.find((channel) => channel.id === editingId.value) || null
}

function modelSyncBlockedReason(key: ChannelKeyEditorDraft): string {
  if (!key.id || !editingId.value || isFormDirty.value) return '请先保存渠道配置'
  if (!form.enabled || key.state !== 'ACTIVE' || !key.autoSyncModels) return '请先启用渠道、密钥和定时同步'
  if (saving.value || key.modelsLoading) return '请等待当前操作完成'
  if (syncingModelKeyId.value) return '有密钥正在同步'
  return ''
}

async function syncKeyModelsNow(key: ChannelKeyEditorDraft): Promise<void> {
  const channelId = editingId.value
  const keyId = key.id
  if (!channelId || !keyId || modelSyncBlockedReason(key)) return
  const draftSession = channelDraftSession
  syncingModelKeyId.value = keyId
  try {
    const updated = await api.refreshChannelKeyModels(channelId, keyId)
    if (listDisposed) return
    const index = channels.value.findIndex(channel => channel.id === channelId)
    if (index >= 0) {
      listRevision++
      loading.value = false
      channels.value[index] = updated
    }
    clearUpstreamModelCache(channelId)
    const sameDraft = showForm.value && draftSession === channelDraftSession
    const keepDraft = sameDraft && isFormDirty.value
    if (sameDraft && !keepDraft) {
      const section = activeFormSection.value
      openEdit(updated, selectedChannelKey.value?.id)
      activeFormSection.value = section
    }
    const count = updated.keys.find(item => item.id === keyId)?.models.length ?? 0
    notify(keepDraft ? '模型已同步；未保存的编辑已保留，重新打开可查看最新目录' : '已同步 ' + count + ' 个模型')
  } catch (cause) {
    if (!listDisposed) notify(errorMessage(cause), 'error')
  } finally {
    syncingModelKeyId.value = null
  }
}

function openTestDrawer(channel: Channel, model?: string): void {
  testTarget.value = { channel, model }
}

function closeTestDrawer(): void {
  testTarget.value = null
}

const channelUpdateSavingIds = ref<string[]>([])

async function toggleChannelEnabled(channel: Channel): Promise<void> {
  if (channelUpdateSavingIds.value.includes(channel.id)) return
  channelUpdateSavingIds.value = [...channelUpdateSavingIds.value, channel.id]
  const enabled = !channel.enabled
  try {
    const updated = await api.updateChannelEnabled(channel.id, buildChannelTogglePayload(channel, enabled))
    listRevision++
    loading.value = false
    const index = channels.value.findIndex((item) => item.id === channel.id)
    if (index >= 0) channels.value[index] = updated
    clearUpstreamModelCache(channel.id)
    if (!listDisposed) void loadHealth(true)
    notify(`提供商「${channel.name}」已${enabled ? '启用' : '停用'}`, 'success')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
    await load()
  } finally {
    channelUpdateSavingIds.value = channelUpdateSavingIds.value.filter((id) => id !== channel.id)
  }
}

type VersionObserver = (version: string | null) => void

function openBinding(binding: ProxyBinding | ModelRouteEditTarget) {
  emit('binding-opened')
  if (showForm.value) return
  const channel = channels.value.find(item => item.id === binding.channelId)
  if (!channel) {
    notify('关联提供商已删除', 'warning')
    return
  }
  if (binding.keyId != null && !channel.keys?.some(key => key.id === binding.keyId)) {
    notify('section' in binding ? '关联密钥已不存在，请刷新模型路由' : '关联密钥已不存在，请刷新代理池', 'warning')
    return
  }
  const section = 'section' in binding ? binding.section : 'keys'
  openEdit(channel, binding.keyId)
  if (section === 'keys' && binding.keyId && selectedChannelKey.value) {
    focusChannelKeyInForm(selectedChannelKey.value)
  } else {
    focusFormSection(section)
  }
}

async function loadChannels(request: number, onProviderVersion?: VersionObserver, forceHealth = false): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const channelsData = await api.listChannels({ onProviderVersion })
    if (request !== listRevision) return
    channels.value = channelsData ?? []
    if (pendingHealthId && !listDisposed) {
      healthTarget.value = channels.value.find(channel => channel.id === pendingHealthId) ?? null
      if (!healthTarget.value) notify('关联提供商已删除', 'warning')
      pendingHealthId = undefined
    }
    if (props.pendingBinding && !listDisposed) openBinding(props.pendingBinding)
    // 关闭自动刷新时相对时间不会自动推进；数据加载后校准，避免“x 分钟前”停留在旧时钟。
    relativeNow.value = Date.now()
    void loadHealth(forceHealth)
  } catch (cause) {
    if (request === listRevision) error.value = errorMessage(cause)
  } finally {
    if (request === listRevision) loading.value = false
  }
}

function loadPrices(scope: 'all' | 'channel' = 'all', onProviderVersion?: VersionObserver): Promise<void> {
  priceController?.abort()
  const controller = new AbortController()
  priceController = controller
  const reuseDefaults = scope === 'channel' && defaultsValid
  defaultsValid = false
  priceError.value = ''
  priceRead = readPrices(controller, reuseDefaults, onProviderVersion).finally(() => {
    if (priceController === controller) {
      priceRead = null
      priceController = null
    }
  })
  return priceRead
}

async function readPrices(controller: AbortController, reuseDefaults: boolean, onProviderVersion?: VersionObserver) {
  const { signal } = controller
  const timeout = setTimeout(() => controller.abort(), 15_000)
  try {
    // 两份价格齐备才能判断模型是否未定价。后台刷新时继续展示上次的完整结果。
    const [channelPrices, defaults] = await Promise.all([
      api.listModelPrices({ signal, onProviderVersion }),
      reuseDefaults ? defaultPrices.value : api.listModelDefaultPrices({ signal, onProviderVersion }),
    ])
    if (priceController !== controller || listDisposed) return
    signal.throwIfAborted()
    prices.value = channelPrices
    defaultPrices.value = defaults
    pricesReady.value = true
    defaultsValid = true
    if (pendingPricePromptId) {
      updatePricePrompt(channels.value.find(channel => channel.id === pendingPricePromptId) ?? null)
    }
  } catch (cause) {
    if (priceController !== controller || listDisposed) return
    priceError.value = signal.aborted ? '读取模型单价超时，请重试' : errorMessage(cause)
    controller.abort()
  } finally {
    clearTimeout(timeout)
  }
}

const initialVersions: (string | null)[] = []
let initialLoad: Promise<boolean> | undefined

async function load(mode: 'initial' | 'poll' | 'reload' = 'reload'): Promise<boolean> {
  const request = ++listRevision
  const observe = mode === 'initial' ? (version: string | null) => initialVersions.push(version) : undefined
  const list = loadChannels(request, observe, mode === 'reload')
  // 只有定时轮询复用在途请求。写入、手动刷新和实时变更必须读取新价格。
  if (mode !== 'poll' || !priceRead) void loadPrices('all', observe)
  await list
  while (request === listRevision && priceRead) await priceRead
  return request === listRevision
}

async function refresh(mode: 'poll' | 'reload' = 'reload'): Promise<void> {
  if (loading.value) return
  // 手动刷新也同步实时占用；关闭自动刷新后占用轮询不会运行。
  void loadOccupancy()
  await load(mode)
}

function openPrice(channel: Channel, upstreamModel: string | null = null): void {
  if (!pricesReady.value) return
  const existingPrice = upstreamModel
    ? findModelPrice(priceIndex.value, channel.id, upstreamModel)
    : null
  priceEditor.value = {
    channels: channels.value,
    price: existingPrice,
    initialTarget: {
      channelId: channel.id,
      modelId: upstreamModel || '',
    },
  }
}

function priceSummary(channel: Channel): { unpriced: string[]; count: number } {
  return priceSummaries.value?.get(channel.id) || { unpriced: [], count: 0 }
}

function priceSourceLabel(source: string): string {
  if (source === 'loading') return '单价加载中'
  if (source === 'unavailable') return '单价暂不可用'
  if (source === 'channel') return '渠道价'
  if (source === 'default') return '默认价'
  if (source === 'mixed') return '混合价'
  return '未定价'
}

function configureChannelPrices(channel: Channel): void {
  openPrice(channel, priceSummary(channel).unpriced[0] || null)
}

function buildModelPreviews({ channel, displayModels }: ProviderListItem) {
  const unpriced = new Set(priceSummary(channel).unpriced)
  const pending = priceError.value ? 'unavailable' : 'loading'
  return displayModels.map(item => {
    const missing = item.upstreamModels.filter(model => unpriced.has(String(model).trim()))
    const base = item.title || item.displayName
    const title = missing.length ? base + '；未配置单价: ' + missing.join('、') : base
    const source = pricesReady.value ? resolveDisplayPriceSource(channel, item.upstreamModels, priceIndex.value) : pending
    const label = priceSourceLabel(source)
    return { displayName: item.displayName, title: title + '；' + label, priceSource: source, priceLabel: label }
  })
}

const previewsByChannel = computed(() => new Map(
  providerItems.value.map(item => [item.channel.id, buildModelPreviews(item)]),
))

function modelPreviewItems(channel: Channel) {
  return previewsByChannel.value.get(channel.id) ?? []
}

function updatePricePrompt(channel: Channel | null): number {
  pendingPricePromptId = priceError.value ? channel?.id ?? null : null
  if (pendingPricePromptId) {
    pricePromptChannelId.value = null
    return 0
  }
  const count = channel ? priceSummary(channel).count : 0
  pricePromptChannelId.value = channel && count > 0 ? channel.id : null
  return count
}

function dismissPricePrompt(): void {
  pricePromptChannelId.value = null
}

function configurePromptPrices() {
  const channel = channels.value.find((item) => item.id === pricePromptChannelId.value)
  if (!channel) {
    pricePromptChannelId.value = null
    return
  }
  configureChannelPrices(channel)
}

async function onPriceSaved() {
  priceEditor.value = null
  notify('计费单价已保存')
  await loadPrices('channel')
  if (priceError.value) notify('单价已保存，但刷新列表失败', 'warning')
}

async function onPriceChanged() {
  await loadPrices('channel')
  if (priceError.value) notify('单价已删除，但刷新列表失败', 'warning')
}

async function onDefaultPricesSaved() {
  await loadPrices()
  if (priceError.value) notify('默认价已变更，但刷新列表失败', 'warning')
}

function openCreate() {
  void loadQuotaProviders()
  channelDraftSession += 1
  proxyPool.value = []
  void loadProxyPool()
  editingId.value = null
  editingModelMappingRevision.value = undefined
  activeFormSection.value = 'basic'
  mappingSearch.value = ''
  showAllMappings.value = true
  probeRequests.invalidate()
  probing.value = false
  probeResults.value = []
  probeAddedProtocols = []
  modelRequests.invalidate()
  hydratingChannelForm = true
  try {
    channelKeys.value = [newKeyDraft({ name: '默认密钥' })]
    selectedChannelKeyId.value = channelKeys.value[0].localId
    expandedChannelKeyId.value = channelKeys.value[0].localId
    clearMappings()
    Object.assign(form, {
      name: '',
      baseUrl: '',
      authType: 'bearer',
      protocolAuthTypes: {},
      protocolBaseUrls: {},
      protocols: ['chat_completions'],
      enabled: true,
      requestPassthrough: false,
      responsesWebSocket: false,
      requestPassthroughHeadersText: '',
      requestOverrides: normalizeRequestOverrides(),
    })
  } finally {
    hydratingChannelForm = false
  }
  showForm.value = true
  formSnapshot.value = channelFormSnapshot(false)
}

function openEdit(channel: Channel, preferredKeyId?: string | null): void {
  void loadQuotaProviders()
  channelDraftSession += 1
  proxyPool.value = []
  void loadProxyPool()
  editingId.value = channel.id
  editingModelMappingRevision.value = channel.modelMappingRevision
  activeFormSection.value = 'basic'
  mappingSearch.value = ''
  showAllMappings.value = false
  probeRequests.invalidate()
  probing.value = false
  probeResults.value = []
  probeAddedProtocols = []
  modelRequests.invalidate()
  hydratingChannelForm = true
  try {
    const savedKeys = channel.keys?.length
      ? channel.keys
      : [{ name: '默认密钥', state: 'ACTIVE' as const, models: channel.models || [] }]
    channelKeys.value = savedKeys.map((key) => newKeyDraft(key))
    const initialKey = channelKeys.value.find(key => preferredKeyId != null && key.id === preferredKeyId)
      ?? (isMobile.value ? defaultChannelKey.value : channelKeys.value[0])
    selectedChannelKeyId.value = initialKey?.localId || null
    expandedChannelKeyId.value = isMobile.value ? initialKey?.localId || null : null
    const channelProtocols = channel.protocols?.length ? [...channel.protocols] : ['chat_completions']
    clearMappings()
    ;(channel.modelMappings || []).forEach((mapping) => {
      originalMappings[mapping.upstreamModel] = {
        canonicalModelId: mapping.canonicalModelId || null,
        mappingSource: mapping.mappingSource || null,
      }
      if (mapping.canonicalModelId) {
        canonicalModels[mapping.upstreamModel] = mapping.canonicalModelId
      }
      const overrideProtocols = normalizeModelProtocolList(mapping.protocols, channelProtocols)
      if (overrideProtocols) {
        modelProtocols[mapping.upstreamModel] = overrideProtocols
      }
    })
    showAllMappings.value = mappingCount.value === 0
    Object.assign(form, {
      name: channel.name,
      baseUrl: channel.baseUrl,
      authType: channel.authType || 'bearer',
      protocolAuthTypes: { ...(channel.protocolAuthTypes || {}) },
      protocolBaseUrls: { ...(channel.protocolBaseUrls || {}) },
      protocols: channelProtocols,
      enabled: channel.enabled,
      requestPassthrough: channel.requestPassthrough ?? false,
      responsesWebSocket: channel.responsesWebSocket ?? false,
      requestPassthroughHeadersText: (channel.requestPassthroughHeaders ?? []).join('\n'),
      requestOverrides: channel.requestOverrides || {},
    })
  } finally {
    hydratingChannelForm = false
  }
  showForm.value = true
  formSnapshot.value = channelFormSnapshot(false)
}

function closeChannelForm() {
  if (!canLeave()) return
  channelDraftSession += 1
  showForm.value = false
  formSnapshot.value = ''
}

function clearMapping(modelId: string): void {
  canonicalModels[modelId] = ''
}

function copyUpstreamToCanonical(modelId: string): void {
  canonicalModels[modelId] = modelId
  nextTick(() => {
    const el = document.getElementById(`canonical-input-${modelId}`) as HTMLInputElement | null
    if (el) {
      el.focus()
      el.select()
    }
  })
}

function clearMappings() {
  Object.keys(canonicalModels).forEach((key) => delete canonicalModels[key])
  Object.keys(modelProtocols).forEach((key) => delete modelProtocols[key])
  Object.keys(originalMappings).forEach((key) => delete originalMappings[key])
  selectedMappingModels.value = []
  batchProtocols.value = []
}

function isModelProtocolSelected(modelId: string, protocol: string): boolean {
  return Boolean(modelProtocols[modelId]?.includes(protocol))
}

function modelProtocolPriorityLabel(modelId: string): string {
  return (modelProtocols[modelId] || [])
    .map((protocol) => protocolOptions.find((option) => option.value === protocol)?.shortLabel || protocol)
    .join(' → ')
}

function toggleModelProtocol(modelId: string, protocol: string): void {
  const next = toggleModelProtocolOverride(modelProtocols[modelId], protocol, form.protocols)
  if (next) modelProtocols[modelId] = next
  else delete modelProtocols[modelId]
}

function resetModelProtocols(modelId: string): void {
  delete modelProtocols[modelId]
}

function toggleMappingSelection(modelId: string): void {
  if (selectedMappingSet.value.has(modelId)) {
    selectedMappingModels.value = selectedMappingModels.value.filter((item) => item !== modelId)
  } else {
    selectedMappingModels.value = [...selectedMappingModels.value, modelId]
  }
}

function toggleSelectAllVisibleMappings(): void {
  const visible = visibleMappingModels.value
  if (!visible.length) return
  if (allVisibleMappingsSelected.value) {
    const visibleSet = new Set(visible)
    selectedMappingModels.value = selectedMappingModels.value.filter((item) => !visibleSet.has(item))
  } else {
    const merged = new Set(selectedMappingModels.value)
    visible.forEach((item) => merged.add(item))
    selectedMappingModels.value = [...merged]
  }
}

function clearSelectedMappings(): void {
  selectedMappingModels.value = []
}

function toggleBatchProtocol(protocol: string): void {
  if (!form.protocols.includes(protocol)) return
  const exists = batchProtocols.value.includes(protocol)
  const next = exists
    ? batchProtocols.value.filter((item) => item !== protocol)
    : [...batchProtocols.value, protocol]
  batchProtocols.value = normalizeModelProtocolList(next, form.protocols) ?? []
}

function applyBatchProtocols(): void {
  const targets = selectedMappingModels.value
  const normalized = normalizeModelProtocolList(batchProtocols.value, form.protocols)
  if (!targets.length || !normalized) return
  targets.forEach((modelId) => {
    modelProtocols[modelId] = [...normalized]
  })
  const labels = normalized
    .map((protocol) => protocolOptions.find((option) => option.value === protocol)?.shortLabel || protocol)
    .join(' / ')
  notify(`已为 ${targets.length} 个模型设置协议覆盖：${labels}`)
}

function resetBatchProtocols(): void {
  const targets = selectedMappingModels.value
  if (!targets.length) return
  targets.forEach((modelId) => {
    delete modelProtocols[modelId]
  })
  notify(`已将 ${targets.length} 个模型恢复继承渠道协议`)
}

function probeState(result: ProtocolProbeResult): { label: string; className: string } {
  if (result.supported) return { label: '支持', className: 'success' }
  if (result.statusCode === 404 || result.statusCode === 405) return { label: '不支持', className: 'neutral' }
  return { label: '未知', className: 'warning' }
}

async function probeProtocols(): Promise<void> {
  const channelId = editingId.value
  if (!channelId) {
    notify('请先保存渠道后再探测协议', 'error')
    return
  }
  const probeBaseUrl = form.baseUrl.trim()
  const probeCredential = channelKeys.value.map((key) => key.credential).join('\u0000')
  const probeAuthType = form.authType
  const probeProtocolAuthTypes = { ...form.protocolAuthTypes }
  const probeProtocolBaseUrls = { ...form.protocolBaseUrls }
  const savedChannel = channels.value.find((channel) => channel.id === channelId)
  if (!canProbeSavedChannel(savedChannel, {
    baseUrl: probeBaseUrl,
    credential: hasCredentialDraft(channelKeys.value) ? 'draft' : '',
    authType: probeAuthType,
    protocolAuthTypes: probeProtocolAuthTypes,
    protocolBaseUrls: probeProtocolBaseUrls,
  })) {
    notify('请先保存基础地址、凭据或鉴权方式，再探测协议', 'error')
    return
  }
  const requestId = probeRequests.begin()
  probing.value = true
  probeResults.value = []
  try {
    const response = await api.probeChannelProtocols(channelId)
    if (
      !probeRequests.isCurrent(requestId) ||
      editingId.value !== channelId ||
      form.baseUrl.trim() !== probeBaseUrl ||
      channelKeys.value.map((key) => key.credential).join('\u0000') !== probeCredential ||
      form.authType !== probeAuthType ||
      JSON.stringify(form.protocolAuthTypes || {}) !== JSON.stringify(probeProtocolAuthTypes) ||
      JSON.stringify(form.protocolBaseUrls || {}) !== JSON.stringify(probeProtocolBaseUrls)
    ) {
      return
    }
    probeResults.value = response?.results || []
    const supported = probeResults.value.filter((item) => item.supported).map((item) => item.protocol)
    let notice = supported.length > 0 ? `探测到：${supported.join(' / ')}` : '未探测到可用协议'
    let tone: 'success' | 'warning' | 'error' = supported.length > 0 ? 'success' : 'error'
    if (supported.length > 0) {
      const nextProtocols = mergeProbedProtocols(form.protocols, supported)
      const preview = Object.fromEntries(
        Object.entries(modelProtocols).map(([modelId, protocols]) => [modelId, [...protocols]]),
      )
      const { prunedCount, resetCount } = pruneModelProtocolsToChannel(preview, nextProtocols)
      if (prunedCount > 0 || resetCount > 0) {
        notice = '探测结果会调整模型级协议覆盖，请手动确认渠道协议'
        tone = 'warning'
      } else {
        const manuallySelected = [...form.protocols]
        form.protocols = nextProtocols
        probeAddedProtocols = supported.filter((protocol) => !manuallySelected.includes(protocol))
      }
    }
    notify(notice, tone)
  } catch (cause) {
    if (probeRequests.isCurrent(requestId) && editingId.value === channelId) {
      notify(errorMessage(cause), 'error')
    }
  } finally {
    if (probeRequests.isCurrent(requestId)) probing.value = false
  }
}

async function save(): Promise<void> {
  if (saving.value || syncingModelKeyId.value) return
  if (!form.name.trim() || !form.baseUrl.trim()) {
    focusFormSection('basic', form.name.trim() ? 'channel-base-url' : 'channel-name')
    notify('请填写渠道名称和基础地址', 'error')
    return
  }
  if (!/^https?:\/\//.test(form.baseUrl.trim())) {
    focusFormSection('basic', 'channel-base-url')
    notify('渠道地址必须以 http:// 或 https:// 开头', 'error')
    return
  }
  if (form.protocols.length === 0) {
    focusFormSection('protocols')
    notify('至少选择一个支持协议', 'error')
    return
  }
  for (const [protocol, baseUrl] of Object.entries(normalizeProtocolBaseUrls(form.protocolBaseUrls))) {
    if (baseUrl.length > 500 || (!baseUrl.startsWith('http://') && !baseUrl.startsWith('https://'))) {
      focusFormSection('protocols', 'channel-protocol-url-' + protocol)
      const label = protocolOptions.find((option) => option.value === protocol)?.label || protocol
      notify(`协议「${label}」的基础地址必须以 http:// 或 https:// 开头且不超过 500 个字符`, 'error')
      return
    }
  }
  if (channelKeys.value.length === 0) {
    focusFormSection('keys')
    notify('请至少添加一把密钥，或直接停用渠道', 'error')
    return
  }
  const names = new Set()
  for (const key of channelKeys.value) {
    const name = key.name.trim()
    if (!name || name.length > 100) {
      focusChannelKeyInForm(key, 'name')
      notify('密钥名称需要 1 至 100 个字符', 'error')
      return
    }
    if (names.has(name)) {
      focusChannelKeyInForm(key, 'name')
      notify(`密钥名称不能重复：${name}`, 'error')
      return
    }
    names.add(name)
    if (!key.id && !key.credential.trim()) {
      focusChannelKeyInForm(key, 'credential')
      notify(`新建密钥「${name}」必须提供上游凭据`, 'error')
      return
    }
    // 已有密钥可能因上游失败而目录为空：允许其关闭定时同步或停用；
    // 新建的手动密钥仍必须授权至少一个模型。
    if (!key.id && !key.autoSyncModels && !key.models.length) {
      focusChannelKeyInForm(key)
      notify(`密钥「${name}」至少需要授权一个模型`, 'error')
      return
    }
    // 读取失败或读取中时列表可能来自旧密钥或手动填写，保存后该密钥路由不到任何模型。
    // 手动添加并选中会清掉 modelsError，用户确认沿用旧列表后重新读取失败会再次置位。
    if (!key.autoSyncModels && (key.modelsLoading || key.modelsError)) {
      focusChannelKeyInForm(key)
      notify(
        key.modelsLoading
          ? `密钥「${name}」正在读取模型，请等待读取完成后再保存`
          : `密钥「${name}」模型列表读取失败，请重新读取模型或手动添加后保存`,
        'error',
      )
      return
    }
    try {
      validateChannelKeyRateLimit(key.rateLimit)
    } catch (cause) {
      focusChannelKeyInForm(key)
      notify(`密钥「${name}」限流规则无效：${errorMessage(cause)}`, 'error')
      return
    }
    if (key.quota && quotaDraftSignature(key.quota) !== key.quota.initialSignature) {
      try { validateQuotaDraft(key.quota) }
      catch (cause) {
        focusChannelKeyInForm(key)
        notify('密钥「' + name + '」额度查询配置无效：' + errorMessage(cause), 'error')
        return
      }
    }
  }
  // 编辑已有渠道时允许保存空目录（例如关闭定时同步或停用密钥）；新建渠道仍要求至少一个模型。
  if (!editingId.value && authorizedModels.value.length === 0 && !channelKeys.value.some(key => key.autoSyncModels)) {
    focusFormSection('keys')
    notify('请至少授权一个上游模型', 'error')
    return
  }

  saving.value = true
  try {
    if (!overrideEditor.value) {
      notify('请求配置尚未加载完成，请稍后重试', 'error')
      return
    }
    try {
      form.requestOverrides = overrideEditor.value.getValue()
    } catch (cause) {
      focusFormSection('protocols', 'channel-overrides-heading')
      const details = document.querySelector<HTMLDetailsElement>('.channel-form .request-overrides-details')
      if (details) details.open = true
      throw cause
    }
    const payload = buildChannelPayload(
      form,
      authorizedModels.value,
      canonicalModels,
      originalMappings,
      channelKeys.value,
      modelProtocols,
    )
    const currentEditingId = editingId.value
    const wasEditing = currentEditingId !== null
    if (wasEditing && editingModelMappingRevision.value != null) {
      payload.expectedModelMappingRevision = editingModelMappingRevision.value
    }
    const saved = wasEditing
      ? await api.updateChannel(currentEditingId, payload)
      : await api.createChannel(payload)
    if (wasEditing) clearUpstreamModelCache(currentEditingId)
    showForm.value = false
    formSnapshot.value = ''
    probeRequests.invalidate()
    probeResults.value = []
    probeAddedProtocols = []
    await refreshUntilCurrent(load, () => listDisposed)
    // 单价保存可能在渠道保存后的回读期间启动新请求。
    while (!listDisposed && priceRead) await priceRead
    if (listDisposed) return
    const savedChannel = resolveSavedChannel(channels.value, saved, currentEditingId, form.name)
    const unpricedCount = updatePricePrompt(savedChannel)
    if (unpricedCount > 0) {
      notify(`渠道已保存，还有 ${unpricedCount} 个上游模型未配置单价`, 'warning')
    } else {
      notify(wasEditing ? '渠道已更新' : '渠道已创建')
    }
  } catch (cause) {
    notify(errorMessage(cause), 'error')
    const conflictCode = typeof cause === 'object' && cause !== null && 'code' in cause
      ? (cause as { code?: unknown }).code
      : undefined
    if (conflictCode === 'channel_name_exists') focusFormSection('basic', 'channel-name')
    if (conflictCode === 'invalid_passthrough_headers') focusFormSection('protocols')
    if (conflictCode === 'invalid_channel_proxy') focusFormSection('keys')
    if (conflictCode === 'channel_key_state_changed' || conflictCode === 'channel_key_config_changed' || conflictCode === 'channel_models_changed') {
      await refreshUntilCurrent(load, () => listDisposed)
    }
  } finally {
    saving.value = false
  }
}

async function remove(channel: Channel): Promise<void> {
  if (!window.confirm(`确定删除渠道「${channel.name}」？`)) return
  try {
    await api.deleteChannel(channel.id)
    clearUpstreamModelCache(channel.id)
    if (pricePromptChannelId.value === channel.id) pricePromptChannelId.value = null
    if (pendingPricePromptId === channel.id) pendingPricePromptId = null
    notify('渠道已删除')
    await load()
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  }
}

function channelActionItems(channel: Channel) {
  const disableMode = channel.keyDisableMode ?? (channel.keyDisablePolicySet ? 'custom' : 'inherit')
  return [
    { id: 'quota', label: '查询账户额度', icon: 'price' },
    { id: 'prices', label: '配置模型单价', icon: 'price', disabled: !pricesReady.value },
    {
      id: 'disable-policy',
      label: {
        inherit: '密钥自动禁用（继承全局）',
        custom: '密钥自动禁用（已自定义，未命中回落全局）',
        disabled: '密钥自动禁用（已关闭）',
      }[disableMode],
      icon: 'shield',
    },
    { id: 'delete', label: '删除提供商', icon: 'trash', danger: true },
  ]
}
function channelAction(id: string, channel: Channel) {
  if (id === 'quota') quotaTarget.value = channel
  if (id === 'prices') openPrice(channel)
  if (id === 'disable-policy') keyDisablePolicyTarget.value = channel
  if (id === 'delete') remove(channel)
}

const autoRefreshPaused = computed(() => Boolean(
  showForm.value || saving.value
  || priceEditor.value || showDefaultPrices.value || testTarget.value || healthTarget.value
  || quotaTarget.value || keyDisablePolicyTarget.value || rateLimitTarget.value
  || channelUpdateSavingIds.value.length,
))
let pendingProviderRefresh = false
let pendingHealthRefresh = false
async function flushRealtimeRefresh(): Promise<void> {
  if (listDisposed || !realtimeEnabled.value || document.hidden || loading.value || autoRefreshPaused.value) return
  if (pendingProviderRefresh) {
    pendingProviderRefresh = false
    pendingHealthRefresh = false
    await refresh()
  } else if (pendingHealthRefresh && !healthLoading.value) {
    // 合并高频日志通知，最后一条仍会在短缓存过期后刷新。
    const remaining = nextEventRefreshAt - Date.now()
    if (remaining > 0) {
      eventRefreshTimer ??= setTimeout(() => {
        eventRefreshTimer = undefined
        void flushRealtimeRefresh()
      }, remaining)
      return
    }
    pendingHealthRefresh = false
    await loadHealth()
  }
}
async function reconcileInitialSnapshot(baseline?: string): Promise<void> {
  // 共享连接可在挂载回调之前同步发送 ready。等首轮返回后才能判定是否需要校准。
  await nextTick()
  await initialLoad
  if (listDisposed || !realtimeEnabled.value || listRevision > 1) return
  if (baseline && !error.value && !priceError.value && initialVersions.length === 3 &&
    initialVersions.every(version => version === baseline)) return
  pendingProviderRefresh = true
  await flushRealtimeRefresh()
}
function receiveAdminEvent(event: AdminEvent, initialReady: boolean): void {
  if (event.type === 'ready' && initialReady && listRevision <= 1) {
    void reconcileInitialSnapshot(event.providerVersion)
    return
  }
  if (event.type === 'occupancy') {
    updateOccupancy(event.occupancy)
    return
  }
  if (event.type === 'request-logs') pendingHealthRefresh = true
  else if (event.type === 'ready' || event.type === 'providers') pendingProviderRefresh = true
  void flushRealtimeRefresh()
}
watch([loading, healthLoading, autoRefreshPaused], () => { void flushRealtimeRefresh() })
useAutoRefresh(listRefreshMs, () => { void refresh('poll') }, () => loading.value || autoRefreshPaused.value || document.hidden, { refreshOnVisible: true })
useAutoRefresh(activeHealthRefreshMs, () => { void loadHealth() }, () => loading.value || healthLoading.value || document.hidden, { refreshOnVisible: true })
useAutoRefresh(activeRelativeRefreshMs, () => { relativeNow.value = Date.now() }, () => document.hidden, { refreshOnVisible: true })
onMounted(() => {
  window.addEventListener('beforeunload', beforeUnload)
  initialLoad = load('initial')
  void loadOccupancy()
})
</script>

<template>
  <section class="page-stack page-compact" :class="{ 'channel-list-compact': compactList }">
    <div class="channel-page-head">
      <dl class="channel-summary" aria-label="提供商概况">
        <div><dt>提供商总数</dt><dd>{{ providerItems.length }}</dd></div>
        <div><dt>启用中</dt><dd class="text-success">{{ enabledCount }}</dd></div>
        <div><dt>API 密钥</dt><dd>{{ routableStaticKeyCount }} / {{ totalStaticKeyCount }}</dd></div>

      </dl>
      <div class="section-head-actions channel-page-actions">
        <Menu as="div" class="logs-refresh-menu">
          <MenuButton as="template">
            <button ref="refreshMenuAnchor" type="button" class="button ghost refresh-button logs-refresh" :aria-busy="loading" aria-label="提供商刷新选项" @click="placeRefreshMenu" @keydown.down="placeRefreshMenu" @keydown.up="placeRefreshMenu" @keydown.enter="placeRefreshMenu" @keydown.space="placeRefreshMenu">
              <Icon name="refresh" :size="16" class="logs-refresh-icon" :class="{ 'is-spinning': (autoRefreshInterval > 0 && !autoRefreshPaused) || loading }" />
              <span class="logs-refresh-label"><span>{{ loading ? '刷新中…' : '刷新' }}</span><span v-if="autoRefreshInterval" class="logs-refresh-interval">{{ realtimeEnabled ? (realtimeConnected ? '实时' : '重连中') : autoRefreshInterval / 1000 + 's' }}</span></span>
              <Icon name="chevron" :size="14" />
            </button>
          </MenuButton>
          <Teleport to="body">
            <MenuItems class="floating-menu logs-refresh-menu-panel" :style="refreshMenuStyle" aria-label="提供商刷新选项">
              <MenuItem v-slot="{ active }" :disabled="loading" as="template">
                <button type="button" class="floating-menu-item" :class="{ active }" :disabled="loading" @click="refresh()">
                  <Icon name="refresh" :size="16" /><span>立即刷新</span>
                </button>
              </MenuItem>
              <div class="logs-refresh-menu-heading" aria-hidden="true">自动刷新</div>
              <MenuItem v-for="option in autoRefreshOptions" :key="option.value" v-slot="{ active }" as="template">
                <button type="button" :aria-label="'自动刷新：' + option.label + (autoRefreshInterval === option.value ? '（已选中）' : '')" class="floating-menu-item logs-refresh-option" :class="{ active, 'is-selected': autoRefreshInterval === option.value }" @click="setAutoRefreshInterval(option.value)">
                  <span>{{ option.label }}</span><Icon v-if="autoRefreshInterval === option.value" name="check" :size="16" />
                </button>
              </MenuItem>
            </MenuItems>
          </Teleport>
        </Menu>
        <span v-if="autoRefreshPaused && autoRefreshInterval" class="logs-refresh-paused muted small" role="status">查看或编辑时暂停自动刷新</span>
        <button type="button" class="button ghost" :disabled="!pricesReady" @click="showDefaultPrices = true">
          <Icon name="price" :size="16" />
          模型默认价
        </button>
        <button type="button" class="button primary" @click="openCreate">
          <Icon name="plus" :size="17" />
          接入提供商
        </button>
      </div>
    </div>

    <ErrorState v-if="error" :title="providerItems.length ? '刷新失败，当前显示上次的提供商列表' : '提供商读取失败'" :message="error" :busy="loading" @retry="load" />
    <ErrorState v-if="priceError" :title="pricesReady ? '单价刷新失败，当前显示上次结果' : '模型单价读取失败'" :message="priceError" @retry="loadPrices()" />

    <div v-if="pricePrompt" class="callout warning channel-price-callout">
      <div>
        <strong>提供商「{{ pricePrompt.channelName }}」还有 {{ pricePrompt.count }} 个上游模型未配置单价</strong>
        <p>这些请求仍会正常转发，但不会计入费用。</p>
      </div>
      <div class="channel-price-callout-actions">
        <button type="button" class="button ghost mini" @click="dismissPricePrompt">稍后配置</button>
        <button type="button" class="button primary mini" @click="configurePromptPrices">立即配置</button>
      </div>
    </div>

    <div v-if="!error || providerItems.length" class="panel table-panel">
      <div v-if="providerItems.length" class="channel-list-toolbar">
        <label class="search-box channel-name-search">
          <Icon name="search" :size="15" />
          <input v-model="channelNameFilter" type="search" aria-label="按提供商名称筛选" placeholder="按提供商名称筛选" autocomplete="off" />
        </label>
        <div class="channel-list-filters" role="group" aria-label="提供商筛选">

          <FilterSelect v-model="channelStatusFilter" label="状态" default-value="all" :options="channelStatusOptions.map(option => ({ value: option.id, label: option.label + '（' + option.count + '）' }))" />
          <FilterSelect v-model="channelModelFilter" label="模型" searchable :options="[{ value: '', label: '全部模型' }, ...channelModelOptions.map(model => ({ value: model, label: model }))]" />
          <FilterSelect v-model="healthFilter" label="健康度" :options="[
            { value: '', label: '全部' }, { value: 'abnormal', label: '仅看异常' },
            { value: 'cooling', label: '冷却中' }, { value: 'credentials', label: '无可用凭据' },
          ]" />
          <FilterSelect v-model="healthSort" label="排序" :options="healthSortOptions" />
          <button v-if="hasChannelFilters" type="button" class="filter-reset" @click="channelStatusFilter = 'all'; channelModelFilter = ''; channelNameFilter = ''; healthFilter = ''">清除筛选</button>
        </div>
        <div class="density-switch" role="group" aria-label="提供商显示密度">
          <button type="button" :class="{ active: compactList }" :aria-pressed="compactList" @click="compactList = true">紧凑</button>
          <button type="button" :class="{ active: !compactList }" :aria-pressed="!compactList" @click="compactList = false">标准</button>
        </div>
        <TableColumnSettings v-if="!isMobile" :settings="providerColumns" compact />
      </div>
      <ErrorState v-if="healthError" title="健康度读取失败" :message="healthError" :busy="healthLoading" @retry="loadHealth(true)" />
      <p v-if="healthReport?.indexing" class="muted small health-indexing-note" role="status">正在分批补齐历史健康度；完成后会自动更新。</p>
      <TablePlaceholder
        v-if="providerItems.length === 0"
        :loading="loading"
        loading-text="正在读取提供商…"
        :empty="providerItems.length === 0"
        icon="channels"
        title="还没有提供商"
        desc="先接入一个自定义 API 上游，并添加可用的 API 密钥。"
        action-text="接入提供商"
        @action="openCreate"
      />
      <div v-else-if="!isMobile" v-scroll-hint class="table-scroll table-scroll-paged channel-table-view">
        <table class="data-table" :class="compactList ? 'compact-table channel-compact-table' : 'channels-table'" :style="providerColumns.tableStyle">
          <colgroup>
            <col v-for="column in providerColumns.visibleColumns" :key="column.id" :style="{ width: providerColumns.sizes[column.id] + 'px' }" />
            <col :style="{ width: providerColumns.actionsWidth + 'px' }" />
          </colgroup>
          <thead>
            <tr>
              <th class="channel-name-col">提供商</th>
              <th v-if="providerColumns.visibility.protocols" class="channel-protocols-col">协议</th>
              <th v-if="providerColumns.visibility.pricing" class="channel-pricing-col">{{ compactList ? '模型定价' : '授权模型' }}</th>
              <th v-if="providerColumns.visibility.health">
                <div v-if="compactList" class="channel-health-columns">
                  <span>近 1h 状态</span><span>成功率 · 24h</span><span>首 Token P95 · 24h</span>
                </div>
                <template v-else>健康观测</template>
              </th>
              <th v-if="providerColumns.visibility.updated">更新时间</th>
              <th class="actions-col">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-if="!displayedProviders.length">
              <td :colspan="providerColumns.visibleColumns.length + 1" class="channel-filter-empty muted">当前筛选条件下没有提供商</td>
            </tr>
            <template v-for="item in displayedProviders" :key="item.key">
              <tr :data-channel-id="item.channel.id" :data-occupancy-region="item.channel.id">
                <td class="channel-name-col">
                  <div class="channel-name-head channel-row-lead">
                    <a
                      v-if="channelLandingUrl(item.channel.baseUrl)"
                      class="primary-cell channel-name-link"
                      :href="channelLandingUrl(item.channel.baseUrl) || undefined"
                      :title="item.channel.name + '；在新窗口打开上游地址：' + channelLandingUrl(item.channel.baseUrl)"
                      target="_blank"
                      rel="noopener noreferrer"
                    >{{ item.channel.name }}</a>
                    <div v-else class="primary-cell" :title="item.channel.name">{{ item.channel.name }}</div>
                    <span v-if="!compactList" class="badge neutral small provider-kind-badge">自定义 API</span>
                    <button
                      type="button"
                      class="channel-status-toggle"
                      role="switch"
                      :class="item.channel.enabled ? 'is-enabled' : 'is-disabled'"
                      :aria-checked="item.channel.enabled"
                      :aria-label="item.channel.name + (item.channel.enabled ? '：已启用，点击停用' : '：已停用，点击启用')"
                      :title="item.channel.enabled ? '点击停用该提供商' : '点击启用该提供商'"
                      :disabled="channelUpdateSavingIds.includes(item.channel.id)"
                      @click="toggleChannelEnabled(item.channel)"
                    >
                      <span class="channel-status-track" aria-hidden="true"><span></span></span>
                      <span class="channel-status-label">{{ item.channel.enabled ? '启用' : '停用' }}</span>
                    </button>
                  </div>
                  <div v-if="!compactList" class="channel-id-cell">
                    <span class="mono muted small channel-id-text" :title="item.channel.id">{{ item.channel.id }}</span>
                    <CopyButton :text="item.channel.id" title="复制提供商 ID" :size="12" />
                  </div>
                  <div class="muted small channel-key-summary">
                    启用密钥 {{ item.channel.keys?.filter(key => isKeyRoutable(key)).length || 0 }}/{{ item.channel.keys?.length || 0 }}
                    <span v-if="channelAutoDisabledCount(item.channel)" class="text-danger">· {{ channelAutoDisabledCount(item.channel) }} 个自动禁用</span>
                    <button
                      v-if="compactList" type="button" class="channel-detail-toggle"
                      :aria-expanded="modelsExpanded(item.channel.id)"
                      :aria-controls="modelsExpanded(item.channel.id) ? 'channel-detail-' + item.channel.id : undefined"
                      :aria-label="item.displayName + ' 的提供商详情'" @click="toggleModels(item.channel.id)"
                    >
                      {{ modelsExpanded(item.channel.id) ? '收起' : '详情' }}
                      <Icon :name="modelsExpanded(item.channel.id) ? 'up' : 'chevron'" :size="13" />
                    </button>
                  </div>
                  <span v-if="channelRoutingHint(item.channel)" class="badge warning channel-status-hint" :title="item.channel.name + '：' + channelRoutingHint(item.channel)">{{ channelRoutingHint(item.channel) }}</span>
                </td>
                <td v-if="providerColumns.visibility.protocols" class="channel-protocols-col">
                  <div class="channel-row-lead"><ChannelProtocols :protocols="item.channel.protocols" /></div>
                </td>
                <td v-if="providerColumns.visibility.pricing" class="channel-pricing-col">
                  <div v-if="compactList && item.channel.models?.length" class="muted small">{{ item.channel.models.length }} 个模型</div>
                  <ChannelModelPreview v-else-if="item.channel.models?.length" :items="modelPreviewItems(item.channel)" :list-id="'channel-models-' + item.channel.id" :expanded="modelsExpanded(item.channel.id)" @toggle="toggleModels(item.channel.id)" />
                  <div v-else class="channel-row-lead"><span class="badge warning">未授权模型</span></div>
                  <button
                    v-if="priceSummary(item.channel).count > 0"
                    type="button"
                    class="channel-price-warning"
                    title="点击配置模型计费单价"
                    @click="configureChannelPrices(item.channel)"
                  >
                    <Icon name="price" :size="12" />
                    {{ priceSummary(item.channel).count }} 个未定价
                  </button>
                  <span v-else-if="compactList && item.channel.models?.length" class="small muted">{{ pricesReady ? '全部已定价' : priceError ? '读取失败' : '读取中…' }}</span>
                </td>
                <td v-if="providerColumns.visibility.health" class="channel-status-cell">
                  <div class="channel-status-stack">
                    <ChannelHealthSummary :compact="compactList" :channel="item.channel" :summary="healthDisplayByChannel.get(item.channel.id)" :loading="healthLoading" :error="healthError" :observed-at="healthDisplayReport?.to" :minimum-samples="healthDisplayReport?.minimumSamples" @open="healthTarget = item.channel" />
                    <button
                      v-if="channelConcurrent(item.channel.id) > 0"
                      type="button"
                      class="channel-occupancy"
                      :class="{ 'is-active': channelConcurrent(item.channel.id) > 0 }"
                      :title="channelOccupancyTitle(item.channel)"
                      :aria-label="item.displayName + '的在途请求明细'"
                      aria-haspopup="dialog"
                      :data-occupancy-channel="item.channel.id"
                      @click="openOccupancy(item.channel, $event)"
                    >
                      <span class="channel-occupancy-dot" aria-hidden="true"></span>
                      {{ channelOccupancyLabel(item.channel.id) }}
                      <Icon name="chevron" :size="12" />
                    </button>
                    <button v-if="channelCooldownText(item.channel)" type="button" class="channel-cooldown muted small" :title="channelCooldownTitle(item.channel)" @click="healthTarget = item.channel">
                      {{ channelCooldownText(item.channel) }}
                    </button>
                  </div>
                </td>
                <td v-if="providerColumns.visibility.updated" class="muted channel-updated-cell" :title="formatTime(item.channel.updatedAt, { style: 'medium' })"><div class="channel-row-lead">{{ formatRelativeTime(item.channel.updatedAt, relativeNow) }}</div></td>
                <td class="actions-col">
                  <div class="row-actions channel-row-lead">
                    <button type="button" class="icon-button" title="模型测试：检查上游响应，可能产生调用费用" :aria-label="'模型测试：' + item.channel.name" @click="openTestDrawer(item.channel)">
                      <Icon name="bolt" :size="16" />
                    </button>
                    <button type="button" class="icon-button" title="编辑提供商" :aria-label="'编辑提供商 ' + item.channel.name" @click="openEdit(item.channel)">
                      <Icon name="edit" :size="16" />
                    </button>
                    <ActionMenu :label="item.channel.name + '的更多操作'" compact :items="channelActionItems(item.channel)" @select="channelAction($event, item.channel)" />
                  </div>
                </td>
              </tr>
              <tr v-if="compactList && modelsExpanded(item.channel.id)" :id="'channel-detail-' + item.channel.id" class="channel-detail-row">
                <td :colspan="providerColumns.visibleColumns.length + 1">
                  <div class="channel-detail-meta">
                    <span class="channel-id-cell mono">{{ item.channel.id }}<CopyButton :text="item.channel.id" title="复制提供商 ID" :size="12" /></span>
                    <ChannelProtocols :protocols="item.channel.protocols" />
                    <span>更新于 {{ formatTime(item.channel.updatedAt) }}</span>
                  </div>
                  <ChannelModelPreview v-if="item.channel.models?.length" :items="modelPreviewItems(item.channel)" :list-id="'channel-models-' + item.channel.id" expanded :limit="modelPreviewItems(item.channel).length" />
                </td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>
      <div v-else-if="displayedProviders.length" class="channel-mobile-list">
        <template v-for="item in displayedProviders" :key="item.key">
          <article class="channel-mobile-card" :data-occupancy-region="item.channel.id">
            <header class="channel-mobile-head">
              <div class="channel-mobile-identity">
                <a
                  v-if="channelLandingUrl(item.channel.baseUrl)"
                  class="channel-mobile-name"
                  :href="channelLandingUrl(item.channel.baseUrl) || undefined"
                  :title="`在新窗口打开上游地址：${channelLandingUrl(item.channel.baseUrl)}`"
                  target="_blank"
                  rel="noopener noreferrer"
                >{{ item.channel.name }}</a>
                <div v-else class="channel-mobile-name" :title="item.channel.name">{{ item.channel.name }}</div>
                <div v-if="!compactList || mobileDetailsOpen(item.channel.id)" class="channel-id-cell channel-mobile-id">
                  <span class="mono muted small channel-id-text" :title="item.channel.id">{{ item.channel.id }}</span>
                  <CopyButton :text="item.channel.id" title="复制提供商 ID" :size="12" />
                </div>
                <div class="muted small channel-mobile-keys">
                  {{ item.channel.keys?.length || 0 }} 个密钥
                  <template v-if="item.channel.keys?.length">· {{ item.channel.keys.filter((key) => isKeyRoutable(key)).length }} 个启用</template>
                  <template v-if="channelAutoDisabledCount(item.channel)">· {{ channelAutoDisabledCount(item.channel) }} 个自动禁用</template>
                </div>
                <span
                  v-if="channelRoutingHint(item.channel)"
                  class="badge warning channel-status-hint"
                  :title="`${item.channel.name}：${channelRoutingHint(item.channel)}，当前没有请求会路由到这些密钥`"
                >{{ channelRoutingHint(item.channel) }}</span>
              </div>
              <button
                type="button"
                class="channel-status-toggle"
                role="switch"
                :class="item.channel.enabled ? 'is-enabled' : 'is-disabled'"
                :aria-checked="item.channel.enabled"
                :aria-label="item.channel.name + (item.channel.enabled ? '：已启用，点击停用' : '：已停用，点击启用')"
                :title="item.channel.enabled ? '点击停用该提供商' : '点击启用该提供商'"
                :disabled="channelUpdateSavingIds.includes(item.channel.id)"
                @click="toggleChannelEnabled(item.channel)"
              >
                <span class="channel-status-track" aria-hidden="true"><span></span></span>
                <span class="channel-status-label">{{ item.channel.enabled ? '启用' : '停用' }}</span>
              </button>
            </header>

            <div class="channel-mobile-status">
              <ChannelHealthSummary :compact="compactList" :channel="item.channel" :summary="healthDisplayByChannel.get(item.channel.id)" :loading="healthLoading" :error="healthError" :observed-at="healthDisplayReport?.to" :minimum-samples="healthDisplayReport?.minimumSamples" @open="healthTarget = item.channel" />
              <div v-if="channelConcurrent(item.channel.id) > 0" class="channel-mobile-status-main">
                <button
                  type="button"
                  class="channel-occupancy"
                  :class="{ 'is-active': channelConcurrent(item.channel.id) > 0 }"
                  :title="channelOccupancyTitle(item.channel)"
                  :aria-label="item.displayName + '的在途请求明细'"
                  aria-haspopup="dialog"
                  :data-occupancy-channel="item.channel.id"
                  @click="openOccupancy(item.channel, $event)"
                >
                  <span class="channel-occupancy-dot" aria-hidden="true"></span>
                  {{ channelOccupancyLabel(item.channel.id) }}
                  <Icon name="chevron" :size="12" />
                </button>
              </div>
              <button v-if="channelCooldownText(item.channel)" type="button" class="channel-cooldown muted small" :title="channelCooldownTitle(item.channel)" @click="healthTarget = item.channel">
                {{ channelCooldownText(item.channel) }}
              </button>
            </div>

            <div v-if="!compactList || mobileDetailsOpen(item.channel.id)" class="channel-mobile-meta">
              <ChannelProtocols :protocols="item.channel.protocols" :size="20" />
              <span class="channel-mobile-updated" :title="formatTime(item.channel.updatedAt, { style: 'medium' })">{{ compactList ? formatTime(item.channel.updatedAt) : formatRelativeTime(item.channel.updatedAt, relativeNow) }}</span>
            </div>
            <ChannelModelPreview v-if="!compactList && item.channel.models?.length && !mobileDetailsOpen(item.channel.id)" :items="modelPreviewItems(item.channel)" :list-id="'channel-mobile-models-' + item.channel.id" :expanded="modelsExpanded(item.channel.id)" @toggle="toggleModels(item.channel.id)" />
            <span v-if="!item.channel.models?.length && !mobileDetailsOpen(item.channel.id)" class="badge warning">未授权模型</span>
            <div class="channel-mobile-actions">
              <button type="button" class="icon-button" title="模型测试：检查上游响应，可能产生调用费用" :aria-label="'模型测试：' + item.channel.name" @click="openTestDrawer(item.channel)">
                <Icon name="bolt" :size="16" />
              </button>
              <button type="button" class="icon-button" title="编辑提供商" :aria-label="'编辑提供商 ' + item.channel.name" @click="openEdit(item.channel)">
                <Icon name="edit" :size="16" />
              </button>
              <ActionMenu :label="item.channel.name + '的更多操作'" compact :items="channelActionItems(item.channel)" @select="channelAction($event, item.channel)" />
              <button
                v-if="priceSummary(item.channel).count > 0"
                type="button"
                class="channel-price-warning channel-mobile-price-warning"
                title="点击配置模型计费单价"
                @click="configureChannelPrices(item.channel)"
              >
                {{ priceSummary(item.channel).count }} 个未定价
              </button>
              <button
                type="button"
                class="button ghost mini channel-mobile-details-toggle"
                :aria-expanded="mobileDetailsOpen(item.channel.id)"
                :aria-controls="mobileDetailsOpen(item.channel.id) ? `channel-mobile-details-${item.channel.id}` : undefined"
                @click="toggleMobileDetails(item.channel.id)"
              >
                {{ mobileDetailsOpen(item.channel.id) ? '收起' : '详情' }}
                <Icon :name="mobileDetailsOpen(item.channel.id) ? 'up' : 'chevron'" :size="14" />
              </button>
            </div>

            <div v-if="mobileDetailsOpen(item.channel.id)" :id="`channel-mobile-details-${item.channel.id}`" class="channel-mobile-details">
              <div v-if="!compactList" class="channel-mobile-detail-grid">
                <div class="channel-mobile-detail-item">
                  <span>P95 首 token</span>
                  <strong>{{ channelP95Text(item.channel) }}</strong>
                </div>
                <div class="channel-mobile-detail-item">
                  <span>更新时间</span>
                  <strong>{{ formatTime(item.channel.updatedAt) }}</strong>
                </div>
              </div>

              <div class="channel-mobile-detail-section">
                <span class="channel-mobile-detail-label">全部模型 · {{ modelPreviewItems(item.channel).length }}</span>
                <div class="channel-mobile-detail-models">
                  <span v-for="modelItem in modelPreviewItems(item.channel)" :key="modelItem.displayName" class="channel-mobile-detail-model">
                    <span class="badge info channel-model-name" :title="modelItem.title">{{ modelItem.displayName }}</span>
                    <span v-if="modelItem.priceSource === 'none'" class="channel-model-price-flag">未定价</span>
                    <span v-else class="channel-model-price-source" :class="`is-${modelItem.priceSource}`">{{ modelItem.priceLabel }}</span>
                  </span>
                  <span v-if="!modelPreviewItems(item.channel).length" class="muted small">未授权模型</span>
                </div>
              </div>

              <div class="channel-mobile-detail-section">
                <span class="channel-mobile-detail-label">密钥 · {{ item.channel.keys?.length || 0 }}</span>
                <div class="channel-mobile-detail-keys">
                  <div v-for="key in (item.channel.keys ?? [])" :key="key.id" class="channel-mobile-key">
                    <span class="channel-mobile-key-name" :title="key.name">{{ key.name || '未命名密钥' }}</span>
                    <span class="badge" :class="keyStateBadge(key.state).class">{{ keyStateBadge(key.state).label }}</span>
                    <span class="muted small channel-mobile-key-meta">{{ channelKeyRateLimitSummary(key.rateLimit) }}</span>
                  </div>
                  <span v-if="!item.channel.keys?.length" class="muted small">没有密钥</span>
                </div>
              </div>
            </div>
          </article>
        </template>
      </div>
      <p v-else class="channel-mobile-empty muted">当前筛选条件下没有提供商</p>
    </div>

    <ChannelHealthModal v-if="healthTarget" :key="healthTarget.id" :channel="healthTarget" :initial-window="healthWindow" :concurrent-requests="occupancy ? channelConcurrent(healthTarget.id) : undefined" @close="onCloseHealthModal" @action="openHealthAction" @logs="emit('health-logs', $event)" />
    <ChannelOccupancyModal
      v-if="occupancyTarget"
      :channel="occupancyTarget"

      :occupancy="occupancyByChannel.get(occupancyTarget.id)"
      :sampled-at="occupancy?.sampledAt"
      :refreshing="occupancyLoading"
      :error="occupancyError"
      :automatic-refresh="automaticRefreshEnabled"
      :realtime="realtimeConnected"
      @refresh="loadOccupancy"
      @close="closeOccupancy"
    />
    <ChannelQuotaModal v-if="quotaTarget" :key="quotaTarget.id" :channel="quotaTarget" @close="quotaTarget = null" @saved="onQuotaSaved" />
    <ChannelTestDrawer
      v-if="testTarget"
      :key="testTarget.channel.id"
      :channel="testTarget.channel"
      :initial-model="testTarget.model"
      @close="closeTestDrawer"
    />

    <Modal v-if="showForm" :title="editingId ? '编辑渠道' : '新建自定义提供商'" wide roomy mobile-fullscreen @close="closeChannelForm">
      <template #subhead>
        <nav class="channel-form-tabs" role="tablist" aria-label="渠道配置分区">
          <button
            v-for="(section, index) in formSectionTabs"
            :id="formSectionTabId(section.id)"
            :key="section.id"
            type="button"
            class="channel-form-tab"
            :class="{ 'is-active': activeFormSection === section.id }"
            role="tab"
            :aria-selected="activeFormSection === section.id"
            :aria-controls="'channel-form-panel-' + section.id"
            :tabindex="activeFormSection === section.id ? 0 : -1"
            @click="setActiveFormSection(section.id)"
            @keydown="handleFormSectionKeydown($event, index)"
          >
            <span>{{ section.label }}</span>
            <span v-if="section.count" class="channel-form-tab-count">{{ section.count }}</span>
          </button>
        </nav>
      </template>
      <form class="channel-form" :inert="saving" @submit.prevent="save">
        <div class="channel-form-sections">
          <section
            v-show="activeFormSection === 'basic'"
            id="channel-form-panel-basic"
            class="channel-form-section"
            role="tabpanel"
            aria-labelledby="channel-form-tab-basic"
          >
            <div class="channel-form-section-head">
              <div><h3>基础连接</h3><p>名称、地址和默认鉴权方式。</p></div>
            </div>
            <div class="channel-form-row channel-form-row-two">
              <label class="field">
                <span>渠道名称</span>
                <input id="channel-name" v-model="form.name" placeholder="例如 openai-primary" autocomplete="off" />
                <small>网关内唯一名称。</small>
              </label>
              <label class="field">
                <span>上游鉴权</span>
                <select v-model="form.authType">
                  <option value="bearer">Bearer token</option>
                  <option value="anthropic">Anthropic API key</option>
                  <option value="google">Google API key</option>
                </select>
                <small>未单独配置协议时使用；Anthropic/Google 使用专用请求头。</small>
              </label>
            </div>
            <label class="field">
              <span>基础地址</span>
              <input id="channel-base-url" v-model="form.baseUrl" placeholder="https://api.openai.com/v1" autocomplete="off" />
              <small>按协议自动追加端点；模型可读取或手动添加。如需按协议覆盖地址（例如 Gemini 使用 /v1beta），请到「协议」页签填写。</small>
            </label>
          </section>

          <section
            v-show="activeFormSection === 'protocols'"
            id="channel-form-panel-protocols"
            class="channel-form-section"
            role="tabpanel"
            aria-labelledby="channel-form-tab-protocols"
          >
            <div class="channel-form-section-head">
              <div><h3>协议与请求</h3><p>选择协议、鉴权方式和转换顺序。</p></div>
              <div class="channel-form-section-actions">
                <span class="badge neutral">{{ form.protocols.length }} 个启用</span>
              </div>
            </div>

            <ChannelPassthroughFields
              v-model:enabled="form.requestPassthrough"
              v-model:socket="form.responsesWebSocket"
              v-model:headers="form.requestPassthroughHeadersText"
              :has-responses="form.protocols.includes('responses')"
              :saving="saving"
            />

            <div class="protocol-table">
              <div class="protocol-table-head" aria-hidden="true">
                <span>启用</span>
                <span>协议</span>
                <span>鉴权方式</span>
                <span>基础地址</span>
                <span>顺序</span>
                <span>探测</span>
              </div>
              <div
                v-for="row in protocolRows"
                :key="row.value"
                class="protocol-row"
                :class="{ 'is-disabled': !row.enabled }"
              >
                <label class="protocol-check">
                  <input
                    type="checkbox"
                    :checked="row.enabled"
                    :aria-label="'启用 ' + row.label"
                    @change="toggleChannelProtocol(row.value)"
                  />
                </label>
                <div class="protocol-name">
                  <strong>{{ row.label }}</strong>
                </div>
                <select
                  :value="form.protocolAuthTypes[row.value] || ''"
                  :disabled="!row.enabled"
                  :aria-label="row.label + '鉴权方式'"
                  @change="setProtocolAuthTypeFromEvent(row.value, $event)"
                >
                  <option value="">继承默认 · {{ authTypeLabel(form.authType) }}</option>
                  <option value="bearer">Bearer</option>
                  <option value="anthropic">Anthropic</option>
                  <option value="google">Google</option>
                </select>
                <input
                  :id="'channel-protocol-url-' + row.value"
                  class="protocol-base-url"
                  type="text"
                  :value="form.protocolBaseUrls[row.value] || ''"
                  :disabled="!row.enabled"
                  :aria-label="row.label + '基础地址覆盖'"
                  placeholder="留空继承基础地址"
                  autocomplete="off"
                  @input="setProtocolBaseUrlFromEvent(row.value, $event)"
                />
                <div class="protocol-order-actions" aria-label="协议顺序">
                  <button type="button" class="icon-button" :disabled="row.index <= 0" title="上移" :aria-label="'上移 ' + row.label" @click="moveProtocol(row.index, -1)">↑</button>
                  <button type="button" class="icon-button" :disabled="row.index < 0 || row.index >= form.protocols.length - 1" title="下移" :aria-label="'下移 ' + row.label" @click="moveProtocol(row.index, 1)">↓</button>
                </div>
                <div class="protocol-probe-cell">
                  <span v-if="row.probe" class="badge" :class="row.probe.className" :title="row.probe.title">{{ row.probe.detail }}</span>
                  <span v-else class="muted small">未探测</span>
                </div>
              </div>
            </div>

            <div class="protocol-probe-row">
              <button
                type="button"
                class="button subtle mini"
                :disabled="!canProbeProtocols || probing"
                @click="probeProtocols"
              >
                {{ probing ? '探测中…' : '探测全部协议' }}
              </button>
              <span v-if="!editingId" class="muted small">保存渠道后可探测。</span>
              <span v-else-if="!canProbeProtocols" class="muted small">保存地址（含协议级覆盖）、凭据、鉴权或出口代理后可探测。</span>
              <span v-else class="muted small">使用已保存密钥探测四种协议，每种最多 1 token。</span>
            </div>
            <p v-if="form.requestPassthrough" class="channel-form-note">
              透传请求跳过全局和渠道覆盖、系统提示词替换与网关搜索。需要改写模型名时，此渠道不可用。模型同步和探测仍使用原配置。
            </p>
            <p v-else class="channel-form-note">同协议优先，需要转换时按上方顺序选择目标协议。</p>
            <p class="channel-form-note">基础地址留空时继承渠道基础地址；同一接入点的不同协议使用不同版本前缀时可按协议覆盖，例如 Gemini 填写 https://api.example.com/v1beta。</p>

            <details class="request-overrides-details">
              <summary id="channel-overrides-heading">高级：上游请求覆盖（UA / 请求头 / 请求体）</summary>
              <div class="request-overrides-fields">
                <RequestOverridesEditor ref="overrideEditor" :value="form.requestOverrides" :disabled="saving" @changed="overrideRevision += 1" />
              </div>
            </details>
          </section>

          <section
            v-show="activeFormSection === 'keys'"
            id="channel-form-panel-keys"
            class="channel-form-section"
            role="tabpanel"
            aria-labelledby="channel-form-tab-keys"
          >
            <div class="channel-form-section-head">
              <div><h3>上游密钥</h3><p>共享地址与协议，可分别授权模型和限流。</p></div>
              <div class="channel-form-section-actions">
                <span class="badge neutral">{{ channelKeys.length }} 个</span>
              </div>
            </div>

            <p class="channel-form-note">全局密钥自动禁用规则在「系统配置」页统一管理。</p>
            <p v-if="poolLoading" class="muted small">正在加载出口代理池…</p>
            <p v-else-if="poolError" class="text-danger small" role="alert">
              代理池加载失败，已保留原绑定。{{ poolError }}
              <button class="button ghost mini" type="button" @click="loadProxyPool">重试</button>
            </p>

            <p v-if="channelKeys.length === 0" class="muted small">
              当前渠道没有密钥，请添加 API 密钥并授权模型后使用。
            </p>

            <div v-if="!isMobile" class="channel-key-workspace">
              <div class="channel-key-nav">
                <div class="channel-key-tabs" role="tablist" aria-label="渠道密钥" aria-orientation="vertical">
                  <button
                    v-for="(key, index) in channelKeys"
                    :id="channelKeyTabId(key.localId)"
                    :key="key.localId"
                    type="button"
                    class="channel-key-nav-item"
                    :class="{ 'is-active': selectedChannelKey?.localId === key.localId }"
                    role="tab"
                    :aria-selected="selectedChannelKey?.localId === key.localId"
                    :aria-controls="selectedChannelKey?.localId === key.localId ? 'channel-key-panel-' + key.localId : undefined"
                    :tabindex="selectedChannelKey?.localId === key.localId ? 0 : -1"
                    :title="keyStateBadge(key.state).label + ' · ' + key.models.length + ' 个模型'"
                    @click="selectedChannelKeyId = key.localId"
                    @keydown="handleChannelKeyTabKeydown($event, index)"
                  >
                    <span class="channel-key-nav-dot" :class="'is-' + keyStateTone(key.state)" aria-hidden="true"></span>
                    <span class="channel-key-nav-body">
                      <span class="channel-key-nav-name">{{ key.name.trim() || `密钥 ${index + 1}` }}</span>
                      <span class="channel-key-nav-meta">{{ keyStateBadge(key.state).label }} · {{ key.models.length }} 个模型</span>
                    </span>
                    <span
                      v-if="channelKeyConcurrent(editingId, key.id) > 0"
                      class="channel-key-nav-live"
                      :title="`当前在途 ${channelKeyConcurrent(editingId, key.id)} 个请求`"
                    >{{ channelKeyConcurrent(editingId, key.id) }}</span>
                  </button>
                </div>
                <button type="button" class="button ghost mini channel-key-add" @click="addKey">＋ 添加密钥</button>
              </div>
              <div
                v-if="selectedChannelKey"
                :id="'channel-key-panel-' + selectedChannelKey.localId"
                class="channel-key-detail"
                role="tabpanel"
                :aria-labelledby="channelKeyTabId(selectedChannelKey.localId)"
              >
                <ChannelKeyEditor
                  :key="selectedChannelKey.localId"
                  :channel-key="selectedChannelKey"
                  :last-key="channelKeys.length === 1"
                  :model-sync-blocked="modelSyncBlockedReason(selectedChannelKey)"
                  :model-syncing="syncingModelKeyId !== null && syncingModelKeyId === selectedChannelKey.id"
                  :egress-proxies="proxyPool" :pool-unavailable="poolLoading || !!poolError"
                  :concurrent="channelKeyConcurrent(editingId, selectedChannelKey.id)"
                  :quota-providers="quotaProviders"
                  :quota-providers-loading="quotaProvidersLoading"
                  :quota-providers-error="quotaProvidersError"
                  @reload-quota-providers="loadQuotaProviders"
                  @remove="removeSelectedKey"
                  @edit-rate-limit="openRateLimitEditor(selectedChannelKey)"
                  @load-models="loadKeyModels(selectedChannelKey)"
                  @sync-models="syncKeyModelsNow(selectedChannelKey)"
                />
              </div>
            </div>

            <div v-else class="channel-key-accordion">
              <div
                v-for="(key, index) in channelKeys"
                :key="key.localId"
                class="channel-key-accordion-item"
                :class="{ 'is-open': expandedChannelKeyId === key.localId }"
              >
                <button
                  :id="channelKeyTabId(key.localId)"
                  type="button"
                  class="channel-key-accordion-head"
                  :aria-expanded="expandedChannelKeyId === key.localId"
                  :aria-controls="expandedChannelKeyId === key.localId ? 'channel-key-panel-' + key.localId : undefined"
                  :title="keyStateBadge(key.state).label + ' · ' + key.models.length + ' 个模型'"
                  @click="toggleKeyAccordion(key)"
                >
                  <span class="channel-key-nav-dot" :class="'is-' + keyStateTone(key.state)" aria-hidden="true"></span>
                  <span class="channel-key-nav-body">
                    <span class="channel-key-nav-name">{{ key.name.trim() || `密钥 ${index + 1}` }}</span>
                    <span class="channel-key-nav-meta">{{ keyStateBadge(key.state).label }} · {{ key.models.length }} 个模型</span>
                  </span>
                  <span
                    v-if="channelKeyConcurrent(editingId, key.id) > 0"
                    class="channel-key-nav-live"
                  >{{ channelKeyConcurrent(editingId, key.id) }}</span>
                  <Icon name="chevron" :size="14" class="channel-key-accordion-chevron" />
                </button>
                <div
                  v-if="expandedChannelKeyId === key.localId"
                  :id="'channel-key-panel-' + key.localId"
                  class="channel-key-accordion-panel"
                >
                  <ChannelKeyEditor
                    :key="key.localId"
                    :channel-key="key"
                    :last-key="channelKeys.length === 1"
                    :model-sync-blocked="modelSyncBlockedReason(key)"
                    :model-syncing="syncingModelKeyId !== null && syncingModelKeyId === key.id"
                    :egress-proxies="proxyPool" :pool-unavailable="poolLoading || !!poolError"
                    :concurrent="channelKeyConcurrent(editingId, key.id)"
                    :quota-providers="quotaProviders"
                    :quota-providers-loading="quotaProvidersLoading"
                    :quota-providers-error="quotaProvidersError"
                    @reload-quota-providers="loadQuotaProviders"
                    @remove="removeKey(index)"
                    @edit-rate-limit="openRateLimitEditor(key)"
                    @load-models="loadKeyModels(key)"
                    @sync-models="syncKeyModelsNow(key)"
                  />
                </div>
              </div>
              <button type="button" class="button ghost channel-key-add" @click="addKey">＋ 添加密钥</button>
            </div>

            <p class="channel-form-note">同一模型可以添加多个跨渠道凭据；具体顺序请在「模型路由」页统一配置。</p>
          </section>

          <section
            v-show="activeFormSection === 'models'"
            id="channel-form-panel-models"
            class="channel-form-section"
            role="tabpanel"
            aria-labelledby="channel-form-tab-models"
          >
            <div class="channel-form-section-head">
              <div><h3>模型映射</h3><p>设置对外模型 ID 和单模型协议覆盖；未设置时沿用上游名并继承渠道协议。</p></div>
              <div class="channel-form-section-actions">
                <span class="badge neutral">{{ authorizedModels.length }} 个模型</span>
                <span v-if="canonicalMappingCount" class="badge info">{{ canonicalMappingCount }} 个映射</span>
                <span v-if="protocolOverrideCount" class="badge info">{{ protocolOverrideCount }} 个协议覆盖</span>
              </div>
            </div>

            <div v-if="!authorizedModels.length" class="channel-form-empty">
              <Icon name="models" :size="24" />
              <strong>还没有可映射的模型</strong>
              <p>先在“密钥”里读取或手动添加模型。</p>
              <button type="button" class="button subtle" @click="setActiveFormSection('keys')">去配置密钥</button>
            </div>

            <template v-else>
              <div class="channel-mapping-toolbar">
                <label class="search-box channel-mapping-search">
                  <Icon name="search" :size="15" />
                  <input v-model="mappingSearch" type="search" placeholder="搜索上游模型或对外 ID" />
                </label>
                <button
                  v-if="mappingCount"
                  type="button"
                  class="button ghost mini"
                  @click="showAllMappings = !showAllMappings"
                >
                  {{ showAllMappings ? '只看自定义' : `显示全部 ${authorizedModels.length} 个` }}
                </button>
              </div>

              <div class="channel-mapping-batch-bar">
                <div class="channel-mapping-batch-selection">
                  <label class="channel-mapping-select-all">
                    <input
                      type="checkbox"
                      :checked="allVisibleMappingsSelected"
                      :indeterminate="someVisibleMappingsSelected"
                      :disabled="!visibleMappingModels.length"
                      @change="toggleSelectAllVisibleMappings"
                    />
                    <span>全选当前 ({{ visibleMappingModels.length }})</span>
                  </label>
                  <span v-if="selectedMappingCount" class="badge info">已选 {{ selectedMappingCount }} 个</span>
                  <button
                    v-if="selectedMappingCount"
                    type="button"
                    class="link-button small"
                    @click="clearSelectedMappings"
                  >清空选择</button>
                </div>
                <div class="channel-mapping-batch-protocols">
                  <span class="channel-mapping-batch-label">批量协议</span>
                  <div class="model-protocol-pills" role="group" aria-label="批量协议选择">
                    <button
                      v-for="option in enabledProtocolOptions"
                      :key="option.value"
                      type="button"
                      class="model-protocol-pill"
                      :class="{ 'is-active': batchProtocols.includes(option.value) }"
                      :aria-pressed="batchProtocols.includes(option.value)"
                      :title="option.label"
                      @click="toggleBatchProtocol(option.value)"
                    >{{ option.shortLabel }}</button>
                  </div>
                  <div class="channel-mapping-batch-actions">
                    <button
                      type="button"
                      class="button subtle mini"
                      :disabled="!selectedMappingCount || !batchProtocols.length"
                      @click="applyBatchProtocols"
                    >应用到已选</button>
                    <button
                      type="button"
                      class="button ghost mini"
                      :disabled="!selectedMappingCount"
                      @click="resetBatchProtocols"
                    >恢复继承</button>
                  </div>
                </div>
              </div>

              <div class="channel-canonical-section">
                <div class="channel-canonical-header">
                  <span></span>
                  <span>上游模型</span>
                  <span></span>
                  <span>对外模型 ID（留空沿用上游名；多个上游可映射为同一个 ID）</span>
                </div>
                <div
                  v-for="modelId in visibleMappingModels"
                  :key="modelId"
                  class="channel-canonical-row"
                  :class="{
                    'is-selected': selectedMappingSet.has(modelId),
                    'has-protocol-override': Boolean(modelProtocols[modelId]?.length),
                  }"
                >
                  <div class="channel-canonical-main">
                    <label class="channel-mapping-row-check">
                      <input
                        type="checkbox"
                        :checked="selectedMappingSet.has(modelId)"
                        :aria-label="'选择模型 ' + modelId"
                        @change="toggleMappingSelection(modelId)"
                      />
                    </label>
                    <div class="channel-canonical-model">
                      <button
                        type="button"
                        class="channel-canonical-upstream"
                        :title="'点击将「' + modelId + '」填入右侧'"
                        @click="copyUpstreamToCanonical(modelId)"
                      >
                        <code>{{ modelId }}</code>
                      </button>
                      <button
                        type="button"
                        class="button ghost mini channel-mapping-fill-btn"
                        @click="copyUpstreamToCanonical(modelId)"
                      >填入</button>
                    </div>
                    <button
                      type="button"
                      class="channel-canonical-arrow-btn"
                      :title="'点击将「' + modelId + '」填入右侧输入框'"
                      :aria-label="'填入 ' + modelId"
                      @click="copyUpstreamToCanonical(modelId)"
                    >
                      <Icon name="arrow" :size="13" />
                    </button>
                    <div class="channel-canonical-input-wrap">
                      <span class="channel-canonical-input-prefix">
                        <Icon name="models" :size="13" />
                      </span>
                      <input
                        :id="`canonical-input-${modelId}`"
                        v-model="canonicalModels[modelId]"
                        placeholder="留空沿用上游名"
                        autocomplete="off"
                        spellcheck="false"
                      />
                      <button
                        v-if="canonicalModels[modelId]"
                        type="button"
                        class="channel-canonical-clear"
                        title="恢复默认（沿用上游名）"
                        @click="clearMapping(modelId)"
                      >
                        <Icon name="close" :size="12" />
                      </button>
                    </div>
                  </div>
                  <div class="channel-canonical-protocols" role="group" :aria-label="modelId + ' 协议覆盖'">
                    <span class="channel-canonical-protocols-label">协议</span>
                    <div class="model-protocol-pills">
                      <button
                        type="button"
                        class="model-protocol-pill is-inherit"
                        :class="{ 'is-active': !modelProtocols[modelId]?.length }"
                        :aria-pressed="!modelProtocols[modelId]?.length"
                        title="继承渠道启用的全部协议"
                        @click="resetModelProtocols(modelId)"
                      >继承渠道</button>
                      <button
                        v-for="option in enabledProtocolOptions"
                        :key="option.value"
                        type="button"
                        class="model-protocol-pill"
                        :class="{ 'is-active': isModelProtocolSelected(modelId, option.value) }"
                        :aria-pressed="isModelProtocolSelected(modelId, option.value)"
                        :title="option.label"
                        @click="toggleModelProtocol(modelId, option.value)"
                      >{{ option.shortLabel }}</button>
                    </div>
                    <span
                      v-if="modelProtocols[modelId]?.length"
                      class="model-protocol-priority"
                    >优先级：{{ modelProtocolPriorityLabel(modelId) }}</span>
                  </div>
                </div>
                <p v-if="!visibleMappingModels.length" class="channel-form-empty-inline">没有匹配的模型。</p>
              </div>
              <p class="channel-form-note">默认继承渠道协议；点击具体协议即可限制该模型仅使用选中的出站协议（多选时按点击顺序作为跨协议转换优先级）。</p>
            </template>
          </section>

          <section
            v-show="activeFormSection === 'routing'"
            id="channel-form-panel-routing"
            class="channel-form-section"
            role="tabpanel"
            aria-labelledby="channel-form-tab-routing"
          >
            <div class="channel-form-section-head">
              <div><h3>路由状态</h3><p>停用后不参与路由。凭据顺序在「模型路由」页统一配置。</p></div>
            </div>
            <div class="channel-form-row">
              <div class="channel-routing-card">
                <div class="field channel-enabled-field">
                  <span>渠道状态</span>
                  <button
                    type="button"
                    class="channel-status-toggle"
                    role="switch"
                    :class="form.enabled ? 'is-enabled' : 'is-disabled'"
                    :aria-checked="form.enabled"
                    :aria-label="form.enabled ? '渠道已启用' : '渠道已停用'"
                    :title="form.enabled ? '点击停用该渠道' : '点击启用该渠道'"
                    @click="form.enabled = !form.enabled"
                  >
                    <span class="channel-status-track" aria-hidden="true"><span></span></span>
                    <span class="channel-status-label">{{ form.enabled ? '启用' : '停用' }}</span>
                  </button>
                  <small>停用后不会参与模型路由。</small>
                </div>
              </div>
            </div>
          </section>
        </div>
      </form>
      <template #footer>
        <span v-if="isFormDirty" class="form-dirty-indicator"><span class="form-dirty-dot"></span>有未保存修改</span>
        <button type="button" class="button ghost" :disabled="saving" @click="closeChannelForm">取消</button>
        <button type="button" class="button primary" :disabled="saving || syncingModelKeyId !== null" @click="save">
          {{ saving ? '保存中…' : '保存渠道' }}
        </button>
      </template>

      <ChannelKeyRateLimitModal
        v-if="rateLimitTarget"
        :key-name="rateLimitTarget.key.name || '未命名密钥'"
        :rule="rateLimitTarget.rule"
        :usage="rateLimitTarget.key.dailyUsage"
        @close="rateLimitTarget = null"
        @save="applyRateLimit"
      />

    </Modal>

    <PriceEditorModal
      v-if="priceEditor"
      :channels="priceEditor.channels"
      :price="priceEditor.price"
      :prices="prices"
      :default-prices="defaultPrices"
      :initial-target="priceEditor.initialTarget"
      @close="priceEditor = null"
      @saved="onPriceSaved"
      @changed="onPriceChanged"
    />

    <DefaultPriceModal
      v-if="showDefaultPrices"
      ref="defaultPriceEditor"
      :prices="defaultPrices"
      :unpriced="priceSummaries"
      :channels="channels"
      @close="showDefaultPrices = false"
      @saved="onDefaultPricesSaved"
    />

    <ChannelKeyDisablePolicyModal
      v-if="keyDisablePolicyTarget"
      :channel-id="keyDisablePolicyTarget.id"
      :channel-name="keyDisablePolicyTarget.name"
      @close="keyDisablePolicyTarget = null"
      @saved="load"
    />
  </section>
</template>

<style scoped>
.channel-list-compact .channel-summary { gap: 16px; }
.channel-list-compact .channel-summary > div {
  padding: 0;
  gap: 6px;
  border: 0;
  background: none;
  box-shadow: none;
  backdrop-filter: none;
}
.channel-list-compact .table-panel { background: color-mix(in srgb, var(--surface-solid) 94%, transparent); }
.channel-compact-table {
  --health-columns: minmax(0, 1fr) minmax(70px, .65fr) minmax(106px, .9fr);
  table-layout: fixed;
  border-collapse: separate;
  border-spacing: 0;
}
.channel-compact-table th, .channel-compact-table td { padding: 7px 10px; }
.channel-compact-table th { height: 40px; }
.channel-compact-table td { height: 60px; }
.channel-compact-table .channel-name-col { padding-left: 15px; }
.channel-compact-table .actions-col { text-align: center; }
.channel-compact-table .row-actions { justify-content: center; }
.channel-compact-table .primary-cell { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-size: 14px; }
.channel-compact-table .channel-price-warning { padding: 1px 0; margin-top: 2px; background: none; font-size: 12px; }
.channel-compact-table .channel-key-summary { display: flex; flex-wrap: wrap; align-items: center; gap: 0 4px; }
.channel-detail-toggle { display: inline-flex; align-items: center; gap: 2px; margin-left: auto; padding: 1px 2px; border: 0; border-radius: 4px; background: transparent; color: var(--brand-deep); font: inherit; cursor: pointer; }
.channel-detail-toggle:hover { background: var(--info-soft); }
.channel-detail-meta { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 20px; margin-bottom: 8px; color: var(--muted); font-size: 12px; }
.channel-detail-row { background: var(--glass-field); }
.channel-detail-row :deep(.channel-model-list) { flex-direction: row; gap: 6px 12px; }
.channel-health-columns { display: grid; grid-template-columns: var(--health-columns); gap: 10px; text-align: right; }
.channel-health-columns > :first-child { text-align: left; }
.channel-list-toolbar .density-switch { flex: 0 0 auto; border: 1px solid var(--glass-line); }
.channel-list-toolbar .density-switch button { padding-inline: 9px; font-size: 12px; }
.channel-list-compact .channel-name-search { flex: 1 1 150px; max-width: 370px; }
.channel-list-filters :deep(.filter-chip-group.is-active .filter-chip-label) { display: none; }
.channel-list-filters :deep(.filter-chip-value) { max-width: 128px; border: 0; padding: 2px; background: none; }
@media (min-width: 641px) and (max-width: 960px) {
  .channel-compact-table .channel-name-col { padding-left: 10px; }
  .channel-compact-table .channel-health-columns { font-size: 11px; }
}
.channel-enabled-field { align-items: flex-start; }
.channel-routing-card { padding: 16px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--glass-field-strong); }
.channel-status-stack { display: flex; flex-direction: column; align-items: flex-start; gap: 5px; min-width: 0; max-width: 100%; }
.channel-status-stack > .channel-status-toggle,
.channel-status-stack > .channel-occupancy,
.channel-status-stack > .channel-cooldown,
.channel-status-stack > .channel-health-probe { margin-top: 0; }
.channel-name-head { display: flex; flex-wrap: nowrap; align-items: center; gap: 5px 6px; min-width: 0; margin-bottom: 3px; }
.channel-name-head .primary-cell { flex: 1 1 auto; min-width: 0; }
.provider-kind-badge { flex: 0 0 auto; }
.channel-name-head .channel-status-toggle { flex: 0 0 auto; gap: 4px; margin-left: auto; }
.channel-name-head .channel-status-track { width: 28px; height: 16px; }
.channel-name-head .channel-status-track > span { left: 2px; width: 10px; height: 10px; }
.channel-name-head .is-enabled .channel-status-track > span { transform: translateX(12px); }
.channel-id-cell :deep(.icon-button) { width: 24px; min-width: 24px; height: 24px; padding: 0; opacity: .75; }
.channel-id-cell :deep(.icon-button:hover), .channel-id-cell :deep(.icon-button:focus-visible) { opacity: 1; }
.channel-updated-cell { font-size: 12px; }
.channel-status-hint { padding: 2px 6px; font-size: 10px; }
.channel-mobile-keys .channel-status-hint { margin-top: 2px; justify-self: start; }
.channel-health-summary { display: flex; align-items: center; flex-wrap: wrap; gap: 5px; margin-top: 7px; }
.channel-health-summary .badge { padding: 3px 6px; font-size: 10px; }
.channel-health-failure { max-width: 190px; margin-top: 4px; overflow: hidden; color: var(--danger); text-overflow: ellipsis; white-space: nowrap; }
.channel-health-probe { margin-top: 3px; }
.channel-cooldown { display: flex; align-items: flex-start; gap: 4px; max-width: 100%; padding: 0; border: 0; background: transparent; color: var(--warning); font: inherit; font-size: 12px; line-height: 1.4; text-align: left; white-space: normal; overflow-wrap: anywhere; cursor: pointer; }
.channel-cooldown:hover { text-decoration: underline; }
.channel-form { display: block; --form-muted: color-mix(in srgb, var(--muted) 80%, var(--ink)); }
.channel-form-tabs { display: flex; align-items: stretch; gap: 2px; overflow-x: auto; scrollbar-width: none; }
.channel-form-tabs::-webkit-scrollbar { display: none; }
.channel-form-tab { position: relative; display: inline-flex; align-items: center; justify-content: center; gap: 6px; min-height: 46px; padding: 0 13px; border: 0; border-bottom: 2px solid transparent; background: transparent; color: color-mix(in srgb, var(--muted) 80%, var(--ink)); font: inherit; font-size: 13px; font-weight: 650; white-space: nowrap; cursor: pointer; transition: color .14s ease, border-color .14s ease; }
.channel-form-tab:hover { color: var(--ink); }
.channel-form-tab.is-active { color: var(--brand-deep); border-bottom-color: var(--brand); }
.channel-form-tab:focus-visible { outline: 2px solid var(--brand); outline-offset: -3px; border-radius: 8px 8px 0 0; }
.channel-form-tab-count { min-width: 18px; padding: 0 5px; border-radius: 999px; background: var(--glass-field); color: color-mix(in srgb, var(--muted) 80%, var(--ink)); font-size: 10px; font-variant-numeric: tabular-nums; line-height: 18px; text-align: center; }
.channel-form-tab.is-active .channel-form-tab-count { background: var(--info-soft); color: var(--brand-deep); }
.channel-form-sections { padding-top: 20px; }
.channel-form-section { display: grid; gap: 16px; padding: 0; border: 0; background: transparent; }
.channel-form-section-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; padding-bottom: 12px; border-bottom: 1px solid var(--glass-line); }
.channel-form-section-head h3 { margin: 0; font-size: 15px; letter-spacing: -0.01em; }
.channel-form-section-head p { margin: 4px 0 0; color: var(--form-muted); font-size: 12px; line-height: 1.5; }
.channel-form-section-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; }
.channel-form-row { display: grid; gap: 12px; }
.channel-form-row-two { grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr); }
.channel-form .field small { color: var(--form-muted); }
.channel-form-note { margin: 0; color: var(--form-muted); font-size: 11px; line-height: 1.6; }
.channel-form-empty { display: grid; justify-items: start; gap: 8px; padding: 20px; border: 1px dashed var(--glass-line); border-radius: 12px; background: var(--glass-field); }
.channel-form-empty > svg { color: var(--muted); }
.channel-form-empty strong { font-size: 13px; }
.channel-form-empty p { margin: 0; color: var(--form-muted); font-size: 12px; line-height: 1.5; }
.channel-form-empty .button.subtle { color: var(--brand-deep); }
.channel-form-empty-inline { margin: 0; padding: 16px; color: var(--form-muted); font-size: 12px; text-align: center; }

.protocol-table { display: grid; gap: 7px; }
.protocol-table-head { display: grid; grid-template-columns: 30px minmax(118px, .95fr) minmax(136px, 1.1fr) minmax(168px, 1.65fr) 68px 92px; align-items: center; gap: 10px; padding: 0 10px; color: var(--muted); font-size: 10px; font-weight: 650; letter-spacing: .02em; }
.protocol-row { display: grid; grid-template-columns: 30px minmax(118px, .95fr) minmax(136px, 1.1fr) minmax(168px, 1.65fr) 68px 92px; align-items: center; gap: 10px; padding: 9px 10px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); transition: border-color .14s ease, background-color .14s ease, opacity .14s ease; }
.protocol-row:not(.is-disabled) { background: var(--glass-field-strong); }
.protocol-row:not(.is-disabled):hover { border-color: color-mix(in srgb, var(--brand) 28%, var(--glass-border)); }
.protocol-row.is-disabled { opacity: .58; background: var(--glass-field); }
.protocol-check { display: grid; place-items: center; }
.protocol-check input { width: 16px; min-height: auto; height: 16px; margin: 0; }
.protocol-name { min-width: 0; }
.protocol-name strong { display: block; overflow: hidden; color: var(--ink); font-size: 12.5px; text-overflow: ellipsis; white-space: nowrap; }
.protocol-row select { min-height: 34px; padding: 6px 30px 6px 9px; font-size: 12px; }
.protocol-row .protocol-base-url { min-width: 0; min-height: 34px; padding: 6px 9px; font-size: 12px; }
.protocol-order-actions { display: flex; gap: 4px; }
.protocol-order-actions .icon-button { width: 32px; height: 32px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--glass-field); color: var(--muted); font-size: 14px; }
.protocol-order-actions .icon-button:hover:not(:disabled) { border-color: var(--brand); color: var(--brand); }
.protocol-probe-cell { min-width: 0; }
.protocol-probe-cell .badge { max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.protocol-probe-row { display: flex; align-items: center; flex-wrap: wrap; gap: 9px; }
.protocol-probe-row .button { flex: 0 0 auto; }
.form-dirty-indicator { display: inline-flex; align-items: center; gap: 7px; margin-right: auto; color: var(--warning); font-size: 12px; font-weight: 650; }
.form-dirty-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--warning-fill); box-shadow: 0 0 0 3px var(--warning-soft); }

.channel-key-workspace { display: grid; grid-template-columns: 210px minmax(0, 1fr); align-items: start; gap: 18px; min-width: 0; }
.channel-key-nav { display: grid; align-content: start; gap: 3px; min-width: 0; }
.channel-key-tabs { display: grid; gap: 3px; min-width: 0; margin-top: 0; padding: 0; overflow: visible; }
.channel-key-nav-item { display: flex; align-items: flex-start; gap: 9px; width: 100%; padding: 10px 11px; border: 1px solid transparent; border-radius: 10px; background: transparent; color: var(--ink); text-align: left; cursor: pointer; font: inherit; transition: background .14s ease, border-color .14s ease, box-shadow .14s ease; }
.channel-key-nav-item:hover { background: var(--glass-field); }
.channel-key-nav-item.is-active { border-color: color-mix(in srgb, var(--brand) 34%, var(--glass-line)); background: var(--glass-field-strong); box-shadow: var(--shadow-soft); }
.channel-key-nav-item:focus-visible { outline: 2px solid var(--brand); outline-offset: 1px; }
.channel-key-nav-dot { width: 8px; height: 8px; flex: 0 0 auto; margin-top: 5px; border-radius: 50%; background: var(--line-strong); }
.channel-key-nav-dot.is-success { background: var(--success-fill); box-shadow: 0 0 0 3px var(--success-soft); }
.channel-key-nav-dot.is-warning { background: var(--warning-fill); box-shadow: 0 0 0 3px var(--warning-soft); }
.channel-key-nav-dot.is-danger { background: var(--danger-fill); box-shadow: 0 0 0 3px var(--danger-soft); }
.channel-key-nav-body { display: grid; gap: 3px; min-width: 0; flex: 1 1 auto; }
.channel-key-nav-name { overflow: hidden; color: var(--ink); font-size: 12.5px; font-weight: 650; text-overflow: ellipsis; white-space: nowrap; }
.channel-key-nav-meta { overflow: hidden; color: var(--form-muted); font-size: 10.5px; text-overflow: ellipsis; white-space: nowrap; }
.channel-key-nav-live { flex: 0 0 auto; min-width: 18px; padding: 0 5px; border-radius: 999px; background: var(--success-soft); color: var(--success); font-size: 10px; font-variant-numeric: tabular-nums; line-height: 18px; text-align: center; }
.channel-key-nav .channel-key-add { justify-content: flex-start; margin-top: 6px; }
.channel-key-detail { min-width: 0; padding: 16px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--glass-field); }
.channel-key-accordion { display: grid; gap: 8px; }
.channel-key-accordion-item { overflow: hidden; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--glass-field); }
.channel-key-accordion-item.is-open { border-color: var(--glass-highlight); }
.channel-key-accordion-head { display: flex; align-items: center; gap: 10px; width: 100%; padding: 12px; border: 0; background: transparent; color: var(--ink); font: inherit; text-align: left; cursor: pointer; }
.channel-key-accordion-head:focus-visible { outline: 2px solid var(--brand); outline-offset: -3px; }
.channel-key-accordion-chevron { flex: 0 0 auto; color: var(--muted); transition: transform .16s ease; }
.channel-key-accordion-item.is-open .channel-key-accordion-chevron { transform: rotate(180deg); }
.channel-key-accordion-panel { padding: 0 12px 14px; border-top: 1px solid var(--glass-line); }
.channel-key-accordion-panel .channel-key-editor { padding-top: 14px; }
.channel-key-accordion > .channel-key-add { justify-self: start; }

.channel-mapping-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.channel-mapping-search { flex: 1 1 220px; max-width: 320px; }
.channel-mapping-batch-bar { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; padding: 9px 12px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); }
.channel-mapping-batch-selection { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.channel-mapping-select-all { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 550; color: var(--ink); cursor: pointer; }
.channel-mapping-select-all input,
.channel-mapping-row-check input { width: 15px; height: 15px; accent-color: var(--brand); cursor: pointer; }
.channel-mapping-batch-protocols { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.channel-mapping-batch-actions { display: inline-flex; align-items: center; gap: 6px; padding-left: 8px; border-left: 1px solid var(--glass-line); }
.channel-mapping-batch-label { color: var(--form-muted); font-size: 11px; font-weight: 600; }
.channel-canonical-section { display: grid; gap: 8px; padding: 12px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--glass-field); }
.channel-canonical-header,
.channel-canonical-main { display: grid; grid-template-columns: 20px minmax(0, 1.15fr) 28px minmax(0, 1.85fr); align-items: center; gap: 10px; min-width: 0; }
.channel-canonical-header { padding: 0 12px; color: var(--form-muted); font-size: 10.5px; font-weight: 650; letter-spacing: .02em; }
.channel-canonical-row { display: grid; grid-template-columns: minmax(0, 1fr); align-items: stretch; gap: 9px; padding: 10px 12px; border: 1px solid var(--glass-line); border-radius: 11px; background: var(--glass-field-strong); box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03); transition: border-color .14s ease, background-color .14s ease, box-shadow .14s ease; }
.channel-canonical-row:hover { border-color: color-mix(in srgb, var(--brand) 28%, var(--glass-border)); }
.channel-canonical-row.is-selected { border-color: color-mix(in srgb, var(--brand) 52%, var(--glass-line)); background: color-mix(in srgb, var(--brand) 5%, var(--glass-field-strong)); }
.channel-canonical-row.has-protocol-override { border-left: 3px solid var(--brand); }
.channel-mapping-row-check { display: inline-flex; align-items: center; justify-content: center; cursor: pointer; }
.channel-canonical-protocols { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding-top: 8px; padding-left: 30px; border-top: 1px dashed var(--glass-line); }
.channel-canonical-protocols-label { color: var(--form-muted); font-size: 10.5px; font-weight: 600; flex: 0 0 auto; }
.model-protocol-pills { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.model-protocol-priority { padding: 2px 8px; border-radius: 999px; background: var(--info-soft); color: var(--brand-deep); font-size: 10.5px; font-weight: 600; }
.model-protocol-pill { display: inline-flex; align-items: center; justify-content: center; min-height: 26px; padding: 3px 10px; border: 1px solid var(--glass-line); border-radius: 999px; background: var(--glass-field); color: var(--muted); font: inherit; font-size: 11px; font-weight: 550; line-height: 1.2; cursor: pointer; transition: border-color .14s ease, background-color .14s ease, color .14s ease; }
.model-protocol-pill:hover { border-color: var(--glass-highlight); color: var(--ink); }
.model-protocol-pill:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; }
.model-protocol-pill.is-active { border-color: var(--brand); background: color-mix(in srgb, var(--brand) 14%, var(--glass-field-strong)); color: var(--brand-deep); font-weight: 650; }
.model-protocol-pill.is-inherit.is-active { border-color: var(--line-strong); background: color-mix(in srgb, var(--ink) 8%, var(--glass-field-strong)); color: var(--ink); }
.channel-canonical-model { display: flex; align-items: center; gap: 7px; min-width: 0; }
.channel-canonical-model .channel-canonical-upstream { min-width: 0; flex: 1 1 auto; }
.channel-canonical-input-wrap input { min-height: 34px; height: 34px; background: var(--glass-field); font-size: 12px; }
.channel-canonical-input-wrap input::placeholder { color: var(--form-muted); opacity: 1; font-size: 10.5px; }
.channel-mapping-search.search-box input::placeholder { color: var(--form-muted); opacity: 1; }
.channel-mapping-fill-btn { display: none; }

.channel-occupancy {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--muted);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  padding: 3px 0;
  border: 0;
  border-radius: 4px;
  background: transparent;
  font-family: inherit;
  cursor: pointer;
}
.channel-occupancy:hover { color: var(--brand); }
.channel-occupancy:focus-visible { outline: 2px solid var(--brand); outline-offset: 3px; }

.channel-occupancy-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--line-strong);
}

.channel-occupancy.is-active { color: var(--success); font-weight: 600; }
.channel-occupancy.is-active .channel-occupancy-dot {
  background: var(--success-fill);
  box-shadow: 0 0 0 3px var(--success-soft);
}

.channel-mobile-list,
.channel-mobile-empty { display: none; }

/* 640px 以下使用摘要卡片；完整模型、密钥和延迟放进展开详情。 */
@media (max-width: 640px) {
  .channel-table-view { display: none; }
  :deep(.table-scroll-hint) { display: none !important; }
  .channel-list-toolbar { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; padding: 10px; }
  .channel-list-toolbar .channel-name-search { width: 100%; min-width: 0; }
  .channel-list-toolbar .density-switch { grid-column: 2; grid-row: 1; }
  .channel-list-toolbar .density-switch button { min-height: 32px; }
  .channel-list-filters { grid-column: 1 / -1; justify-content: flex-start; gap: 6px; }
  .channel-list-filters :deep(.filter-select-trigger) { gap: 4px; padding-inline: 8px; }
  .channel-list-compact .channel-summary { gap: 12px; }
  .channel-list-compact .channel-page-actions { gap: 6px; }
  .channel-list-compact .channel-page-actions .button { padding-inline: 8px; }
  .channel-list-compact .channel-mobile-list { padding: 0; gap: 0; }
  .channel-list-compact .channel-mobile-card {
    min-width: 0;
    padding: 12px 14px;
    gap: 6px;
    border: 0;
    border-radius: 0;
    background: transparent;
    box-shadow: none;
    border-bottom: 1px solid var(--glass-line);
  }
  .channel-list-compact .channel-mobile-details-toggle { min-height: 40px; padding-inline: 10px; }
  .channel-list-compact .channel-mobile-actions { padding-top: 0; border: 0; }
  .channel-mobile-list {
    display: grid;
    flex: 1 1 auto;
    align-content: start;
    gap: 12px;
    min-height: 0;
    padding: 12px;
    overflow: auto;
  }
  .channel-mobile-empty { display: block; padding: 28px 12px; text-align: center; }
  .channel-mobile-card {
    display: grid;
    gap: 11px;
    padding: 14px;
    border: 1px solid var(--glass-border);
    border-radius: var(--radius-md);
    background: var(--glass-surface-strong);
    box-shadow: var(--shadow-soft), var(--glass-inset);
    transition: border-color 0.15s ease;
  }
  .channel-mobile-card:hover { border-color: color-mix(in srgb, var(--brand) 26%, var(--glass-border)); }
  .channel-mobile-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
  .channel-mobile-identity { display: grid; flex: 1 1 auto; gap: 3px; min-width: 0; }
  .channel-mobile-name { min-width: 0; color: var(--ink); font-size: 14px; font-weight: 650; line-height: 1.35; overflow-wrap: anywhere; text-decoration: none; }
  a.channel-mobile-name:hover { color: var(--brand); text-decoration: underline; }
  .channel-mobile-id { display: grid; grid-template-columns: minmax(0, 1fr) 40px; align-items: center; gap: 4px; width: 100%; min-width: 0; }
  .channel-mobile-id :deep(.icon-button) { width: 40px; min-width: 40px; height: 40px; }
  .channel-mobile-id .channel-id-text { min-width: 0; }
  .channel-mobile-keys { line-height: 1.5; }
  .channel-mobile-head .channel-status-toggle { flex: 0 0 auto; }
  .channel-mobile-status { display: grid; gap: 6px; }
  .channel-mobile-status-main { display: flex; align-items: center; justify-content: space-between; gap: 12px; min-width: 0; }
  .channel-mobile-status-main .channel-occupancy { flex: 0 0 auto; margin: 0; }
  .channel-mobile-card .channel-cooldown { margin: 0; }
  .channel-mobile-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
  .channel-mobile-meta .channel-protocol-matrix { gap: 4px; }
  .channel-mobile-price-warning { justify-self: start; margin-top: 0; min-height: 32px; padding: 4px 8px; }
  .channel-mobile-updated { margin-left: auto; color: var(--muted); font-size: 11px; }
  .channel-mobile-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding-top: 9px; border-top: 1px solid var(--glass-line); }
  .channel-mobile-actions .button,
  .channel-mobile-actions .icon-button,
  .channel-mobile-actions :deep(.icon-button) { min-height: 40px; }
  .channel-mobile-actions .icon-button,
  .channel-mobile-actions :deep(.icon-button) { width: 40px; height: 40px; }
  .channel-mobile-details-toggle { margin-left: auto; }
  .channel-mobile-details { display: grid; gap: 10px; padding-top: 10px; border-top: 1px solid var(--glass-line); }
  .channel-mobile-detail-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 8px 12px; }
  .channel-mobile-detail-item { display: grid; gap: 2px; min-width: 0; }
  .channel-mobile-detail-item span { color: var(--muted); font-size: 10px; }
  .channel-mobile-detail-item strong { font-size: 12px; font-weight: 600; overflow-wrap: anywhere; }
  .channel-mobile-detail-section { display: grid; gap: 5px; min-width: 0; }
  .channel-mobile-detail-label { color: var(--muted); font-size: 10px; font-weight: 600; }
  .channel-mobile-detail-models { display: flex; flex-wrap: wrap; gap: 6px; }
  .channel-mobile-detail-model { display: inline-flex; align-items: center; gap: 4px; max-width: 100%; }
  .channel-mobile-detail-keys { display: grid; gap: 6px; }
  .channel-mobile-key { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: 2px 6px; min-width: 0; font-size: 12px; }
  .channel-mobile-key-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .channel-mobile-key-meta { grid-column: 1 / -1; }
}

@media (max-width: 385px) {
  .channel-page-actions .button { padding-inline: 7px; }
  .channel-list-compact .channel-page-actions .button { padding-inline: 6px; }
  .channel-list-compact .logs-refresh-label:has(.logs-refresh-interval) > :first-child,
  .channel-page-actions > .button > svg,
  .channel-list-filters :deep(.filter-select-trigger > svg) { display: none; }
  .channel-list-filters :deep(.filter-select-trigger) { padding-inline: 7px; }
  .channel-mobile-actions { gap: 3px; }
  .channel-mobile-actions .channel-mobile-details-toggle { padding-inline: 6px; }
  .channel-mobile-detail-grid { grid-template-columns: 1fr; }
}

@media (max-width: 820px) {
  .protocol-table-head { display: none; }
  .protocol-row {
    grid-template-columns: 32px minmax(0, 1fr) auto;
    grid-template-areas:
      "check name order"
      "auth auth auth"
      "base base base"
      "probe probe probe";
    gap: 8px;
    padding: 10px;
  }
  .protocol-check { grid-area: check; }
  .protocol-name { grid-area: name; }
  .protocol-row select { grid-area: auth; width: 100%; }
  .protocol-row .protocol-base-url { grid-area: base; width: 100%; }
  .protocol-order-actions { grid-area: order; }
  .protocol-probe-cell { grid-area: probe; }
  .channel-key-workspace { grid-template-columns: minmax(168px, 196px) minmax(0, 1fr); gap: 14px; }
  .channel-mapping-batch-actions { padding-left: 0; border-left: 0; }
}

@media (max-width: 640px) {
  .channel-form-tabs { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 0; overflow: visible; }
  .channel-form-tab { min-height: 44px; padding: 0 2px; font-size: 12px; }
  .channel-form-tab-count { display: none; }
  .channel-form-sections { padding-top: 16px; }
  .channel-form-section { gap: 14px; }
  .channel-form-section-head { align-items: flex-start; }
  .channel-form-section-head h3 { font-size: 14px; }
  .channel-form-section-actions { justify-content: flex-start; }
  .channel-form-row-two { grid-template-columns: 1fr; }
  .channel-form-note { font-size: 12px; }
  .channel-form .field input,
  .channel-form .field select,
  .channel-form .field textarea { min-height: 44px; font-size: 16px; }
  .channel-form .field small { font-size: 12px; }
  .channel-form .button.mini { min-height: 40px; }

  .protocol-check { min-height: 44px; }
  .protocol-check input { width: 18px; height: 18px; }
  .protocol-row select { min-height: 44px; font-size: 16px; }
  .protocol-row .protocol-base-url { min-height: 44px; font-size: 16px; }
  .protocol-order-actions .icon-button { width: 40px; height: 40px; }
  .protocol-probe-row { align-items: flex-start; flex-direction: column; gap: 7px; }

  .channel-key-accordion { gap: 7px; }
  .channel-key-accordion-head { min-height: 56px; padding: 11px 12px; }
  .channel-key-nav-meta { font-size: 11.5px; }
  .channel-key-accordion-panel { padding: 0 11px 12px; }
  .channel-key-accordion-panel .channel-key-editor { padding-top: 12px; }
  .channel-key-accordion > .channel-key-add { width: 100%; min-height: 42px; }

  .channel-mapping-toolbar { align-items: stretch; flex-direction: column; }
  .channel-mapping-toolbar > .button { align-self: flex-start; }
  .channel-mapping-search { width: 100%; max-width: none; min-height: 44px; }
  .channel-mapping-search input { height: 44px; min-height: 44px; font-size: 16px; }
  .channel-canonical-section { padding: 10px; }
  .channel-mapping-batch-bar { flex-direction: column; align-items: stretch; gap: 8px; }
  .channel-mapping-batch-protocols { gap: 6px; }
  .channel-canonical-header { display: none; }
  .channel-canonical-row { gap: 8px; padding: 9px 10px; }
  .channel-canonical-main { grid-template-columns: 24px minmax(0, 1fr); gap: 7px 8px; }
  .channel-canonical-main .channel-canonical-input-wrap { grid-column: 1 / -1; }
  .channel-canonical-model { flex-wrap: wrap; }
  .channel-canonical-upstream { min-height: 40px; }
  .channel-canonical-arrow-btn { display: none; }
  .channel-canonical-protocols { padding-left: 0; gap: 6px; }
  .model-protocol-pill { min-height: 32px; padding: 4px 10px; font-size: 12px; }
  .channel-mapping-fill-btn { display: inline-flex; }
  .channel-canonical-input-wrap input { min-height: 44px; height: 44px; padding-right: 46px !important; font-size: 16px; }
  .channel-canonical-input-wrap input::placeholder { font-size: 12px; }
  .channel-canonical-clear { width: 34px; height: 34px; }
}
/* 降低透明度时，渠道表单与密钥区的玻璃表面回退到实色。 */
@media (prefers-reduced-transparency: reduce) {
  .channel-form-empty,
  .channel-routing-card,
  .channel-key-nav-item.is-active,
  .channel-key-detail,
  .channel-key-accordion-item,
  .channel-mapping-batch-bar,
  .channel-canonical-section,
  .channel-canonical-row,
  .channel-mobile-card,
  .protocol-row,
  .channel-canonical-input-wrap input {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }

  .channel-form-tab-count,
  .protocol-order-actions .icon-button {
    background: var(--bg);
  }
}
</style>
