<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import type { RoutingLiveCandidate, RoutingLiveRoute, RoutingLiveSnapshot, RoutingLiveTrace } from '../types/api'
import { useAdminEvents } from '../composables/useAdminEvents'
import { useAutoRefresh } from '../composables/useAutoRefresh'
import {
  formatLiveBytes,
  formatLiveDuration,
  formatLiveRelative,
  formatLiveSpeed,
  formatLiveTokens,
  liveAttemptTone,
  liveCandidateKey,
  liveCandidateState,
  liveCandidateStatus,
  liveSourceKey,
  liveTraceActive,
  liveTraceDiagnosis,
  liveTraceElapsed,
  liveTraceOutcome,
  liveTraceSpeed,
  liveTraceStatusLabel,
  liveTraceTone,
  maskLiveName,
} from '../utils/liveRouting'
import { cancellationLabel } from '../utils/errorMessage'
import { attemptFailoverLabel, skipReasonLabel } from '../utils/requestLogDisplay'
import ErrorState from './ErrorState.vue'
import Icon from './Icon.vue'
import RoutingScore from './RoutingScore.vue'

interface SourceNode {
  key: string
  rawName: string
  name: string
  avatar: string
  tone: FlowTone
  active: number
  total: number
  lastAt: number
}

type FlowTone = 'brand' | 'reasoning' | 'success' | 'warning'

interface WirePath {
  key: string
  d: string
  kind: 'active' | 'selected' | 'failed'
  tone?: FlowTone
  selected?: boolean
  animated?: boolean
}

interface FlowPath {
  key: string
  d: string
  returnD: string
  tone: FlowTone
  streaming: boolean
  selected?: boolean
  count: number
}

interface HeldDot {
  key: string
  x: number
  y: number
  tone: FlowTone
}

const MASK_KEY = 'prism.liveRouting.mask'
const FLOW_TONES: FlowTone[] = ['brand', 'reasoning', 'success', 'warning']
const DEFAULT_VISIBLE_ROUTES = 4
const DEFAULT_VISIBLE_CANDIDATES = 4
const MAX_WIRE_GROUPS = 48
const MAX_ANIMATED_FLOWS = 16
const MIN_REFRESH_INTERVAL_MS = 120
const SNAPSHOT_REQUEST_TIMEOUT_MS = 10_000
const TRACE_PAGE_SIZE = 20

const snapshot = ref<RoutingLiveSnapshot | null>(null)
const loading = ref(true)
const refreshing = ref(false)
const error = ref('')
const now = ref(Date.now())
const realtimeEnabled = ref(true)
const maskNames = ref(readMaskPreference())
const emit = defineEmits<{ 'request-logs': [requestId: string] }>()
const selectedTraceKey = ref('')
const onlyIssues = ref(false)
const modelFilter = ref('')
const traceListLimit = ref(TRACE_PAGE_SIZE)
const expandedRoutes = ref(false)
const expandedCandidateRoutes = ref<Set<string>>(new Set())
const stageEl = ref<HTMLElement | null>(null)
const canvasEl = ref<HTMLElement | null>(null)
const wirePaths = ref<WirePath[]>([])
const flowPaths = ref<FlowPath[]>([])
const streamingFlows = computed(() => flowPaths.value.filter(flow => flow.streaming))
const heldDots = ref<HeldDot[]>([])
const hitCandidates = ref<Set<string>>(new Set())
const hubTick = ref(false)
const reduceMotion = ref(false)
const compactLayout = ref(false)
const pageHidden = ref(typeof document !== 'undefined' && document.hidden)
const resizing = ref(false)
const flowEpoch = ref(0)

let disposed = false
let requestSeq = 0
let inFlight = false
let pendingLoad = false
let loadTimer: ReturnType<typeof setTimeout> | undefined
let clockTimer: ReturnType<typeof setInterval> | undefined
let snapshotReceivedAt = 0
let wireFrame: number | undefined
let resizeObserver: ResizeObserver | undefined
let abortController: AbortController | null = null
let hubTimer: ReturnType<typeof setTimeout> | undefined
let hubFrame: number | undefined
let lastWireSignature = ''
let lastFlowGeometrySignature = ''
let lastLoadStartedAt = 0
let resizeSettleTimer: ReturnType<typeof setTimeout> | undefined
let resizeGeometryChanged = false
const hitTimers = new Map<string, ReturnType<typeof setTimeout>>()
const hitFrames = new Map<string, number>()
let motionQuery: MediaQueryList | undefined
let motionListener: ((event: MediaQueryListEvent) => void) | undefined
let narrowQuery: MediaQueryList | undefined
let narrowListener: ((event: MediaQueryListEvent) => void) | undefined

function readMaskPreference(): boolean {
  try {
    return localStorage.getItem(MASK_KEY) === '1'
  } catch {
    return false
  }
}

function toggleMask(): void {
  maskNames.value = !maskNames.value
  try {
    localStorage.setItem(MASK_KEY, maskNames.value ? '1' : '0')
  } catch {}
  scheduleWires()
}

function sourceTone(key: string): FlowTone {
  let hash = 0
  for (let index = 0; index < key.length; index += 1) {
    hash = (hash * 31 + key.charCodeAt(index)) | 0
  }
  return FLOW_TONES[Math.abs(hash) % FLOW_TONES.length]
}

const { connected: realtimeConnected } = useAdminEvents(realtimeEnabled, (event) => {
  if (event.type === 'ready') {
    if (!document.hidden) void loadSnapshot(error.value !== '', true)
    return
  }
  if (event.type === 'routing' || event.type === 'occupancy' || event.type === 'request-logs' || event.type === 'providers') {
    scheduleLoad(event.type === 'occupancy' ? 150 : 80)
  }
})

const fallbackRefreshMs = computed(() => realtimeConnected.value && !error.value ? 10_000 : 2_000)
useAutoRefresh(fallbackRefreshMs, () => { void loadSnapshot() }, () => document.hidden || inFlight)

const traces = computed(() => snapshot.value?.traces ?? [])
const routes = computed(() => snapshot.value?.routes ?? [])
const modelOptions = computed(() => Array.from(new Set([
  ...routes.value.map(route => route.modelId),
  ...traces.value.map(trace => trace.modelId),
])).sort())
const activeTraces = computed(() => traces.value
  .filter(trace => liveTraceActive(trace))
  .sort((left, right) => right.startedAt - left.startedAt))

const matchingTraces = computed(() => {
  return traces.value.filter(trace => {
    if (modelFilter.value && trace.modelId !== modelFilter.value) return false
    if (!onlyIssues.value) return true
    const outcome = liveTraceOutcome(trace)
    return outcome === 'failed' || outcome === 'cancelled' || outcome === 'recovered'
  })
})
const visibleTraces = computed(() => matchingTraces.value.slice(0, traceListLimit.value))
const hiddenTraceCount = computed(() => Math.max(0, matchingTraces.value.length - visibleTraces.value.length))
const hasTraceFilter = computed(() => onlyIssues.value || Boolean(modelFilter.value))

function showMoreTraces(): void {
  traceListLimit.value += TRACE_PAGE_SIZE
}

function collapseTraces(): void {
  traceListLimit.value = TRACE_PAGE_SIZE
}

const routeCards = computed<RoutingLiveRoute[]>(() => {
  return routes.value.flatMap(route => {
    const hasActiveRequest = route.activeRequests > 0 || route.candidates.some(candidate => candidate.activeRequests > 0)
    if (!hasActiveRequest) return []
    const candidates = [...route.candidates].sort((left, right) => left.order - right.order)
    return [{
      ...route,
      candidates,
      activeRequests: Math.max(route.activeRequests, candidates.reduce((total, candidate) => total + (candidate.activeRequests || 0), 0)),
    }]
  }).sort((left, right) => compareModelIds(left.modelId, right.modelId))
})

const activeCandidateTones = computed(() => {
  const map = new Map<string, FlowTone>()
  for (const trace of activeTraces.value) {
    const tone = sourceTone(liveSourceKey(trace))
    for (const attempt of trace.attempts) {
      const key = modelCandidateKey(trace.modelId, attempt)
      if (attempt.state === 'active' && !map.has(key)) map.set(key, tone)
    }
  }
  return map
})

const activeRouteTones = computed(() => {
  const map = new Map<string, FlowTone>()
  for (const trace of activeTraces.value) {
    if (!map.has(trace.modelId)) map.set(trace.modelId, sourceTone(liveSourceKey(trace)))
  }
  return map
})

function modelCandidateKey(modelId: string, candidate: Pick<RoutingLiveCandidate, 'channelId' | 'credentialId' | 'upstreamModel'>): string {
  return `${modelId}|${liveCandidateKey(candidate)}`
}

function candidateTone(route: RoutingLiveRoute, candidate: RoutingLiveCandidate): FlowTone | '' {
  return activeCandidateTones.value.get(modelCandidateKey(route.modelId, candidate)) ?? ''
}

function routeTone(route: RoutingLiveRoute): FlowTone | '' {
  return activeRouteTones.value.get(route.modelId) ?? ''
}

function traceToneClass(trace: RoutingLiveTrace): string {
  return `tone-${sourceTone(liveSourceKey(trace))}`
}

const sourceNodes = computed<SourceNode[]>(() => {
  const map = new Map<string, SourceNode>()
  for (const trace of traces.value) {
    const key = liveSourceKey(trace)
    const fallback = trace.clientKeyId ? '调用方密钥' : '直连调用方'
    const rawName = trace.clientKeyName?.trim() || fallback
    const current = map.get(key) ?? {
      key,
      rawName,
      name: trace.clientKeyName?.trim() ? maskLiveName(trace.clientKeyName, maskNames.value) : fallback,
      avatar: maskNames.value ? '••' : rawName.slice(0, 1).toUpperCase(),
      tone: sourceTone(key),
      active: 0,
      total: 0,
      lastAt: 0,
    }
    current.total += 1
    if (liveTraceActive(trace)) current.active += 1
    current.lastAt = Math.max(current.lastAt, trace.startedAt)
    map.set(key, current)
  }
  const sorted = [...map.values()]
    .sort((left, right) => right.active - left.active || right.lastAt - left.lastAt || right.total - left.total)
  const visible = sorted.slice(0, 6)
  const selected = traces.value.find(trace => traceIdentity(trace) === selectedTraceKey.value)
  if (selected) {
    const selectedKey = liveSourceKey(selected)
    if (!visible.some(node => node.key === selectedKey)) {
      const selectedNode = map.get(selectedKey)
      if (selectedNode) visible[visible.length - 1] = selectedNode
    }
  }
  return visible
})

const stats = computed(() => {
  const cutoff = now.value - 60_000
  const recent = traces.value.filter(trace => trace.startedAt >= cutoff)
  return {
    active: activeTraces.value.length,
    recent: recent.length,
    failovers: recent.reduce((total, trace) => total + trace.attempts.filter(attempt => attempt.failoverFromIndex != null || attempt.failoverReason).length, 0),
    failures: recent.filter(trace => liveTraceOutcome(trace) === 'failed').length,
  }
})

const selectedTrace = computed(() => traces.value.find(trace => traceIdentity(trace) === selectedTraceKey.value) ?? null)

function compareModelIds(left: string, right: string): number {
  return left < right ? -1 : left > right ? 1 : 0
}

const visibleRouteCards = computed<RoutingLiveRoute[]>(() => {
  const list = routeCards.value
  if (expandedRoutes.value || list.length <= DEFAULT_VISIBLE_ROUTES) return list
  const selectedModel = selectedTrace.value?.modelId
  const base = list.slice(0, DEFAULT_VISIBLE_ROUTES)
  if (!selectedModel || base.some(route => route.modelId === selectedModel)) return base
  const selected = list.find(route => route.modelId === selectedModel)
  if (!selected) return base
  const chosen = new Set([...base.slice(0, DEFAULT_VISIBLE_ROUTES - 1), selected])
  return list.filter(route => chosen.has(route))
})

