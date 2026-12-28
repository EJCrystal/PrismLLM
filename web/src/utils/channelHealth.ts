import type { ChannelHealthSummary, HealthFailureKind, HealthMetrics, HealthState, HealthWindow, HealthRecentAttempt, UsageGroup } from '../types/api'
import { usageCacheHitRate, usageGroupLabel } from './usageReport'
import { formatTime, formatDuration, formatTokensCompact } from './format'

export function healthTrendSlots(attempts: HealthRecentAttempt[] | null | undefined): (HealthRecentAttempt | null)[] {
  const recent = (attempts ?? []).slice(-30)
  return [...Array<null>(30 - recent.length).fill(null), ...recent]
}

export function healthAttemptTitle(attempt: HealthRecentAttempt): string {
  return [
    formatTime(attempt.createdAt), attempt.outcome === 'SUCCESS' ? '成功' : '失败',
    attempt.upstreamModel, attempt.statusCode != null ? 'HTTP ' + attempt.statusCode : null,
    attempt.errorCode, '耗时 ' + formatDuration(attempt.elapsedMs),
    attempt.firstTokenMs != null ? '首 token ' + formatDuration(attempt.firstTokenMs) : null,
  ].filter(Boolean).join(' · ')
}

export const HEALTH_WINDOWS: { id: HealthWindow; label: string }[] = [
  { id: '15m', label: '15 分钟' }, { id: '1h', label: '1 小时' }, { id: '6h', label: '6 小时' },
  { id: '24h', label: '24 小时' }, { id: '7d', label: '7 天' }, { id: '15d', label: '15 天' }, { id: '30d', label: '30 天' },
]
export const HEALTH_LABELS: Record<HealthState, string> = {
  HEALTHY: '健康',
  WARNING: '需关注',
  CRITICAL: '异常',
  UNKNOWN: '未知',
  DISABLED: '已停用',
  NO_CREDENTIALS: '无可用凭据',
}
export function healthSymbol(state: HealthState): string {
  return state === 'HEALTHY' ? '✓' : state === 'WARNING' || state === 'CRITICAL' ? '!' : state === 'DISABLED' || state === 'NO_CREDENTIALS' ? '−' : '?'
}
export function healthPercent(rate: number | null | undefined): string {
  if (rate == null || !Number.isFinite(rate)) return '—'
  // 展示层兜底：百分比不超过 100%，避免异常上游数据把命中率显示成 120%。
  const clamped = Math.min(1, Math.max(0, rate))
  if (clamped > 0.999 && clamped < 1) return '>99.9%'
  return `${(clamped * 100).toFixed(1)}%`
}

export function healthThroughput(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value) || value < 0) return '—'
  if (value >= 10_000) return formatTokensCompact(value)
  return value.toFixed(1)
}

export function healthMetricWarnings(
  state: HealthState,
  metrics: HealthMetrics,
  policy: { minimumSamples: number; warningErrorRate: number; slowFirstTokenMs: number; slowP50FirstTokenMs: number },
): { failureRate: boolean; p95: boolean; p50: boolean } {
  const eligible = state === 'WARNING' || state === 'CRITICAL'
  const enoughFirstTokens = metrics.firstTokenSamples >= policy.minimumSamples
  return {
    failureRate: eligible && metrics.attempts > 0 && metrics.failures / metrics.attempts >= policy.warningErrorRate,
    p95: eligible && enoughFirstTokens && metrics.p95FirstTokenMs != null && metrics.p95FirstTokenMs > policy.slowFirstTokenMs,
    p50: eligible && enoughFirstTokens && metrics.p50FirstTokenMs != null && metrics.p50FirstTokenMs > policy.slowP50FirstTokenMs,
  }
}
/**
 * 渠道详情里的缓存命中率只作展示，不参与健康度判定。
 * 口径与用量报表一致：缓存读 token ÷ 输入 token，输入已包含缓存读与缓存写。
 */
export function healthCacheHitText(
  usage: { inputTokens: number; cachedTokens: number } | null | undefined,
  loading = false,
): string {
  if (usage) return healthPercent(usageCacheHitRate(usage.inputTokens, usage.cachedTokens))
  return loading ? '汇总中…' : '—'
}

