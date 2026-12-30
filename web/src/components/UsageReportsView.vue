<script setup lang="ts">
import CostCoverage from './CostCoverage.vue'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import type { Channel, ClientKey, UsageGroup, UsageReport, UsageTotal, UsageTrend } from '../types/api'
import Icon from './Icon.vue'
import CopyButton from './CopyButton.vue'
import FilterPanel from './FilterPanel.vue'
import { vScrollHint } from '../directives/scrollHint'
import TablePlaceholder from './TablePlaceholder.vue'
import ErrorState from './ErrorState.vue'
import FilterSelect from './FilterSelect.vue'
import { formatNumber, formatTokensCompact, formatDuration } from '../utils/format'
import { errorMessage } from '../utils/errorMessage'
import {
  usageDeltaTone,
  USAGE_REPORT_PRESETS,
  usageReportPresetRange,
  toDatetimeLocalValue,
  fromDatetimeLocalValue,
  validateUsageReportRange,
  reportTimezoneOffset,
  reportTimezoneLabel,
  fillTrendBuckets,
  buildTrendSegments,
  formatUsageCost,
  costPerMillion,
  knownCostShare,
  compareChannelCosts,
  usageErrorRate,
  usageErrorDistribution,
  usageTrendMax,
  trendCost,
  usageModelOptions,
  usagePercent,
  usageCacheHitRate,
  usageGroupLabel,
  usageGranularityLabel,
  usageReportCsv,
} from '../utils/usageReport'
import { createLatestRequestGuard } from '../utils/latestRequest'
import { usageChartBucketRange, usageChartIndex, usageChartPoint, usageChartScale } from '../utils/usageChart'
import { ORDERED_PROTOCOLS } from '../utils/channelDisplay'
import { protocolLabel } from '../utils/requestLogDisplay'

type DimensionId = 'clientKey' | 'channel' | 'model' | 'channelKey' | 'protocol' | 'error'
type DimensionKey = 'byClientKey' | 'byChannel' | 'byModel' | 'byChannelKey' | 'byProtocol' | 'byErrorCode'
type TrendMetricId = 'requests' | 'tokens' | 'cost' | 'rate'

interface RangeDraft {
  from: string
  to: string
}

interface ExactRange { from: number; to: number }

interface UsageFilters {
  clientKeyId: string
  channelId: string
  model: string
  protocol: string
}

const props = withDefaults(defineProps<{ initialState?: Record<string, string>; active?: boolean }>(), { active: true })
const emit = defineEmits<{
  'state-change': [state: Record<string, string>]
  'open-logs': [query: ExactRange & UsageFilters & { errorCode?: string }]
}>()

interface DimensionOption {
  id: DimensionId
  label: string
  title: string
  key: DimensionKey
  filter?: keyof UsageFilters
}

type TrendSeriesId = 'requests' | 'errors' | 'errorRate' | 'input' | 'output' | 'cachedRead' | 'cachedWrite' | 'cost' | 'rate'

interface TrendSeries {
  id: TrendSeriesId
  label: string
  value: (row: UsageTrend) => number | null
}

interface TrendMetric {
  id: TrendMetricId
  label: string
  series: TrendSeries[]
}

const localOffset = reportTimezoneOffset()
const timezoneOffsetMinutes = ref(localOffset)
const loadedOffset = ref(localOffset)
// 与报表 API 支持的 UTC ±14 小时范围一致，包含 15 分钟、半小时时区。
const maxOffset = 14 * 60
const offsets = Array.from({ length: 2 * maxOffset / 15 + 1 }, (_, index) => index * 15 - maxOffset)
const timezoneOptions = [...new Set([localOffset, 0, ...offsets])]
  .map(offset => ({ value: String(offset), label: reportTimezoneLabel(offset) + (offset === localOffset ? ' · 本地' : '') }))
const protocolOptions = [
  { value: '', label: '全部协议' },
  ...ORDERED_PROTOCOLS.map(value => ({ value, label: protocolLabel(value) })),
]
const initialRange = usageReportPresetRange('last7d')
const preset = ref('last7d')
const rangeStep = computed(() => preset.value ? 60 : 0.001)
const rangeDraft = ref<RangeDraft>(createRangeDraft(initialRange))
const rangeError = ref('')
const maxDatetimeLocal = ref(toDatetimeLocalValue(Date.now(), true))
const filters = ref<UsageFilters>({ clientKeyId: '', channelId: '', model: '', protocol: '' })
const report = ref<UsageReport | null>(null)
const exactRange = ref<ExactRange>(initialRange)
const previousReport = ref<UsageReport | null>(null)
const channels = ref<Channel[]>([])
const clientKeys = ref<ClientKey[]>([])
const loading = ref(true)
const refreshing = ref(false)
const error = ref('')
const reportScope = computed(() => JSON.stringify([exactRange.value, filters.value, timezoneOffsetMinutes.value]))
const loadedScope = ref<string | null>(null)
const loadedFilterSummary = ref('')
const reportIsCurrent = computed(() => !!report.value && !loading.value && !refreshing.value && !error.value &&
  !rangeError.value && loadedScope.value === reportScope.value)
const requests = createLatestRequestGuard()
const dimension = ref<DimensionId>('clientKey')
const trendMetric = ref<TrendMetricId>('requests')

const dimensions: DimensionOption[] = [
  { id: 'clientKey', label: '调用方密钥', title: '按调用方密钥', key: 'byClientKey', filter: 'clientKeyId' },
  { id: 'channel', label: '渠道', title: '按渠道', key: 'byChannel', filter: 'channelId' },
  { id: 'model', label: '模型', title: '按模型', key: 'byModel', filter: 'model' },
  { id: 'channelKey', label: '渠道密钥', title: '按渠道密钥', key: 'byChannelKey' },
  { id: 'protocol', label: '协议', title: '按协议', key: 'byProtocol' },
  { id: 'error', label: '错误', title: '按错误码', key: 'byErrorCode' },
]
const trendMetrics: TrendMetric[] = [
  {
    id: 'requests',
    label: '请求与错误',
    series: [
      { id: 'requests', label: '请求', value: (row) => row.requests },
      { id: 'errors', label: '错误', value: (row) => row.errors },
    ],
  },
  {
    id: 'tokens',
    label: 'Token 用量',
    series: [
      { id: 'input', label: '输入 token（含缓存）', value: (row) => row.inputTokens },
      { id: 'output', label: '输出 token', value: (row) => row.outputTokens },
      { id: 'cachedRead', label: '缓存读', value: (row) => row.cachedTokens },
      { id: 'cachedWrite', label: '缓存写', value: (row) => row.cachedWriteTokens },
    ],
  },
  {
    id: 'cost',
    label: '费用',
    series: [{ id: 'cost', label: '费用', value: trendCost }],
  },
  {
    id: 'rate',
    label: '混合单价',
    series: [{ id: 'rate', label: '每百万 Token', value: costPerMillion }],
  },
]