const hiddenRouteCount = computed(() => Math.max(0, routeCards.value.length - visibleRouteCards.value.length))

function visibleCandidates(route: RoutingLiveRoute): RoutingLiveCandidate[] {
  const list = route.candidates
  if (expandedCandidateRoutes.value.has(route.modelId) || list.length <= DEFAULT_VISIBLE_CANDIDATES) return list
  const chosen = new Set<string>()
  const keep = (candidate: RoutingLiveCandidate) => chosen.add(liveCandidateKey(candidate))
  for (const candidate of list) {
    if (candidate.activeRequests > 0 || candidateTone(route, candidate)) keep(candidate)
  }
  const selected = selectedTrace.value
  if (selected?.modelId === route.modelId) {
    const selectedKeys = new Set([
      ...selected.attempts.map(attempt => liveCandidateKey(attempt)),
      ...selected.skipped.map(skip => liveCandidateKey(skip)),
    ])
    for (const candidate of list) {
      if (selectedKeys.has(liveCandidateKey(candidate))) keep(candidate)
    }
  }
  for (const candidate of list) {
    if (chosen.size >= DEFAULT_VISIBLE_CANDIDATES) break
    const status = candidateStatus(candidate)
    if (status.tone === 'warning' || status.tone === 'danger') keep(candidate)
  }
  for (const candidate of list) {
    if (chosen.size >= DEFAULT_VISIBLE_CANDIDATES) break
    keep(candidate)
  }
  return list.filter(candidate => chosen.has(liveCandidateKey(candidate)))
}

const visibleCandidateSignature = computed(() => routeCards.value
  .map(route => `${route.modelId}:${visibleCandidates(route).map(candidate => liveCandidateKey(candidate)).join(',')}`)
  .join('|'))

function candidateRemaining(route: RoutingLiveRoute): number {
  return Math.max(0, route.candidates.length - visibleCandidates(route).length)
}

function toggleAllRoutes(): void {
  expandedRoutes.value = !expandedRoutes.value
  scheduleWires()
}

function toggleCandidates(modelId: string): void {
  const next = new Set(expandedCandidateRoutes.value)
  if (next.has(modelId)) next.delete(modelId)
  else next.add(modelId)
  expandedCandidateRoutes.value = next
  scheduleWires()
}

const stageCaption = computed(() => {
  if (loading.value && !snapshot.value) return '正在读取实时路由…'
  const active = activeTraces.value
  if (active.length) {
    const trace = active[0]
    const currentAttempt = [...trace.attempts].reverse().find(attempt => attempt.state === 'active') ?? trace.attempts[trace.attempts.length - 1]
    if (currentAttempt) {
      return `${traceSourceLabel(trace)} 正在请求 ${trace.modelId} · ${currentAttempt.channelName} / ${maskCredential(currentAttempt.credentialName)}`
    }
    return `${traceSourceLabel(trace)} 正在请求 ${trace.modelId} · 网关选择候选凭据中`
  }
  const latest = traces.value[0]
  if (!latest) return '等待调用方请求；收到请求后会实时显示网关的选择与尝试。'
  return `最近一次请求：${latest.modelId} · ${traceStatusLabel(latest)} · ${formatLiveRelative(latest.startedAt, now.value)}`
})

function candidateStatus(candidate: RoutingLiveCandidate) {
  return liveCandidateStatus(candidate, now.value)
}

function traceStatusLabel(trace: RoutingLiveTrace): string {
  return liveTraceStatusLabel(trace)
}

function traceTone(trace: RoutingLiveTrace) {
  return liveTraceTone(trace)
}

function traceElapsed(trace: RoutingLiveTrace): number {
  return liveTraceElapsed(trace, now.value)
}

function traceSpeed(trace: RoutingLiveTrace): number | null {
  return liveTraceSpeed(trace, now.value)
}

function traceSourceLabel(trace: RoutingLiveTrace): string {
  const fallback = trace.clientKeyId ? '调用方密钥' : '直连调用方'
  return trace.clientKeyName?.trim() ? maskLiveName(trace.clientKeyName, maskNames.value) : fallback
}

function maskCredential(value: string | null | undefined): string {
  return maskLiveName(value, maskNames.value)
}

function attemptStateLabel(attempt: RoutingLiveTrace['attempts'][number], attemptIndex: number, trace: RoutingLiveTrace): string {
  if (attempt.state === 'active') return '回答中'
  const cancellation = cancellationLabel(attempt.errorCode, attempt.statusCode, attempt.state)
  if (cancellation) return cancellation
  if (attempt.state === 'success') return '成功'
  const hasFollowing = trace.attempts.slice(attemptIndex + 1).length > 0
  if (attempt.statusCode == null) return `${attempt.errorCode ?? '未收到上游响应'}${hasFollowing ? '，已切换' : '，终止'}`
  return hasFollowing ? '失败，已切换' : '失败，终止'
}

function attemptFailoverText(attempt: RoutingLiveTrace['attempts'][number]): string {
  return attemptFailoverLabel(attempt)
}

function traceIdentity(trace: Pick<RoutingLiveTrace, 'traceKey' | 'requestId'>): string {
  return trace.traceKey || trace.requestId
}

function toggleTrace(traceKey: string): void {
  selectedTraceKey.value = selectedTraceKey.value === traceKey ? '' : traceKey
  scheduleWires()
}

function monotonicNow(): number {
  return typeof performance !== 'undefined' && typeof performance.now === 'function'
    ? performance.now()
    : Date.now()
}

function updateClock(): void {
  now.value = snapshot.value
    ? snapshot.value.sampledAt + Math.max(0, monotonicNow() - snapshotReceivedAt)
    : Date.now()
}

function startClock(): void {
  if (clockTimer || disposed || document.hidden) return
  clockTimer = setInterval(updateClock, 1000)
}

function stopClock(): void {
  if (!clockTimer) return
  clearInterval(clockTimer)
  clockTimer = undefined
}

function scheduleLoad(delayMs = 120): void {
  if (disposed || document.hidden) return
  pendingLoad = true
  if (loadTimer) return
  loadTimer = setTimeout(() => {
    loadTimer = undefined
    if (disposed || inFlight) return
    pendingLoad = false
    void loadSnapshot()
  }, delayMs)
}

function pulseHub(): void {
  if (hubTimer) {
    clearTimeout(hubTimer)
    hubTimer = undefined
  }
  if (hubFrame != null && typeof cancelAnimationFrame !== 'undefined') cancelAnimationFrame(hubFrame)
  hubTick.value = false
  hubFrame = requestAnimationFrame(() => {
    hubFrame = undefined
    if (disposed) return
    hubTick.value = true
    hubTimer = setTimeout(() => {
      hubTick.value = false
      hubTimer = undefined
    }, 420)
  })
}

function triggerCandidateHit(key: string): void {
  const existing = hitTimers.get(key)
  if (existing) {
    clearTimeout(existing)
    hitTimers.delete(key)
  }
  const existingFrame = hitFrames.get(key)
  if (existingFrame != null && typeof cancelAnimationFrame !== 'undefined') cancelAnimationFrame(existingFrame)
  const cleared = new Set(hitCandidates.value)
  cleared.delete(key)
  hitCandidates.value = cleared
  const frame = requestAnimationFrame(() => {
    hitFrames.delete(key)
    if (disposed) return
    const next = new Set(hitCandidates.value)
    next.add(key)
    hitCandidates.value = next
    hitTimers.set(key, setTimeout(() => {
      const after = new Set(hitCandidates.value)
      after.delete(key)
      hitCandidates.value = after
      hitTimers.delete(key)
    }, 900))
  })
  hitFrames.set(key, frame)
}

function clearCandidateHit(key: string): void {
  const timer = hitTimers.get(key)
  if (timer) {
    clearTimeout(timer)
    hitTimers.delete(key)
  }
  const frame = hitFrames.get(key)
  if (frame != null) {
    if (typeof cancelAnimationFrame !== 'undefined') cancelAnimationFrame(frame)
    hitFrames.delete(key)
  }
  if (!hitCandidates.value.has(key)) return
  const next = new Set(hitCandidates.value)
  next.delete(key)
  hitCandidates.value = next
}

function handleVisibilityChange(): void {
  if (disposed) return
  pageHidden.value = document.hidden
  if (document.hidden) {
    stopClock()
    if (resizeSettleTimer) {
      clearTimeout(resizeSettleTimer)
      resizeSettleTimer = undefined
    }
    resizing.value = false
    resizeGeometryChanged = false
    if (wireFrame != null && typeof cancelAnimationFrame !== 'undefined') {
      cancelAnimationFrame(wireFrame)
      wireFrame = undefined
    }
    if (loadTimer) {
      clearTimeout(loadTimer)
      loadTimer = undefined
      pendingLoad = false
    }
    return
  }
  updateClock()
  startClock()
  flowEpoch.value += 1
  void loadSnapshot(false, true)
  void nextTick().then(() => { if (!disposed) scheduleWires() })
}

function handleViewportChange(): void {
  if (disposed || document.hidden) return
  if (!resizing.value) resizeGeometryChanged = false
  resizing.value = true
  if (resizeSettleTimer) clearTimeout(resizeSettleTimer)
  scheduleWires()
  resizeSettleTimer = setTimeout(() => {
    resizeSettleTimer = undefined
    const changed = resizeGeometryChanged
    resizeGeometryChanged = false
    resizing.value = false
    if (changed) flowEpoch.value += 1
    if (!disposed && !document.hidden) scheduleWires()
  }, 120)
}

function markSnapshotTransitions(previous: RoutingLiveSnapshot | null, next: RoutingLiveSnapshot): void {
  const previousActive = new Set((previous?.traces ?? []).filter(liveTraceActive).map(traceIdentity))
  if (next.traces.some(trace => liveTraceActive(trace) && !previousActive.has(traceIdentity(trace)))) pulseHub()
  if (!previous) return
  const previousStates = new Map<string, string>()
  for (const route of previous.routes) {
    for (const candidate of route.candidates) previousStates.set(modelCandidateKey(route.modelId, candidate), liveCandidateState(candidate))
  }
  const nextStates = new Map<string, string>()
  for (const route of next.routes) {
    for (const candidate of route.candidates) {
      const key = modelCandidateKey(route.modelId, candidate)
      const nextState = liveCandidateState(candidate)
      nextStates.set(key, nextState)
      const previousState = previousStates.get(key)
      if (nextState === 'failed' && previousState !== undefined && previousState !== 'failed') {
        triggerCandidateHit(key)
      } else if (nextState !== 'failed' && previousState === 'failed') {
        clearCandidateHit(key)
      }
    }
  }
  for (const key of [...hitCandidates.value]) {
    if (!nextStates.has(key)) clearCandidateHit(key)
  }
  const validExpanded = new Set(
    next.routes.filter(route => route.candidates.length > DEFAULT_VISIBLE_CANDIDATES).map(route => route.modelId),
  )
  if ([...expandedCandidateRoutes.value].some(modelId => !validExpanded.has(modelId))) {
    expandedCandidateRoutes.value = new Set([...expandedCandidateRoutes.value].filter(modelId => validExpanded.has(modelId)))
  }
}