/**
 * 缓存用量按模型或渠道密钥拆分的展示行，只作诊断展示，不参与健康度判定。
 * 每行来自用量报表的 byModel / byChannelKey，每行自行计算命中率，输入 token 为 0 的分组显示“—”。
 */
export function healthCacheRows(usage: UsageGroup[] | null | undefined): Array<{
  /** 后端分组 ID，直接用作列表 key。 */
  id: string
  name: string
  rate: string
  cachedTokens: number
  inputTokens: number
  cachedWriteTokens: number
}> {
  if (!usage?.length) return []
  return usage
    .slice()
    .sort((a, b) => b.inputTokens - a.inputTokens)
    .map((row) => ({
      id: row.id,
      name: usageGroupLabel(row),
      rate: healthPercent(usageCacheHitRate(row.inputTokens, row.cachedTokens)),
      cachedTokens: row.cachedTokens,
      inputTokens: row.inputTokens,
      cachedWriteTokens: row.cachedWriteTokens,
    }))
}

export function channelHealthSuccessRateText(
  row: { metrics: { successRate: number | null } } | null | undefined,
  loading: boolean,
  error: string,
): string {
  if (row?.metrics.successRate != null) return healthPercent(row.metrics.successRate)
  if (loading) return '汇总中…'
  if (error) return '读取失败'
  return healthPercent(null)
}

export function channelListHealthState(
  channel: { enabled: boolean } | null | undefined,
  reported: HealthState | null | undefined,
): HealthState {
  if (!channel?.enabled) return 'DISABLED'
  return reported && reported !== 'DISABLED' ? reported : 'UNKNOWN'
}

/** Trend colours describe observed error bands, not a guarantee of current availability. */
export function healthBucketState(metrics: HealthMetrics, warningRate = 0.05, criticalRate = 0.2): HealthState {
  if (metrics.attempts <= 0) return 'UNKNOWN'
  const rate = metrics.failures / metrics.attempts
  return rate >= criticalRate ? 'CRITICAL' : rate >= warningRate ? 'WARNING' : 'HEALTHY'
}

export const FAILURE_LABELS: Record<HealthFailureKind, string> = {
  limited: '限流', auth: '鉴权失败', timeout: '超时', server: '上游故障', incomplete: '生成未完成', other: '其他失败',
}
export const failureKinds = Object.keys(FAILURE_LABELS) as HealthFailureKind[]

export function failureSummary(metrics?: HealthMetrics, limit = 2): string {
  const counts = metrics?.failureKinds
  if (!counts) return ''
  return failureKinds.filter(kind => counts[kind])
    .sort((a, b) => (counts[b] ?? 0) - (counts[a] ?? 0))
    .slice(0, limit).map(kind => FAILURE_LABELS[kind] + ' ' + counts[kind] + ' 次').join(' · ')
}

export function sampleLabel(state: HealthState, count: number, minimum = 20): string {
  if (state === 'DISABLED' || state === 'NO_CREDENTIALS' || state === 'UNKNOWN') return HEALTH_LABELS[state]
  if (count < 5) return '样本不足'
  return (count < minimum ? '小样本 · ' : '') + HEALTH_LABELS[state]
}

export function recentFailureStreak(row?: ChannelHealthSummary): number {
  const attempts = row?.recentAttempts ?? []
  const since = row?.recent?.from ?? 0
  let count = 0
  for (let index = attempts.length - 1; index >= 0; index--) {
    if (attempts[index].createdAt < since || attempts[index].outcome !== 'FAILURE') break
    count++
  }
  return count
}

export function healthPriority(row?: ChannelHealthSummary): number {
  if (!row || row.state === 'DISABLED') return 6
  const current = row.recent ?? row
  if (current.state === 'NO_CREDENTIALS') return 0
  if (recentFailureStreak(row) >= 3 || (row.coolingCandidates ?? 0) > 0) return 1
  if (current.metrics.attempts >= 5 && current.state === 'CRITICAL') return 2
  if (current.metrics.attempts >= 5 && current.state === 'WARNING') return 3
  return current.state === 'UNKNOWN' ? 5 : 4
}