const reportState = computed<Record<string, string>>(() => ({
  from: String(exactRange.value.from), to: String(exactRange.value.to), ...filters.value,
  timezoneOffsetMinutes: String(timezoneOffsetMinutes.value), preset: preset.value,
  dimension: dimension.value, trendMetric: trendMetric.value,
}))

function restoreReportState(state: Record<string, string>) {
  const zone = timezoneOptions.find(item => item.value === state.timezoneOffsetMinutes)
  timezoneOffsetMinutes.value = zone ? Number(zone.value) : localOffset
  const from = Number(state.from)
  const to = Number(state.to)
  const validRange = !!state.from && !!state.to && Number.isSafeInteger(from) && Number.isSafeInteger(to) && from >= 0 && to < Date.UTC(9999, 11, 31) &&
    !validateUsageReportRange(from, to)
  const selection = USAGE_REPORT_PRESETS.find(p => p.id === state.preset)?.id ?? (validRange ? '' : 'last7d')
  applyRange(validRange ? { from, to } : presetRange(selection), selection)
  filters.value = {
    clientKeyId: state.clientKeyId || '', channelId: state.channelId || '', model: state.model || '',
    protocol: protocolOptions.find(item => item.value === state.protocol)?.value || '',
  }
  dimension.value = dimensions.find(item => item.id === state.dimension)?.id ?? 'clientKey'
  trendMetric.value = trendMetrics.find(item => item.id === state.trendMetric)?.id ?? 'requests'
}

if (props.initialState) restoreReportState(props.initialState)
watch([() => props.active, () => props.initialState], ([active, state], [wasActive]) => {
  if (!active) return
  if (!wasActive) loadFilters()
  // 裸 #usage-reports 传入空对象，仍须恢复默认时间、筛选与分组。
  if (state && Object.entries(reportState.value).some(([key, value]) => value !== (state[key] ?? ''))) {
    restoreReportState(state)
    if (loadedScope.value !== reportScope.value || requests.hasActive() || error.value) load()
  } else if (!report.value && !requests.hasActive()) {
    load()
  } else if (!wasActive && reportIsCurrent.value) {
    emit('state-change', reportState.value)
  }
})
watch([dimension, trendMetric], () => {
  if (props.active && reportIsCurrent.value) emit('state-change', reportState.value)
})

const emptyTotal: UsageTotal = {
  requests: 0, errors: 0, inputTokens: 0, outputTokens: 0, cachedTokens: 0, cachedWriteTokens: 0,
  reasoningTokens: 0, totalTokens: 0, activeClientKeys: 0, failovers: 0, avgFirstTokenMs: null, avgTotalMs: null, costUsd: null,
}
const total = computed<UsageTotal>(() => report.value?.total || emptyTotal)
const successRate = computed(() => usagePercent(total.value.requests, total.value.errors))
const overallErrorRateText = computed(() => total.value.requests ? `${((total.value.errors / total.value.requests) * 100).toFixed(1)}%` : '—')
const cacheHitText = computed(() => formatCacheHit(total.value))
const activeDimension = computed(() => dimensions.find((item) => item.id === dimension.value) || dimensions[0])
const dimensionRows = computed<UsageGroup[]>(() => report.value?.[activeDimension.value.key] || [])
const trendPanel = ref<HTMLElement | null>(null)
async function showCostTrend(row: UsageGroup) {
  const key = activeDimension.value.filter
  if (!key || !reportIsCurrent.value || !report.value) return
  trendMetric.value = 'cost'
  if (filters.value[key] !== row.id) {
    filters.value[key] = row.id
    await load()
  }
  if (props.active && reportIsCurrent.value) trendPanel.value?.scrollIntoView({ block: 'start' })
}

const showRates = computed(() => reportIsCurrent.value && ['channel', 'model'].includes(dimension.value))
const channelComparison = computed(() => showRates.value && dimension.value === 'channel' && filters.value.model
  ? compareChannelCosts(dimensionRows.value) : null)
