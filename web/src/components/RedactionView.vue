<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import type {
  RedactionAction,
  RedactionBodyComparison,
  RedactionHitComparison,
  RedactionPreview,
  RedactionPreviewMode,
  RedactionRequest,
  RedactionRequestHit,
  RedactionSettings,
  RedactionStats,
  RedactionValue,
} from '../types/api'
import { formatNumber, formatTime } from '../utils/format'
import { createLatestRequestGuard } from '../utils/latestRequest'
import { redactionDayBuckets, redactionHourBuckets } from '../utils/redactionDays'
import {
  DEFAULT_PREVIEW_JSON,
  DEFAULT_PREVIEW_TEXT,
  splitPlaceholderSegments,
} from '../utils/redactionHelpers'
import CopyButton from './CopyButton.vue'
import CursorLoadMore from './CursorLoadMore.vue'
import ErrorState from './ErrorState.vue'
import FilterSelect from './FilterSelect.vue'
import Icon from './Icon.vue'
import ProtocolIcon from './ProtocolIcon.vue'
import RedactionBodyComparisonPanel from './RedactionBodyComparisonPanel.vue'
import RedactionSettingsModal from './RedactionSettingsModal.vue'

type ChartMetric = 'masked' | 'requests' | 'warned' | 'blocked'
type ValueSort = 'count' | 'recent' | 'unrecovered' | 'requests'

interface ActiveTimeBucket {
  label: string
  from: number
  to: number
}

const emit = defineEmits<{
  (event: 'open-log', requestId: string): void
}>()

const days = ref(7)
const settings = ref<RedactionSettings | null>(null)
const stats = ref<RedactionStats | null>(null)
const requests = ref<RedactionRequest[]>([])
const values = ref<RedactionValue[]>([])
const loading = ref(true)
const refreshing = ref(false)
const listLoading = ref(false)
const loadingMore = ref(false)
const hasMoreRequests = ref(false)
const hasMoreValues = ref(false)
const requestPageSize = ref(25)
const valuePageSize = ref(25)
const error = ref('')
const tab = ref<'requests' | 'values'>('requests')

const modelFilter = ref('')
const clientKeyFilter = ref('')
const kindFilter = ref('')
const protocolFilter = ref('')
const actionFilter = ref('')
const unrecoveredOnly = ref(false)
const valueSort = ref<ValueSort>('count')
const requestSearchQuery = ref('')
const valueSearchQuery = ref('')
const searchQuery = computed({
  get: () => (tab.value === 'requests' ? requestSearchQuery.value : valueSearchQuery.value),
  set: (value: string) => {
    if (tab.value === 'requests') requestSearchQuery.value = value
    else valueSearchQuery.value = value
  },
})

const chartMetric = ref<ChartMetric>('masked')
const hoveredBucket = ref<{ label: string; text: string } | null>(null)
const activeTimeBucket = ref<ActiveTimeBucket | null>(null)
const showAllKinds = ref(false)
const expandedRequestId = ref<number | null>(null)
const showSettings = ref(false)
const toggling = ref(false)
const previewMode = ref<RedactionPreviewMode>('text')
const previewAuto = ref(false)
const previewing = ref(false)
const previewResult = ref<RedactionPreview | null>(null)
const previewError = ref('')
const lastAllowlistedSample = ref<string | null>(null)
const redactionComparison = ref<RedactionBodyComparison | null>(null)
const redactionComparisonLoading = ref(false)
const redactionComparisonError = ref('')
interface HitComparisonState {
  open: boolean
  loading: boolean
  error: string
  data: RedactionHitComparison | null
}
const hitComparisons = ref<Record<string, HitComparisonState>>({})
const hitComparisonNowTick = ref(Date.now())
const hitComparisonGenerations = new Map<string, number>()
const hitComparisonExpiryTimers = new Map<string, ReturnType<typeof setTimeout>>()
let hitComparisonRequestSeq = 0
let hitComparisonTickTimer: ReturnType<typeof setInterval> | undefined
const statsRequests = createLatestRequestGuard()
const listRequests = createLatestRequestGuard()
let listAbort: AbortController | null = null
let filterTimer: number | null = null
let previewTimer: number | null = null
let previewGeneration = 0
let previewAbort: AbortController | null = null
let redactionComparisonGeneration = 0
let redactionComparisonExpiryTimer: ReturnType<typeof setTimeout> | undefined
const valuesOffset = ref(0)
const allowlistingKey = ref('')
const previewText = ref(DEFAULT_PREVIEW_TEXT)
const previewJson = ref(DEFAULT_PREVIEW_JSON)

const currentPreviewInput = computed({
  get: () => (previewMode.value === 'json' ? previewJson.value : previewText.value),
  set: (value: string) => {
    if (previewMode.value === 'json') previewJson.value = value
    else previewText.value = value
  },
})

const protocolLabels: Record<string, string> = {
  chat_completions: 'Chat Completions',
  responses: 'Responses',
  messages: 'Messages',
  gemini: 'Gemini',
}

const protocolOptions = [
  { value: '', label: '全部协议' },
  { value: 'chat_completions', label: 'Chat Completions' },
  { value: 'responses', label: 'Responses' },
  { value: 'messages', label: 'Messages' },
  { value: 'gemini', label: 'Gemini' },
]

const actionLabels: Record<string, string> = {
  mask: '脱敏',
  warn: '仅提醒',
  block: '拦截',
}

const actionFilterOptions = [
  { value: '', label: '全部动作' },
  { value: 'mask', label: '含脱敏' },
  { value: 'warn', label: '含仅提醒' },
  { value: 'block', label: '已拦截' },
]

const valueSortOptions = [
  { value: 'count', label: '按命中次数' },
  { value: 'recent', label: '按最近出现' },
  { value: 'unrecovered', label: '按未恢复数' },
  { value: 'requests', label: '按影响请求' },
]

const chartMetrics: ChartMetric[] = ['masked', 'requests', 'warned', 'blocked']
const chartMetricMeta: Record<ChartMetric, { label: string; unit: string }> = {
  masked: { label: '脱敏', unit: '处' },
  requests: { label: '请求', unit: '次' },
  warned: { label: '提醒', unit: '处' },
  blocked: { label: '拦截', unit: '次' },
}

const kindLabels = computed<Record<string, string>>(() => {
  const map: Record<string, string> = {}
  for (const kind of settings.value?.kinds || []) map[kind.id] = kind.label
  map.TERM = map.TERM || '自定义词'
  for (const rule of settings.value?.rules || []) map[rule.kind] = map[rule.kind] || rule.kind
  return map
})

const kindGroups = computed<Record<string, string>>(() => {
  const map: Record<string, string> = {}
  for (const kind of settings.value?.kinds || []) map[kind.id] = kind.group
  map.TERM = 'custom'
  for (const rule of settings.value?.rules || []) map[rule.kind] = 'custom'
  return map
})

function metricValue(
  item: { maskedCount: number; requests: number; warnedCount?: number; blockedRequests?: number } | undefined,
  metric: ChartMetric,
): number {
  if (!item) return 0
  if (metric === 'requests') return item.requests
  if (metric === 'warned') return item.warnedCount ?? 0
  if (metric === 'blocked') return item.blockedRequests ?? 0
  return item.maskedCount
}

const chartSeries = computed(() => {
  const meta = chartMetricMeta[chartMetric.value]
  if (days.value === 1) {
    const hourly = stats.value?.hourly || []
    const hasOneDayRange = stats.value?.days === 1 && stats.value.from != null && stats.value.to != null
    const buckets = hasOneDayRange
      ? redactionHourBuckets(stats.value!.from, stats.value!.to)
      : redactionHourBuckets()
    return buckets.map((bucket) => {
      const point = hourly.find((item) => item.bucketStart === bucket.bucketStart)
      const value = metricValue(point, chartMetric.value)
      return {
        key: `h-${bucket.bucketStart}`,
        label: bucket.label,
        from: hasOneDayRange ? Math.max(bucket.bucketStart, stats.value!.from) : bucket.bucketStart,
        to: hasOneDayRange ? Math.min(bucket.bucketEnd, stats.value!.to + 1) : bucket.bucketEnd,
        value,
        fullLabel: `${bucket.fullDateLabel} · ${meta.label} ${formatNumber(value)} ${meta.unit}`,
      }
    })
  }
  const daily = stats.value?.daily || []
  return redactionDayBuckets(days.value).map((bucket) => {
    const point = daily.find((item) => item.bucketStart === bucket.localMidnight)
    const value = metricValue(point, chartMetric.value)
    return {
      key: `d-${bucket.localMidnight}`,
      label: bucket.label,
      from: bucket.localMidnight,
      to: bucket.bucketEnd,
      value,
      fullLabel: `${bucket.label} · ${meta.label} ${formatNumber(value)} ${meta.unit}`,
    }
  })
})

const chartMax = computed(() => Math.max(1, ...chartSeries.value.map((point) => point.value)))
const chartAxisLeft = computed(() => chartSeries.value[0]?.label || '')
const chartAxisRight = computed(() => (days.value === 1 ? '现在' : '今天'))
const chartCaption = computed(() => {
  if (hoveredBucket.value) return hoveredBucket.value.text
  if (activeTimeBucket.value) return `已筛选时段：${activeTimeBucket.value.label}（再次点击柱体可取消）`
  const meta = chartMetricMeta[chartMetric.value]
  const total = chartSeries.value.reduce((sum, item) => sum + item.value, 0)
  return `${days.value === 1 ? '近 24 小时' : `近 ${days.value} 天`}${meta.label}合计 ${formatNumber(total)} ${meta.unit}，点击柱体可筛查对应时段`
})

const activeTabCount = computed(() => (tab.value === 'requests' ? requests.value.length : values.value.length))

function keepSelected(options: Array<{ value: string; label: string }>, selectedValue: string, fallbackLabel?: string) {
  if (!selectedValue || options.some((opt) => opt.value === selectedValue)) return options
  return [...options, { value: selectedValue, label: fallbackLabel || selectedValue }]
}

const modelSelectOptions = computed(() => {
  const fromApi = stats.value?.availableModels?.length
    ? stats.value.availableModels
    : (stats.value?.byModel || []).map((item) => item.name)
  const opts = [{ value: '', label: '全部模型' }, ...fromApi.map((name) => ({ value: name, label: name }))]
  return keepSelected(opts, modelFilter.value)
})

