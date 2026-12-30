import type { ClientKey, ClientKeyRequest } from '../types/api'
import { normalizeDecimalText, usdUnits } from './decimalInput'
import { formatTime, formatTokensCompact } from './format'

export interface ClientKeyFormDraft {
  name: string
  enabled: boolean
  dailyTokenLimit: number | string | null
  dailyUsdLimit: number | string | null
  dailyRequestLimit: number | string | null
  dailyResetTimezone: string | null
  dailyResetTime: string | null
  maxConcurrentRequests: number | string | null
  requestsPerMinute: number | string | null
}

export function buildClientKeyPayload(form: ClientKeyFormDraft, expiresAt: number | null): ClientKeyRequest {
  return {
    name: form.name.trim(),
    enabled: form.enabled,
    expiresAt,
    dailyTokenLimit: optionalInteger(form.dailyTokenLimit),
    dailyUsdLimit: normalizeDecimalText(form.dailyUsdLimit),
    dailyRequestLimit: optionalInteger(form.dailyRequestLimit),
    dailyResetTimezone: optionalText(form.dailyResetTimezone),
    dailyResetTime: optionalText(form.dailyResetTime),
    maxConcurrentRequests: optionalInteger(form.maxConcurrentRequests),
    requestsPerMinute: optionalInteger(form.requestsPerMinute),
  }
}

export function quotaSummary(key: ClientKey): string {
  const quotas: string[] = []
  if (key.dailyTokenLimit != null) {
    const usedTokens = key.quotaUsage?.dailyTokens ?? 0
    // 紧凑显示会掩盖临界差值；用原始数值标出已达上限，避免 1.996B 与 2.004B 都显示为 2B / 2B。
    const exhausted = usedTokens >= key.dailyTokenLimit ? '（已达上限）' : ''
    quotas.push(`${formatTokensCompact(usedTokens)} / ${formatTokensCompact(key.dailyTokenLimit)} token${exhausted}`)
  }
  if (key.dailyRequestLimit != null) {
    const usedRequests = key.quotaUsage?.dailyRequests ?? 0
    const exhausted = usedRequests >= key.dailyRequestLimit ? '（已达上限）' : ''
    quotas.push(`${usedRequests} / ${key.dailyRequestLimit} 次${exhausted}`)
  }
  if (key.dailyUsdLimit != null) {
    quotas.push(`$${key.quotaUsage?.dailyUsdCost ?? '0'} / ${key.dailyUsdLimit}`)
  }
  if (key.requestsPerMinute != null) {
    quotas.push(`${key.quotaUsage?.currentMinuteRequests ?? 0} / ${key.requestsPerMinute} 次/分钟`)
  }
  return quotas.length ? quotas.join(' · ') : '未设置限额'
}

/** 基于当前账期已消耗的比例作线性估算，跨夏令时按实际重置时间截断。 */
export function quotaForecast(key: ClientKey): string {
  const usage = key.quotaUsage
  if (!key.enabled || key.revokedAt != null || !usage) return ''
  const { sampledAt, periodStart, nextResetAt } = usage
  if (sampledAt == null || periodStart == null || nextResetAt == null || sampledAt >= nextResetAt) return ''
  const elapsed = sampledAt - periodStart
  const budgets = [
    { label: 'Token', used: usage.dailyTokens, limit: key.dailyTokenLimit },
    { label: '请求', used: usage.dailyRequests, limit: key.dailyRequestLimit },
    { label: '费用', used: usdUnits(usage.dailyUsdCost), limit: usdUnits(key.dailyUsdLimit) },
  ]
  let earliest = Math.min(nextResetAt, key.expiresAt ?? nextResetAt)
  let hint = ''
  for (const { label, used, limit } of budgets) {
    if (limit == null || used == null || (typeof used === 'number' && !Number.isFinite(used))) continue
    if (used >= limit) return label + '额度已用尽'
    if (used <= 0 || elapsed < 60_000) continue
    // 金额按整数单位比较后，再用近似比例估算时间。临界值舍入到 1 时仍有剩余额度。
    const fraction = Number(used) / Number(limit)
    const projected = periodStart + elapsed / fraction
    if (projected < earliest) {
      earliest = projected
      const percent = fraction > 0.999 ? '>99.9%' : (fraction * 100).toFixed(1) + '%'
      hint = label + '已用 ' + percent + '，按本期均速预计 ' + formatTime(projected) + ' 用尽'
    }
  }
  return hint
}

/** 每日额度重置规则；仅在设置了至少一项每日上限时展示。 */
export function dailyResetSummary(key: ClientKey): string {
  if (key.dailyTokenLimit == null && key.dailyUsdLimit == null && key.dailyRequestLimit == null) return ''
  return `每日 ${key.dailyResetTime || '00:00'}（${key.dailyResetTimezone || 'UTC'}）重置`
}

/** 实时并发占用；配置了并发上限时同时展示上限。 */
export function concurrencySummary(key: ClientKey, concurrentRequests = key.quotaUsage?.concurrentRequests ?? 0): string {
  return key.maxConcurrentRequests != null
    ? `并发 ${concurrentRequests} / ${key.maxConcurrentRequests}`
    : `在途 ${concurrentRequests}`
}

function optionalInteger(value: unknown): number | null {
  const text = String(value ?? '').trim()
  return text ? Number(text) : null
}

function optionalText(value: unknown): string | null {
  const text = String(value ?? '').trim()
  return text || null
}