async function loadSnapshot(force = false, supersede = false): Promise<void> {
  if (disposed) return
  if (inFlight) {
    const inFlightAge = Date.now() - lastLoadStartedAt
    if (!supersede || (!force && inFlightAge < MIN_REFRESH_INTERVAL_MS)) {
      pendingLoad = true
      return
    }
    abortController?.abort()
    if (loadTimer) {
      clearTimeout(loadTimer)
      loadTimer = undefined
    }
    pendingLoad = false
  } else {
    const startedAt = Date.now()
    const elapsed = startedAt - lastLoadStartedAt
    if (!force && lastLoadStartedAt > 0 && elapsed < MIN_REFRESH_INTERVAL_MS) {
      pendingLoad = true
      scheduleLoad(MIN_REFRESH_INTERVAL_MS - elapsed)
      return
    }
  }
  if (loadTimer) {
    clearTimeout(loadTimer)
    loadTimer = undefined
  }
  pendingLoad = false
  inFlight = true
  const startedAt = Date.now()
  lastLoadStartedAt = startedAt
  if (!snapshot.value) loading.value = true
  refreshing.value = true
  const seq = ++requestSeq
  abortController?.abort()
  const controller = new AbortController()
  abortController = controller
  let onAbort: (() => void) | undefined
  const cancelled = new Promise<never>((_, reject) => {
    onAbort = () => reject(controller.signal.reason)
    controller.signal.addEventListener('abort', onAbort, { once: true })
  })
  let timedOut = false
  const timeout = setTimeout(() => {
    timedOut = true
    controller.abort()
  }, SNAPSHOT_REQUEST_TIMEOUT_MS)
  try {
    const result = await Promise.race([api.getRoutingLive({ signal: controller.signal }), cancelled])
    if (disposed || seq !== requestSeq) return
    const current = snapshot.value
    if (current && current.instanceId === result.instanceId && result.sampledAt < current.sampledAt) {
      error.value = ''
      return
    }
    const previous = snapshot.value
    if (!previous || previous.instanceId !== result.instanceId || result.sampledAt > previous.sampledAt) {
      snapshotReceivedAt = monotonicNow()
    }
    snapshot.value = result
    updateClock()
    markSnapshotTransitions(previous, result)
    error.value = ''
  } catch (cause) {
    if (disposed || seq !== requestSeq) return
    if (document.hidden) return
    if (timedOut) {
      error.value = snapshot.value ? '实时路由刷新超时，正在显示上次结果。' : '实时路由读取超时，请重试。'
      return
    }
    const message = cause instanceof Error ? cause.message : String(cause)
    error.value = snapshot.value ? '实时刷新失败，正在显示上次结果。' : message
  } finally {
    clearTimeout(timeout)
    if (onAbort) controller.signal.removeEventListener('abort', onAbort)
    if (!disposed && seq === requestSeq) {
      loading.value = false
      refreshing.value = false
      inFlight = false
      if (pendingLoad) {
        pendingLoad = false
        scheduleLoad(80)
      }
    }
  }
}

function findElement(attribute: string, key: string): HTMLElement | null {
  const root = canvasEl.value
  if (!root) return null
  return [...root.querySelectorAll<HTMLElement>(`[${attribute}]`)]
    .find(element => element.getAttribute(attribute) === key) ?? null
}

interface Box {
  left: number
  top: number
  right: number
  bottom: number
  width: number
  height: number
}

interface CurveSegment {
  x1: number
  y1: number
  c1x: number
  c1y: number
  c2x: number
  c2y: number
  x2: number
  y2: number
}

interface ActiveGroup {
  key: string
  sourceRect: Box
  targetRect: Box | null
  targetAttempt: RoutingLiveTrace['attempts'][number] | null
  trace: RoutingLiveTrace
  tone: FlowTone
  selected: boolean
  streaming: boolean
  hasActiveAttempt: boolean
  count: number
}

function box(left: number, top: number, width: number, height: number): Box {
  return { left, top, right: left + width, bottom: top + height, width, height }
}

function relativeRect(element: HTMLElement, root: HTMLElement): Box | null {
  if (element.offsetWidth > 0 && element.offsetHeight > 0) {
    let left = 0
    let top = 0
    let node: HTMLElement | null = element
    while (node && node !== root) {
      left += node.offsetLeft
      top += node.offsetTop
      node = node.offsetParent as HTMLElement | null
    }
    if (node === root) return box(left, top, element.offsetWidth, element.offsetHeight)
  }
  const rect = element.getBoundingClientRect()
  const rootRect = root.getBoundingClientRect()
  if (rect.width <= 0 || rect.height <= 0) return null
  return box(rect.left - rootRect.left, rect.top - rootRect.top, rect.width, rect.height)
}

function roundCoord(value: number): number {
  return Math.round(value * 10) / 10
}

function curveSegment(from: Box, to: Box): CurveSegment {
  const x1 = roundCoord(from.right)
  const y1 = roundCoord(from.top + from.height / 2)
  const x2 = roundCoord(to.left)
  const y2 = roundCoord(to.top + to.height / 2)
  const bend = roundCoord(Math.max(24, Math.abs(x2 - x1) * 0.42))
  return { x1, y1, c1x: roundCoord(x1 + bend), c1y: y1, c2x: roundCoord(x2 - bend), c2y: y2, x2, y2 }
}

function segmentPath(segment: CurveSegment): string {
  return `M ${segment.x1} ${segment.y1} C ${segment.c1x} ${segment.c1y}, ${segment.c2x} ${segment.c2y}, ${segment.x2} ${segment.y2}`
}

function combinedPath(first: CurveSegment, second: CurveSegment): string {
  return `M ${first.x1} ${first.y1} C ${first.c1x} ${first.c1y}, ${first.c2x} ${first.c2y}, ${first.x2} ${first.y2} ` +
    `L ${second.x1} ${second.y1} C ${second.c1x} ${second.c1y}, ${second.c2x} ${second.c2y}, ${second.x2} ${second.y2}`
}

function reverseCombinedPath(first: CurveSegment, second: CurveSegment): string {
  return `M ${second.x2} ${second.y2} C ${second.c2x} ${second.c2y}, ${second.c1x} ${second.c1y}, ${second.x1} ${second.y1} ` +
    `L ${first.x2} ${first.y2} C ${first.c2x} ${first.c2y}, ${first.c1x} ${first.c1y}, ${first.x1} ${first.y1}`
}

function rectVisible(rect: Box, canvasHeight: number): boolean {
  return rect.width > 0 && rect.height > 0 && rect.bottom > 4 && rect.top < canvasHeight - 4
}

function clearWireState(): void {
  if (!lastWireSignature && !lastFlowGeometrySignature && !wirePaths.value.length && !flowPaths.value.length && !heldDots.value.length) return
  lastWireSignature = ''
  lastFlowGeometrySignature = ''
  wirePaths.value = []
  flowPaths.value = []
  heldDots.value = []
}

function findCandidateInRoute(route: HTMLElement, candidate: RoutingLiveTrace['attempts'][number]): HTMLElement | null {
  const key = liveCandidateKey(candidate)
  return [...route.querySelectorAll<HTMLElement>('[data-candidate-key]')]
    .find(element => element.getAttribute('data-candidate-key') === key) ?? null
}

function traceEndpoint(trace: RoutingLiveTrace, canvas: HTMLElement, canvasHeight: number) {
  const currentAttempt = [...trace.attempts].reverse().find(attempt => attempt.state === 'active')
    ?? trace.attempts[trace.attempts.length - 1]
  const route = findElement('data-route-key', trace.modelId)
  const candidate = currentAttempt && route ? findCandidateInRoute(route, currentAttempt) : null
  let target: HTMLElement | null = candidate
  let targetRect = candidate ? relativeRect(candidate, canvas) : null
  if (!target || !targetRect || !rectVisible(targetRect, canvasHeight)) {
    target = route
    targetRect = route ? relativeRect(route, canvas) : null
  }
  if (!target || !targetRect || !rectVisible(targetRect, canvasHeight)) return { targetKey: '', targetRect: null, currentAttempt }
  const targetKey = target === candidate && currentAttempt ? liveCandidateKey(currentAttempt) : `route:${trace.modelId}`
  return { targetKey, targetRect, currentAttempt }
}

function refreshWires(): void {
  if (disposed) return
  if (compactLayout.value) {
    clearWireState()
    return
  }
  const canvas = canvasEl.value
  if (!canvas) {
    clearWireState()
    return
  }
  const canvasRect = canvas.getBoundingClientRect()
  const canvasWidth = canvas.offsetWidth || canvasRect.width
  const canvasHeight = canvas.offsetHeight || canvasRect.height
  if (canvasWidth <= 0 || canvasHeight <= 0) {
    clearWireState()
    return
  }
  const hub = canvas.querySelector<HTMLElement>('.live-hub')
  const hubRect = hub ? relativeRect(hub, canvas) : null
  if (!hub || !hubRect) {
    clearWireState()
    return
  }

  const wires: WirePath[] = []
  const flows: FlowPath[] = []
  const held: HeldDot[] = []

  const groups = new Map<string, ActiveGroup>()
  const sourceOnly = new Map<string, { sourceRect: Box; tone: FlowTone; selected: boolean }>()
  for (const trace of activeTraces.value) {
    const sourceKey = liveSourceKey(trace)
    const source = findElement('data-source-key', sourceKey)
    const sourceRect = source ? relativeRect(source, canvas) : null
    if (!source || !sourceRect) continue
    const tone = sourceTone(sourceKey)
    const selected = selectedTraceKey.value === traceIdentity(trace)
    const endpoint = traceEndpoint(trace, canvas, canvasHeight)
    if (!endpoint.targetRect) {
      const existing = sourceOnly.get(sourceKey)
      if (existing) existing.selected = existing.selected || selected
      else sourceOnly.set(sourceKey, { sourceRect, tone, selected })
      continue
    }
    const groupKey = `${sourceKey}|${trace.modelId}|${endpoint.targetKey}`
    let group = groups.get(groupKey)
    if (!group) {
      group = {
        key: groupKey,
        sourceRect,
        targetRect: endpoint.targetRect,
        targetAttempt: endpoint.currentAttempt ?? null,
        trace,
        tone,
        selected,
        streaming: trace.state === 'streaming',
        hasActiveAttempt: endpoint.currentAttempt?.state === 'active',
        count: 0,
      }
      groups.set(groupKey, group)
    }
    group.count += 1
    group.selected = group.selected || selected
    group.streaming = group.streaming || trace.state === 'streaming'
    group.hasActiveAttempt = group.hasActiveAttempt || endpoint.currentAttempt?.state === 'active'
    if (trace.startedAt > group.trace.startedAt) {
      group.trace = trace
      group.targetAttempt = endpoint.currentAttempt ?? null
    }
  }

  const orderedGroups = [...groups.values()]
    .sort((left, right) => Number(right.selected) - Number(left.selected) || right.trace.startedAt - left.trace.startedAt)
    .slice(0, MAX_WIRE_GROUPS)
  let animatedCount = 0
  let heldCount = 0
  for (const group of orderedGroups) {
    if (!group.targetRect) continue
    const first = curveSegment(group.sourceRect, hubRect)
    const second = curveSegment(hubRect, group.targetRect)
    const path = combinedPath(first, second)
    const animated = animatedCount < MAX_ANIMATED_FLOWS
    wires.push({ key: `active:${group.key}`, d: path, kind: 'active', tone: group.tone, selected: group.selected, animated })
    if (animated) {
      animatedCount += 1
      flows.push({
        key: `flow:${group.key}`,
        d: path,
        returnD: reverseCombinedPath(first, second),
        tone: group.tone,
        streaming: group.streaming,
        selected: group.selected,
        count: group.count,
      })
    }
    if (group.hasActiveAttempt && heldCount < MAX_WIRE_GROUPS) {
      held.push({
        key: `held:${group.key}`,
        x: roundCoord(group.targetRect.left - 6),
        y: roundCoord(group.targetRect.top + group.targetRect.height / 2),
        tone: group.tone,
      })
      heldCount += 1
    } else if (!group.targetAttempt && group.trace.state === 'routing' && heldCount < MAX_WIRE_GROUPS) {
      held.push({
        key: `held:${group.key}`,
        x: roundCoord(hubRect.right + 6),
        y: roundCoord(hubRect.top + hubRect.height / 2),
        tone: group.tone,
      })
      heldCount += 1
    }
  }
  for (const [sourceKey, entry] of sourceOnly) {
    wires.push({
      key: `active-source:${sourceKey}`,
      d: segmentPath(curveSegment(entry.sourceRect, hubRect)),
      kind: 'active',
      tone: entry.tone,
      selected: entry.selected,
      animated: true,
    })
    if (heldCount < MAX_WIRE_GROUPS) {
      held.push({
        key: `held-source:${sourceKey}`,
        x: roundCoord(hubRect.right + 6),
        y: roundCoord(hubRect.top + hubRect.height / 2),
        tone: entry.tone,
      })
      heldCount += 1
    }
  }

  if (selectedTrace.value && !liveTraceActive(selectedTrace.value)) {
    const trace = selectedTrace.value
    const source = findElement('data-source-key', liveSourceKey(trace))
    const sourceRect = source ? relativeRect(source, canvas) : null
    if (source && sourceRect && findElement('data-route-key', trace.modelId)) {
      const tone = sourceTone(liveSourceKey(trace))
      const endpoint = traceEndpoint(trace, canvas, canvasHeight)
      if (endpoint.targetRect) {
        wires.push({
          key: `selected:${traceIdentity(trace)}`,
          d: combinedPath(curveSegment(sourceRect, hubRect), curveSegment(hubRect, endpoint.targetRect)),
          kind: 'selected',
          tone,
          selected: true,
        })
      } else {
        wires.push({ key: `selected:${traceIdentity(trace)}:source`, d: segmentPath(curveSegment(sourceRect, hubRect)), kind: 'selected', tone, selected: true })
      }
    }
  }

  const failedTargets = new Map<string, { rect: Box; tone: FlowTone }>()
  const tracesForFailures = [...activeTraces.value]
  if (selectedTrace.value && !liveTraceActive(selectedTrace.value)) tracesForFailures.push(selectedTrace.value)
  for (const trace of tracesForFailures) {
    const tone = sourceTone(liveSourceKey(trace))
    const route = findElement('data-route-key', trace.modelId)
    for (const attempt of trace.attempts) {
      if (liveAttemptTone(attempt) !== 'danger') continue
      const key = `${trace.modelId}|${liveCandidateKey(attempt)}`
      if (failedTargets.has(key)) continue
      const element = route ? findCandidateInRoute(route, attempt) : null
      const rect = element ? relativeRect(element, canvas) : null
      if (!rect || !rectVisible(rect, canvasHeight)) continue
      failedTargets.set(key, { rect, tone })
    }
  }
  for (const [key, value] of failedTargets) {
    wires.push({ key: `failed:${key}`, d: segmentPath(curveSegment(hubRect, value.rect)), kind: 'failed', tone: value.tone })
  }

  const flowGeometry = JSON.stringify(flows.map(item => [item.key, item.d, item.returnD, item.tone]))
  if (flowGeometry !== lastFlowGeometrySignature) {
    if (resizing.value) resizeGeometryChanged = true
    else flowEpoch.value += 1
    lastFlowGeometrySignature = flowGeometry
  }
  const signature = JSON.stringify([
    Math.round(canvasWidth), Math.round(canvasHeight),
    wires.map(item => [item.key, item.d, item.kind, item.tone, item.selected, item.animated]),
    flows.map(item => [item.key, item.d, item.returnD, item.tone, item.streaming, item.selected, item.count]),
    held.map(item => [item.key, item.x, item.y, item.tone]),
  ])
  if (signature === lastWireSignature) return
  if (resizing.value) resizeGeometryChanged = true
  lastWireSignature = signature
  wirePaths.value = wires
  flowPaths.value = flows
  heldDots.value = held
}