const clientKeySelectOptions = computed(() => {
  const source = stats.value?.availableClientKeys?.length
    ? stats.value.availableClientKeys
    : (stats.value?.byClientKey || [])
  const opts = [
    { value: '', label: '全部密钥' },
    ...source.map((item) => ({ value: item.id || '__unassigned_key__', label: item.name })),
  ]
  return keepSelected(opts, clientKeyFilter.value, clientKeyFilter.value === '__unassigned_key__' ? '未知密钥' : clientKeyFilter.value)
})

const kindOptions = computed(() => stats.value?.byKind || [])
const kindSelectOptions = computed(() => {
  const opts = [
    { value: '', label: '全部类型' },
    ...kindOptions.value.map((item) => ({ value: item.kind, label: `${kindLabel(item.kind)} (${item.count})` })),
  ]
  return keepSelected(opts, kindFilter.value, kindLabel(kindFilter.value))
})

const visibleKinds = computed(() => (showAllKinds.value ? kindOptions.value : kindOptions.value.slice(0, 6)))

const hasActiveFilters = computed(() => {
  if (tab.value === 'requests') {
    return Boolean(
      modelFilter.value ||
      clientKeyFilter.value ||
      kindFilter.value ||
      protocolFilter.value ||
      actionFilter.value ||
      unrecoveredOnly.value ||
      activeTimeBucket.value ||
      requestSearchQuery.value.trim(),
    )
  }
  return Boolean(kindFilter.value || unrecoveredOnly.value || valueSearchQuery.value.trim() || valueSort.value !== 'count')
})

const modelInsightsMax = computed(() => Math.max(1, ...(stats.value?.byModel || []).map((item) => item.maskedCount || item.requests)))
const clientKeyInsightsMax = computed(() => Math.max(1, ...(stats.value?.byClientKey || []).map((item) => item.maskedCount || item.requests)))
const topValuesMax = computed(() => Math.max(1, ...(stats.value?.topValues || []).map((item) => item.count)))
const hasInsights = computed(
  () =>
    (stats.value?.byModel.length || 0) > 0 ||
    (stats.value?.byClientKey.length || 0) > 0 ||
    (stats.value?.topValues.length || 0) > 0,
)

const enabledSummary = computed(() => {
  const current = settings.value
  if (!current) return '加载中'
  if (!current.enabled) return '已关闭'
  if (current.secretsEnabled && current.personalEnabled) return '机密与个人信息'
  if (current.secretsEnabled) return '仅机密信息'
  if (current.personalEnabled) return '仅个人信息'
  if (current.customWords.length || current.rules.length) return '仅自定义规则'
  return '已开启（未选择类型）'
})

const actionOverridesList = computed(() => {
  const map = settings.value?.actions || {}
  return Object.entries(map).map(([kind, action]) => ({ kind, action }))
})

const enabledPersonalCategories = computed(() => {
  const current = settings.value
  if (!current || !current.personalEnabled) return []
  return (current.categoryOptions || [])
    .filter((option) => current.categories[option.id] ?? option.defaultOn)
    .map((option) => option.label)
})

const heroPrimaryCount = computed(() => {
  const current = stats.value
  if (!current) return 0
  if (current.maskedCount === 0 && current.warnedCount > 0) return current.warnedCount
  return current.maskedCount
})

const heroPrimaryLabel = computed(() => {
  const current = stats.value
  if (current && current.maskedCount === 0 && current.warnedCount > 0) return '处仅提醒命中'
  return '处已脱敏'
})

const maskedPreviewSegments = computed(() => splitPlaceholderSegments(previewResult.value?.maskedText || ''))

function requestComparisonUnavailableText(row: RedactionRequest): string {
  if (settings.value?.requestBodyLoggingEnabled === false) {
    return '未开启请求正文记录，不会生成脱敏前后比对（可在「系统配置 → 请求日志保留」中开启）。'
  }
  if (row.hits.some((hit) => hit.comparisonAvailable)) {
    return '完整正文比对不可用（可能超过 512 KiB 或超出最近 32 条限制），可点击上方各命中项的「查看对比」直接查看脱敏前后的值。'
  }
  return '该请求的脱敏前后比对已过期或不可用（完整正文仅保留最近 32 条、单条约 512 KiB 以内；命中值对比仅保留最近 512 条，均保留 30 分钟）。'
}

function kindLabel(kind: string): string {
  return kindLabels.value[kind] || kind
}

function kindGroup(kind: string): string {
  return kindGroups.value[kind] || 'custom'
}

function protocolLabel(protocol: string): string {
  return protocolLabels[protocol] || protocol
}

function actionLabel(action: string): string {
  return actionLabels[action] || action
}

function requestKindEntries(row: RedactionRequest): Array<[string, number]> {
  return Object.entries(row.kinds).sort((left, right) => right[1] - left[1])
}

function barHeight(value: number): string {
  if (value <= 0) return '0%'
  return `${Math.max(4, Math.round((value / chartMax.value) * 100))}%`
}

function insightWidth(value: number, max: number): string {
  if (value <= 0) return '0%'
  return `${Math.max(4, Math.round((value / Math.max(1, max)) * 100))}%`
}

function toggleRequest(id: number): void {
  clearRedactionComparison()
  expandedRequestId.value = expandedRequestId.value === id ? null : id
}

function stopHitComparisonTicker(): void {
  if (hitComparisonTickTimer != null) {
    clearInterval(hitComparisonTickTimer)
    hitComparisonTickTimer = undefined
  }
}

function ensureHitComparisonTicker(): void {
  if (hitComparisonTickTimer != null) return
  hitComparisonTickTimer = setInterval(() => {
    hitComparisonNowTick.value = Date.now()
  }, 15_000)
}

function clearHitComparisons(): void {
  stopHitComparisonTicker()
  for (const timer of hitComparisonExpiryTimers.values()) {
    clearTimeout(timer)
  }
  hitComparisonExpiryTimers.clear()
  hitComparisonGenerations.clear()
  hitComparisons.value = {}
}

function hitComparisonState(placeholder: string): HitComparisonState | undefined {
  return hitComparisons.value[placeholder]
}

function hitComparisonValues(placeholder: string) {
  return hitComparisons.value[placeholder]?.data?.values || []
}

function hitComparisonExpiresAt(placeholder: string): number | null {
  return hitComparisons.value[placeholder]?.data?.expiresAt ?? null
}

function hitComparisonTtlLabel(expiresAt: number): string {
  const remainingMs = expiresAt - hitComparisonNowTick.value
  if (remainingMs <= 0) return '已过期'
  const totalSeconds = Math.ceil(remainingMs / 1000)
  if (totalSeconds < 60) return `剩余 ${totalSeconds} 秒`
  return `剩余 ${Math.ceil(totalSeconds / 60)} 分钟`
}

async function toggleHitComparison(row: RedactionRequest, hit: RedactionRequestHit): Promise<void> {
  if (!hit.comparisonAvailable) return
  const key = hit.placeholder
  const existing = hitComparisons.value[key]
  if (existing?.open) {
    hitComparisons.value = {
      ...hitComparisons.value,
      [key]: { ...existing, open: false },
    }
    return
  }
  const now = Date.now()
  hitComparisonNowTick.value = now
  if (existing?.data && existing.data.expiresAt > now) {
    ensureHitComparisonTicker()
    hitComparisons.value = {
      ...hitComparisons.value,
      [key]: { ...existing, open: true, error: '' },
    }
    return
  }
  if (existing?.loading) {
    hitComparisons.value = {
      ...hitComparisons.value,
      [key]: { ...existing, open: true },
    }
    return
  }

  const generation = ++hitComparisonRequestSeq
  hitComparisonGenerations.set(key, generation)
  const previousTimer = hitComparisonExpiryTimers.get(key)
  if (previousTimer != null) {
    clearTimeout(previousTimer)
    hitComparisonExpiryTimers.delete(key)
  }
  hitComparisons.value = {
    ...hitComparisons.value,
    [key]: { open: true, loading: true, error: '', data: null },
  }
  try {
    const result = await api.getRedactionHitComparison(row.id, key)
    if (hitComparisonGenerations.get(key) !== generation || expandedRequestId.value !== row.id) return
    const current = hitComparisons.value[key]
    if (!current) return
    const responseNow = Date.now()
    hitComparisonNowTick.value = responseNow
    const expiresIn = result.expiresAt - responseNow
    if (expiresIn <= 0) {
      hitComparisons.value = {
        ...hitComparisons.value,
        [key]: { open: current.open, loading: false, error: '该命中项的脱敏前后对比已过期，请刷新列表后重试。', data: null },
      }
      if (hitComparisonExpiryTimers.size === 0) stopHitComparisonTicker()
      return
    }
    hitComparisons.value = {
      ...hitComparisons.value,
      [key]: { open: current.open, loading: false, error: '', data: result },
    }
    ensureHitComparisonTicker()
    const timer = setTimeout(() => {
      if (hitComparisonGenerations.get(key) !== generation) return
      hitComparisonExpiryTimers.delete(key)
      if (hitComparisonExpiryTimers.size === 0) stopHitComparisonTicker()
      const latest = hitComparisons.value[key]
      if (!latest) return
      hitComparisons.value = {
        ...hitComparisons.value,
        [key]: { open: latest.open, loading: false, error: '该命中项的脱敏前后对比已过期，请刷新列表后重试。', data: null },
      }
    }, expiresIn)
    hitComparisonExpiryTimers.set(key, timer)
  } catch (cause) {
    if (hitComparisonGenerations.get(key) !== generation || expandedRequestId.value !== row.id) return
    const current = hitComparisons.value[key]
    if (!current) return
    hitComparisons.value = {
      ...hitComparisons.value,
      [key]: {
        open: current.open,
        loading: false,
        error: cause instanceof Error ? cause.message : String(cause),
        data: null,
      },
    }
  }
}

function clearRedactionComparison(): void {
  redactionComparisonGeneration++
  if (redactionComparisonExpiryTimer != null) {
    clearTimeout(redactionComparisonExpiryTimer)
    redactionComparisonExpiryTimer = undefined
  }
  redactionComparison.value = null
  redactionComparisonLoading.value = false
  redactionComparisonError.value = ''
  clearHitComparisons()
}