const trendRows = computed(() => fillTrendBuckets(
  report.value?.trend || [],
  report.value?.from ?? NaN,
  report.value?.to ?? NaN,
  report.value?.granularity ?? 'day',
  loadedOffset.value,
))
const activeTrendMetric = computed(() => trendMetrics.find((item) => item.id === trendMetric.value) || trendMetrics[0])
const chartHint = computed(() => reportIsCurrent.value ? '悬停查看，点击进入该时间段' : '悬停查看上次查询结果')
const chartLabel = computed(() => {
  const unit = { cost: 'USD', rate: 'USD / 百万 Token', tokens: 'token', requests: '次与百分比' }[trendMetric.value]
  const drilldown = reportIsCurrent.value ? '，点击图表或按 Enter 进入对应时间段' : ''
  return activeTrendMetric.value.label + '趋势，单位 ' + unit + drilldown + '，使用左右方向键查看读数'
})
const trendSeriesClasses = ['', 'secondary', 'tertiary', 'quaternary']
function trendSeriesClass(index: number): string {
  return trendSeriesClasses[index] || ''
}
const trendSeriesMax = computed(() => activeTrendMetric.value.series.map((series) => {
  const values = trendRows.value.map(series.value).filter((value): value is number => value != null && Number.isFinite(value))
  return values.length ? Math.max(...values) : null
}))
const trendMaxValue = computed(() => usageTrendMax(
  trendRows.value,
  ...activeTrendMetric.value.series.map((series) => series.value),
))
const chartScale = computed(() => usageChartScale(trendMaxValue.value))
const errorRateHasSamples = computed(() => trendRows.value.some((row) => row.requests > 0))
const errorRateMax = computed(() => Math.max(0, ...trendRows.value.map((row) => usageErrorRate(row) ?? 0)))
const errorRateScale = computed(() => usageChartScale(errorRateMax.value))
const errorRateSegments = computed(() => (
  trendMetric.value === 'requests' ? buildTrendSegments(trendRows.value, usageErrorRate, errorRateScale.value.max) : []
))
const chartIndex = ref<number | null>(null)
const chartSliderIndex = computed(() => Math.max(0, Math.min(trendRows.value.length - 1, chartIndex.value ?? trendRows.value.length - 1)))
const chartValueText = computed(() => {
  const row = trendRows.value[chartSliderIndex.value]
  if (!row) return ''
  const parts = activeTrendMetric.value.series.map((series) => `${series.label} ${formatTrendValue(series.value(row))}`)
  if (trendMetric.value === 'requests') parts.push(`错误率 ${formatErrorRateValue(usageErrorRate(row))}`)
  if (trendMetric.value === 'tokens') parts.push(`缓存命中率 ${formatCacheHit(row)}`)
  return `${formatTimeRange(row.bucketStart)}，${parts.join('，')}`
})
const chartRow = computed(() => chartIndex.value == null ? null : trendRows.value[chartIndex.value] || null)
const chartErrorRatePoint = computed(() => {
  const row = chartRow.value
  if (!row || trendMetric.value !== 'requests') return null
  const rate = usageErrorRate(row)
  if (rate == null) return null
  return usageChartPoint(chartIndex.value!, trendRows.value.length, rate, errorRateScale.value.max)
})
function pointStyle(x: number, y: number): Record<string, string> {
  return { left: `${(x / 640) * 100}%`, top: `${(y / 150) * 100}%` }
}
function isolatedPointStyle(points: string): Record<string, string> {
  const [x, y] = points.split(',').map(Number)
  return pointStyle(x || 0, y || 0)
}
const axisRef = ref<HTMLElement | null>(null)
const chartAxisWidth = ref(0)
let axisObserver: ResizeObserver | null = null
const maxAxisLabels = computed(() => (chartAxisWidth.value > 0 ? Math.max(2, Math.floor(chartAxisWidth.value / 84)) : 8))
function axisTickStyle(index: number): Record<string, string> {
  const { x } = usageChartPoint(index, trendRows.value.length, 0, 1)
  return { left: `${(x / 640) * 100}%` }
}
function isAxisTickHidden(index: number): boolean {
  const count = trendRows.value.length
  const maxLabels = maxAxisLabels.value
  if (count <= maxLabels) return false
  const last = count - 1
  if (index === 0 || index === last) return false
  const step = Math.ceil(count / maxLabels)
  return index % step !== 0 || last - index < step
}
watch(axisRef, (element) => {
  axisObserver?.disconnect()
  axisObserver = null
  if (!element) {
    chartAxisWidth.value = 0
    return
  }
  chartAxisWidth.value = element.clientWidth || 0
  if (typeof ResizeObserver === 'function') {
    axisObserver = new ResizeObserver((entries) => {
      const width = entries[0]?.contentRect?.width ?? element.clientWidth
      if (Number.isFinite(width) && width > 0) chartAxisWidth.value = width
    })
    axisObserver.observe(element)
  }
})
const chartSeriesPoints = computed(() => {
  const row = chartRow.value
  if (!row) return []
  return activeTrendMetric.value.series.flatMap((series, index) => {
    const value = series.value(row)
    if (value == null) return []
    const point = usageChartPoint(chartIndex.value!, trendRows.value.length, value, chartScale.value.max)
    return [{ id: series.id, x: point.x, y: point.y, className: trendSeriesClass(index) }]
  })
})
let lastPointerType = 'mouse'
let touchPreviouslySelected = false
function chartBucketAtClientX(target: Element, clientX: number): number {
  const rect = target.getBoundingClientRect()
  const index = usageChartIndex(clientX, rect.left, rect.width, trendRows.value.length)
  return index < 0 ? -1 : index
}
function inspectChart(event: PointerEvent) {
  lastPointerType = event.pointerType || 'mouse'
  const index = chartBucketAtClientX(event.currentTarget as SVGElement, event.clientX)
  if (event.type === 'pointerdown' && lastPointerType === 'touch') {
    touchPreviouslySelected = index >= 0 && chartIndex.value === index
  }
  chartIndex.value = index < 0 ? null : index
}
function clickChart(event: MouseEvent) {
  const index = chartBucketAtClientX(event.currentTarget as SVGElement, event.clientX)
  if (index < 0) return
  if (lastPointerType === 'touch' && !touchPreviouslySelected) {
    touchPreviouslySelected = true
    return
  }
  touchPreviouslySelected = false
  chartIndex.value = index
  selectChartBucket()
}
function chartKey(event: KeyboardEvent) {
  if (event.key === 'Enter' && chartRow.value) {
    event.preventDefault()
    selectChartBucket()
    return
  }
  if (!['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End', 'Escape'].includes(event.key)) return
  event.preventDefault()
  if (event.key === 'Escape') { chartIndex.value = null; return }
  const last = trendRows.value.length - 1
  if (last < 0) return
  chartIndex.value = event.key === 'Home' ? 0 : event.key === 'End' ? last : Math.max(0, Math.min(last, (chartIndex.value ?? last) + (['ArrowLeft', 'ArrowDown'].includes(event.key) ? -1 : 1)))
}
function chartFocusOut(event: FocusEvent) {
  const container = event.currentTarget as HTMLElement
  if (!container.contains(event.relatedTarget as Node | null)) chartIndex.value = null
}
function selectChartBucket(): void {
  const row = chartRow.value
  if (!reportIsCurrent.value || !row || !report.value) return
  // 报表两端都包含，图表桶右端不包含。避免将下一个桶的首毫秒算入本次钻取。
  const { from, to, granularity } = report.value
  const bucket = usageChartBucketRange({ from, to: to + 1, granularity }, row.bucketStart)
  if (!bucket) return
  const range = { from: bucket.from, to: bucket.to - 1 }
  if (range.from === exactRange.value.from && range.to === exactRange.value.to) return
  applyRange(range, '')
  void load()
}
watch([trendRows, trendMetric], () => { chartIndex.value = null })
const trendSeriesPoints = computed(() => activeTrendMetric.value.series.map((series, index) => ({
  id: series.id,
  label: series.label,
  segments: buildTrendSegments(trendRows.value, series.value, chartScale.value.max),
  max: trendSeriesMax.value[index] ?? null,
  className: trendSeriesClass(index),
})))
const trendAreas = computed(() => (trendSeriesPoints.value[0]?.segments ?? []).flatMap(segment => {
  const points = segment.split(' ')
  if (points.length < 2) return []
  const firstX = points[0].split(',')[0]
  const lastX = points[points.length - 1].split(',')[0]
  return [firstX + ',142 ' + segment + ' ' + lastX + ',142']
}))
const modelOptions = computed(() => usageModelOptions(report.value, channels.value))
const hasFilters = computed(() => Object.values(filters.value).some(Boolean))
const filterChips = computed(() => {
  const labels: Record<keyof UsageFilters, string> = {
    clientKeyId: '密钥：' + (clientKeys.value.find(item => item.id === filters.value.clientKeyId)?.name || filters.value.clientKeyId),
    channelId: '渠道：' + (channels.value.find(item => item.id === filters.value.channelId)?.name || filters.value.channelId),
    model: '模型：' + filters.value.model,
    protocol: '协议：' + protocolLabel(filters.value.protocol),
  }
  return (Object.keys(filters.value) as (keyof UsageFilters)[]).filter(key => filters.value[key]).map(key => ({ key, label: labels[key] }))
})
function removeFilter(key: keyof UsageFilters) { filters.value[key] = ''; load() }
const filterRangeSummary = computed(() => USAGE_REPORT_PRESETS.find(item => item.id === preset.value)?.label || '自定义时间')
const rangeLabel = computed(() => report.value ? `${formatTimeRange(report.value.from)} — ${formatTimeRange(report.value.to)}` : '')
const activePreset = computed(() => preset.value)
const showAllErrors = ref(false)
const errorPreviewCount = 6
const errorDistribution = computed(() => {
  const rows = report.value?.byErrorCode ?? []
  return usageErrorDistribution(rows, total.value.errors, showAllErrors.value ? rows.length : errorPreviewCount)
    .map((row, index) => ({ ...row, aggregate: !showAllErrors.value && index === errorPreviewCount }))
})
function openLogs(errorCode?: string) {
  if (!props.active || !report.value || !reportIsCurrent.value) return
  emit('open-logs', {
    ...filters.value,
    from: report.value.from,
    to: report.value.to + 1,
    ...(errorCode ? { errorCode } : {}),
  })
}
const failoverRate = computed(() => total.value.requests ? `${((total.value.failovers / total.value.requests) * 100).toFixed(1)}%` : '0%')
function deltaPercent(current: number, previous: number): number | null {
  if (previous === 0) return null
  return ((current - previous) / previous) * 100
}
function deltaText(current: number, previous: number): string {
  const delta = deltaPercent(current, previous)
  if (delta == null) return '—'
  return `${delta >= 0 ? '↑' : '↓'} ${Math.abs(delta).toFixed(1)}%`
}
const comparison = computed(() => {
  const previous = previousReport.value?.total
  if (!previous) return null
  const complete = ![total.value, previous].some(item => item.unpricedRequests || item.unknownUsageRequests)
  const currentCost = Number(total.value.costUsd ?? '') || 0
  const previousCost = Number(previous.costUsd ?? '') || 0
  return {
    from: previousReport.value?.from || 0,
    to: previousReport.value?.to || 0,
    requests: deltaText(total.value.requests, previous.requests),
    requestsTone: usageDeltaTone(total.value.requests, previous.requests),
    errors: deltaText(total.value.errors, previous.errors),
    errorsTone: usageDeltaTone(total.value.errors, previous.errors, true),
    tokens: deltaText(total.value.totalTokens, previous.totalTokens),
    latency: total.value.avgFirstTokenMs != null && previous.avgFirstTokenMs != null ? deltaText(total.value.avgFirstTokenMs, previous.avgFirstTokenMs) : '—',
    latencyTone: total.value.avgFirstTokenMs != null && previous.avgFirstTokenMs != null ? usageDeltaTone(total.value.avgFirstTokenMs, previous.avgFirstTokenMs, true) : 'neutral',
    cost: complete && total.value.costUsd != null && previous.costUsd != null ? deltaText(currentCost, previousCost) : '—',
    costTone: complete && total.value.costUsd != null && previous.costUsd != null ? usageDeltaTone(currentCost, previousCost, true) : 'neutral',
  }
})