function scheduleWires(): void {
  if (disposed || document.hidden || wireFrame != null) return
  if (typeof requestAnimationFrame === 'undefined') {
    void nextTick(refreshWires)
    return
  }
  wireFrame = requestAnimationFrame(() => {
    wireFrame = undefined
    if (disposed) return
    refreshWires()
  })
}

watch([snapshot, selectedTraceKey, maskNames], async () => {
  await nextTick()
  scheduleWires()
})
watch(visibleTraces, list => {
  if (selectedTraceKey.value && !list.some(trace => traceIdentity(trace) === selectedTraceKey.value)) {
    selectedTraceKey.value = ''
  }
})
watch(modelOptions, options => {
  if (modelFilter.value && !options.includes(modelFilter.value)) modelFilter.value = ''
})
watch(sourceNodes, () => { scheduleWires() })
watch(routeCards, () => { scheduleWires() })
watch([onlyIssues, modelFilter], () => { traceListLimit.value = TRACE_PAGE_SIZE })
watch(visibleCandidateSignature, async () => {
  await nextTick()
  scheduleWires()
})
watch([expandedRoutes, expandedCandidateRoutes], async () => {
  await nextTick()
  scheduleWires()
})

onMounted(() => {
  void loadSnapshot(true)
  startClock()
  document.addEventListener('visibilitychange', handleVisibilityChange)
  if (typeof window.matchMedia === 'function') {
    motionQuery = window.matchMedia('(prefers-reduced-motion: reduce)')
    reduceMotion.value = motionQuery.matches
    motionListener = (event) => {
      reduceMotion.value = event.matches
      scheduleWires()
    }
    motionQuery.addEventListener?.('change', motionListener)
    narrowQuery = window.matchMedia('(max-width: 900px)')
    compactLayout.value = narrowQuery.matches
    narrowListener = (event) => {
      const changed = compactLayout.value !== event.matches
      compactLayout.value = event.matches
      if (changed && !event.matches) flowEpoch.value += 1
      scheduleWires()
    }
    narrowQuery.addEventListener?.('change', narrowListener)
  }
  if (typeof ResizeObserver !== 'undefined' && canvasEl.value) {
    resizeObserver = new ResizeObserver(() => scheduleWires())
    resizeObserver.observe(canvasEl.value)
  }
  if (document.fonts?.ready) {
    document.fonts.ready.then(() => {
      if (!disposed) scheduleWires()
    }).catch(() => {})
  }
  window.addEventListener('resize', handleViewportChange)
  window.addEventListener('orientationchange', handleViewportChange)
  window.visualViewport?.addEventListener('resize', handleViewportChange)
})

onBeforeUnmount(() => {
  disposed = true
  requestSeq += 1
  clearTimeout(loadTimer)
  if (resizeSettleTimer) {
    clearTimeout(resizeSettleTimer)
    resizeSettleTimer = undefined
  }
  stopClock()
  if (hubTimer) {
    clearTimeout(hubTimer)
    hubTimer = undefined
  }
  if (hubFrame != null && typeof cancelAnimationFrame !== 'undefined') {
    cancelAnimationFrame(hubFrame)
    hubFrame = undefined
  }
  for (const timer of hitTimers.values()) clearTimeout(timer)
  hitTimers.clear()
  for (const frame of hitFrames.values()) if (typeof cancelAnimationFrame !== 'undefined') cancelAnimationFrame(frame)
  hitFrames.clear()
  if (wireFrame != null && typeof cancelAnimationFrame !== 'undefined') {
    cancelAnimationFrame(wireFrame)
    wireFrame = undefined
  }
  abortController?.abort()
  resizeObserver?.disconnect()
  if (motionQuery && motionListener) motionQuery.removeEventListener?.('change', motionListener)
  if (narrowQuery && narrowListener) narrowQuery.removeEventListener?.('change', narrowListener)
  document.removeEventListener('visibilitychange', handleVisibilityChange)
  window.removeEventListener('resize', handleViewportChange)
  window.removeEventListener('orientationchange', handleViewportChange)
  window.visualViewport?.removeEventListener('resize', handleViewportChange)
})
</script>