async function loadRedactionComparison(row: RedactionRequest): Promise<void> {
  if (!row.redactionComparisonAvailable || redactionComparisonLoading.value) return
  const generation = ++redactionComparisonGeneration
  redactionComparisonLoading.value = true
  redactionComparisonError.value = ''
  try {
    const result = await api.getRedactionRequestComparison(row.id)
    if (generation !== redactionComparisonGeneration || expandedRequestId.value !== row.id) return
    const expiresIn = result.expiresAt - Date.now()
    if (expiresIn <= 0) {
      redactionComparisonError.value = '比对内容已过期，请刷新脱敏记录后重试。'
      return
    }
    redactionComparison.value = result
    redactionComparisonExpiryTimer = setTimeout(() => {
      if (generation !== redactionComparisonGeneration) return
      redactionComparison.value = null
      redactionComparisonError.value = '比对内容已过期，请刷新脱敏记录后重试。'
    }, expiresIn)
  } catch (cause) {
    if (generation === redactionComparisonGeneration && expandedRequestId.value === row.id) {
      redactionComparisonError.value = cause instanceof Error ? cause.message : String(cause)
    }
  } finally {
    if (generation === redactionComparisonGeneration) redactionComparisonLoading.value = false
  }
}

function selectChartBucket(point: { label: string; from: number; to: number }): void {
  if (activeTimeBucket.value && activeTimeBucket.value.from === point.from && activeTimeBucket.value.to === point.to) {
    activeTimeBucket.value = null
  } else {
    activeTimeBucket.value = { label: point.label, from: point.from, to: point.to }
    tab.value = 'requests'
  }
}

function toggleKindQuickFilter(kind: string): void {
  kindFilter.value = kindFilter.value === kind ? '' : kind
}

function filterByModel(name: string): void {
  tab.value = 'requests'
  modelFilter.value = modelFilter.value === name ? '' : name
}

function filterByClientKey(id: string | null): void {
  const value = id || '__unassigned_key__'
  tab.value = 'requests'
  clientKeyFilter.value = clientKeyFilter.value === value ? '' : value
}

function searchRequestsByPlaceholder(placeholder: string): void {
  tab.value = 'requests'
  requestSearchQuery.value = placeholder
}

function clearFilters(): void {
  if (tab.value === 'requests') {
    modelFilter.value = ''
    clientKeyFilter.value = ''
    kindFilter.value = ''
    protocolFilter.value = ''
    actionFilter.value = ''
    unrecoveredOnly.value = false
    activeTimeBucket.value = null
    requestSearchQuery.value = ''
  } else {
    kindFilter.value = ''
    unrecoveredOnly.value = false
    valueSort.value = 'count'
    valueSearchQuery.value = ''
  }
}

function timezoneParams() {
  return {
    timezoneOffsetMinutes: -new Date().getTimezoneOffset(),
    timezone: Intl.DateTimeFormat().resolvedOptions().timeZone || undefined,
  }
}

function updateSettingsDraft(current: RedactionSettings, patch: Partial<RedactionSettings>): Promise<RedactionSettings> {
  return api.updateRedactionSettings({
    enabled: patch.enabled ?? current.enabled,
    secretsEnabled: patch.secretsEnabled ?? current.secretsEnabled,
    personalEnabled: patch.personalEnabled ?? current.personalEnabled,
    categories: patch.categories ?? current.categories,
    action: (patch.action ?? current.action) as RedactionAction,
    actions: patch.actions ?? current.actions,
    customWords: patch.customWords ?? current.customWords,
    customWordsCaseInsensitive: patch.customWordsCaseInsensitive ?? current.customWordsCaseInsensitive,
    customWordsWhole: patch.customWordsWhole ?? current.customWordsWhole,
    allowlist: patch.allowlist ?? current.allowlist,
    rules: patch.rules ?? current.rules,
  })
}

async function toggleEnabled(): Promise<void> {
  const current = settings.value
  if (!current || toggling.value) return
  toggling.value = true
  try {
    const saved = await updateSettingsDraft(current, { enabled: !current.enabled })
    settings.value = saved
    notify(saved.enabled ? '脱敏已开启，立即生效' : '脱敏已关闭')
    await loadStats()
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    toggling.value = false
  }
}

function isAllowlisted(entry: string): boolean {
  const normalized = entry.trim().toLowerCase()
  if (!normalized) return false
  return (settings.value?.allowlist ?? []).some((item) => item.trim().toLowerCase() === normalized)
}

async function toggleAllowlist(rawEntry: string, source: 'preview' | 'list' = 'list'): Promise<void> {
  const entry = rawEntry.trim()
  const current = settings.value
  if (!entry || !current || allowlistingKey.value) return
  const normalized = entry.toLowerCase()
  const exists = current.allowlist.some((item) => item.trim().toLowerCase() === normalized)
  const next = exists
    ? current.allowlist.filter((item) => item.trim().toLowerCase() !== normalized)
    : [...current.allowlist, entry]
  allowlistingKey.value = normalized
  try {
    const saved = await updateSettingsDraft(current, { allowlist: next })
    settings.value = saved
    notify(exists ? '已移出「从不脱敏」并重置会话缓存' : '已加入「从不脱敏」，后续请求生效（已重置会话缓存）')
    if (source === 'preview') {
      lastAllowlistedSample.value = exists ? null : entry
      if (currentPreviewInput.value.trim()) await runPreview()
    } else if (lastAllowlistedSample.value?.toLowerCase() === normalized && exists) {
      lastAllowlistedSample.value = null
    }
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    allowlistingKey.value = ''
  }
}

async function undoAllowlistSample(rawEntry: string): Promise<void> {
  const entry = rawEntry.trim()
  const current = settings.value
  if (!entry || !current || allowlistingKey.value) return
  const normalized = entry.toLowerCase()
  const exists = current.allowlist.some((item) => item.trim().toLowerCase() === normalized)
  if (!exists) {
    lastAllowlistedSample.value = null
    notify('该项已不在「从不脱敏」中，无需撤销')
    return
  }
  allowlistingKey.value = normalized
  try {
    const next = current.allowlist.filter((item) => item.trim().toLowerCase() !== normalized)
    const saved = await updateSettingsDraft(current, { allowlist: next })
    settings.value = saved
    lastAllowlistedSample.value = null
    notify('已移出「从不脱敏」并重置会话缓存')
    if (currentPreviewInput.value.trim()) await runPreview()
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    allowlistingKey.value = ''
  }
}

async function loadSettings(): Promise<void> {
  settings.value = await api.getRedactionSettings()
}

async function loadStats(): Promise<void> {
  const tz = timezoneParams()
  try {
    const result = await statsRequests.run(() => api.getRedactionStats(days.value, tz.timezoneOffsetMinutes, tz.timezone))
    if (result.isLatest) stats.value = result.value
  } catch (cause) {
    if ((cause as { isLatest?: boolean }).isLatest !== false) throw cause
  }
}

async function loadCurrentList(append = false): Promise<void> {
  if (append) {
    if (loading.value || listLoading.value || loadingMore.value) return
    if (tab.value === 'requests' && !hasMoreRequests.value) return
    if (tab.value === 'values' && !hasMoreValues.value) return
  }
  if (filterTimer != null) {
    window.clearTimeout(filterTimer)
    filterTimer = null
  }
  if (listAbort != null) {
    listRequests.invalidate()
    listAbort?.abort()
  }
  if (!append) {
    clearRedactionComparison()
    requests.value = []
    values.value = []
    valuesOffset.value = 0
    hasMoreRequests.value = false
    hasMoreValues.value = false
    expandedRequestId.value = null
  }
  const lastRequest = append && tab.value === 'requests' ? requests.value[requests.value.length - 1] : undefined
  const requestValueOffset = append && tab.value === 'values' ? valuesOffset.value : 0
  const tz = timezoneParams()
  const controller = new AbortController()
  listAbort = controller
  listLoading.value = !append
  loadingMore.value = append
  const activeTab = tab.value
  try {
    const result = await listRequests.run(async () => {
      if (activeTab === 'requests') {
        return {
          tab: activeTab,
          requests: await api.listRedactionRequests({
            days: days.value,
            limit: requestPageSize.value + 1,
            beforeId: lastRequest?.id,
            beforeCreatedAt: lastRequest?.createdAt,
            model: modelFilter.value,
            clientKeyId: clientKeyFilter.value,
            kind: kindFilter.value,
            protocol: protocolFilter.value,
            action: actionFilter.value,
            unrecoveredOnly: unrecoveredOnly.value,
            from: activeTimeBucket.value?.from,
            to: activeTimeBucket.value?.to,
            timezoneOffsetMinutes: tz.timezoneOffsetMinutes,
            timezone: tz.timezone,
            q: requestSearchQuery.value,
          }, { signal: controller.signal }),
          values: null as RedactionValue[] | null,
        }
      }
      return {
        tab: activeTab,
        requests: null as RedactionRequest[] | null,
        values: await api.listRedactionValues({
          days: days.value,
          limit: valuePageSize.value + 1,
          offset: requestValueOffset,
          kind: kindFilter.value,
          sort: valueSort.value,
          unrecoveredOnly: unrecoveredOnly.value,
          timezoneOffsetMinutes: tz.timezoneOffsetMinutes,
          timezone: tz.timezone,
          q: valueSearchQuery.value,
        }, { signal: controller.signal }),
      }
    })
    if (!result.isLatest) return
    if (result.value.tab === 'requests') {
      const rows = result.value.requests ?? []
      hasMoreRequests.value = rows.length > requestPageSize.value
      const page = rows.slice(0, requestPageSize.value)
      const existingIds = new Set(append ? requests.value.map((item) => item.id) : [])
      requests.value = [...(append ? requests.value : []), ...page.filter((item) => !existingIds.has(item.id))]
    } else {
      const rows = result.value.values ?? []
      hasMoreValues.value = rows.length > valuePageSize.value
      const page = rows.slice(0, valuePageSize.value)
      valuesOffset.value = requestValueOffset + page.length
      const existingKeys = new Set(append ? values.value.map((item) => `${item.placeholder}:${item.kind}`) : [])
      values.value = [...(append ? values.value : []), ...page.filter((item) => !existingKeys.has(`${item.placeholder}:${item.kind}`))]
    }
  } catch (cause) {
    const stale = (cause as { isLatest?: boolean }).isLatest === false || controller.signal.aborted
    if (!stale) notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    if (listAbort === controller) {
      listAbort = null
      if (!listRequests.hasActive()) {
        listLoading.value = false
        loadingMore.value = false
      }
    }
  }
}