function formatTimeRange(value: number): string {
  return new Intl.DateTimeFormat('zh-CN', {
    month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', timeZone: 'UTC',
  }).format(value + loadedOffset.value * 60_000)
}

function formatBucket(value: number): string {
  const options: Intl.DateTimeFormatOptions = report.value?.granularity === 'hour'
    ? { month: 'numeric', day: 'numeric', hour: '2-digit' }
    : { month: 'numeric', day: 'numeric' }
  return new Intl.DateTimeFormat('zh-CN', { ...options, timeZone: 'UTC' }).format(value + loadedOffset.value * 60_000)
}

function formatTrendValue(value: number | null): string {
  if (value == null) return '—'
  if (trendMetric.value === 'cost' || trendMetric.value === 'rate') {
    return formatUsageCost(value)
  }
  return trendMetric.value === 'requests' ? formatNumber(value) : formatTokensCompact(value)
}

function formatErrorRateValue(value: number | null): string {
  return value == null ? '—' : `${value.toFixed(1)}%`
}

function formatCacheHit(row: Pick<UsageTrend, 'inputTokens' | 'cachedTokens'>): string {
  const rate = usageCacheHitRate(row.inputTokens, row.cachedTokens)
  return rate == null ? '—' : `${(rate * 100).toFixed(1)}%`
}

function displayName(row: UsageGroup): string {
  if (dimension.value === 'protocol') return protocolLabel(row.id)
  if (['clientKey', 'channel', 'channelKey'].includes(dimension.value) && (!row.name || row.name === row.id)) return dimensionId(row)
  return usageGroupLabel(row)
}

function costText(row: UsageGroup): string {
  return formatUsageCost(row.costUsd)
}

function latency(value: number | null | undefined): string {
  return value == null ? '—' : formatDuration(value)
}

function errorRate(row: UsageGroup): string {
  return usagePercent(row.requests, row.errors)
}

function errorRateTone(row: UsageGroup): string {
  if (!row.requests) return 'neutral'
  const successRate = 1 - (Number(row.errors) || 0) / row.requests
  if (successRate >= 0.95) return 'success'
  if (successRate >= 0.8) return 'warning'
  return 'danger'
}

function dimensionId(row: UsageGroup): string {
  const value = dimension.value === 'protocol' ? protocolLabel(row.id) : row.id
  return value.length > 24 ? value.slice(0, 10) + '…' + value.slice(-8) : value
}

const comparisonTitle = computed(() => comparison.value
  ? '较上一周期：' + formatTimeRange(comparison.value.from) + ' — ' + formatTimeRange(comparison.value.to)
  : '上一周期无可用对比数据')

function createRangeDraft({ from, to }: ExactRange): RangeDraft {
  // 自定义范围包含钻取后的闭区间，结束时间可能恰为下一桶的前 1 毫秒。
  const precise = !preset.value
  return {
    from: toDatetimeLocalValue(from, precise, timezoneOffsetMinutes.value),
    to: toDatetimeLocalValue(to, precise, timezoneOffsetMinutes.value),
  }
}

function applyRange(range: ExactRange, selection: string) {
  preset.value = selection
  exactRange.value = range
  rangeDraft.value = createRangeDraft(range)
  rangeError.value = validateUsageReportRange(range.from, range.to)
}

// 预设只在显式选择或刷新时滚动。筛选、重试、历史恢复都复用毫秒区间。
function presetRange(id: string): ExactRange {
  return usageReportPresetRange(id, Date.now(), timezoneOffsetMinutes.value)
}

function selectPreset(presetId: string) {
  applyRange(presetRange(presetId), presetId)
  return load()
}

