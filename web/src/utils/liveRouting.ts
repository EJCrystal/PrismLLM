import type { RoutingLiveCandidate, RoutingLiveTrace } from '../types/api'
import { cooldownReasonLabel, formatCooldownRemaining } from './cooldown'
import { cancellationLabel } from './errorMessage'
import { skipReasonLabel } from './requestLogDisplay'

export type LiveTraceTone = 'active' | 'success' | 'warning' | 'danger' | 'muted'

export interface LiveStatus {
  label: string
  tone: LiveTraceTone
  detail: string
}

export function liveCandidateKey(item: Pick<RoutingLiveCandidate, 'channelId' | 'credentialId' | 'upstreamModel'>): string {
  return `${item.channelId}|${item.credentialId}|${item.upstreamModel}`
}

export function liveTraceActive(trace: Pick<RoutingLiveTrace, 'state' | 'finishedAt'>): boolean {
  return trace.finishedAt == null || trace.state === 'routing' || trace.state === 'attempting' || trace.state === 'streaming'
}

export function liveTraceOutcome(trace: Pick<RoutingLiveTrace, 'state' | 'finishedAt' | 'statusCode' | 'errorCode' | 'attempts'>): 'active' | 'success' | 'recovered' | 'failed' | 'cancelled' {
  if (liveTraceActive(trace)) return 'active'
  if (cancellationLabel(trace.errorCode, trace.statusCode, trace.state)) return 'cancelled'
  if (trace.state === 'failed' || (trace.statusCode ?? 0) >= 400 || trace.errorCode) return 'failed'
  const failedAttempts = trace.attempts.filter(attempt => attempt.state === 'failed' || (attempt.statusCode ?? 0) >= 400 || attempt.errorCode)
  if (failedAttempts.length > 0 || trace.attempts.length > 1) return 'recovered'
  return 'success'
}

export function liveTraceStatusLabel(trace: Pick<RoutingLiveTrace, 'state' | 'finishedAt' | 'statusCode' | 'errorCode' | 'attempts'>): string {
  const outcome = liveTraceOutcome(trace)
  if (outcome === 'active') return trace.state === 'routing' ? '正在路由' : '回答中'
  if (outcome === 'cancelled') return '已取消'
  if (outcome === 'recovered') return '重试成功'
  if (outcome === 'failed') return '失败'
  return '成功'
}

/** 根据实际尝试和路由快照解释路径，不从评分推测跳过原因或显示凭据名称。 */
export function liveTraceDiagnosis(trace: RoutingLiveTrace): string {
  const parts: string[] = []
  const first = trace.attempts[0]
  const matches = (attempt: typeof first) => (candidate: typeof trace.candidates[number]) =>
    candidate.channelId === attempt.channelId && candidate.credentialId === attempt.credentialId && candidate.upstreamModel === attempt.upstreamModel
  const fallback = (attempt: typeof first) => trace.fallbackCandidates?.some(matches(attempt))
  const rank = first && !fallback(first) ? (trace.candidates ?? []).findIndex(matches(first)) : -1
  if (rank >= 0) parts.push('首试常规候选第 ' + (rank + 1) + ' 位')
  if (trace.skipped.length) {
    const reasons = [...new Set(trace.skipped.map(skip => skipReasonLabel(skip.reason)).filter(Boolean))]
    parts.push('跳过 ' + trace.skipped.length + ' 次' + (reasons.length ? '（' + reasons.slice(0, 2).join('、') + (reasons.length > 2 ? '等' : '') + '）' : ''))
  }
  const switches = trace.attempts.filter(attempt => attempt.failoverFromIndex != null || attempt.failoverReason).length
  if (switches) parts.push('故障切换 ' + switches + ' 次')
  else if (trace.attempts.length > 1) parts.push('尝试 ' + trace.attempts.length + ' 次')
  if (trace.attempts.some(fallback)) {
    parts.push('使用冷却兜底')
  }
  if (!first && !liveTraceActive(trace)) parts.push('未发起上游调用')
  parts.push(trace.state === 'attempting' ? '正在请求上游' : liveTraceStatusLabel(trace))
  return parts.join('，') + '。'
}

export function liveTraceTone(trace: Pick<RoutingLiveTrace, 'state' | 'finishedAt' | 'statusCode' | 'errorCode' | 'attempts'>): LiveTraceTone {
  const outcome = liveTraceOutcome(trace)
  if (outcome === 'active') return 'active'
  if (outcome === 'failed') return 'danger'
  if (outcome === 'cancelled') return 'warning'
  return 'success'
}

export function liveTraceElapsed(trace: Pick<RoutingLiveTrace, 'state' | 'finishedAt' | 'startedAt' | 'elapsedMs'>, now: number): number {
  if (liveTraceActive(trace)) return Math.max(0, now - trace.startedAt)
  return Math.max(0, trace.elapsedMs)
}

export function liveTraceSpeed(trace: Pick<RoutingLiveTrace, 'state' | 'finishedAt' | 'startedAt' | 'elapsedMs' | 'firstTokenMs' | 'outputTokens' | 'tokensPerSecond'>, now: number): number | null {
  if (trace.tokensPerSecond != null && Number.isFinite(trace.tokensPerSecond) && trace.tokensPerSecond > 0) {
    return trace.tokensPerSecond
  }
  const output = trace.outputTokens
  if (output == null || output <= 0) return null
  const elapsed = liveTraceElapsed(trace, now)
  const generation = Math.max(1, elapsed - (trace.firstTokenMs ?? 0))
  return generation > 0 ? output * 1000 / generation : null
}

export function liveCandidateState(candidate: Pick<RoutingLiveCandidate, 'state' | 'lastStatusCode' | 'lastErrorCode'>): string {
  if (candidate.state === 'failed' && cancellationLabel(candidate.lastErrorCode, candidate.lastStatusCode)) return 'cancelled'
  return candidate.state
}