function setRequestPageSize(pageSize: number): void {
  if (![25, 50, 100].includes(pageSize) || pageSize === requestPageSize.value) return
  requestPageSize.value = pageSize
  void loadCurrentList()
}

function setValuePageSize(pageSize: number): void {
  if (![25, 50, 100].includes(pageSize) || pageSize === valuePageSize.value) return
  valuePageSize.value = pageSize
  void loadCurrentList()
}

async function loadAll(refresh = false): Promise<void> {
  if (refresh) refreshing.value = true
  else loading.value = true
  error.value = ''
  try {
    await Promise.all([loadSettings(), loadStats(), loadCurrentList()])
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : String(cause)
  } finally {
    loading.value = false
    refreshing.value = false
  }
}

async function runPreview(): Promise<void> {
  const input = currentPreviewInput.value
  const mode = previewMode.value
  previewGeneration += 1
  const generation = previewGeneration
  previewAbort?.abort()
  previewAbort = null
  if (!input.trim()) {
    previewing.value = false
    previewResult.value = null
    previewError.value = ''
    return
  }
  const controller = new AbortController()
  previewAbort = controller
  previewing.value = true
  previewError.value = ''
  try {
    const result = await api.previewRedaction({ text: input, mode }, { signal: controller.signal })
    if (generation !== previewGeneration || controller.signal.aborted) return
    previewResult.value = result
  } catch (cause) {
    if (generation !== previewGeneration || controller.signal.aborted) return
    const message = cause instanceof Error ? cause.message : String(cause)
    previewError.value = message
    previewResult.value = null
    notify(message, 'error')
  } finally {
    if (generation === previewGeneration) {
      previewAbort = null
      previewing.value = false
    }
  }
}

function onPreviewInput(): void {
  previewGeneration += 1
  previewAbort?.abort()
  previewAbort = null
  previewing.value = false
  previewResult.value = null
  previewError.value = ''
  if (previewTimer != null) window.clearTimeout(previewTimer)
  if (previewAuto.value && currentPreviewInput.value.trim()) {
    previewTimer = window.setTimeout(() => {
      previewTimer = null
      void runPreview()
    }, 420)
  }
}

function resetPreviewSample(): void {
  if (previewMode.value === 'json') previewJson.value = DEFAULT_PREVIEW_JSON
  else previewText.value = DEFAULT_PREVIEW_TEXT
  lastAllowlistedSample.value = null
  void runPreview()
}

function clearPreviewInput(): void {
  previewGeneration += 1
  previewAbort?.abort()
  previewAbort = null
  previewing.value = false
  currentPreviewInput.value = ''
  previewResult.value = null
  previewError.value = ''
  lastAllowlistedSample.value = null
}

function onPreviewKeydown(event: KeyboardEvent): void {
  if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
    event.preventDefault()
    void runPreview()
  }
}

async function onSettingsSaved(): Promise<void> {
  await loadAll(true)
  await runPreview()
}

function scheduleFilterReload(): void {
  listRequests.invalidate()
  listAbort?.abort()
  listAbort = null
  listLoading.value = true
  loadingMore.value = false
  hasMoreRequests.value = false
  hasMoreValues.value = false
  if (filterTimer != null) window.clearTimeout(filterTimer)
  filterTimer = window.setTimeout(() => {
    filterTimer = null
    void loadCurrentList()
  }, 240)
}

watch(days, async () => {
  expandedRequestId.value = null
  activeTimeBucket.value = null
  hoveredBucket.value = null
  clearRedactionComparison()
  try {
    await Promise.all([loadStats(), loadCurrentList()])
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  }
})

watch(tab, async () => {
  expandedRequestId.value = null
  clearRedactionComparison()
  await loadCurrentList()
})

watch(previewMode, () => {
  previewGeneration += 1
  previewAbort?.abort()
  previewAbort = null
  previewing.value = false
  previewResult.value = null
  previewError.value = ''
  lastAllowlistedSample.value = null
  if (currentPreviewInput.value.trim()) void runPreview()
})

watch(
  [modelFilter, clientKeyFilter, kindFilter, protocolFilter, actionFilter, unrecoveredOnly, activeTimeBucket, valueSort, requestSearchQuery, valueSearchQuery],
  scheduleFilterReload,
)

onMounted(async () => {
  await loadAll()
  await runPreview()
})

onBeforeUnmount(() => {
  previewGeneration += 1
  previewAbort?.abort()
  previewAbort = null
  statsRequests.invalidate()
  listRequests.invalidate()
  clearRedactionComparison()
  listAbort?.abort()
  listAbort = null
  if (filterTimer != null) {
    window.clearTimeout(filterTimer)
    filterTimer = null
  }
  if (previewTimer != null) {
    window.clearTimeout(previewTimer)
    previewTimer = null
  }
})
</script>