function changeTimezone(value: string) {
  timezoneOffsetMinutes.value = Number(value)
  if (preset.value === 'today' || preset.value === 'yesterday') return selectPreset(preset.value)
  rangeDraft.value = createRangeDraft(exactRange.value)
  return load()
}

function refresh() {
  loadFilters()
  if (preset.value) applyRange(presetRange(preset.value), preset.value)
  return load({ quiet: true })
}

function onRangeInput(boundary: keyof ExactRange) {
  // 退出预设时恢复未编辑端的完整显示，始终只解析用户编辑的端点。
  if (preset.value) {
    preset.value = ''
    const other = boundary === 'from' ? 'to' : 'from'
    rangeDraft.value[other] = toDatetimeLocalValue(exactRange.value[other], true, timezoneOffsetMinutes.value)
  }
  exactRange.value = { ...exactRange.value, [boundary]: fromDatetimeLocalValue(rangeDraft.value[boundary], timezoneOffsetMinutes.value) }
}

async function load({ quiet = false }: { quiet?: boolean } = {}): Promise<void> {
  maxDatetimeLocal.value = toDatetimeLocalValue(Date.now(), true, timezoneOffsetMinutes.value)
  const { from, to } = exactRange.value
  rangeError.value = validateUsageReportRange(from, to)
  if (rangeError.value) {
    requests.invalidate()
    loading.value = false
    refreshing.value = false
    return
  }
  if (quiet) refreshing.value = true
  else loading.value = true
  error.value = ''
  // 服务端按毫秒闭区间查询，上一周期应与当前周期等长且不重叠。
  const previousEnd = from - 1
  const scope = reportScope.value
  const filterSummary = filterChips.value.map(chip => chip.label).join(' · ')
  const queryFilters = { ...filters.value, timezoneOffsetMinutes: timezoneOffsetMinutes.value }
  // run 每次发起主查询都会递增序号。相同条件重复刷新时，主表和环比也必须属于同一轮。
  const isCurrent = (request: number) => requests.isLatest(request) && scope === reportScope.value
  try {
    const { request, value } = await requests.run(() => api.getUsageReport({ from, to, ...queryFilters }))
    if (!isCurrent(request)) return
    report.value = value
    loadedOffset.value = queryFilters.timezoneOffsetMinutes
    showAllErrors.value = false
    loadedScope.value = scope
    loadedFilterSummary.value = filterSummary
    previousReport.value = null
    void api.getUsageReport({
      summaryOnly: true,
      from: previousEnd - (to - from),
      to: previousEnd,
      ...queryFilters,
    }).catch(() => null).then(comparison => {
      if (isCurrent(request)) previousReport.value = comparison
    })
    if (props.active) emit('state-change', reportState.value)
  } catch (cause) {
    if (cause instanceof Error && 'request' in cause && typeof cause.request === 'number' && isCurrent(cause.request)) {
      error.value = errorMessage(cause)
    }
  } finally {
    if (!requests.hasActive()) {
      loading.value = false
      refreshing.value = false
    }
  }
}

async function loadFilters() {
  try {
    const [nextChannels, nextKeys] = await Promise.all([api.listChannels(), api.listClientKeys()])
    channels.value = nextChannels || []
    clientKeys.value = nextKeys || []
  } catch {
    // 报表仍可加载，筛选选项稍后由手动刷新补齐。
  }
}

function resetFilters(): void {
  filters.value = { clientKeyId: '', channelId: '', model: '', protocol: '' }
  load()
}

