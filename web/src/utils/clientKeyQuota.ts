import type { ClientKey, ClientKeyRequest } from '../types/api'
import { normalizeDecimalText } from './decimalInput'
import { formatTokensCompact } from './format'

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