<template>
  <section class="page-stack redaction-page">
    <ErrorState v-if="error" title="脱敏数据加载失败" :message="error" :busy="refreshing" @retry="loadAll(true)" />

    <div class="panel redaction-hero">
      <div class="hero-copy">
        <div class="hero-kicker">
          <span class="hero-icon"><Icon name="shield-check" :size="16" /></span>
          <span class="status-pill" :class="{ 'is-on': settings?.enabled }">
            {{ settings?.enabled ? '运行中' : '已关闭' }}
          </span>
          <span v-if="actionOverridesList.length > 0" class="override-pill">
            已自定义 {{ actionOverridesList.length }} 项类型动作
          </span>
        </div>
        <div class="hero-number">{{ formatNumber(heroPrimaryCount) }}</div>
        <div class="hero-number-label">
          {{ heroPrimaryLabel }}
          <span>· {{ formatNumber(stats?.distinctValues ?? 0) }} 个不同的值</span>
        </div>
        <div class="hero-metrics">
          <div>
            <strong>{{ formatNumber(stats?.requests ?? 0) }}</strong>
            <span>个请求</span>
          </div>
          <div>
            <strong :class="{ 'is-warn': (stats?.warnedCount ?? 0) > 0 }">{{ formatNumber(stats?.warnedCount ?? 0) }}</strong>
            <span>仅提醒</span>
          </div>
          <div>
            <strong>{{ formatNumber(stats?.restoredCount ?? 0) }}</strong>
            <span>已恢复</span>
          </div>
          <div>
            <strong :class="{ 'is-danger': (stats?.unrecoveredCount ?? 0) > 0 }">{{ formatNumber(stats?.unrecoveredCount ?? 0) }}</strong>
            <span>未恢复</span>
          </div>
          <div>
            <strong :class="{ 'is-danger': (stats?.blockedRequests ?? 0) > 0 }">{{ formatNumber(stats?.blockedRequests ?? 0) }}</strong>
            <span>已拦截</span>
          </div>
        </div>
      </div>

      <div class="hero-side">
        <div class="hero-actions">
          <button
            type="button"
            class="button"
            :class="settings?.enabled ? 'subtle' : 'primary'"
            :disabled="!settings || toggling"
            @click="toggleEnabled"
          >
            <Icon :name="settings?.enabled ? 'eye-off' : 'shield-check'" :size="14" />
            {{ toggling ? '保存中…' : (settings?.enabled ? '关闭脱敏' : '开启脱敏') }}
          </button>
          <button type="button" class="button ghost" :disabled="!settings" @click="showSettings = true">
            <Icon name="settings" :size="14" />
            设置
          </button>
        </div>

        <div class="chart-controls">
          <div class="range-tabs" role="tablist" aria-label="统计指标">
            <button
              v-for="metric in chartMetrics"
              :key="metric"
              type="button"
              role="tab"
              :aria-selected="chartMetric === metric"
              :class="{ active: chartMetric === metric }"
              @click="chartMetric = metric"
            >
              {{ chartMetricMeta[metric].label }}
            </button>
          </div>
          <div class="range-tabs" role="tablist" aria-label="统计时间范围">
            <button
              v-for="option in [1, 7, 30, 90]"
              :key="option"
              type="button"
              role="tab"
              :aria-selected="days === option"
              :class="{ active: days === option }"
              @click="days = option"
            >
              {{ option }} 天
            </button>
          </div>
        </div>

        <div class="daily-chart" :aria-label="days === 1 ? '每小时脱敏趋势' : '每日脱敏趋势'">
          <div class="daily-bars">
            <button
              v-for="point in chartSeries"
              :key="point.key"
              type="button"
              class="daily-bar"
              :class="{
                'is-empty': point.value === 0,
                'is-selected': activeTimeBucket?.from === point.from && activeTimeBucket?.to === point.to,
                'is-warn': chartMetric === 'warned',
                'is-danger': chartMetric === 'blocked',
              }"
              :title="point.fullLabel"
              :aria-label="point.fullLabel"
              :aria-pressed="activeTimeBucket?.from === point.from && activeTimeBucket?.to === point.to"
              @mouseenter="hoveredBucket = { label: point.label, text: point.fullLabel }"
              @mouseleave="hoveredBucket = null"
              @focus="hoveredBucket = { label: point.label, text: point.fullLabel }"
              @blur="hoveredBucket = null"
              @click="selectChartBucket(point)"
            >
              <span :style="{ height: barHeight(point.value) }"></span>
            </button>
          </div>
          <div class="daily-axis">
            <span>{{ chartAxisLeft }}</span>
            <span class="chart-caption">{{ chartCaption }}</span>
            <span>{{ chartAxisRight }}</span>
          </div>
        </div>

        <div class="kind-summary">
          <button
            v-for="item in visibleKinds"
            :key="item.kind"
            type="button"
            class="kind-pill kind-pill-btn"
            :class="[kindGroup(item.kind), { 'is-active': kindFilter === item.kind }]"
            :aria-pressed="kindFilter === item.kind"
            @click="toggleKindQuickFilter(item.kind)"
          >
            {{ kindLabel(item.kind) }} {{ formatNumber(item.count) }}
          </button>
          <button
            v-if="kindOptions.length > 6"
            type="button"
            class="more-kinds-btn"
            @click="showAllKinds = !showAllKinds"
          >
            {{ showAllKinds ? '收起' : `+${kindOptions.length - 6} 类型` }}
          </button>
          <span v-if="kindOptions.length === 0" class="muted-copy">尚无命中记录</span>
        </div>
      </div>
    </div>

    <div v-if="hasInsights" class="redaction-insights">
      <div class="panel insight-card">
        <div class="insight-head">
          <h3>热门模型</h3>
          <span class="muted small">点击筛选</span>
        </div>
        <div v-if="(stats?.byModel.length || 0) === 0" class="muted small">暂无数据</div>
        <button
          v-for="item in (stats?.byModel || []).slice(0, 5)"
          :key="item.name"
          type="button"
          class="insight-row"
          :class="{ 'is-active': modelFilter === item.name }"
          @click="filterByModel(item.name)"
        >
          <span class="insight-name" :title="item.name">{{ item.name }}</span>
          <span class="insight-count">{{ formatNumber(item.maskedCount) }} 处 · {{ formatNumber(item.requests) }} 次</span>
          <span class="insight-bar"><i :style="{ width: insightWidth(item.maskedCount || item.requests, modelInsightsMax) }"></i></span>
        </button>
      </div>

      <div class="panel insight-card">
        <div class="insight-head">
          <h3>热门调用方密钥</h3>
          <span class="muted small">点击筛选</span>
        </div>
        <div v-if="(stats?.byClientKey.length || 0) === 0" class="muted small">暂无数据</div>
        <button
          v-for="item in (stats?.byClientKey || []).slice(0, 5)"
          :key="item.id || item.name"
          type="button"
          class="insight-row"
          :class="{ 'is-active': clientKeyFilter === (item.id || '__unassigned_key__') }"
          @click="filterByClientKey(item.id)"
        >
          <span class="insight-name" :title="item.name">{{ item.name }}</span>
          <span class="insight-count">{{ formatNumber(item.maskedCount) }} 处 · {{ formatNumber(item.requests) }} 次</span>
          <span class="insight-bar"><i :style="{ width: insightWidth(item.maskedCount || item.requests, clientKeyInsightsMax) }"></i></span>
        </button>
      </div>

      <div class="panel insight-card">
        <div class="insight-head">
          <h3>高频脱敏值</h3>
          <span class="muted small">点击反查请求</span>
        </div>
        <div v-if="(stats?.topValues.length || 0) === 0" class="muted small">暂无数据</div>
        <button
          v-for="item in (stats?.topValues || []).slice(0, 5)"
          :key="`${item.placeholder}:${item.kind}`"
          type="button"
          class="insight-row"
          @click="searchRequestsByPlaceholder(item.placeholder)"
        >
          <code class="insight-name insight-code" :title="item.placeholder">{{ item.placeholder }}</code>
          <span class="insight-count">{{ formatNumber(item.count) }} 次</span>
          <span class="insight-bar"><i :style="{ width: insightWidth(item.count, topValuesMax) }"></i></span>
        </button>
      </div>
    </div>

    <div class="redaction-grid">
      <div class="panel preview-panel">
        <div class="section-head">
          <div>
            <h2>试一试</h2>
            <p>粘贴纯文本或完整 JSON 请求体，查看离开网关前的样子和响应还原结果。</p>
          </div>
          <div class="range-tabs" role="tablist" aria-label="预览模式">
            <button
              type="button"
              role="tab"
              :aria-selected="previewMode === 'text'"
              :class="{ active: previewMode === 'text' }"
              @click="previewMode = 'text'"
            >
              纯文本
            </button>
            <button
              type="button"
              role="tab"
              :aria-selected="previewMode === 'json'"
              :class="{ active: previewMode === 'json' }"
              @click="previewMode = 'json'"
            >
              JSON 请求体
            </button>
          </div>
        </div>
        <label class="field">
          <span>{{ previewMode === 'json' ? '示例 JSON 请求体（可测试工具定义 / 字段名 / data URL 是否跳过）' : '示例文本' }}</span>
          <textarea
            v-model="currentPreviewInput"
            :rows="previewMode === 'json' ? 9 : 6"
            :class="{ 'is-mono': previewMode === 'json' }"
            @input="onPreviewInput"
            @keydown="onPreviewKeydown"
          ></textarea>
        </label>
        <div class="preview-actions">
          <button type="button" class="button primary mini" :disabled="previewing" @click="runPreview">
            <Icon name="shield-check" :size="13" />
            {{ previewing ? '检测中…' : '预览脱敏' }}
          </button>
          <button type="button" class="button ghost mini" :disabled="previewing" @click="resetPreviewSample">
            恢复示例
          </button>
          <button type="button" class="button ghost mini" :disabled="previewing || !currentPreviewInput" @click="clearPreviewInput">
            清空
          </button>
          <label class="preview-auto-toggle">
            <input v-model="previewAuto" type="checkbox" />
            <span>输入时实时预览</span>
          </label>
          <span v-if="previewResult?.blocked" class="blocked-note">命中拦截策略，真实请求会被直接拒绝。</span>
        </div>
        <p v-if="previewError" class="blocked-note preview-error" role="alert">{{ previewError }}</p>
        <div v-if="lastAllowlistedSample" class="undo-banner" role="status">
          <span>已将 <code>{{ lastAllowlistedSample }}</code> 加入「从不脱敏」并重置会话缓存。</span>
          <button type="button" class="button ghost mini" @click="undoAllowlistSample(lastAllowlistedSample)">撤销</button>
        </div>
        <div v-if="previewResult" class="preview-result">
          <div class="preview-columns">
            <div class="preview-block">
              <div class="preview-block-head">
                <span class="preview-label">离开网关前</span>
                <CopyButton :text="previewResult.maskedText" title="复制脱敏结果" success-tip="已复制脱敏结果" />
              </div>
              <pre><template v-for="(seg, index) in maskedPreviewSegments" :key="index"><mark v-if="seg.isPlaceholder" class="preview-placeholder">{{ seg.text }}</mark><template v-else>{{ seg.text }}</template></template></pre>
            </div>
            <div class="preview-block">
              <div class="preview-block-head">
                <span class="preview-label">响应还原后</span>
                <CopyButton :text="previewResult.restoredText" title="复制还原结果" success-tip="已复制还原结果" />
              </div>
              <pre>{{ previewResult.restoredText }}</pre>
            </div>
          </div>
          <p v-if="previewResult.unrecoveredPlaceholders?.length" class="blocked-note preview-error" role="alert">
            以下占位符未能自动还原：{{ previewResult.unrecoveredPlaceholders.join('、') }}
          </p>
          <div class="preview-hits">
            <div v-for="hit in previewResult.hits" :key="hit.placeholder" class="preview-hit-item">
              <span class="kind-pill" :class="kindGroup(hit.kind)">
                {{ kindLabel(hit.kind) }} ×{{ hit.count }}
              </span>
              <span class="action-tag" :class="hit.action">{{ actionLabel(hit.action) }}</span>
              <template v-if="hit.values && hit.values.length > 0">
                <button
                  v-for="sample in hit.values"
                  :key="sample"
                  type="button"
                  class="allowlist-chip"
                  :class="{ 'is-active': isAllowlisted(sample) }"
                  :disabled="!settings || allowlistingKey === sample.trim().toLowerCase()"
                  :title="`${sample}（点击加入「从不脱敏」，会清空会话缓存）`"
                  @click="toggleAllowlist(sample, 'preview')"
                >
                  <span class="allowlist-chip-sample">{{ sample }}</span>
                  <span>{{ isAllowlisted(sample) ? '已加白' : '从不脱敏' }}</span>
                </button>
              </template>
              <button
                v-else
                type="button"
                class="allowlist-chip"
                :class="{ 'is-active': isAllowlisted(hit.placeholder) }"
                :disabled="!settings || allowlistingKey === hit.placeholder.toLowerCase()"
                @click="toggleAllowlist(hit.placeholder, 'preview')"
              >
                {{ isAllowlisted(hit.placeholder) ? '已加白' : '从不脱敏' }}
              </button>
            </div>
            <span v-if="previewResult.hits.length === 0" class="muted-copy">没有发现需要脱敏的内容</span>
          </div>
        </div>
      </div>

      <div class="panel config-summary">
        <div class="section-head">
          <div>
            <h2>当前策略</h2>
            <p>设置保存后立即作用于新的模型请求。</p>
          </div>
          <button type="button" class="button ghost mini" :disabled="!settings" @click="showSettings = true">
            <Icon name="edit" :size="13" />
            编辑
          </button>
        </div>
        <dl class="summary-list">
          <div>
            <dt>脱敏状态</dt>
            <dd>{{ enabledSummary }}</dd>
          </div>
          <div>
            <dt>默认动作</dt>
            <dd>{{ actionLabel(settings?.action || 'mask') }}</dd>
          </div>
          <div>
            <dt>按类型覆盖</dt>
            <dd v-if="actionOverridesList.length === 0">无</dd>
            <dd v-else class="summary-tags">
              <span v-for="item in actionOverridesList" :key="item.kind" class="action-tag" :class="item.action">
                {{ kindLabel(item.kind) }}：{{ actionLabel(item.action) }}
              </span>
            </dd>
          </div>
          <div v-if="settings?.personalEnabled">
            <dt>细分类型</dt>
            <dd class="summary-sub">{{ enabledPersonalCategories.length ? enabledPersonalCategories.join('、') : '仅基础 4 项' }}</dd>
          </div>
          <div>
            <dt>自定义词</dt>
            <dd>{{ settings?.customWords.length || 0 }} 项</dd>
          </div>
          <div>
            <dt>自定义规则</dt>
            <dd>{{ settings?.rules.length || 0 }} 条</dd>
          </div>
          <div>
            <dt>从不脱敏</dt>
            <dd>{{ settings?.allowlist.length || 0 }} 项</dd>
          </div>
          <div>
            <dt>正文比对</dt>
            <dd :class="{ 'is-muted-value': settings?.requestBodyLoggingEnabled === false }">
              {{ settings?.requestBodyLoggingEnabled === false ? '未开启正文记录' : '已启用（内存 30 分钟）' }}
            </dd>
          </div>
        </dl>
        <div class="privacy-note">
          <Icon name="lock" :size="14" />
          <span>不落库、不记录任何敏感原值；进程内按会话隔离维护最长 30 分钟的占位符映射缓存（修改设置或加白会清空该缓存）。</span>
        </div>
      </div>
    </div>

    <div class="panel redaction-list">
      <div class="list-head">
        <div class="list-tabs" role="tablist" aria-label="脱敏记录视图">
          <button
            type="button"
            role="tab"
            :aria-selected="tab === 'requests'"
            :class="{ active: tab === 'requests' }"
            @click="tab = 'requests'"
          >
            按请求
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="tab === 'values'"
            :class="{ active: tab === 'values' }"
            @click="tab = 'values'"
          >
            按值
          </button>
        </div>
        <div class="list-head-actions">
          <button v-if="hasActiveFilters" type="button" class="button ghost mini" @click="clearFilters">
            <Icon name="close" :size="13" />
            清空筛选
          </button>
          <button type="button" class="button ghost mini list-refresh-btn" :disabled="refreshing" @click="loadAll(true)">
            <Icon name="refresh" :size="14" />
            {{ refreshing ? '刷新中…' : '刷新' }}
          </button>
        </div>
      </div>

      <div class="list-filters">
        <div class="search-box">
          <Icon name="search" :size="14" />
          <input
            v-model="searchQuery"
            type="search"
            :placeholder="tab === 'requests' ? '搜索占位符、类型或请求 ID' : '搜索占位符或类型'"
          />
        </div>
        <template v-if="tab === 'requests'">
          <FilterSelect v-model="modelFilter" label="模型" searchable :options="modelSelectOptions" />
          <FilterSelect v-model="clientKeyFilter" label="调用方密钥" searchable :options="clientKeySelectOptions" />
          <FilterSelect v-model="kindFilter" label="类型" searchable :options="kindSelectOptions" />
          <FilterSelect v-model="protocolFilter" label="协议" :options="protocolOptions" />
          <FilterSelect v-model="actionFilter" label="动作" :options="actionFilterOptions" />
          <button
            type="button"
            class="toggle-filter-chip"
            :class="{ 'is-active': unrecoveredOnly }"
            :aria-pressed="unrecoveredOnly"
            @click="unrecoveredOnly = !unrecoveredOnly"
          >
            仅看未恢复
          </button>
          <span v-if="activeTimeBucket" class="time-bucket-chip">
            <span>时段：{{ activeTimeBucket.label }}</span>
            <button type="button" aria-label="清除时段筛选" @click="activeTimeBucket = null">
              <Icon name="close" :size="12" />
            </button>
          </span>
        </template>
        <template v-else>
          <FilterSelect v-model="kindFilter" label="类型" searchable :options="kindSelectOptions" />
          <FilterSelect v-model="valueSort" label="排序" default-value="count" :clearable="false" :options="valueSortOptions" />
          <button
            type="button"
            class="toggle-filter-chip"
            :class="{ 'is-active': unrecoveredOnly }"
            :aria-pressed="unrecoveredOnly"
            @click="unrecoveredOnly = !unrecoveredOnly"
          >
            仅看未恢复
          </button>
        </template>
      </div>

      <div v-if="loading" class="list-empty">正在读取脱敏记录…</div>
      <div v-else-if="listLoading" class="list-empty">正在刷新列表…</div>
      <div v-else-if="activeTabCount === 0" class="list-empty">
        <Icon :name="hasActiveFilters ? 'filter' : 'shield-check'" :size="22" />
        <strong>{{ hasActiveFilters ? '没有符合当前筛选条件的记录' : '暂无脱敏记录' }}</strong>
        <span>{{ hasActiveFilters ? '可放宽筛选条件、切换时间范围或清空筛选后重试。' : '开启脱敏后，经过网关的请求会在这里留下元数据。' }}</span>
        <button v-if="hasActiveFilters" type="button" class="button subtle mini" @click="clearFilters">清空筛选</button>
      </div>

      <div v-else-if="tab === 'requests'" class="request-list">
        <div v-for="row in requests" :key="row.id" class="request-item" :class="{ expanded: expandedRequestId === row.id }">
          <button type="button" class="request-row" :aria-expanded="expandedRequestId === row.id" @click="toggleRequest(row.id)">
            <div class="request-main">
              <span class="request-time">{{ formatTime(row.createdAt, { style: 'short' }) }}</span>
              <div class="request-route">
                <span class="request-client">{{ row.clientKeyName || '未知密钥' }}</span>
                <Icon name="arrow" :size="12" />
                <span class="request-model">{{ row.modelAlias }}</span>
              </div>
              <span class="protocol-badge">
                <ProtocolIcon :protocol="row.protocol" :size="13" />
                {{ protocolLabel(row.protocol) }}
              </span>
              <span v-if="row.blocked" class="blocked-badge">已拦截</span>
              <span v-if="row.unrecoveredCount > 0" class="blocked-badge">未恢复 {{ formatNumber(row.unrecoveredCount) }}</span>
              <span v-if="row.warnedCount > 0" class="warned-badge">提醒 {{ formatNumber(row.warnedCount) }}</span>
            </div>
            <div class="request-kinds">
              <span v-for="[kind, count] in requestKindEntries(row).slice(0, 3)" :key="kind" class="kind-pill" :class="kindGroup(kind)">
                {{ kindLabel(kind) }} ×{{ count }}
              </span>
              <span v-if="requestKindEntries(row).length > 3" class="more-kinds">+{{ requestKindEntries(row).length - 3 }}</span>
            </div>
            <div class="request-count">
              <strong>{{ formatNumber(row.hitCount) }}</strong>
              <small>恢复 {{ formatNumber(row.restoredCount) }}</small>
            </div>
            <Icon name="down" :size="15" class="request-chevron" />
          </button>
          <div v-if="expandedRequestId === row.id" class="request-detail">
            <div class="detail-meta">
              <span class="detail-request-id">
                请求 ID <code>{{ row.requestId }}</code>
                <CopyButton :text="row.requestId" title="复制请求 ID" success-tip="已复制请求 ID" />
                <button type="button" class="link-button" @click="emit('open-log', row.requestId)">
                  在请求日志中查看
                </button>
              </span>
              <span>脱敏 {{ formatNumber(row.maskedCount) }} · 提醒 {{ formatNumber(row.warnedCount) }} · 恢复 {{ formatNumber(row.restoredCount) }}</span>
              <span v-if="row.unrecoveredCount > 0" class="danger-text">未恢复 {{ formatNumber(row.unrecoveredCount) }}</span>
            </div>
            <div class="detail-hits">
              <div v-for="hit in row.hits" :key="hit.placeholder" class="detail-hit">
                <div class="detail-hit-row">
                  <span class="placeholder-cell">
                    <code>{{ hit.placeholder }}</code>
                    <CopyButton :text="hit.placeholder" title="复制占位符" success-tip="已复制占位符" />
                  </span>
                  <span class="kind-pill" :class="kindGroup(hit.kind)">{{ kindLabel(hit.kind) }}</span>
                  <span class="action-tag" :class="hit.action">{{ actionLabel(hit.action) }}</span>
                  <button
                    v-if="hit.comparisonAvailable"
                    type="button"
                    class="hit-compare-chip"
                    :class="{ 'is-active': hitComparisonState(hit.placeholder)?.open }"
                    :aria-expanded="Boolean(hitComparisonState(hit.placeholder)?.open)"
                    @click="toggleHitComparison(row, hit)"
                  >
                    <Icon :name="hitComparisonState(hit.placeholder)?.open ? 'eye-off' : 'eye'" :size="12" />
                    {{ hitComparisonState(hit.placeholder)?.open ? '收起对比' : '查看对比' }}
                  </button>
                  <span class="hit-counts">请求 {{ hit.requestCount }} · 恢复 {{ hit.restoredCount }}</span>
                  <button
                    type="button"
                    class="allowlist-chip"
                    :class="{ 'is-active': isAllowlisted(hit.placeholder) }"
                    :disabled="!settings || allowlistingKey === hit.placeholder.toLowerCase()"
                    title="点击切换白名单（会清空进程内会话缓存）"
                    @click="toggleAllowlist(hit.placeholder, 'list')"
                  >
                    {{ isAllowlisted(hit.placeholder) ? '已加白' : '从不脱敏' }}
                  </button>
                </div>
                <div v-if="hitComparisonState(hit.placeholder)?.open" class="hit-compare-panel" role="region" :aria-label="`${hit.placeholder} 脱敏前后对比`">
                  <span v-if="hitComparisonState(hit.placeholder)?.loading" class="muted-copy">正在读取对比…</span>
                  <p v-else-if="hitComparisonState(hit.placeholder)?.error" class="blocked-note hit-compare-error" role="alert">
                    {{ hitComparisonState(hit.placeholder)?.error }}
                  </p>
                  <template v-else-if="hitComparisonExpiresAt(hit.placeholder) != null">
                    <div
                      v-for="(item, idx) in hitComparisonValues(hit.placeholder)"
                      :key="idx"
                      class="hit-compare-item"
                    >
                      <span class="hit-compare-side">
                        <span class="hit-compare-label">脱敏前</span>
                        <code class="hit-compare-value is-before">{{ item.before }}</code>
                        <CopyButton :text="item.before" title="复制原值" success-tip="已复制原值" />
                        <span v-if="item.truncated" class="hit-compare-truncated">已截断（前 512 字符）</span>
                      </span>
                      <Icon name="arrow" :size="12" class="hit-compare-arrow" />
                      <span class="hit-compare-side">
                        <span class="hit-compare-label">脱敏后</span>
                        <code class="hit-compare-value is-after">{{ hit.placeholder }}</code>
                      </span>
                    </div>
                    <span class="hit-compare-ttl">
                      仅保留在内存中 · 过期时间 {{ formatTime(hitComparisonExpiresAt(hit.placeholder) || 0, { style: 'timeOnly' }) }}（{{ hitComparisonTtlLabel(hitComparisonExpiresAt(hit.placeholder) || 0) }}）
                    </span>
                  </template>
                </div>
              </div>
            </div>
            <div v-if="row.redactionComparisonAvailable" class="redaction-comparison">
              <p class="muted-copy">可查看 Prism 收到的请求与脱敏后的内容；比对仅保存在内存，最长 30 分钟。</p>
              <button v-if="!redactionComparison" type="button" class="button ghost mini" :disabled="redactionComparisonLoading" @click="loadRedactionComparison(row)">
                {{ redactionComparisonLoading ? '读取比对内容…' : redactionComparisonError ? '重试查看比对' : '查看脱敏前后比对' }}
              </button>
              <p v-if="redactionComparisonError" class="blocked-note" role="alert">{{ redactionComparisonError }}</p>
              <RedactionBodyComparisonPanel v-if="redactionComparison" :comparison="redactionComparison" />
            </div>
            <p v-else class="muted-copy">{{ requestComparisonUnavailableText(row) }}</p>
          </div>
        </div>
      </div>

      <div v-else class="value-list">
        <div v-for="row in values" :key="`${row.placeholder}:${row.kind}`" class="value-row">
          <span class="placeholder-cell value-placeholder">
            <code>{{ row.placeholder }}</code>
            <CopyButton :text="row.placeholder" title="复制占位符" success-tip="已复制占位符" />
          </span>
          <span class="kind-pill" :class="kindGroup(row.kind)">{{ kindLabel(row.kind) }}</span>
          <span class="value-count">命中 {{ formatNumber(row.count) }}</span>
          <span v-if="row.requestCount != null" class="value-requests">{{ formatNumber(row.requestCount) }} 个请求</span>
          <span class="value-restored">恢复 {{ formatNumber(row.restoredCount) }}</span>
          <span v-if="(row.unrecoveredRequests ?? 0) > 0" class="blocked-badge">未恢复 {{ formatNumber(row.unrecoveredRequests ?? 0) }}</span>
          <span class="value-time">{{ formatTime(row.lastSeenAt, { style: 'short' }) }}</span>
          <div class="value-actions">
            <button type="button" class="value-link-chip" @click="searchRequestsByPlaceholder(row.placeholder)">
              相关请求
            </button>
            <button
              type="button"
              class="allowlist-chip"
              :class="{ 'is-active': isAllowlisted(row.placeholder) }"
              :disabled="!settings || allowlistingKey === row.placeholder.toLowerCase()"
              title="点击切换白名单（会清空进程内会话缓存）"
              @click="toggleAllowlist(row.placeholder, 'list')"
            >
              {{ isAllowlisted(row.placeholder) ? '已加白' : '从不脱敏' }}
            </button>
          </div>
        </div>
      </div>

      <CursorLoadMore
        v-if="tab === 'requests' && !loading && !listLoading"
        :loaded="requests.length"
        :has-more="hasMoreRequests"
        :loading-more="loadingMore"
        :page-size="requestPageSize"
        @load-more="loadCurrentList(true)"
        @page-size-change="setRequestPageSize"
      />
      <CursorLoadMore
        v-if="tab === 'values' && !loading && !listLoading"
        :loaded="values.length"
        :has-more="hasMoreValues"
        :loading-more="loadingMore"
        :page-size="valuePageSize"
        @load-more="loadCurrentList(true)"
        @page-size-change="setValuePageSize"
      />
    </div>

    <RedactionSettingsModal
      v-if="showSettings && settings"
      :settings="settings"
      @close="showSettings = false"
      @saved="onSettingsSaved"
    />
  </section>