function exportCsv() {
  if (!reportIsCurrent.value || !report.value) return
  const csv = usageReportCsv(report.value, dimensionRows.value, activeDimension.value.title)
  const blob = new Blob(['\ufeff', csv], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  const day = toDatetimeLocalValue(report.value.to, false, loadedOffset.value).slice(0, 10)
  const zone = reportTimezoneLabel(loadedOffset.value).replace(':', '')
  link.download = `usage-${activeDimension.value.id}-${day}-${zone}.csv`
  link.click()
  URL.revokeObjectURL(url)
}

onMounted(() => {
  if (!props.active) return
  loadFilters()
  load()
})
onBeforeUnmount(() => {
  requests.invalidate()
  axisObserver?.disconnect()
  axisObserver = null
})
</script>

<template>
  <section class="page-stack usage-report-page">
    <div class="section-head report-head">
      <span class="report-head-note" role="status">
        <strong v-if="report && !reportIsCurrent" class="text-warning">上次查询结果 · </strong>
        <template v-if="rangeLabel">{{ rangeLabel }} · {{ reportTimezoneLabel(loadedOffset) }} · </template>{{ usageGranularityLabel(report?.granularity) }}
        <template v-if="report && !reportIsCurrent"> · {{ loadedFilterSummary || '未设筛选' }}</template>
      </span>
      <div class="report-head-actions">
        <button type="button" class="button ghost refresh-button" :disabled="loading || refreshing" :aria-busy="refreshing" @click="refresh">
          <Icon name="refresh" :size="16" /> {{ refreshing ? '刷新中…' : '刷新' }}
        </button>
        <button type="button" class="button subtle" :disabled="!reportIsCurrent" @click="exportCsv">
          <Icon name="down" :size="16" /> 导出 CSV
        </button>
      </div>
    </div>

    <FilterPanel label="时间与筛选" :summary="filterRangeSummary" :count="filterChips.length">
    <div class="panel usage-filter-control">
    <div class="report-range-bar">
      <div class="report-presets" role="group" aria-label="快捷时间范围">
        <button
          v-for="item in USAGE_REPORT_PRESETS"
          :key="item.id"
          type="button"
          class="report-preset"
          :class="{ active: activePreset === item.id }"
          @click="selectPreset(item.id)"
        >{{ item.label }}</button>
      </div>
      <div class="report-custom-range">
        <FilterSelect label="账单时区" :model-value="String(timezoneOffsetMinutes)" :options="timezoneOptions" :clearable="false" searchable @update:model-value="changeTimezone" />
        <label class="report-range-field">
          <span>开始</span>
          <input v-model="rangeDraft.from" type="datetime-local" :step="rangeStep" :max="rangeDraft.to" @input="onRangeInput('from')" @change="load()" />
        </label>
        <span class="report-range-sep">—</span>
        <label class="report-range-field">
          <span>结束</span>
          <input v-model="rangeDraft.to" type="datetime-local" :step="rangeStep" :min="rangeDraft.from" :max="maxDatetimeLocal" @input="onRangeInput('to')" @change="load()" />
        </label>
      </div>
      <div class="report-range-hint">
        <span>最长 30 天</span>
        <span v-if="rangeError" class="report-range-error">{{ rangeError }}</span>
      </div>
    </div>

    <div class="report-filter-bar">
      <div class="report-filter-fields">
        <FilterSelect v-model="filters.clientKeyId" label="调用方密钥" searchable :disabled="loading || refreshing" :options="[{ value: '', label: '全部密钥' }, ...clientKeys.map(key => ({ value: key.id, label: key.name + ' · ' + key.keyPrefix }))]" @update:model-value="load()" />
        <FilterSelect v-model="filters.channelId" label="渠道" searchable :disabled="loading || refreshing" :options="[{ value: '', label: '全部渠道' }, ...channels.map(channel => ({ value: channel.id, label: channel.name }))]" @update:model-value="load()" />
        <FilterSelect v-model="filters.model" label="模型" searchable :disabled="loading || refreshing" :options="[{ value: '', label: '全部模型' }, ...modelOptions.map(model => ({ value: model, label: model }))]" @update:model-value="load()" />
        <FilterSelect v-model="filters.protocol" label="协议" :disabled="loading || refreshing" :options="protocolOptions" @update:model-value="load()" />
        <button v-if="hasFilters" type="button" class="button ghost report-reset" @click="resetFilters">清除筛选</button>
      </div>
    </div>
    </div>

    <template #chips>
      <button v-if="preset !== 'last7d'" type="button" class="filter-chip" aria-label="恢复默认时间：最近 7 天" @click="selectPreset('last7d')"><span>{{ filterRangeSummary }}</span><Icon name="close" :size="13" /></button>
      <button v-for="chip in filterChips" :key="chip.key" type="button" class="filter-chip" :aria-label="'移除筛选：' + chip.label" @click="removeFilter(chip.key)"><span>{{ chip.label }}</span><Icon name="close" :size="13" /></button>
    </template>
    </FilterPanel>

    <ErrorState v-if="error" :message="error" :busy="loading || refreshing" @retry="load" />
    <TablePlaceholder v-if="loading && !report" :loading="true" loading-text="正在汇总请求日志…" />
    <template v-else-if="report">
      <div class="stat-row four usage-kpis">
        <div class="stat-card">
          <span>请求</span><strong>{{ formatNumber(total.requests) }}</strong>
          <span class="usage-kpi-delta" :title="comparisonTitle">较上期 <b :class="'text-' + (comparison?.requestsTone || 'neutral')">{{ comparison?.requests || '—' }}</b></span>
          <small>{{ total.errors }} 错误 · 成功率 {{ successRate }}</small>
          <small :title="comparisonTitle">错误较上期 <b :class="'text-' + (comparison?.errorsTone || 'neutral')">{{ comparison?.errors || '—' }}</b></small>
        </div>
        <div class="stat-card">
          <span>总 token</span><strong>{{ formatTokensCompact(total.totalTokens) }}</strong>
          <span class="usage-kpi-delta" :title="comparisonTitle">较上期 <b>{{ comparison?.tokens || '—' }}</b></span>
          <small>输入 {{ formatTokensCompact(total.inputTokens) }} · 输出 {{ formatTokensCompact(total.outputTokens) }}</small>
        </div>
        <div class="stat-card accent">
          <span>费用</span>
          <strong v-if="total.costUsd != null" class="cost-amount report-cost usage-exact-cost" tabindex="0" :data-exact="total.costUsd + ' USD'" :aria-label="'费用 ' + total.costUsd + ' USD'">{{ formatUsageCost(total.costUsd) }}</strong>
          <strong v-else class="report-cost muted">—</strong>
          <span class="usage-kpi-delta" :title="comparisonTitle">较上期 <b :class="'text-' + (comparison?.costTone || 'neutral')">{{ comparison?.cost || '—' }}</b></span>
          <small>已知费用合计（USD）</small>
        </div>
        <div class="stat-card">
          <span>平均首 token</span><strong>{{ latency(total.avgFirstTokenMs) }}</strong>
          <span class="usage-kpi-delta" :title="comparisonTitle">较上期 <b :class="'text-' + (comparison?.latencyTone || 'neutral')">{{ comparison?.latency || '—' }}</b></span>
          <small>平均总耗时 {{ latency(total.avgTotalMs) }}</small>
        </div>
      </div>
      <CostCoverage v-if="reportIsCurrent" :key="reportScope" :total="total" @open-logs="openLogs()" />
      <div class="usage-support-metrics">
        <div class="usage-support-group"><span class="usage-support-label">缓存效率</span><strong title="缓存命中率 = 缓存读 token / 输入 token；输入 token 已包含缓存读写">命中率 {{ cacheHitText }}</strong><span>读 {{ formatTokensCompact(total.cachedTokens) }}</span><span>写 {{ formatTokensCompact(total.cachedWriteTokens) }}</span></div>
        <div class="usage-support-group"><span class="usage-support-label">推理用量</span><strong>{{ formatTokensCompact(total.reasoningTokens) }} token</strong><span>已含在输出用量中</span></div>
        <div class="usage-support-group"><span class="usage-support-label">路由运行</span><strong>{{ formatNumber(total.failovers) }} 次故障转移</strong><span>{{ failoverRate }} / 请求</span><span>{{ total.activeClientKeys }} 个活跃密钥</span></div>
      </div>

      <div ref="trendPanel" class="panel usage-trend-panel">
        <div class="report-panel-head">
          <div class="report-panel-title">
            <h3>用量趋势</h3>
            <span class="report-count">{{ trendRows.length }} 个时间点</span>
          </div>
          <div class="usage-trend-controls">
            <div class="usage-segmented" role="tablist" aria-label="趋势指标">
              <button v-for="metric in trendMetrics" :key="metric.id" type="button" :class="{ active: trendMetric === metric.id }" @click="trendMetric = metric.id">{{ metric.label }}</button>
            </div>
          </div>
        </div>
        <div v-if="!trendRows.length" class="usage-chart-empty">该时间范围没有请求。</div>
        <div v-else class="usage-chart-wrap" @focusout="chartFocusOut">
          <div class="usage-chart-readout" :class="{ 'is-idle': !chartRow }">
            <div class="usage-chart-values" aria-live="polite" aria-atomic="true">
              <strong>{{ chartRow ? formatTimeRange(chartRow.bucketStart) : chartHint }}</strong>
              <span v-for="series in activeTrendMetric.series" :key="series.id"><span class="usage-chart-series-label" :title="series.label">{{ series.label }}</span><b>{{ chartRow ? formatTrendValue(series.value(chartRow)) : '—' }}</b></span>
              <span v-if="trendMetric === 'requests'"><span class="usage-chart-series-label">错误率</span><b>{{ chartRow ? formatErrorRateValue(usageErrorRate(chartRow)) : '—' }}</b></span>
              <span v-if="trendMetric === 'tokens'"><span class="usage-chart-series-label" title="缓存命中率 = 缓存读 token / 输入 token">缓存命中率</span><b>{{ chartRow ? formatCacheHit(chartRow) : '—' }}</b></span>
            </div>
            <button type="button" class="button subtle usage-chart-filter" :disabled="!reportIsCurrent || !chartRow" @click="selectChartBucket">只看此时间段</button>
          </div>
          <div class="usage-chart-with-axis" :class="{ 'has-right-axis': trendMetric === 'requests' }">
          <div class="usage-chart-y-axis" aria-hidden="true"><span v-for="tick in chartScale.ticks" :key="tick" :style="{ top: `${(142 - tick / chartScale.max * 134) / 150 * 100}%` }">{{ trendMetric === 'cost' || trendMetric === 'rate' ? Number(tick.toPrecision(6)).toLocaleString('zh-CN', { maximumFractionDigits: 8 }) : formatTokensCompact(tick) }}</span></div>
          <div v-if="trendMetric === 'requests'" class="usage-chart-y-axis is-right" aria-hidden="true"><span v-for="tick in errorRateScale.ticks" :key="'rate-' + tick" :style="{ top: `${(142 - tick / errorRateScale.max * 134) / 150 * 100}%` }">{{ tick }}%</span></div>
          <div class="usage-chart-canvas">
            <svg class="usage-chart" viewBox="0 0 640 150" preserveAspectRatio="none" role="slider" tabindex="0" aria-orientation="horizontal" :aria-valuemin="1" :aria-valuemax="trendRows.length" :aria-valuenow="chartSliderIndex + 1" :aria-valuetext="chartValueText" @focus="chartIndex = chartSliderIndex" :aria-label="chartLabel" @pointermove="inspectChart" @pointerdown="inspectChart" @click="clickChart" @keydown="chartKey">
              <defs><linearGradient id="usage-fill" x1="0" x2="0" y1="0" y2="1"><stop offset="0%" stop-color="var(--brand)" stop-opacity="0.22"/><stop offset="100%" stop-color="var(--brand)" stop-opacity="0.01"/></linearGradient></defs>
              <line v-for="tick in chartScale.ticks" :key="tick" x1="8" :y1="142 - tick / chartScale.max * 134" x2="632" :y2="142 - tick / chartScale.max * 134" class="usage-chart-grid" />
              <polygon v-for="area in trendAreas" :key="area" :points="area" class="usage-chart-area" />
              <template v-for="series in trendSeriesPoints" :key="series.id"><polyline v-for="(points, index) in series.segments" :key="index" :points="points" :class="['usage-chart-line', series.className]" /></template>
              <polyline v-for="(points, index) in errorRateSegments" :key="'rate-' + index" :points="points" class="usage-chart-line rate" />
              <line v-if="chartSeriesPoints.length" :x1="chartSeriesPoints[0].x" :x2="chartSeriesPoints[0].x" y1="8" y2="142" class="usage-chart-crosshair" />
            </svg>
            <div class="usage-chart-markers" aria-hidden="true">
              <template v-for="series in trendSeriesPoints" :key="'m-' + series.id"><template v-for="(points, index) in series.segments" :key="index"><span v-if="!points.includes(' ')" :class="['usage-chart-point', 'is-isolated', series.className]" :style="isolatedPointStyle(points)"></span></template></template>
              <template v-for="(points, index) in errorRateSegments" :key="'mr-' + index"><span v-if="!points.includes(' ')" class="usage-chart-point is-isolated rate" :style="isolatedPointStyle(points)"></span></template>
              <template v-if="chartSeriesPoints.length"><span v-for="point in chartSeriesPoints" :key="point.id" :class="['usage-chart-point', point.className]" :style="pointStyle(point.x, point.y)"></span><span v-if="chartErrorRatePoint" class="usage-chart-point rate is-ring" :style="pointStyle(chartErrorRatePoint.x, chartErrorRatePoint.y)"></span></template>
            </div>
          </div>
          </div>
          <div ref="axisRef" class="usage-chart-axis">
            <span v-for="(row, index) in trendRows" :key="row.bucketStart" :class="{ 'is-hidden': isAxisTickHidden(index), 'is-first': index === 0 && trendRows.length > 1, 'is-last': index === trendRows.length - 1 && trendRows.length > 1 }" :style="axisTickStyle(index)">{{ formatBucket(row.bucketStart) }}</span>
          </div>
          <div class="usage-chart-legend">
            <span v-for="series in trendSeriesPoints" :key="series.id"><i :class="['dot', series.className]"></i>{{ series.label }} 最高 {{ formatTrendValue(series.max) }}</span>
            <span v-if="trendMetric === 'requests'"><i class="dot rate"></i>错误率 最高 {{ errorRateHasSamples ? formatErrorRateValue(errorRateMax) : '—' }}（整体 {{ overallErrorRateText }} · 无请求不连线）</span>
            <span v-if="trendMetric === 'tokens'" class="usage-chart-note" title="输入 token 包含缓存读与缓存写；缓存命中率只统计缓存读">缓存读 / 写是输入 token 的子集 · 整体缓存命中率 {{ cacheHitText }}</span>
            <span v-if="trendMetric === 'cost'">仅统计 USD 费用</span>
            <span v-if="trendMetric === 'rate'">按完整计费的时段计算，缺价或缺少用量时断开</span>
          </div>
        </div>
      </div>

      <div class="panel report-panel usage-dimension-panel">
        <div class="report-panel-head usage-dimension-head">
          <div class="report-panel-title">
            <h3>{{ activeDimension.title }}</h3>
            <span class="report-count">{{ dimensionRows.length }} 项</span>
          </div>
          <div class="usage-segmented usage-dimension-tabs" role="tablist" aria-label="报表分组维度">
            <button v-for="item in dimensions" :key="item.id" type="button" :class="{ active: dimension === item.id }" @click="dimension = item.id">{{ item.label }}</button>
          </div>
        </div>
        <div v-if="showRates && dimensionRows.length" class="small muted usage-rate-note">
          <template v-if="channelComparison">
            {{ filters.model }} 有 {{ channelComparison.count }} 个可比渠道。按最低混合单价（{{ displayName(channelComparison.lowest.row) }}，每百万 Token {{ formatUsageCost(channelComparison.lowest.rate) }}）折算，可比用量的费用差额约 {{ formatUsageCost(channelComparison.difference) }}。
          </template>
          <template v-else-if="dimension === 'channel'">{{ filters.model ? '可比渠道不足两个。' : '筛选单个模型后可比较渠道费用。' }}</template>
          历史混合单价受输入、输出和缓存占比影响，请结合成功率与首 Token 耗时判断。费用或用量不完整时不计算单价。
        </div>
        <TablePlaceholder v-if="!dimensionRows.length" :empty="true" compact title="该维度没有数据" desc="调整筛选条件或时间范围后再试。" />
        <div v-else-if="dimension === 'error'" v-scroll-hint class="table-scroll">
          <table class="data-table compact-table usage-dimension-table usage-errors-table">
            <thead><tr><th>错误码</th><th>失败请求</th><th>占全部请求</th><th>Token</th><th>费用</th></tr></thead>
            <tbody>
              <tr v-for="row in dimensionRows" :key="row.id">
                <td>
                  <button class="report-log-link" type="button" :disabled="!reportIsCurrent" :aria-label="'查看 ' + row.id + ' 请求日志'" @click="openLogs(row.id)">
                    <code class="usage-error-code">{{ row.id }}</code><Icon name="arrow" :size="14" />
                  </button>
                </td>
                <td data-label="失败请求"><strong>{{ formatNumber(row.requests) }}</strong></td>
                <td data-label="占全部请求">{{ total.requests ? `${((row.requests / total.requests) * 100).toFixed(1)}%` : '0%' }}</td>
                <td data-label="Token">{{ formatTokensCompact(row.totalTokens) }}</td>
                <td data-label="费用"><span class="usage-exact-cost" tabindex="0" :data-exact="row.costUsd != null ? row.costUsd + ' USD' : '无计费数据'" :aria-label="row.costUsd != null ? row.costUsd + ' USD' : '无计费数据'">{{ costText(row) }}</span></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else v-scroll-hint class="table-scroll">
          <table class="data-table compact-table usage-dimension-table">
            <thead>
              <tr><th>{{ activeDimension.label }}</th><th>请求</th><th>成功率</th><th>Token</th><th>延迟</th><th>费用</th></tr>
            </thead>
            <tbody>
              <tr v-for="row in dimensionRows" :key="row.id">
                <td class="usage-dimension-name">
                  <div class="usage-dimension-title">
                    <strong :title="row.name || row.id">{{ displayName(row) }}</strong>
                    <CopyButton v-if="['clientKey', 'channel', 'channelKey'].includes(dimension) && (!row.name || row.name === row.id)" :text="row.id" :title="'复制' + activeDimension.label + ' ID'" />
                  </div>
                  <div v-if="row.name && row.id !== row.name" class="usage-dimension-id"><code :title="row.id">{{ dimensionId(row) }}</code><CopyButton v-if="['clientKey', 'channel', 'channelKey'].includes(dimension)" :text="row.id" :title="'复制' + activeDimension.label + ' ID'" /></div>
                  <button v-if="activeDimension.filter && !row.id.startsWith('__')" type="button" class="report-log-link small"
                    :disabled="!reportIsCurrent" :aria-label="'查看 ' + displayName(row) + ' 费用趋势'" @click="showCostTrend(row)">
                    费用趋势 <Icon name="chart" :size="14" />
                  </button>
                </td>
                <td data-label="请求"><strong>{{ formatNumber(row.requests) }}</strong><small class="muted">{{ row.errors ? `含 ${formatNumber(row.errors)} 错误` : '无错误' }}</small></td>
                <td data-label="成功率"><span class="badge" :class="errorRateTone(row)">{{ errorRate(row) }}</span></td>
                <td data-label="Token">{{ formatTokensCompact(row.totalTokens) }}<small class="muted"> 入 {{ formatTokensCompact(row.inputTokens) }} / 出 {{ formatTokensCompact(row.outputTokens) }}<template v-if="row.inputTokens > 0 && row.cachedTokens > 0"> · 缓存 {{ formatCacheHit(row) }}</template></small></td>
                <td data-label="延迟">{{ latency(row.avgTotalMs) }}<small class="muted"> 首 token {{ latency(row.avgFirstTokenMs) }}</small></td>
                <td data-label="费用" class="small"><span class="usage-exact-cost" tabindex="0" :data-exact="row.costUsd != null ? row.costUsd + ' USD' : '无计费数据'" :aria-label="row.costUsd != null ? row.costUsd + ' USD' : '无计费数据'">{{ costText(row) }}</span>
                  <small v-if="row.costUsd != null && total.costUsd != null" class="muted">占已知费用 {{ knownCostShare(row.costUsd, total.costUsd) }}</small>
                  <small v-if="showRates" class="muted usage-unit-price">每百万 Token {{ formatUsageCost(costPerMillion(row)) }}</small>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <div class="usage-insight-grid">
        <div class="panel usage-insight-card">
          <div class="report-panel-head"><div class="report-panel-title"><h3>错误分布</h3><span class="report-count">{{ report.byErrorCode.length }} 种</span></div></div>
          <div v-if="!report.byErrorCode.length" class="usage-chart-empty">该时间范围没有失败请求。</div>
          <div v-else class="usage-error-list">
            <button v-for="row in errorDistribution" :key="row.aggregate ? 'aggregate' : 'code-' + row.id"
              class="usage-error-row" type="button" :disabled="!reportIsCurrent"
              :aria-label="row.aggregate ? '展开其他错误码' : '查看 ' + row.id + ' 请求日志'"
              @click="row.aggregate ? showAllErrors = true : openLogs(row.id)">
              <span class="usage-error-summary">
                <code :title="row.id">{{ row.id }}</code>
                <span>{{ formatNumber(row.requests) }} 次（{{ row.percent.toFixed(1) }}%）</span>
                <Icon :name="row.aggregate ? 'chevron' : 'arrow'" :size="14" />
              </span>
              <span class="usage-error-track"><span :style="{ width: row.percent + '%' }"></span></span>
            </button>
            <button v-if="showAllErrors" class="button ghost mini" type="button" @click="showAllErrors = false">收起错误码</button>
          </div>
        </div>
        <div class="panel usage-insight-card usage-latency-panel">
          <div class="report-panel-head"><div class="report-panel-title"><h3>成功请求耗时分位</h3><span class="report-count">总耗时</span></div></div>
          <div class="usage-percentiles"><div><span>P50</span><strong>{{ latency(total.p50TotalMs) }}</strong><small>中位耗时</small></div><div><span>P90</span><strong>{{ latency(total.p90TotalMs) }}</strong><small>90% 请求不超过</small></div><div><span>P99</span><strong>{{ latency(total.p99TotalMs) }}</strong><small>99% 请求不超过</small></div></div>
          <p class="usage-latency-note" v-if="total.successfulLatencySamples != null">基于 {{ formatNumber(total.successfulLatencySamples) }} 个最终成功请求（含重试成功）；排除失败、取消、中断及负耗时。{{ total.successfulLatencySamples === 0 ? '暂无有效样本。' : '按连续分位数插值计算。' }}</p>
          <p class="usage-latency-note" v-else>当前接口未提供耗时分位数据，请更新后端；不会使用平均值估算。</p>
        </div>
      </div>

    </template>
  </section>
</template>

<style scoped>
@media (min-width: 641px) {
  .report-range-field input[step="0.001"] { width: 246px; max-width: 100%; }
}
</style>