<template>
  <section class="live-routing-view" :class="{ 'is-page-hidden': pageHidden }" aria-label="实时路由">
    <header class="panel live-routing-head">
      <div class="live-routing-heading">
        <div class="live-status-pill" :class="{ 'is-connected': realtimeConnected }">
          <span class="live-status-dot" :class="{ 'is-connected': realtimeConnected, 'is-waiting': !snapshot && !loading }" aria-hidden="true"></span>
          <span class="live-routing-kicker">实时 · 网关正在做的决定</span>
        </div>
        <span class="live-routing-note muted small">仅展示在途模型与可用渠道 · 不含正文或密钥</span>
      </div>
      <div class="live-routing-actions">
        <span class="live-connection-label muted small" :class="{ 'is-connected': realtimeConnected }" role="status">
          {{ loading && !snapshot ? '正在读取…' : refreshing ? '更新中…' : realtimeConnected ? '实时已连接' : '轮询兜底' }}
          <template v-if="snapshot"> · {{ formatLiveRelative(snapshot.sampledAt, now) || '刚刚' }}更新</template>
        </span>
        <button type="button" class="live-mask-button" :class="{ 'is-on': maskNames }" :aria-pressed="maskNames" @click="toggleMask">
          <Icon :name="maskNames ? 'eye-off' : 'eye'" :size="14" />
          <span>账号打码</span>
        </button>
        <button type="button" class="button ghost mini" :disabled="refreshing" @click="loadSnapshot(true, true)">
          <Icon name="refresh" :size="14" />
          <span>刷新</span>
        </button>
      </div>
    </header>

    <p v-if="error && snapshot" class="live-refresh-error small" role="status">{{ error }}</p>

    <div v-if="error && !snapshot && !loading" class="panel live-routing-error">
      <ErrorState title="实时路由读取失败" :message="error" :busy="loading" @retry="loadSnapshot(true, true)" />
    </div>

    <div v-else class="live-routing-body">
      <section class="panel live-stage-panel" aria-label="实时路由图">
        <div class="live-stage-columns" aria-hidden="true">
          <span>调用方</span>
          <span>Prism 网关</span>
          <span>活跃模型与候选池</span>
        </div>
        <div ref="stageEl" class="live-stage">
          <div ref="canvasEl" class="live-stage-canvas" :class="{ 'is-resizing': resizing }">
            <svg class="live-wires" aria-hidden="true">
              <path
                v-for="wire in wirePaths"
                :key="wire.key"
                :d="wire.d"
                class="live-wire"
                :class="[`is-${wire.kind}`, wire.tone ? `tone-${wire.tone}` : '', { 'is-picked': wire.selected, 'is-static': wire.kind === 'active' && !wire.animated }]"
              />
            </svg>
            <svg v-if="flowPaths.length" class="live-sky" aria-hidden="true">
              <template v-for="flow in flowPaths" :key="`out|${flow.key}|${flowEpoch}`">
                <circle r="4.5" class="live-flight" :class="[`tone-${flow.tone}`, { 'is-selected': flow.selected }]" :data-flow-count="flow.count">
                  <animateMotion v-if="!reduceMotion && !pageHidden" :path="flow.d" dur="1.8s" repeatCount="indefinite" />
                </circle>
              </template>
              <template v-for="flow in streamingFlows" :key="`back|${flow.key}|${flowEpoch}`">
                <circle r="4.5" class="live-flight is-return" :class="`tone-${flow.tone}`">
                  <animateMotion v-if="!reduceMotion && !pageHidden" :path="flow.returnD" dur="2.2s" begin="0.6s" repeatCount="indefinite" />
                </circle>
              </template>
            </svg>
            <span
              v-for="dot in heldDots"
              :key="dot.key"
              class="live-held-dot"
              :class="`tone-${dot.tone}`"
              :style="{ left: dot.x + 'px', top: dot.y + 'px' }"
              aria-hidden="true"
            ></span>

            <div class="live-sources" aria-label="调用方">
              <div
                v-for="source in sourceNodes"
                :key="source.key"
                class="live-source-node"
                :class="[`tone-${source.tone}`, { 'is-active': source.active > 0 }]"
                :data-source-key="source.key"
              >
                <span class="live-source-avatar" aria-hidden="true">{{ source.avatar }}</span>
                <span class="live-source-copy">
                  <strong><span class="live-source-dot" aria-hidden="true"></span>{{ source.name }}</strong>
                  <small>{{ source.active > 0 ? `${source.active} 个在途` : '近期调用' }}</small>
                </span>
              </div>
              <p v-if="!sourceNodes.length" class="live-source-empty muted small">等待调用方请求</p>
            </div>

            <div class="live-mobile-flow-arrow" aria-hidden="true">
              <Icon name="down" :size="15" />
            </div>

            <div class="live-hub" :class="{ 'is-active': stats.active > 0, 'is-tick': hubTick }">
              <span class="live-hub-mark" aria-hidden="true">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round">
                  <path d="M12 3L4 19h16L12 3z" />
                  <path d="M12 3l3.2 16" />
                  <path d="M2 13l7.4-2.2" />
                  <path d="M14.6 10.8L22 9" />
                  <path d="M15.4 13.5L22 14.5" />
                </svg>
              </span>
              <strong class="live-hub-name">Prism</strong>
              <small>{{ stats.active > 0 ? '网关正在路由' : '网关正在监听' }}</small>
              <span class="live-hub-pill">{{ stats.active > 0 ? `${stats.active} 在途` : '空闲' }}</span>
            </div>

            <div class="live-mobile-flow-arrow" aria-hidden="true">
              <Icon name="down" :size="15" />
            </div>

            <div class="live-routes" aria-label="模型路由候选">
              <article
                v-for="route in visibleRouteCards"
                :key="route.modelId"
                class="live-route-card"
                :class="[{ 'is-active': route.activeRequests > 0 }, routeTone(route) ? `tone-${routeTone(route)}` : '']"
                :data-route-key="route.modelId"
              >
                <header class="live-route-head">
                  <span class="live-route-dot" aria-hidden="true"></span>
                  <div class="live-route-title">
                    <strong>{{ route.modelId }}</strong>
                  </div>
                  <span class="live-route-count" :class="{ 'is-active': route.activeRequests > 0 }">
                    {{ route.activeRequests > 0 ? `${route.activeRequests} 在途` : route.lastUsedAt ? formatLiveRelative(route.lastUsedAt, now) : '等待请求' }}
                  </span>
                </header>

                <ol class="live-candidate-list">
                  <li
                    v-for="candidate in visibleCandidates(route)"
                    :key="liveCandidateKey(candidate)"
                    class="live-candidate"
                    :class="[
                      `is-${candidateStatus(candidate).tone}`,
                      candidateTone(route, candidate) ? `tone-${candidateTone(route, candidate)}` : '',
                      { 'is-hit': hitCandidates.has(modelCandidateKey(route.modelId, candidate)) },
                    ]"
                    :data-candidate-key="liveCandidateKey(candidate)"
                  >
                    <span class="live-candidate-dot" aria-hidden="true"></span>
                    <div class="live-candidate-main">
                      <div class="live-candidate-title">
                        <strong>{{ maskCredential(candidate.credentialName) }}</strong>
                        <span class="live-candidate-channel">{{ candidate.channelName }}</span>
                        <code>{{ candidate.upstreamModel }}</code>
                      </div>
                      <div class="live-candidate-meta">
                        <span v-if="candidate.attempts === 0">近期未调用</span>
                        <span v-if="candidateStatus(candidate).detail">{{ candidateStatus(candidate).detail }}</span>
                        <span v-if="candidate.lastElapsedMs != null" class="tabular">{{ formatLiveDuration(candidate.lastElapsedMs) }}</span>
                        <span v-if="candidate.tokensPerSecond">{{ formatLiveSpeed(candidate.tokensPerSecond) }}</span>
                        <span v-if="candidate.lastUsedAt">{{ formatLiveRelative(candidate.lastUsedAt, now) }}</span>
                        <span v-if="candidate.attempts > 1">尝试 {{ candidate.attempts }} 次</span>
                      </div>
                      <RoutingScore :score="candidate.score" @layout="scheduleWires" />
                    </div>
                    <span class="live-candidate-side">
                      <span class="live-candidate-state" :class="`is-${candidateStatus(candidate).tone}`">{{ candidateStatus(candidate).label }}</span>
                      <small v-if="candidate.activeRequests > 1">{{ candidate.activeRequests }} 在途</small>
                    </span>
                  </li>
                </ol>

                <button
                  v-if="route.candidates.length > DEFAULT_VISIBLE_CANDIDATES"
                  type="button"
                  class="live-route-toggle"
                  :aria-expanded="expandedCandidateRoutes.has(route.modelId)"
                  @click="toggleCandidates(route.modelId)"
                >
                  {{ expandedCandidateRoutes.has(route.modelId) ? '收起候选' : `展开其余 ${candidateRemaining(route)} 个候选` }}
                </button>
              </article>

              <button
                v-if="hiddenRouteCount > 0 || expandedRoutes"
                type="button"
                class="live-routes-toggle"
                :aria-expanded="expandedRoutes"
                @click="toggleAllRoutes"
              >
                {{ expandedRoutes ? '收起多余模型' : `显示其余 ${hiddenRouteCount} 个模型` }}
              </button>

              <div v-if="!routeCards.length" class="live-routes-empty muted small">
                <span class="live-empty-orbit" aria-hidden="true"></span>
                <strong>{{ loading && !snapshot ? '正在读取实时路由…' : '等待近期实际路由' }}</strong>
                <span>这里只展示当前有在途请求的模型与候选，请求完成后自动隐藏。</span>
              </div>
            </div>
          </div>
        </div>

        <footer class="live-stage-foot">
          <p class="live-stage-caption" aria-live="polite">{{ stageCaption }}</p>
          <div class="live-stats" aria-label="实时统计（仅统计保留轨迹）">
            <span class="live-stat-chip" :class="{ 'is-active': stats.active > 0 }"><strong>{{ stats.active }}</strong> 在途</span>
            <span class="live-stat-chip"><strong>{{ stats.recent }}</strong> 近 1 分钟</span>
            <span class="live-stat-chip" :class="{ 'is-warning': stats.failovers > 0 }"><strong>{{ stats.failovers }}</strong> 故障切换</span>
            <span class="live-stat-chip" :class="{ 'is-danger': stats.failures > 0 }"><strong>{{ stats.failures }}</strong> 失败</span>
            <span class="live-stats-note muted small">仅统计保留轨迹</span>
          </div>
        </footer>
      </section>

      <section class="panel live-traces-panel" aria-label="请求轨迹">
        <div class="live-section-head">
          <div>
            <h2>请求轨迹</h2>
            <p class="muted small">按发生顺序记录候选尝试、跳过原因与故障切换；点击可高亮路径。</p>
          </div>
          <div class="live-trace-filters">
            <select v-model="modelFilter" class="live-model-filter" aria-label="筛选模型">
              <option value="">全部模型</option>
              <option v-for="model in modelOptions" :key="model" :value="model">{{ model }}</option>
            </select>
            <label class="live-issue-filter" :class="{ 'is-active': onlyIssues }">
              <input v-model="onlyIssues" type="checkbox" />
              <span>仅看异常</span>
            </label>
          </div>
        </div>

        <ol v-if="visibleTraces.length" class="live-trace-list">
          <li
            v-for="trace in visibleTraces"
            :key="traceIdentity(trace)"
            class="live-trace"
            :class="[`is-${traceTone(trace)}`, traceToneClass(trace), { 'is-selected': selectedTraceKey === traceIdentity(trace) }]"
          >
            <button type="button" class="live-trace-button" :aria-expanded="selectedTraceKey === traceIdentity(trace)" @click="toggleTrace(traceIdentity(trace))">
              <span class="live-trace-status-dot" aria-hidden="true"></span>
              <span class="live-trace-main">
                <span class="live-trace-title">
                  <strong>{{ trace.modelId }}</strong>
                  <span class="live-trace-badge" :class="`is-${traceTone(trace)}`">{{ traceStatusLabel(trace) }}</span>
                  <span class="live-trace-source">{{ traceSourceLabel(trace) }}</span>
                  <span class="muted">{{ formatLiveRelative(trace.startedAt, now) }}</span>
                </span>
                <span class="live-trace-path">
                  <span class="live-trace-node is-source">{{ traceSourceLabel(trace) }}</span>
                  <span class="live-trace-arrow">→</span>
                  <span class="live-trace-node is-hub">Prism</span>
                  <template v-if="trace.attempts.length">
                    <template v-for="attempt in trace.attempts" :key="attempt.index">
                      <span class="live-trace-arrow">→</span>
                      <span class="live-trace-node" :class="`is-${liveAttemptTone(attempt)}`">
                        <span>#{{ attempt.index }}</span>
                        <span>{{ attempt.channelName }} / {{ maskCredential(attempt.credentialName) }}</span>
                        <code>{{ attempt.upstreamModel }}</code>
                      </span>
                    </template>
                  </template>
                  <template v-else>
                    <span class="live-trace-arrow">→</span>
                    <span class="live-trace-node is-muted">{{ liveTraceActive(trace) ? '选择候选凭据中…' : '未发起上游尝试' }}</span>
                  </template>
                  <span v-if="trace.skipped.length" class="live-trace-node is-warning">跳过 {{ trace.skipped.length }}</span>
                </span>
                <span class="live-trace-meta">
                  <span v-if="liveTraceActive(trace)">回答中… {{ formatLiveDuration(traceElapsed(trace)) }}</span>
                  <span v-else>{{ formatLiveDuration(traceElapsed(trace)) }}</span>
                  <span v-if="trace.firstTokenMs != null">首 token {{ formatLiveDuration(trace.firstTokenMs) }}</span>
                  <span v-if="trace.totalTokens != null">{{ formatLiveTokens(trace.totalTokens) }} token</span>
                  <span v-if="traceSpeed(trace) != null">{{ formatLiveSpeed(traceSpeed(trace)) }}</span>
                  <span v-if="trace.bytesOut > 0">{{ formatLiveBytes(trace.bytesOut) }}</span>
                  <span v-if="trace.statusCode != null">HTTP {{ trace.statusCode }}</span>
                  <span v-if="trace.errorCode" :class="traceTone(trace) === 'warning' ? 'text-warning' : 'text-danger'">{{ trace.errorCode }}</span>
                </span>
              </span>
              <Icon name="chevron" :size="14" class="live-trace-chevron" />
            </button>

            <div v-if="selectedTraceKey === traceIdentity(trace)" class="live-trace-detail">
              <p class="live-diagnosis">{{ liveTraceDiagnosis(trace) }}</p>
              <ol v-if="trace.attempts.length" class="live-attempt-list">
                <li v-for="(attempt, attemptIndex) in trace.attempts" :key="attempt.index" class="live-attempt-row">
                  <span class="live-attempt-index">#{{ attempt.index }}</span>
                  <strong>{{ attempt.channelName }} / {{ maskCredential(attempt.credentialName) }}</strong>
                  <code>{{ attempt.upstreamModel }}</code>
                  <span class="live-attempt-state" :class="`is-${liveAttemptTone(attempt)}`">{{ attemptStateLabel(attempt, attemptIndex, trace) }}</span>
                  <span class="muted">{{ formatLiveDuration(attempt.elapsedMs) }}</span>
                  <span v-if="attempt.firstTokenMs != null" class="muted">首 token {{ formatLiveDuration(attempt.firstTokenMs) }}</span>
                  <span v-if="attempt.outputTokens != null" class="muted">{{ formatLiveTokens(attempt.outputTokens) }} token</span>
                  <span v-if="attempt.tokensPerSecond != null" class="muted">{{ formatLiveSpeed(attempt.tokensPerSecond) }}</span>
                  <span v-if="attempt.statusCode != null" class="muted">HTTP {{ attempt.statusCode }}</span>
                  <span v-if="attemptFailoverText(attempt)" class="live-attempt-failover">{{ attemptFailoverText(attempt) }}</span>
                </li>
              </ol>
              <template v-for="phase in [
                { key: 'regular', label: '常规候选顺序', candidates: trace.candidates },
                { key: 'cooldown_fallback', label: '冷却兜底顺序', candidates: trace.fallbackCandidates },
              ]" :key="phase.key">
                <div v-if="phase.candidates?.length" class="live-skip-list live-decision-block" :data-phase="phase.key">
                  <span class="muted small live-decision-heading">{{ phase.label }}：</span>
                  <div v-for="(candidate, candidateIndex) in phase.candidates" :key="liveCandidateKey(candidate)" class="live-decision-candidate">
                    <span class="live-decision-title"><span class="live-decision-rank">#{{ candidateIndex + 1 }}</span> {{ candidate.channelName }} / {{ maskCredential(candidate.credentialName) }} / <code>{{ candidate.upstreamModel }}</code></span>
                    <RoutingScore :score="candidate.score" decision @layout="scheduleWires" />
                  </div>
                </div>
              </template>
              <div v-if="trace.skipped.length" class="live-skip-list">
                <span class="muted small">路由跳过：</span>
                <span v-for="(skip, skipIndex) in trace.skipped" :key="`${skip.channelId}-${skip.credentialId}-${skipIndex}`" class="live-skip-chip">
                  {{ skipReasonLabel(skip.reason) }} · {{ skip.channelName }} / {{ maskCredential(skip.credentialName) }} / <code>{{ skip.upstreamModel }}</code>
                </span>
              </div>
              <p class="muted small live-trace-id">
                请求 ID <code>{{ trace.requestId }}</code> · 协议 <code>{{ trace.protocol }}</code>{{ trace.stream ? ' · 流式' : '' }}
                <button type="button" class="button ghost mini" @click="emit('request-logs', trace.requestId)">查看请求日志</button>
                <template v-if="trace.routeFingerprint != null"> · 路由指纹 <code :title="trace.routeFingerprint">{{ trace.routeFingerprint.slice(0, 8) }}</code></template>
              </p>
            </div>
          </li>
        </ol>

        <p v-else class="live-traces-empty muted small">
          {{ hasTraceFilter ? '当前筛选条件下没有请求轨迹。' : '还没有请求轨迹。网关收到模型请求后，会在这里实时显示选择过程。' }}
        </p>

        <button v-if="hiddenTraceCount > 0" type="button" class="live-traces-toggle" @click="showMoreTraces">
          显示更多轨迹（剩余 {{ hiddenTraceCount }} 条）
        </button>
        <button v-else-if="visibleTraces.length > TRACE_PAGE_SIZE" type="button" class="live-traces-toggle" @click="collapseTraces">
          收起较早轨迹
        </button>
      </section>
    </div>
  </section>