</template>

<style scoped>
.redaction-page {
  display: grid;
  gap: 18px;
}

.redaction-hero {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(320px, 1fr);
  gap: 24px;
  padding: 22px 24px;
}

.hero-copy {
  min-width: 0;
}

.hero-kicker {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  color: var(--muted);
  font-size: 13px;
  font-weight: 600;
}

.hero-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 9px;
  color: var(--brand);
  background: var(--brand-soft);
}

.status-pill,
.override-pill {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 650;
}

.status-pill {
  color: var(--muted);
  background: color-mix(in srgb, var(--muted) 12%, transparent);
}

.status-pill.is-on {
  color: var(--success);
  background: var(--success-soft);
}

.override-pill {
  color: var(--brand-deep);
  background: var(--brand-soft);
}

.hero-number {
  margin-top: 14px;
  font-size: clamp(38px, 6vw, 54px);
  line-height: 1;
  font-weight: 760;
  letter-spacing: -0.04em;
  font-variant-numeric: tabular-nums;
  color: var(--ink);
}

.hero-number-label {
  margin-top: 8px;
  color: var(--ink-soft);
  font-size: 14px;
  font-weight: 600;
}

.hero-number-label span {
  color: var(--muted);
  font-weight: 450;
}

.hero-metrics {
  display: flex;
  flex-wrap: wrap;
  gap: 18px;
  margin-top: 22px;
  padding-top: 16px;
  border-top: 1px solid var(--glass-line);
}

