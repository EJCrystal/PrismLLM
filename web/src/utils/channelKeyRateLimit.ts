import type { ChannelKeyDailyUsage, ChannelKeyRateLimit, ChannelKeyRateLimitRequest } from '../types/api'
import { normalizeDecimalText } from './decimalInput'
import { formatTokensCompact } from './format'

export const DEFAULT_CHANNEL_KEY_RATE_LIMIT: Readonly<ChannelKeyRateLimit> = Object.freeze({
  enabled: false,
  requestsPerMinute: null,
  maxConcurrentRequests: null,
  dailyRequestLimit: null,
  dailyTokenLimit: null,
  dailyUsdLimit: null,
  dailyResetTimezone: 'UTC',
  dailyResetTime: '00:00',
})

export type ChannelKeyRateLimitDraft = Omit<
  ChannelKeyRateLimit,
  'requestsPerMinute' | 'maxConcurrentRequests' | 'dailyRequestLimit' | 'dailyTokenLimit' | 'dailyUsdLimit'
> & {
  requestsPerMinute: number | string | null
  maxConcurrentRequests: number | string | null
  dailyRequestLimit: number | string | null
  dailyTokenLimit: number | string | null
  dailyUsdLimit: number | string | null
}

export function normalizeChannelKeyRateLimit(rule: unknown = {}): ChannelKeyRateLimitDraft & Record<string, unknown> {
  const source = (rule && typeof rule === 'object' ? rule : {}) as Record<string, unknown>
  return {
    ...source,
    enabled: source.enabled === true,
    requestsPerMinute: optionalNumber(source.requestsPerMinute),
    maxConcurrentRequests: optionalNumber(source.maxConcurrentRequests),
    dailyRequestLimit: optionalNumber(source.dailyRequestLimit),
    dailyTokenLimit: optionalNumber(source.dailyTokenLimit),
    dailyUsdLimit: optionalDecimal(source.dailyUsdLimit),
    dailyResetTimezone: optionalResetText(source.dailyResetTimezone, 'UTC'),
    dailyResetTime: optionalResetText(source.dailyResetTime, '00:00'),
  }
}

export function validateChannelKeyRateLimit(rule: unknown = {}): ChannelKeyRateLimit & Record<string, unknown> {
  const normalized = normalizeChannelKeyRateLimit(rule)
  const requestsPerMinute = validateOptionalInteger(
    normalized.requestsPerMinute,
    1,
    1_000_000,
    '每分钟请求数必须是 1..1000000 的整数',
  )
  const maxConcurrentRequests = validateOptionalInteger(
    normalized.maxConcurrentRequests,
    1,
    100_000,
    '最大并发请求数必须是 1..100000 的整数',
  )
  const dailyRequestLimit = validateOptionalCount(normalized.dailyRequestLimit, '每日请求数上限')
  const dailyTokenLimit = validateOptionalCount(normalized.dailyTokenLimit, '每日 token 上限')
  const dailyUsdLimit = validateOptionalDecimal(normalized.dailyUsdLimit)
  const dailyResetTimezone = validateResetTimezone(String(normalized.dailyResetTimezone ?? ''))
  const dailyResetTime = validateResetTime(String(normalized.dailyResetTime ?? ''))
  if (
    normalized.enabled &&
    requestsPerMinute === null &&
    maxConcurrentRequests === null &&
    dailyRequestLimit === null &&
    dailyTokenLimit === null &&
    dailyUsdLimit === null
  ) {
    throw new Error('启用限流时至少填写每分钟请求数、最大并发请求数或任一每日上限')
  }
  return {
    ...normalized,
    requestsPerMinute,
    maxConcurrentRequests,
    dailyRequestLimit,
    dailyTokenLimit,
    dailyUsdLimit,
    dailyResetTimezone,
    dailyResetTime,
  }
}

export function buildChannelKeyRateLimitPayload(rule: unknown = {}): ChannelKeyRateLimitRequest {
  const normalized = validateChannelKeyRateLimit(rule)
  return {
    ...normalized,
    requestsPerMinute: normalized.requestsPerMinute,
    maxConcurrentRequests: normalized.maxConcurrentRequests,
    dailyRequestLimit: normalized.dailyRequestLimit,
    dailyTokenLimit: normalized.dailyTokenLimit,
    dailyUsdLimit: normalized.dailyUsdLimit,
    dailyResetTimezone: normalized.dailyResetTimezone || 'UTC',
    dailyResetTime: normalized.dailyResetTime || '00:00',
  }
}