</template>

<style scoped>
.live-routing-view { display: flex; flex-direction: column; gap: 12px; height: 100%; min-height: 0; min-width: 0; overflow: hidden; }
.live-routing-head { flex: 0 0 auto; display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px 16px; padding: 11px 16px; }
.live-routing-heading { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; min-width: 0; }
.live-status-pill { display: inline-flex; align-items: center; gap: 7px; padding: 4px 10px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field); }
.live-status-pill.is-connected { border-color: color-mix(in srgb, var(--success) 26%, var(--glass-line)); background: var(--success-soft); }
.live-status-dot { position: relative; width: 8px; height: 8px; flex: 0 0 auto; border-radius: 999px; background: var(--muted); }
.live-status-dot.is-connected { background: var(--success-fill); }
.live-status-dot.is-connected::after { content: ""; position: absolute; inset: -1px; border-radius: 50%; background: var(--success-fill); opacity: .5; animation: live-dot-ring 1.8s ease-out infinite; }
.live-routing-kicker { color: var(--ink); font-size: 12px; font-weight: 650; }
.live-routing-note { margin: 0; line-height: 1.45; }
.live-routing-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.live-connection-label { display: inline-flex; align-items: center; padding: 4px 9px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field); white-space: nowrap; font-variant-numeric: tabular-nums; }
.live-connection-label.is-connected { color: var(--success); border-color: color-mix(in srgb, var(--success) 24%, var(--glass-line)); }
.live-mask-button { display: inline-flex; align-items: center; gap: 5px; min-height: 32px; padding: 4px 11px; border: 1px solid var(--glass-line); border-radius: 999px; background: var(--glass-field); color: var(--ink-soft); font: inherit; font-size: 12px; font-weight: 600; cursor: pointer; transition: background .18s, border-color .18s, color .18s; }
.live-mask-button:hover { background: var(--glass-field-strong); }
.live-mask-button.is-on { border-color: color-mix(in srgb, var(--brand) 42%, var(--glass-line)); background: var(--brand-soft); color: var(--brand-deep); }
[data-theme="dark"] .live-mask-button.is-on { color: var(--brand); }
.live-routing-actions .button.mini { min-height: 32px; padding: 4px 11px; }
.live-refresh-error { margin: 0; padding: 6px 10px; border: 1px solid color-mix(in srgb, var(--warning) 30%, var(--glass-line)); border-radius: 8px; background: var(--warning-soft); color: var(--warning); }
.live-routing-error { padding: 18px; }
.live-routing-body { flex: 1 1 auto; min-height: 0; overflow: auto; display: flex; flex-direction: column; gap: 12px; padding-right: 2px; }

/* Stage mirrors magpie's three-column routing stage: caller, gateway, routes. */
.live-stage-panel { flex: 0 0 auto; display: flex; flex-direction: column; gap: 6px; min-width: 0; padding: 12px 16px 14px; }
.live-stage-columns { display: grid; grid-template-columns: fit-content(max(124px, 15%)) fit-content(max(124px, 15%)) minmax(0, 1fr); column-gap: 56px; padding: 0 6px; color: var(--muted); font-size: 11px; font-weight: 650; letter-spacing: 0.02em; }
.live-stage-columns span:nth-child(2) { text-align: center; }
.live-mobile-flow-arrow { display: none; }
.live-stage { min-width: 0; }
.live-stage-canvas {
  position: relative;
  display: grid;
  grid-template-columns: fit-content(max(124px, 15%)) fit-content(max(124px, 15%)) minmax(0, 1fr);
  column-gap: 56px;
  align-items: center;
  min-height: 240px;
  padding: 22px 6px;
  border-radius: 10px;
  background-image: radial-gradient(color-mix(in srgb, var(--ink) 11%, transparent) 1px, transparent 1px);
  background-size: 22px 22px;
  overflow: visible;
}
.live-wires, .live-sky { position: absolute; inset: 0; width: 100%; height: 100%; overflow: visible; pointer-events: none; }
.live-wires { z-index: 1; }
.live-sky { z-index: 4; transition: opacity .12s ease; }
.live-stage-canvas.is-resizing .live-sky, .live-stage-canvas.is-resizing .live-held-dot { opacity: 0; }
.live-wire { fill: none; stroke-linecap: round; transition: opacity .3s, stroke .3s, stroke-width .3s; }
.live-wire.is-active { stroke: var(--flow-color, var(--brand)); stroke-width: 1.8; stroke-dasharray: 3 6; animation: live-wire-flow .75s linear infinite; }
.live-wire.is-active.is-static { animation: none; stroke-dasharray: none; opacity: .82; }
.live-wire.is-selected { stroke: var(--flow-color, var(--brand)); stroke-width: 2; stroke-dasharray: 2 6; opacity: .95; }
.live-wire.is-failed { stroke: var(--danger); stroke-width: 1.6; stroke-dasharray: 2 7; opacity: .65; }
.live-wire.is-picked { stroke-width: 2.4; opacity: 1; }
.live-flight { fill: var(--flow-color, var(--brand)); filter: drop-shadow(0 0 3px var(--flow-color, var(--brand))); }
.live-flight.is-return { fill: var(--panel); stroke: var(--flow-color, var(--brand)); stroke-width: 2; filter: none; }
.live-held-dot { position: absolute; z-index: 5; width: 9px; height: 9px; border-radius: 999px; background: var(--flow-color, var(--brand)); box-shadow: 0 0 0 4px var(--flow-soft, var(--brand-soft)); transform: translate(-50%, -50%); pointer-events: none; transition: opacity .12s ease; animation: live-hold 1.2s ease-in-out infinite; }

.tone-brand { --flow-color: var(--brand); --flow-soft: var(--brand-soft); }
.tone-reasoning { --flow-color: var(--reasoning); --flow-soft: var(--reasoning-soft); }
.tone-success { --flow-color: var(--success); --flow-soft: var(--success-soft); }
.tone-warning { --flow-color: var(--warning); --flow-soft: var(--warning-soft); }