.hero-metrics div {
  display: grid;
  gap: 2px;
  min-width: 60px;
}

.hero-metrics strong {
  font-size: 17px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--ink);
}

.hero-metrics strong.is-danger,
.danger-text {
  color: var(--danger);
}

.hero-metrics strong.is-warn {
  color: var(--warning);
}

.hero-metrics span {
  color: var(--muted);
  font-size: 12px;
}

.hero-side {
  display: grid;
  align-content: start;
  gap: 12px;
  min-width: 0;
}

.hero-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
}

.chart-controls {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
}

.range-tabs {
  display: inline-flex;
  padding: 3px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
}

.range-tabs button {
  padding: 5px 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 12px;
  white-space: nowrap;
  cursor: pointer;
}

.range-tabs button.active {
  background: var(--panel);
  color: var(--ink);
  font-weight: 650;
  box-shadow: var(--shadow-soft);
}

.daily-chart {
  display: grid;
  gap: 6px;
}

.daily-bars {
  display: flex;
  align-items: flex-end;
  gap: 3px;
  height: 76px;
  padding: 8px 10px 6px;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: linear-gradient(180deg, color-mix(in srgb, var(--brand) 6%, transparent), transparent);
}

.daily-bar {
  display: flex;
  flex: 1;
  align-items: flex-end;
  height: 100%;
  min-width: 3px;
  padding: 0;
  border: 0;
  border-radius: 4px;
  background: transparent;
  cursor: pointer;
}

.daily-bar:hover,
.daily-bar:focus-visible {
  background: color-mix(in srgb, var(--brand) 10%, transparent);
  outline: none;
}

.daily-bar.is-selected {
  background: color-mix(in srgb, var(--brand) 18%, transparent);
}

.daily-bar span {
  display: block;
  width: 100%;
  border-radius: 4px 4px 1px 1px;
  background: linear-gradient(180deg, var(--brand), color-mix(in srgb, var(--brand) 52%, transparent));
  transition: filter 0.14s ease;
}

.daily-bar.is-warn span {
  background: linear-gradient(180deg, var(--warning), color-mix(in srgb, var(--warning) 55%, transparent));
}

.daily-bar.is-danger span {
  background: linear-gradient(180deg, var(--danger), color-mix(in srgb, var(--danger) 55%, transparent));
}

.daily-bar.is-empty {
  border-bottom: 1px solid color-mix(in srgb, var(--muted) 22%, transparent);
  border-radius: 0;
}

.daily-bar.is-empty span {
  height: 0 !important;
}

.daily-bar:hover span {
  filter: brightness(1.1);
}

.daily-axis {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 8px;
  color: var(--muted);
  font-size: 11px;
}

.chart-caption {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: center;
}

.kind-summary {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 6px;
}

.redaction-insights {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
}

.insight-card {
  display: grid;
  align-content: start;
  gap: 8px;
  padding: 14px 16px;
}

.insight-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.insight-head h3 {
  margin: 0;
  font-size: 13px;
  font-weight: 650;
}

.insight-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 4px 10px;
  width: 100%;
  padding: 6px 8px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.insight-row:hover {
  background: color-mix(in srgb, var(--brand) 6%, transparent);
}

.insight-row.is-active {
  border-color: color-mix(in srgb, var(--brand) 42%, var(--glass-line));
  background: var(--brand-soft);
}

.insight-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  font-weight: 550;
  color: var(--ink);
}

.insight-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
}

.insight-count {
  color: var(--muted);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.insight-bar {
  grid-column: 1 / -1;
  height: 3px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--muted) 14%, transparent);
  overflow: hidden;
}

.insight-bar i {
  display: block;
  height: 100%;
  border-radius: 999px;
  background: var(--brand);
}

.redaction-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.38fr) minmax(270px, 0.62fr);
  gap: 18px;
}

.preview-panel,
.config-summary,
.redaction-list {
  display: grid;
  align-content: start;
  gap: 14px;
  padding: 18px 20px;
}

.section-head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.section-head h2 {
  margin: 0 0 4px;
  font-size: 15px;
  font-weight: 680;
}

.section-head p {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.55;
}

.field textarea.is-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
}

.preview-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.preview-auto-toggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin-left: auto;
  color: var(--muted);
  font-size: 12px;
  cursor: pointer;
}

.preview-auto-toggle input {
  accent-color: var(--brand);
}

.blocked-note {
  color: var(--danger);
  font-size: 12px;
}

.preview-error {
  margin: 0;
}

.undo-banner {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  border: 1px solid color-mix(in srgb, var(--success) 35%, var(--glass-line));
  border-radius: 9px;
  background: var(--success-soft);
  color: var(--ink-soft);
  font-size: 12px;
}

.undo-banner code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.preview-result {
  display: grid;
  gap: 10px;
}