export function liveCandidateStatus(candidate: Pick<RoutingLiveCandidate, 'state' | 'activeRequests' | 'cooldownUntil' | 'cooldownReason' | 'skipReason' | 'lastStatusCode' | 'lastErrorCode'>, now: number): LiveStatus {
  if (candidate.activeRequests > 0 || candidate.state === 'active') {
    return { label: '回答中', tone: 'active', detail: candidate.activeRequests > 1 ? `${candidate.activeRequests} 个在途` : '' }
  }
  if (candidate.cooldownUntil != null && candidate.cooldownUntil > now) {
    const remaining = formatCooldownRemaining(candidate.cooldownUntil, now)
    const reason = cooldownReasonLabel(candidate.cooldownReason)
    return {
      label: '冷却中',
      tone: 'warning',
      detail: [remaining, reason].filter(Boolean).join(' · '),
    }
  }
  if (candidate.state === 'skipped') {
    return { label: '已跳过', tone: 'warning', detail: skipReasonLabel(candidate.skipReason) || '' }
  }
  if (liveCandidateState(candidate) === 'cancelled') {
    return { label: '已取消', tone: 'warning', detail: cancellationLabel(candidate.lastErrorCode, candidate.lastStatusCode) }
  }
  if (candidate.state === 'failed') {
    const detail = [
      candidate.lastStatusCode != null ? `HTTP ${candidate.lastStatusCode}` : '',
      candidate.lastErrorCode || '',
    ].filter(Boolean).join(' · ')
    return { label: '最近失败', tone: 'danger', detail }
  }
  if (candidate.state === 'success') return { label: '可用', tone: 'success', detail: '' }
  if (candidate.state === 'unrouted') return { label: '未纳入路由', tone: 'muted', detail: '支持此模型，未参与当前路由' }
  return { label: '空闲', tone: 'muted', detail: '' }
}

export function formatLiveDuration(ms: number | null | undefined): string {
  if (ms == null || !Number.isFinite(ms)) return '—'
  const value = Math.max(0, ms)
  if (value < 1000) return `${Math.round(value)} ms`
  if (value < 60_000) {
    const seconds = value / 1000
    return `${seconds >= 10 ? Math.round(seconds) : seconds.toFixed(1).replace(/\.0$/, '')} 秒`
  }
  const totalSeconds = Math.floor(value / 1000)
  const minutes = Math.floor(totalSeconds / 60)
  const seconds = totalSeconds % 60
  if (minutes < 60) return seconds ? `${minutes} 分 ${seconds} 秒` : `${minutes} 分`
  const hours = Math.floor(minutes / 60)
  const restMinutes = minutes % 60
  return restMinutes ? `${hours} 小时 ${restMinutes} 分` : `${hours} 小时`
}

export function formatLiveBytes(bytes: number | null | undefined): string {
  if (bytes == null || !Number.isFinite(bytes)) return '0 B'
  const value = Math.max(0, bytes)
  if (value < 1024) return `${Math.round(value)} B`
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KiB`
  return `${(value / (1024 * 1024)).toFixed(1)} MiB`
}

export function formatLiveTokens(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return '—'
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1)}M`
  if (value >= 10_000) return `${(value / 1000).toFixed(1)}K`
  return String(Math.round(value))
}

export function formatLiveSpeed(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value) || value <= 0) return ''
  const rounded = value >= 1000 ? `${(value / 1000).toFixed(1)}K` : String(Math.round(value))
  return `≈ ${rounded} token/秒`
}

export function formatLiveRelative(timestamp: number | null | undefined, now: number): string {
  if (timestamp == null || !Number.isFinite(timestamp)) return ''
  const diff = Math.max(0, now - timestamp)
  if (diff < 1000) return '刚刚'
  if (diff < 60_000) return `${Math.floor(diff / 1000)} 秒前`
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`
  if (diff < 86_400_000) return `${Math.floor(diff / 3_600_000)} 小时前`
  return new Date(timestamp).toLocaleDateString('zh-CN', { month: 'numeric', day: 'numeric' })
}

export function maskLiveName(value: string | null | undefined, masked: boolean): string {
  const text = (value ?? '').trim()
  if (!text) return masked ? '••••' : '未命名'
  if (!masked) return text
  const at = text.indexOf('@')
  if (at > 0) {
    const local = text.slice(0, at)
    const visible = local.length <= 2 ? local.slice(0, 1) : local.slice(0, 2)
    return `${visible}•••@${text.slice(at + 1)}`
  }
  if (text.length <= 4) return '••••'
  return `${text.slice(0, 2)}••••${text.slice(-2)}`
}

export function liveSourceKey(trace: Pick<RoutingLiveTrace, 'clientKeyId' | 'clientKeyName'>): string {
  return trace.clientKeyId ? `key:${trace.clientKeyId}` : `anon:${trace.clientKeyName || 'anonymous'}`
}

export function liveSourceName(trace: Pick<RoutingLiveTrace, 'clientKeyId' | 'clientKeyName'>, masked: boolean): string {
  const name = trace.clientKeyName || (trace.clientKeyId ? '调用方密钥' : '直连调用方')
  return maskLiveName(name, masked)
}

export function liveAttemptTone(attempt: Pick<RoutingLiveTrace['attempts'][number], 'state' | 'statusCode' | 'errorCode'>): LiveTraceTone {
  if (attempt.state === 'active') return 'active'
  if (cancellationLabel(attempt.errorCode, attempt.statusCode, attempt.state)) return 'warning'
  if (attempt.state === 'failed' || (attempt.statusCode ?? 0) >= 400 || attempt.errorCode) return 'danger'
  return 'success'
}