.live-sources, .live-hub, .live-routes { position: relative; z-index: 2; min-width: 0; }
.live-sources { display: grid; gap: 10px; }
.live-source-node { position: relative; display: flex; flex-direction: column; align-items: center; gap: 2px; min-width: 0; padding: 12px 10px 10px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--panel); box-shadow: var(--shadow-soft); text-align: center; transition: border-color .3s, box-shadow .3s, transform .45s cubic-bezier(.2, .8, .2, 1); }
.live-source-node.is-active { border-color: var(--flow-color, var(--brand)); box-shadow: 0 0 0 4px var(--flow-soft, var(--brand-soft)), var(--shadow-soft); }
.live-source-avatar { display: inline-flex; align-items: center; justify-content: center; width: 32px; height: 32px; flex: 0 0 auto; margin-bottom: 3px; border-radius: 999px; background: var(--flow-soft, var(--brand-soft)); color: var(--flow-color, var(--brand)); font-size: 13px; font-weight: 700; }
.live-source-copy { display: grid; gap: 2px; width: 100%; min-width: 0; }
.live-source-copy strong { display: flex; align-items: center; justify-content: center; gap: 6px; min-width: 0; font-size: 13px; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.live-source-dot { position: relative; width: 7px; height: 7px; flex: 0 0 auto; border-radius: 50%; background: var(--flow-color, var(--brand)); }
.live-source-node.is-active .live-source-dot::after { content: ""; position: absolute; inset: 0; border-radius: 50%; background: var(--flow-color, var(--brand)); animation: live-dot-ring 1.6s ease-out infinite; }
.live-source-copy small { color: var(--muted); font-size: 11px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.live-source-empty { margin: 0; padding: 12px 10px; border: 1px dashed var(--glass-line); border-radius: 12px; text-align: center; }

.live-hub { justify-self: center; display: flex; flex-direction: column; align-items: center; gap: 2px; min-width: 124px; padding: 12px 10px 10px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--panel); box-shadow: var(--shadow-soft); text-align: center; transition: border-color .3s, box-shadow .3s; }
.live-hub.is-active { border-color: var(--brand); box-shadow: 0 0 0 4px var(--brand-soft), var(--shadow-soft); }
.live-hub.is-tick { animation: live-tick .4s ease-out; }
.live-hub-mark { width: 30px; height: 30px; margin-bottom: 3px; color: var(--brand); }
.live-hub-mark svg { display: block; width: 100%; height: 100%; }
.live-hub-name { font-size: 13.5px; font-weight: 600; }
.live-hub small { color: var(--muted); font-size: 11px; }
.live-hub-pill { margin-top: 5px; padding: 1px 9px; border: 1px solid transparent; border-radius: 999px; background: var(--brand); color: var(--panel); font-size: 10.5px; font-weight: 600; white-space: nowrap; }
.live-hub:not(.is-active) .live-hub-pill { border-color: var(--glass-line); background: var(--glass-field); color: var(--muted); }

.live-routes { display: grid; gap: 8px; }
.live-route-card { position: relative; min-width: 0; padding: 10px 12px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--panel); box-shadow: var(--shadow-soft); transition: border-color .3s, box-shadow .3s; animation: live-row-in .35s ease-out; }
.live-route-card.is-active { border-color: var(--flow-color, var(--brand)); box-shadow: 0 0 0 3px var(--flow-soft, var(--brand-soft)), var(--shadow-soft); }
.live-route-head { display: flex; align-items: flex-start; gap: 8px; min-width: 0; }
.live-route-dot { position: relative; width: 8px; height: 8px; flex: 0 0 auto; margin-top: 5px; border: 1.5px solid var(--muted); border-radius: 50%; background: transparent; }
.live-route-card.is-active .live-route-dot { border-color: var(--flow-color, var(--brand)); background: var(--flow-color, var(--brand)); }
.live-route-card.is-active .live-route-dot::after { content: ""; position: absolute; inset: 0; border-radius: 50%; background: var(--flow-color, var(--brand)); animation: live-dot-ring 1.6s ease-out infinite; }
.live-route-title { flex: 1 1 auto; display: grid; gap: 2px; min-width: 0; }
.live-route-title strong { font-size: 13px; font-weight: 600; overflow-wrap: anywhere; }
.live-route-sub { display: flex; flex-wrap: wrap; align-items: center; gap: 2px 5px; color: var(--muted); font-size: 11px; }
.live-route-count { flex: 0 0 auto; padding: 2px 7px; border: 1px solid var(--glass-line); border-radius: 999px; background: var(--glass-field); color: var(--muted); font-size: 10.5px; white-space: nowrap; }
.live-route-count.is-active { border-color: color-mix(in srgb, var(--flow-color, var(--brand)) 42%, var(--glass-line)); background: var(--flow-soft, var(--brand-soft)); color: var(--flow-color, var(--brand)); }
.live-candidate-list { list-style: none; display: grid; gap: 7px; margin: 9px 0 0; padding: 0; }
.live-candidate { position: relative; display: grid; grid-template-columns: 10px minmax(0, 1fr) auto; align-items: center; column-gap: 10px; row-gap: 4px; min-width: 0; padding: 9px 12px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); overflow: hidden; transition: opacity .3s, border-color .3s, background .3s, transform .5s cubic-bezier(.2, .8, .2, 1); }
.live-candidate.is-active { border-color: var(--flow-color, var(--brand)); background: color-mix(in srgb, var(--flow-soft, var(--brand-soft)) 72%, var(--glass-field)); }
.live-candidate.is-success { border-color: color-mix(in srgb, var(--success) 30%, var(--glass-line)); }
.live-candidate.is-warning { border-style: dashed; border-color: color-mix(in srgb, var(--warning) 42%, var(--glass-line)); }
.live-candidate.is-danger { border-color: color-mix(in srgb, var(--danger) 40%, var(--glass-line)); }
.live-candidate.is-warning .live-candidate-main, .live-candidate.is-warning .live-candidate-dot { opacity: .68; }
.live-candidate.is-hit { animation: live-row-hit .45s; }
.live-candidate-dot { position: relative; width: 8px; height: 8px; border: 1.5px solid var(--muted); border-radius: 50%; background: transparent; }
.live-candidate.is-active .live-candidate-dot { border-color: var(--flow-color, var(--brand)); background: var(--flow-color, var(--brand)); }
.live-candidate.is-active .live-candidate-dot::after { content: ""; position: absolute; inset: 0; border-radius: 50%; background: var(--flow-color, var(--brand)); animation: live-dot-ring 1.4s ease-out infinite; }
.live-candidate.is-success .live-candidate-dot { border-color: var(--success); background: var(--success); }
.live-candidate.is-warning .live-candidate-dot { border-color: var(--warning); background: var(--warning); }
.live-candidate.is-danger .live-candidate-dot { border-color: var(--danger); background: var(--danger); }
.live-candidate-main { display: grid; gap: 4px; min-width: 0; }
.live-candidate-title { display: flex; flex-wrap: wrap; align-items: baseline; gap: 3px 7px; min-width: 0; }
.live-candidate-title strong { font-size: 13px; font-weight: 600; overflow-wrap: anywhere; }
.live-candidate-channel { padding: 1px 6px; border-radius: 6px; background: color-mix(in srgb, var(--ink) 6%, transparent); color: var(--ink-soft); font-size: 11px; font-weight: 500; overflow-wrap: anywhere; }
.live-candidate-title code { padding: 1px 6px; border: 1px solid var(--glass-line); border-radius: 5px; background: var(--glass-field-strong); color: var(--ink-soft); font-size: 10.5px; overflow-wrap: anywhere; }
.live-candidate-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 3px 9px; color: var(--muted); font-size: 11px; line-height: 1.4; font-variant-numeric: tabular-nums; }
.live-candidate-side { display: flex; flex-direction: column; align-items: flex-end; gap: 2px; min-width: 0; }
.live-candidate-side small { color: var(--muted); font-size: 10px; white-space: nowrap; }
.live-candidate-state { display: inline-flex; align-items: center; padding: 2px 8px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field-strong); color: var(--muted); font-size: 11px; font-weight: 650; white-space: nowrap; }
.live-candidate-state.is-active { border-color: color-mix(in srgb, var(--flow-color, var(--brand)) 35%, transparent); background: var(--flow-soft, var(--brand-soft)); color: var(--flow-color, var(--brand)); }
.live-candidate-state.is-success { border-color: color-mix(in srgb, var(--success) 26%, transparent); background: var(--success-soft); color: var(--success); }
.live-candidate-state.is-warning { border-color: color-mix(in srgb, var(--warning) 28%, transparent); background: var(--warning-soft); color: var(--warning); }
.live-candidate-state.is-danger { border-color: color-mix(in srgb, var(--danger) 28%, transparent); background: var(--danger-soft); color: var(--danger); }
.live-candidate.is-active::after { content: ""; position: absolute; left: 0; bottom: 0; width: 34%; height: 2px; background: linear-gradient(90deg, transparent, var(--flow-color, var(--brand)), transparent); opacity: .75; animation: live-sweep 1.5s linear infinite; }
.live-route-toggle, .live-routes-toggle, .live-traces-toggle { display: inline-flex; align-items: center; justify-content: center; gap: 4px; margin-top: 8px; padding: 4px 10px; border: 1px dashed var(--glass-line); border-radius: 999px; background: var(--glass-field); color: var(--muted); font: inherit; font-size: 11px; cursor: pointer; transition: background .18s, color .18s, border-color .18s; }
.live-route-toggle:hover, .live-routes-toggle:hover, .live-traces-toggle:hover { border-color: var(--line-strong); background: var(--glass-field-strong); color: var(--ink-soft); }
.live-route-toggle:focus-visible, .live-routes-toggle:focus-visible, .live-traces-toggle:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; }
.live-routes-toggle { justify-self: start; }
.live-traces-toggle { align-self: flex-start; margin-top: 0; }
.live-routes-empty { display: grid; justify-items: center; gap: 8px; padding: 40px 18px; border: 1px dashed var(--glass-line); border-radius: 12px; text-align: center; }
.live-routes-empty strong { color: var(--ink-soft); font-size: 13px; }
.live-empty-orbit { width: 28px; height: 28px; border: 2px solid var(--glass-line); border-top-color: var(--brand); border-radius: 999px; animation: live-spin 1.6s linear infinite; }

.live-stage-foot { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px 20px; padding: 10px 2px 0; border-top: 1px solid var(--glass-line); }
.live-stage-caption { flex: 1 1 20em; display: flex; align-items: center; min-height: 44px; margin: 0; min-width: 0; color: var(--ink-soft); font-size: 13px; line-height: 1.45; }
.live-stats { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.live-stat-chip { display: flex; flex-direction: column; gap: 1px; min-width: 68px; padding: 5px 11px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); color: var(--muted); font-size: 10.5px; white-space: nowrap; }
.live-stat-chip strong { color: var(--ink); font-size: 17px; line-height: 1.2; font-weight: 700; font-variant-numeric: tabular-nums; }
.live-stat-chip.is-active { border-color: color-mix(in srgb, var(--brand) 30%, var(--glass-line)); background: var(--brand-soft); }
.live-stat-chip.is-active strong { color: var(--brand-deep); }
[data-theme="dark"] .live-stat-chip.is-active strong { color: var(--brand); }
.live-stat-chip.is-warning { border-color: color-mix(in srgb, var(--warning) 30%, var(--glass-line)); background: var(--warning-soft); }
.live-stat-chip.is-warning strong { color: var(--warning); }
.live-stat-chip.is-danger { border-color: color-mix(in srgb, var(--danger) 30%, var(--glass-line)); background: var(--danger-soft); }
.live-stat-chip.is-danger strong { color: var(--danger); }
.live-stats-note { padding-left: 4px; font-size: 11px; white-space: nowrap; }