.preview-columns {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.preview-block {
  display: grid;
  align-content: start;
  gap: 5px;
  min-width: 0;
}

.preview-block-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.preview-label {
  color: var(--muted);
  font-size: 11px;
  font-weight: 650;
  letter-spacing: 0.02em;
}

.preview-block pre {
  margin: 0;
  max-height: 280px;
  overflow: auto;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  color: var(--ink-soft);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.preview-placeholder {
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--brand-soft);
  color: var(--brand-deep);
  font-weight: 600;
}

.preview-hits {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.preview-hit-item {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.allowlist-chip,
.value-link-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border: 1px solid var(--glass-line);
  border-radius: 999px;
  background: var(--glass-field);
  color: var(--ink-soft);
  font-size: 11px;
  line-height: 1.5;
  cursor: pointer;
  white-space: nowrap;
}

.allowlist-chip:hover:not(:disabled),
.value-link-chip:hover:not(:disabled) {
  border-color: color-mix(in srgb, var(--brand) 38%, var(--glass-line));
  color: var(--brand-deep);
}

.allowlist-chip.is-active {
  border-color: color-mix(in srgb, var(--success) 38%, var(--glass-line));
  background: var(--success-soft);
  color: var(--success);
}

.allowlist-chip:disabled {
  opacity: 0.55;
  cursor: default;
}

.allowlist-chip-sample {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.summary-list {
  display: grid;
  gap: 0;
  margin: 0;
}

.summary-list div {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px solid var(--glass-line);
}

.summary-list div:last-child {
  border-bottom: 0;
}

.summary-list dt {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: 12px;
}

.summary-list dd {
  margin: 0;
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
  text-align: right;
}

.summary-list dd.is-muted-value {
  color: var(--muted);
  font-weight: 500;
}

.summary-tags {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 4px;
}

.summary-sub {
  font-size: 12px;
  font-weight: 500;
  color: var(--ink-soft);
}

.privacy-note {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  color: var(--muted);
  font-size: 12px;
  line-height: 1.55;
}

.list-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.list-head-actions {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.list-tabs {
  display: inline-flex;
  gap: 4px;
  padding: 3px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
}

.list-tabs button {
  padding: 6px 12px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.list-tabs button.active {
  background: var(--panel);
  color: var(--ink);
  box-shadow: var(--shadow-soft);
}

.list-filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.list-filters .search-box {
  flex: 1 1 210px;
  max-width: 300px;
  display: flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 10px 0 9px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--glass-field);
  color: var(--muted);
}

.list-filters .search-box input {
  flex: 1 1 auto;
  width: 0;
  min-width: 0;
  height: 30px;
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--ink);
  font-size: 12px;
  outline: none;
}

.toggle-filter-chip {
  height: 32px;
  padding: 0 11px;
  border: 1px solid var(--glass-line);
  border-radius: 999px;
  background: var(--glass-field);
  color: var(--ink-soft);
  font-size: 12px;
  cursor: pointer;
  white-space: nowrap;
}

.toggle-filter-chip.is-active {
  border-color: color-mix(in srgb, var(--danger) 42%, var(--glass-line));
  background: var(--danger-soft);
  color: var(--danger);
  font-weight: 600;
}

.time-bucket-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 32px;
  padding: 0 8px 0 11px;
  border: 1px solid color-mix(in srgb, var(--brand) 38%, var(--glass-line));
  border-radius: 999px;
  background: var(--brand-soft);
  color: var(--brand-deep);
  font-size: 12px;
  font-weight: 600;
}

.time-bucket-chip button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: inherit;
  cursor: pointer;
}

.list-empty {
  display: grid;
  justify-items: center;
  gap: 8px;
  padding: 32px 16px;
  color: var(--muted);
  font-size: 12px;
  text-align: center;
}

.list-empty strong {
  color: var(--ink-soft);
  font-size: 13px;
}

.request-list,
.value-list {
  display: grid;
  gap: 8px;
}

.request-item {
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
  overflow: hidden;
}

.request-item.expanded {
  border-color: var(--line-strong);
}

.request-row {
  display: grid;
  grid-template-columns: minmax(0, 1.5fr) minmax(0, 1fr) auto auto;
  align-items: center;
  gap: 12px;
  width: 100%;
  padding: 11px 12px;
  border: 0;
  background: transparent;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.request-row:hover {
  background: color-mix(in srgb, var(--brand) 5%, transparent);
}

.request-main {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
  min-width: 0;
}

.request-time {
  color: var(--muted);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.request-route {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  color: var(--ink-soft);
  font-size: 12px;
  font-weight: 600;
}

.request-client,
.request-model {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.request-model {
  color: var(--ink);
}

.protocol-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--brand-soft);
  color: var(--brand-deep);
  font-size: 10px;
  font-weight: 650;
  white-space: nowrap;
}

.blocked-badge {
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 10px;
  font-weight: 650;
  white-space: nowrap;
}

.warned-badge {
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 10px;
  font-weight: 650;
  white-space: nowrap;
}

.request-kinds {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 5px;
}

.request-count {
  display: grid;
  justify-items: end;
  gap: 1px;
  min-width: 56px;
}

.request-count strong {
  font-size: 15px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.request-count small {
  color: var(--muted);
  font-size: 10px;
}

.request-chevron {
  color: var(--muted);
  transition: transform 0.16s ease;
}

.request-item.expanded .request-chevron {
  transform: rotate(180deg);
}

.request-detail {
  display: grid;
  gap: 8px;
  padding: 0 12px 12px;
  border-top: 1px dashed var(--glass-line);
}

.redaction-comparison {
  display: grid;
  justify-items: start;
  gap: 8px;
  margin-top: 4px;
}

.detail-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px 16px;
  padding-top: 10px;
  color: var(--muted);
  font-size: 11px;
}

.detail-request-id,
.placeholder-cell {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

.link-button {
  padding: 0 4px;
  border: 0;
  background: transparent;
  color: var(--brand-deep);
  font-size: 11px;
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 2px;
  cursor: pointer;
}

.detail-meta code,
.detail-hit code,
.value-placeholder code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.detail-hits {
  display: grid;
  gap: 6px;
}

.detail-hit {
  display: grid;
  gap: 8px;
  padding: 7px 9px;
  border-radius: 8px;
  background: color-mix(in srgb, var(--panel) 70%, transparent);
  font-size: 12px;
}

.detail-hit-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.detail-hit code {
  color: var(--ink);
  font-size: 11px;
  word-break: break-all;
}

.hit-compare-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 8px;
  border: 1px solid color-mix(in srgb, var(--brand) 32%, var(--glass-line));
  border-radius: 999px;
  background: var(--brand-soft);
  color: var(--brand-deep);
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
  cursor: pointer;
  white-space: nowrap;
}

.hit-compare-chip:hover {
  border-color: var(--brand);
}

.hit-compare-chip.is-active {
  background: var(--brand);
  border-color: var(--brand);
  color: #fff;
}

.hit-compare-panel {
  display: grid;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--glass-field);
}

.hit-compare-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.hit-compare-side {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  min-width: 0;
  max-width: 100%;
}

.hit-compare-label {
  color: var(--muted);
  font-size: 10px;
  font-weight: 650;
  white-space: nowrap;
}

.hit-compare-value {
  padding: 2px 6px;
  border-radius: 5px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.hit-compare-value.is-before {
  background: var(--danger-soft);
  color: var(--ink);
}

.hit-compare-value.is-after {
  background: var(--success-soft);
  color: var(--ink);
}

.hit-compare-truncated {
  color: var(--warning);
  font-size: 10px;
}

.hit-compare-arrow {
  color: var(--muted);
  flex: 0 0 auto;
}

.hit-compare-ttl {
  color: var(--muted);
  font-size: 10px;
}

.hit-compare-error {
  margin: 0;
}

.hit-counts {
  margin-left: auto;
  color: var(--muted);
  font-size: 11px;
}

.action-tag {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--info-soft, var(--brand-soft));
  color: var(--info, var(--brand-deep));
  font-size: 10px;
  font-weight: 650;
}

.action-tag.warn {
  background: var(--warning-soft);
  color: var(--warning);
}

.action-tag.block {
  background: var(--danger-soft);
  color: var(--danger);
}

.value-row {
  display: grid;
  grid-template-columns: minmax(180px, 1.4fr) auto auto auto auto auto auto auto;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  font-size: 12px;
}

.value-placeholder code {
  color: var(--ink);
  font-size: 12px;
  overflow-wrap: anywhere;
}

.value-count,
.value-requests,
.value-restored,
.value-time {
  color: var(--muted);
  font-size: 11px;
  white-space: nowrap;
}

.value-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  justify-self: end;
}

.kind-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 650;
  white-space: nowrap;
}

.kind-pill-btn {
  border: 1px solid transparent;
  cursor: pointer;
}

.kind-pill-btn.is-active {
  border-color: currentColor;
}

.kind-pill.secret {
  background: var(--brand-soft);
  color: var(--brand-deep);
}

.kind-pill.personal {
  background: var(--success-soft);
  color: var(--success);
}

.kind-pill.custom {
  background: var(--reasoning-soft);
  color: var(--reasoning);
}

.more-kinds,
.more-kinds-btn {
  color: var(--muted);
  font-size: 10px;
  font-weight: 600;
}

.more-kinds-btn {
  padding: 2px 7px;
  border: 1px dashed var(--glass-line);
  border-radius: 999px;
  background: transparent;
  cursor: pointer;
}

.muted-copy {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
}

@media (max-width: 1080px) {
  .redaction-insights {
    grid-template-columns: 1fr;
  }

  .preview-columns {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 980px) {
  .redaction-hero,
  .redaction-grid {
    grid-template-columns: 1fr;
  }

  .hero-actions,
  .chart-controls,
  .kind-summary {
    justify-content: flex-start;
  }
}

@media (max-width: 720px) {
  .redaction-hero {
    padding: 18px 16px;
  }

  .preview-panel,
  .config-summary,
  .redaction-list {
    padding: 16px;
  }

  .preview-auto-toggle {
    margin-left: 0;
  }

  .request-row {
    grid-template-columns: minmax(0, 1fr) auto auto;
    gap: 8px;
  }

  .request-kinds {
    grid-column: 1 / -1;
    justify-content: flex-start;
    order: 3;
  }

  .value-row {
    grid-template-columns: 1fr auto;
  }

  .value-placeholder,
  .value-time,
  .value-actions {
    grid-column: 1 / -1;
  }

  .value-actions {
    justify-self: start;
  }

  .list-filters .search-box {
    flex: 1 1 100%;
    max-width: none;
    min-height: 40px;
  }

  .list-filters .search-box input {
    height: 38px;
    font-size: 16px;
  }
}

@media (prefers-reduced-transparency: reduce) {
  .redaction-hero,
  .insight-card,
  .preview-panel,
  .config-summary,
  .redaction-list,
  .request-item,
  .value-row,
  .privacy-note {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>