export function channelKeyRateLimitSummary(rule: unknown = {}): string {
  const normalized = normalizeChannelKeyRateLimit(rule)
  const parts: string[] = []
  if (normalized.requestsPerMinute !== null) {
    parts.push(`RPM ${formatNumber(normalized.requestsPerMinute)}`)
  }
  if (normalized.maxConcurrentRequests !== null) {
    parts.push(`并发 ${formatNumber(normalized.maxConcurrentRequests)}`)
  }
  if (normalized.dailyRequestLimit !== null) {
    parts.push(`每日请求 ${formatNumber(normalized.dailyRequestLimit)} 次`)
  }
  if (normalized.dailyTokenLimit !== null) {
    parts.push(`每日 ${formatTokensCompact(normalized.dailyTokenLimit)} token`)
  }
  if (normalized.dailyUsdLimit !== null) {
    parts.push(`每日 $${normalized.dailyUsdLimit}`)
  }
  if (!parts.length) return '未配置，不限流'
  if (
    normalized.dailyRequestLimit !== null ||
    normalized.dailyTokenLimit !== null ||
    normalized.dailyUsdLimit !== null
  ) {
    parts.push(`重置 ${normalized.dailyResetTime || '00:00'}（${normalized.dailyResetTimezone || 'UTC'}）`)
  }
  return normalized.enabled ? parts.join(' · ') : `已关闭（保留 ${parts.join(' · ')}）`
}

/** 当前周期已用的渠道密钥每日用量；仅展示已配置上限的维度。 */
export function channelKeyDailyUsageSummary(rule: unknown = {}, usage?: ChannelKeyDailyUsage | null): string {
  const normalized = normalizeChannelKeyRateLimit(rule)
  if (
    normalized.dailyRequestLimit === null &&
    normalized.dailyTokenLimit === null &&
    normalized.dailyUsdLimit === null
  ) return ''
  const current = usage || { requests: 0, tokens: 0, usdCost: '0' }
  const parts: string[] = []
  if (normalized.dailyRequestLimit !== null) {
    parts.push(`请求 ${formatNumber(current.requests)} / ${formatNumber(normalized.dailyRequestLimit)} 次`)
  }
  if (normalized.dailyTokenLimit !== null) {
    parts.push(`token ${formatTokensCompact(current.tokens)} / ${formatTokensCompact(normalized.dailyTokenLimit)}`)
  }
  if (normalized.dailyUsdLimit !== null) {
    parts.push(`$${current.usdCost ?? '0'} / ${normalized.dailyUsdLimit}`)
  }
  return `本周期已用：${parts.join(' · ')}`
}

function optionalNumber(value: unknown): number | string | null {
  if (value === '' || value === null || value === undefined) return null
  const number = Number(value)
  return Number.isFinite(number) ? number : String(value)
}

function optionalDecimal(value: unknown): number | string | null {
  return normalizeDecimalText(value)
}

function optionalResetText(value: unknown, fallback: string): string {
  if (value === null || value === undefined) return fallback
  return String(value).trim()
}

function validateOptionalInteger(
  value: number | string | null,
  min: number,
  max: number,
  message: string,
): number | null {
  if (value === null) return null
  const number = Number(value)
  if (!Number.isInteger(number) || number < min || number > max) throw new Error(message)
  return number
}

function validateOptionalCount(value: number | string | null, label: string): number | null {
  if (value === null) return null
  const number = Number(value)
  if (!Number.isSafeInteger(number) || number < 0) throw new Error(`${label}必须是非负整数`)
  return number
}

function validateOptionalDecimal(value: number | string | null): string | null {
  const text = normalizeDecimalText(value)
  if (text === null) return null
  if (!/^\d+(?:\.\d{1,8})?$/.test(text)) throw new Error('每日费用上限必须是非负数字，最多 8 位小数')
  const integerDigits = text.split('.')[0].replace(/^0+(?=\d)/, '')
  if (integerDigits.length > 10) throw new Error('每日费用上限必须小于 10000000000')
  return text
}

function validateResetTimezone(value: string): string {
  const text = value.trim()
  if (!text) return ''
  if (text.length > 64) throw new Error('每日重置时区名称不能超过 64 个字符')
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: text }).format(new Date())
  } catch {
    throw new Error('每日重置时区无效')
  }
  return text
}

function validateResetTime(value: string): string {
  const text = value.trim()
  if (!text) return ''
  if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(text)) throw new Error('每日重置时间必须是 HH:mm 格式')
  return text
}

function formatNumber(value: unknown): string {
  return Number(value).toLocaleString('zh-CN')
}
