import type { RequestLogPageOptions, HealthLogFilter } from '../types/api'

export interface LogPosition {
  state: Record<string, string>
  top: number
  count: number
  pageSize: number
  selected?: number
}

export const requestLogTimePresets = [
  { value: 'last15m', label: '最近 15 分钟' },
  { value: 'last1h', label: '最近 1 小时' },
  { value: 'last24h', label: '最近 24 小时' },
  { value: 'custom', label: '自定义时间' },
  { value: 'all', label: '全部保留日志' },
]

export function requestLogPresetRange(preset: string, now = Date.now()): { from?: number; to?: number } {
  const durations: Record<string, number> = { last15m: 900_000, last1h: 3_600_000, last24h: 86_400_000 }
  const duration = durations[preset]
  return duration ? { from: now - duration, to: now } : {}
}

export function logViewState(filters: RequestLogPageOptions, preset: string, channelName?: string): Record<string, string> {
  const result: Record<string, string> = { preset }
  for (const [key, value] of Object.entries(filters)) {
    if (value == null || value === '' || key === 'limit' || key === 'beforeId') continue
    if (preset !== 'custom' && (key === 'from' || key === 'to')) continue
    result[key] = String(value)
  }
  if (channelName) result.channelName = channelName
  return result
}

export function readLogViewState(state: Record<string, string> = {}) {
  const from = Number(state.from)
  const to = Number(state.to)
  const validRange = Number.isSafeInteger(from) && Number.isSafeInteger(to) && from >= 0 && from < to && to <= 8.64e15
  const preset = requestLogTimePresets.find(option => option.value === state.preset && (state.preset !== 'custom' || validRange))?.value ?? 'last24h'
  const range = preset === 'custom' ? { from, to } : requestLogPresetRange(preset)
  const field = state.requestId ? 'requestId' : state.traceId ? 'traceId' : 'q'
  const filters: RequestLogPageOptions = { ...range }
  for (const key of ['channelId', 'model', 'httpStatus', 'clientKeyId', 'protocol', 'upstreamModel', 'errorCode', field] as const) {
    if (state[key]) filters[key] = state[key]
  }
  const outcomes: RequestLogPageOptions['outcome'][] = ['success', 'recovered', 'failed', 'cancelled', 'other', 'abnormal']
  filters.outcome = outcomes.find(value => value === state.outcome)
  let health: HealthLogFilter | undefined
  if (state.failedAttemptChannel) {
    const logId = Number(state.logId)
    health = {
      channelId: state.failedAttemptChannel, channelName: state.channelName || state.failedAttemptChannel,
      code: state.attemptError, model: state.attemptModel, keyId: state.attemptKeyId,
      logId: Number.isSafeInteger(logId) && logId > 0 ? logId : undefined,
      from: range.from ?? 0, to: range.to ?? Date.now(),
    }
  }
  return { filters, field, preset, health } as const
}

export function requestLogCustomRange(fromValue: string, toValue: string): { from: number; to: number } {
  const from = fromValue ? new Date(fromValue).getTime() : NaN
  const end = toValue ? new Date(toValue).getTime() : NaN
  if (!Number.isFinite(from) || !Number.isFinite(end)) throw new Error('请选择有效的开始和结束时间。')
  if (from > end) throw new Error('开始时间不能晚于结束时间。')
  return { from, to: end + 60_000 }
}

export function shouldOpenRequestLog(event: MouseEvent | KeyboardEvent): boolean {
  const target = event.target
  if (target instanceof Element && target.closest('button, a, input, select, textarea, summary, [contenteditable="true"]')) return false
  if (typeof window !== 'undefined' && window.getSelection()?.toString()) return false
  return !('key' in event) || ((event.key === 'Enter' || event.key === ' ') && event.target === event.currentTarget)
}