.live-traces-panel { flex: 0 0 auto; display: flex; flex-direction: column; gap: 10px; min-width: 0; padding: 14px 16px; }
.live-section-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px 12px; }
.live-section-head h2 { margin: 0; font-size: 14px; }
.live-section-head p { margin: 2px 0 0; line-height: 1.45; }
.live-trace-filters { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 10px; min-width: 0; }
.live-model-filter { max-width: 240px; min-height: 34px; padding: 4px 28px 4px 10px; border: 1px solid var(--glass-line); border-radius: 9px; background: var(--glass-field); color: var(--ink-soft); font: inherit; font-size: 12px; }
.live-model-filter:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; }
.live-issue-filter { display: inline-flex; align-items: center; gap: 6px; min-height: 34px; padding: 4px 11px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field); color: var(--muted); font-size: 12px; font-weight: 500; cursor: pointer; user-select: none; transition: border-color 0.14s ease, background 0.14s ease, color 0.14s ease; }
.live-issue-filter.is-active { border-color: color-mix(in srgb, var(--warning) 35%, var(--glass-line)); background: var(--warning-soft); color: var(--warning); font-weight: 600; }
.live-issue-filter input { margin: 0; accent-color: var(--brand); }
.live-trace-list { list-style: none; display: flex; flex-direction: column; gap: 8px; margin: 0; padding: 0; }
.live-trace { position: relative; overflow: hidden; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field); transition: border-color .3s, box-shadow .3s, background .3s; animation: live-row-in .35s ease-out; content-visibility: auto; contain-intrinsic-size: auto 84px; }
.live-trace.is-active { border-color: color-mix(in srgb, var(--flow-color, var(--brand)) 55%, var(--glass-line)); background: linear-gradient(135deg, color-mix(in srgb, var(--flow-soft, var(--brand-soft)) 82%, transparent), var(--glass-field)); }
.live-trace.is-active::before { content: ""; position: absolute; left: 0; top: 0; bottom: 0; width: 2px; background: var(--flow-color, var(--brand)); }
.live-trace.is-selected { border-color: color-mix(in srgb, var(--flow-color, var(--brand)) 58%, var(--glass-line)); box-shadow: 0 0 0 1px color-mix(in srgb, var(--flow-color, var(--brand)) 22%, transparent); }
.live-trace-button { display: flex; width: 100%; align-items: center; gap: 10px; padding: 9px 11px; border: 0; background: transparent; color: inherit; font: inherit; text-align: left; cursor: pointer; }
.live-trace-button:hover { background: var(--glass-field-strong); }
.live-trace-button:focus-visible { outline: 2px solid var(--brand); outline-offset: -2px; }
.live-trace-status-dot { position: relative; width: 8px; height: 8px; flex: 0 0 auto; border: 1.5px solid var(--muted); border-radius: 50%; background: transparent; }
.live-trace.is-active .live-trace-status-dot { border-color: var(--flow-color, var(--brand)); background: var(--flow-color, var(--brand)); }
.live-trace.is-active .live-trace-status-dot::after { content: ""; position: absolute; inset: 0; border-radius: 50%; background: var(--flow-color, var(--brand)); animation: live-dot-ring 1.4s ease-out infinite; }
.live-trace.is-success .live-trace-status-dot { border-color: var(--success); background: var(--success); }
.live-trace.is-warning .live-trace-status-dot { border-color: var(--warning); background: var(--warning); }
.live-trace.is-danger .live-trace-status-dot { border-color: var(--danger); background: var(--danger); }
.live-trace-main { flex: 1 1 auto; display: grid; gap: 5px; min-width: 0; }
.live-trace-title { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 8px; min-width: 0; }
.live-trace-title strong { font-size: 12.5px; overflow-wrap: anywhere; }
.live-trace-source { color: var(--ink-soft); font-size: 11.5px; overflow-wrap: anywhere; }
.live-trace-badge { display: inline-flex; align-items: center; padding: 1px 6px; border: 1px solid var(--glass-line); border-radius: 999px; background: var(--glass-field); color: var(--muted); font-size: 10.5px; white-space: nowrap; }
.live-trace-badge.is-active { border-color: color-mix(in srgb, var(--flow-color, var(--brand)) 38%, var(--glass-line)); background: var(--flow-soft, var(--brand-soft)); color: var(--flow-color, var(--brand)); }
.live-trace-badge.is-success { border-color: color-mix(in srgb, var(--success) 30%, var(--glass-line)); background: var(--success-soft); color: var(--success); }
.live-trace-badge.is-warning { border-color: color-mix(in srgb, var(--warning) 30%, var(--glass-line)); background: var(--warning-soft); color: var(--warning); }
.live-trace-badge.is-danger { border-color: color-mix(in srgb, var(--danger) 30%, var(--glass-line)); background: var(--danger-soft); color: var(--danger); }
.live-trace-path { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 5px; min-width: 0; color: var(--muted); font-size: 11.5px; }
.live-trace-node { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 4px; max-width: 100%; padding: 2px 6px; border: 1px solid var(--glass-line); border-radius: 6px; background: var(--surface-solid); color: var(--ink-soft); font-size: 11px; overflow-wrap: anywhere; }
.live-trace-node code { color: inherit; font-size: 10.5px; overflow-wrap: anywhere; }
.live-attempt-row code, .live-attempt-row strong { overflow-wrap: anywhere; }
.live-trace-node.is-source, .live-trace-node.is-hub { border-color: var(--glass-line); background: var(--glass-field); color: var(--muted); }
.live-trace-node.is-active { border-color: color-mix(in srgb, var(--flow-color, var(--brand)) 38%, var(--glass-line)); background: var(--flow-soft, var(--brand-soft)); color: var(--flow-color, var(--brand)); }
.live-trace-node.is-success { border-color: color-mix(in srgb, var(--success) 28%, var(--glass-line)); background: var(--success-soft); color: var(--success); }
.live-trace-node.is-warning { border-color: color-mix(in srgb, var(--warning) 28%, var(--glass-line)); background: var(--warning-soft); color: var(--warning); }
.live-trace-node.is-danger { border-color: color-mix(in srgb, var(--danger) 28%, var(--glass-line)); background: var(--danger-soft); color: var(--danger); }
.live-trace-node.is-muted { border-style: dashed; color: var(--muted); }
.live-trace-arrow { color: var(--muted); font-size: 11px; }
.live-trace-meta { display: flex; flex-wrap: wrap; gap: 4px 10px; color: var(--muted); font-size: 11px; font-variant-numeric: tabular-nums; }
.live-trace-chevron { flex: 0 0 auto; color: var(--muted); transition: transform .18s ease; }
.live-trace.is-selected .live-trace-chevron { transform: rotate(180deg); }
.live-diagnosis { margin: 0; font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.live-trace-detail { display: grid; gap: 10px; padding: 12px 13px; border-top: 1px solid var(--glass-line); background: var(--glass-field-strong); }
.live-attempt-list { list-style: none; display: grid; gap: 6px; margin: 0; padding: 0; }
.live-attempt-row { display: flex; flex-wrap: wrap; align-items: center; gap: 5px 8px; padding: 8px 10px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--glass-field); font-size: 11.5px; }
.live-attempt-index { display: inline-flex; align-items: center; justify-content: center; min-width: 24px; padding: 1px 6px; border-radius: 999px; background: var(--info-soft); color: var(--brand-deep); font-size: 10.5px; font-weight: 700; }
[data-theme="dark"] .live-attempt-index { color: var(--brand); }
.live-attempt-state { font-weight: 650; color: var(--muted); }
.live-attempt-state.is-active { color: var(--brand); }
.live-attempt-state.is-success { color: var(--success); }
.live-attempt-state.is-warning { color: var(--warning); }
.live-attempt-state.is-danger { color: var(--danger); }
.live-attempt-failover { color: var(--warning); }
.live-skip-list { display: flex; flex-wrap: wrap; align-items: center; gap: 5px; }
.live-decision-block { display: grid; gap: 6px; padding: 9px 10px; border: 1px solid var(--glass-line); border-radius: 9px; background: var(--glass-field); }
.live-decision-heading { font-weight: 650; }
.live-decision-candidate { display: grid; gap: 5px; min-width: 0; width: 100%; padding: 6px 0; border-top: 1px dashed var(--glass-line); color: var(--muted); font-size: 11px; overflow-wrap: anywhere; }
.live-decision-candidate:first-of-type { border-top: 0; padding-top: 2px; }
.live-decision-title { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 4px; color: var(--ink-soft); }
.live-decision-rank { display: inline-flex; align-items: center; justify-content: center; min-width: 22px; padding: 0 5px; border-radius: 5px; background: color-mix(in srgb, var(--ink) 7%, transparent); color: var(--ink); font-size: 10px; font-weight: 700; font-variant-numeric: tabular-nums; }
.live-skip-chip { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 3px; padding: 2px 7px; border: 1px solid color-mix(in srgb, var(--warning) 26%, var(--glass-line)); border-radius: 6px; background: var(--warning-soft); color: var(--warning); font-size: 10.5px; overflow-wrap: anywhere; }
.live-trace-id { margin: 0; padding-top: 6px; border-top: 1px dashed var(--glass-line); overflow-wrap: anywhere; }
.live-traces-empty { margin: 0; padding: 16px 12px; border: 1px dashed var(--glass-line); border-radius: 10px; text-align: center; }
.tabular { font-variant-numeric: tabular-nums; }

@keyframes live-dot-ring { 0% { transform: scale(1); opacity: .55; } 75%, 100% { transform: scale(2.7); opacity: 0; } }
@keyframes live-wire-flow { to { stroke-dashoffset: -18; } }
@keyframes live-hold { 0%, 100% { opacity: 1; } 50% { opacity: .5; } }
@keyframes live-row-in { from { opacity: 0; transform: translateY(4px); } }
@keyframes live-row-hit { 20% { transform: translateX(-5px); } 40% { transform: translateX(4px); } 60% { transform: translateX(-2px); } 80% { transform: translateX(1px); } }
@keyframes live-tick { 40% { transform: scale(1.04); } }
@keyframes live-sweep { from { transform: translateX(-100%); } to { transform: translateX(295%); } }
@keyframes live-spin { to { transform: rotate(360deg); } }

.live-routing-view.is-page-hidden *,
.live-routing-view.is-page-hidden *::before,
.live-routing-view.is-page-hidden *::after { animation-play-state: paused !important; }

@media (max-width: 1080px) {
  .live-stage-columns,
  .live-stage-canvas { grid-template-columns: fit-content(max(112px, 15%)) fit-content(max(112px, 15%)) minmax(0, 1fr); column-gap: 28px; }
}

@media (max-width: 900px) {
  .live-routing-view { height: auto; min-height: 0; overflow: visible; }
  .live-routing-body { overflow: visible; padding-right: 0; }
  .live-stage-columns { display: none; }
  .live-stage-canvas { grid-template-columns: minmax(0, 1fr); row-gap: 8px; min-height: 0; padding: 12px 4px; background-size: 18px 18px; }
  .live-wires, .live-sky, .live-held-dot { display: none; }
  .live-mobile-flow-arrow { display: flex; justify-content: center; align-items: center; color: var(--muted); opacity: 0.72; }
  .live-sources { grid-auto-flow: column; grid-auto-columns: minmax(150px, 1fr); overflow-x: auto; scroll-snap-type: x proximity; padding-bottom: 4px; }
  .live-source-node { min-width: 150px; scroll-snap-align: start; }
  .live-source-empty { grid-column: 1 / -1; }
  .live-hub { flex-direction: row; justify-content: center; gap: 9px; width: 100%; min-width: 0; padding: 10px 12px; text-align: left; }
  .live-hub-mark { width: 26px; height: 26px; margin-bottom: 0; }
  .live-hub-pill { margin-top: 0; margin-left: 4px; }
  .live-routes { gap: 10px; }
}

@media (max-width: 600px) {
  .live-routing-head { align-items: flex-start; padding: 11px 12px; }
  .live-routing-note { display: none; }
  .live-routing-actions { width: 100%; justify-content: space-between; }
  .live-connection-label { flex: 1 1 130px; }
  .live-mask-button, .live-routing-actions .button.mini { min-height: 36px; }
  .live-route-toggle, .live-routes-toggle, .live-traces-toggle { min-height: 34px; padding: 5px 12px; }
  .live-stage-panel, .live-traces-panel { padding: 10px 12px; }
  .live-trace-filters { width: 100%; }
  .live-model-filter { flex: 1 1 150px; min-width: 0; max-width: none; min-height: 40px; font-size: 16px; }
  .live-issue-filter { min-height: 40px; }
  .live-candidate { column-gap: 8px; padding: 9px 10px; }
  .live-candidate-side { align-items: flex-end; }
  .live-trace-button { align-items: flex-start; gap: 8px; padding: 10px; }
  .live-trace-path { gap: 3px 4px; }
  .live-trace-detail { padding: 10px; }
  .live-stage-foot { align-items: flex-start; flex-direction: column; }
  .live-stage-caption { flex: 0 0 auto; min-height: 0; }
  .live-stats { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); width: 100%; gap: 8px; }
  .live-stats-note { grid-column: 1 / -1; padding-left: 0; }
}

@media (max-width: 380px) {
  .live-sources { grid-auto-columns: minmax(136px, 1fr); }
  .live-source-node { min-width: 136px; padding: 10px 8px 8px; }
  .live-route-card { padding: 9px 10px; }
  .live-candidate { column-gap: 7px; padding: 7px 8px; }
  .live-stat-chip strong { font-size: 16px; }
}

@media (prefers-reduced-motion: reduce) {
  .live-status-dot.is-connected::after,
  .live-wire.is-active, .live-wire.is-selected,
  .live-flight, .live-held-dot,
  .live-source-node.is-active .live-source-dot::after,
  .live-hub.is-tick,
  .live-route-card, .live-route-card.is-active .live-route-dot::after,
  .live-candidate.is-hit, .live-candidate.is-active .live-candidate-dot::after, .live-candidate.is-active::after,
  .live-trace, .live-trace.is-active .live-trace-status-dot::after,
  .live-empty-orbit { animation: none; }
  .live-flight { display: none; }
}

@media (prefers-reduced-transparency: reduce) {
  .live-routing-head,
  .live-stage-panel,
  .live-traces-panel,
  .live-source-node,
  .live-hub,
  .live-route-card,
  .live-candidate,
  .live-trace,
  .live-trace-detail,
  .live-stat-chip,
  .live-attempt-row,
  .live-decision-block {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>
