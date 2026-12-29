export function reasoningModeLabel(mode: string | null | undefined): string | null {
  switch (mode) {
    case 'standard': return 'Standard'
    case 'ultra': return 'Ultra'
    case 'persistent': return 'Persistent'
    default: return null
  }
}

export function reasoningEffortLabel(value: string | null | undefined): string {
  const normalized = String(value ?? '').trim().toLowerCase()
  return normalized || 'none'
}

export interface TokenUsageInput {
  usageKnown?: boolean
  upstreamAttempts?: number | null
  channelId?: string | null
  upstreamModel?: string | null
}

export function tokenUsageState(log: TokenUsageInput | null | undefined): 'known' | 'unknown' | 'no-request' {
  if (log?.usageKnown === true) return 'known'
  const attempts = Number(log?.upstreamAttempts)
  if (attempts > 0 || (log?.channelId && log?.upstreamModel)) return 'unknown'
  return 'no-request'
}

export function tokenUsageLabel(log: TokenUsageInput | null | undefined): string {
  return tokenUsageState(log) === 'no-request' ? '无请求' : '未知'
}

const PROTOCOL_LABELS: Record<string, string> = {
  chat_completions: 'Chat Completions',
  responses: 'Responses',
  messages: 'Messages',
  gemini: 'Gemini',
}

export function protocolLabel(value: string | null | undefined): string {
  const normalized = String(value ?? '').trim()
  if (!normalized) return '—'
  return PROTOCOL_LABELS[normalized] || normalized
}

export interface ProtocolEndpointInfo {
  value: string
  label: string
  shortName: string
  apiFormat: string
  endpointPath: string
  known: boolean
}

interface ProtocolEndpointDefinition {
  label: string
  shortName: string
  apiFormat: string
  endpointPath: string
}

const PROTOCOL_ENDPOINTS: Record<string, ProtocolEndpointDefinition> = {
  chat_completions: {
    label: 'OpenAI Chat Completions',
    shortName: 'Chat',
    apiFormat: 'openai/chat_completions',
    endpointPath: '/v1/chat/completions',
  },
  responses: {
    label: 'OpenAI Responses',
    shortName: 'Responses',
    apiFormat: 'openai/responses',
    endpointPath: '/v1/responses',
  },
  messages: {
    label: 'Anthropic Messages',
    shortName: 'Messages',
    apiFormat: 'anthropic/messages',
    endpointPath: '/v1/messages',
  },
  gemini: {
    label: 'Google Gemini',
    shortName: 'Gemini',
    apiFormat: 'gemini/contents',
    endpointPath: '/v1beta/models/{model}:generateContent',
  },
}

export function protocolEndpoint(value: string | null | undefined, stream?: boolean | null): ProtocolEndpointInfo {
  const normalized = String(value ?? '').trim()
  if (!Object.hasOwn(PROTOCOL_ENDPOINTS, normalized)) {
    const label = protocolLabel(normalized)
    return { value: normalized, label, shortName: label, apiFormat: label, endpointPath: '', known: false }
  }
  const definition = PROTOCOL_ENDPOINTS[normalized]
  const endpointPath = normalized === 'gemini' && stream
    ? '/v1beta/models/{model}:streamGenerateContent?alt=sse'
    : definition.endpointPath
  return { value: normalized, ...definition, endpointPath, known: true }
}

export interface ProtocolConversionInfo {
  converted: boolean
  inbound: ProtocolEndpointInfo
  outbound: ProtocolEndpointInfo | null
  title: string
}

export function effectiveProtocolEndpoint(info: ProtocolConversionInfo): ProtocolEndpointInfo {
  if (!info.inbound.value && info.outbound) {
    return info.outbound
  }
  return info.inbound
}

export function protocolConversion(
  inbound: string | null | undefined,
  outbound: string | null | undefined,
  stream?: boolean | null,
  upstreamAttempts?: number | null,
): ProtocolConversionInfo {
  const from = protocolEndpoint(inbound, stream)
  const to = String(outbound ?? '').trim() ? protocolEndpoint(outbound, stream) : null
  if (!from.value) {
    const outboundReason = to ? to.label : ((upstreamAttempts ?? 0) > 0 ? '出站协议未知' : '未发起上游请求')
    return {
      converted: false,
      inbound: from,
      outbound: to,
      title: to
        ? `入站协议：未知\n出站协议：${to.label}（${to.apiFormat}）`
        : `入站协议：未知\n出站协议：未知（${outboundReason}）`,
    }
  }
  if (!to) {
    const outboundReason = (upstreamAttempts ?? 0) > 0 ? '出站协议未知' : '未发起上游请求'
    return {
      converted: false,
      inbound: from,
      outbound: null,
      title: `入站协议：${from.label}（${from.apiFormat}）\n出站协议：未知（${outboundReason}）`,
    }
  }
  if (from.value === to.value) {
    return {
      converted: false,
      inbound: from,
      outbound: to,
      title: `入站 / 出站协议一致，透传未转换（${to.apiFormat}）`,
    }
  }
  return {
    converted: true,
    inbound: from,
    outbound: to,
    title: `入站协议：${from.label}（${from.apiFormat}）\n出站协议：已由入站协议转换（${to.apiFormat}）`,
  }
}

export interface ReportedModelAttemptInput {
  channelId?: string | null
  channelKeyId?: string | null
  upstreamModel?: string | null
  upstreamReportedModel?: string | null
  skipped?: boolean
}

export interface ReportedModelLogInput {
  channelId?: string | null
  channelKeyId?: string | null
  upstreamModel?: string | null
  attempts?: ReportedModelAttemptInput[] | null
}

export interface ReportedModelStatus {
  state: 'match' | 'mismatch' | 'unknown'
  reportedModel: string | null
}

/** Resolve the final route's report so retries from other channels cannot mislabel the summary row. */
export function reportedModelStatus(log: ReportedModelLogInput | null | undefined): ReportedModelStatus | null {
  const channelId = String(log?.channelId ?? '').trim()
  const upstreamModel = String(log?.upstreamModel ?? '').trim()
  if (!channelId || !upstreamModel) return null

  const attempt = [...(log?.attempts ?? [])].reverse().find((candidate) =>
    !candidate.skipped &&
    candidate.channelId === channelId &&
    (log?.channelKeyId == null || candidate.channelKeyId === log.channelKeyId) &&
    String(candidate.upstreamModel ?? '').trim() === upstreamModel,
  )
  if (!attempt) return { state: 'unknown', reportedModel: null }

  const reportedModel = String(attempt.upstreamReportedModel ?? '').trim() || null
  if (!reportedModel) return { state: 'unknown', reportedModel: null }

  const normalize = (value: string) => value.replace(/\s+/g, ' ')
  return {
    state: normalize(reportedModel) === normalize(upstreamModel) ? 'match' : 'mismatch',
    reportedModel,
  }
}

export interface AttemptDisplayInput {
  statusCode?: number | null
  upstreamErrorStatusCode?: number | null
  errorCode?: string | null
  upstreamErrorCode?: string | null
  errorMessage?: string | null
  committed?: boolean
  retryable?: boolean
  skipped?: boolean
  skipReason?: string | null
  failoverFromIndex?: number | null
  failoverReason?: string | null
  elapsedMs?: number | null
}

export function summarizeAttemptTimings(attempts: AttemptDisplayInput[]) {
  const calls = attempts.filter(attempt => !attempt.skipped)
  const durations = calls.map(attempt => attempt.elapsedMs).filter((duration): duration is number =>
    duration != null && Number.isFinite(duration) && duration >= 0,
  )
  return {
    recordedMs: durations.reduce((total, duration) => total + duration, 0),
    maxMs: durations.reduce((longest, duration) => Math.max(longest, duration), 0),
    measuredCount: durations.length,
    callCount: calls.length,
  }
}

export function attemptDurationPercent(attempt: AttemptDisplayInput, maxMs: number): number | null {
  const duration = attempt.elapsedMs
  if (attempt.skipped || duration == null || !Number.isFinite(duration) || duration < 0) return null
  return maxMs > 0 ? Math.min(100, duration / maxMs * 100) : 0
}

const SKIP_REASON_LABELS: Record<string, string> = {
  cooldown: '冷却中',
  key_rate_limit_rpm: '密钥 RPM 限流',
  key_rate_limit_concurrency: '密钥并发已满',
  key_rate_limit_daily_requests: '密钥每日请求上限',
  key_rate_limit_daily_tokens: '密钥每日 token 上限',
  key_rate_limit_daily_usd: '密钥每日 USD 上限',
  key_disabled: '密钥已停用',
  key_pending_outcome: '密钥停用结果待同步',
  key_quota_settlement_pending: '密钥用量结算待恢复',
  key_probe_busy: '密钥探测进行中',
  protocol_conversion_unsupported: '协议转换不支持',
  // 历史 OAuth 订阅跳过原因（仅兼容旧请求日志回显）
  oauth_window: '订阅账号窗口已用尽',
  oauth_concurrency: '订阅账号并发已满',
  oauth_cooldown: '订阅账号限流冷却中',
}

const SKIP_REASON_RESULT_LABELS: Record<string, string> = {
  cooldown: '冷却',
  key_rate_limit_rpm: '密钥 RPM 限流',
  key_rate_limit_concurrency: '密钥并发已满',
  key_rate_limit_daily_requests: '密钥每日请求上限',
  key_rate_limit_daily_tokens: '密钥每日 token 上限',
  key_rate_limit_daily_usd: '密钥每日 USD 上限',
  key_disabled: '密钥已停用',
  key_pending_outcome: '密钥停用待同步',
  key_quota_settlement_pending: '密钥结算待恢复',
  key_probe_busy: '密钥探测中',
  protocol_conversion_unsupported: '协议转换不支持',
  // 历史 OAuth 订阅跳过原因（仅兼容旧请求日志回显）
  oauth_window: '订阅账号窗口已用尽',
  oauth_concurrency: '订阅账号并发已满',
  oauth_cooldown: '订阅账号限流冷却中',
}

const FAILOVER_REASON_LABELS: Record<string, string> = {
  upstream_error: '上游错误',
  upstream_timeout: '上游超时',
  upstream_unreachable: '无法连接上游',
  upstream_empty_stream: '上游空流',
  stream_interrupted: '上游流中断',
  stream_timeout: '上游流超时',
  rate_limit_error: '上游限流',
  protocol_conversion_failed: '协议转换失败',
}

export function skipReasonLabel(value: string | null | undefined): string {
  const normalized = String(value ?? '').trim()
  if (!normalized) return ''
  return SKIP_REASON_LABELS[normalized] || normalized
}

export function attemptHasError(attempt: AttemptDisplayInput | null | undefined): boolean {
  if (attempt?.skipped) return false
  return Boolean(attempt?.errorCode || (attempt?.statusCode ?? 0) >= 400 || (attempt?.upstreamErrorStatusCode ?? 0) >= 400)
}

export interface RequestLogOutcomeInput {
  outcome?: 'success' | 'recovered' | 'failed' | 'cancelled' | 'other'
  statusCode: number
  errorCode?: string | null
  upstreamErrorCode?: string | null
  upstreamAttempts?: number | null
  attempts?: AttemptDisplayInput[] | null
}

export function requestLogOutcome(log: RequestLogOutcomeInput): NonNullable<RequestLogOutcomeInput['outcome']> {
  if (log.outcome) return log.outcome
  if (log.statusCode === 499 || log.errorCode === 'client_disconnect' || log.errorCode === 'client_cancelled') return 'cancelled'
  if (log.statusCode >= 400 || log.errorCode || log.upstreamErrorCode) return 'failed'
  if (log.statusCode < 200 || log.statusCode >= 300) return 'other'
  if ((log.upstreamAttempts ?? 0) > 1 || (log.attempts?.filter(attempt => !attempt.skipped).length ?? 0) > 1 || log.attempts?.some(attemptHasError)) return 'recovered'
  return 'success'
}

export function requestLogTone(log: RequestLogOutcomeInput): 'danger' | 'warning' | 'recovered' | null {
  const outcome = requestLogOutcome(log)
  if (outcome === 'cancelled') return 'warning'
  if (outcome === 'failed') return log.statusCode >= 400 && log.statusCode < 500 ? 'warning' : 'danger'
  if (outcome === 'recovered') return 'recovered'
  return null
}

export function requestLogStatusLabel(log: RequestLogOutcomeInput): string {
  if (log.errorCode === 'client_disconnect') return '客户端断开'
  if (log.errorCode === 'client_cancelled') return '客户端取消'
  if (requestLogOutcome(log) === 'cancelled') return '取消或断开'
  const tone = requestLogTone(log)
  if (tone === 'recovered') return '重试成功'
  if (tone === 'danger') return '请求失败'
  if (tone === 'warning') return '请求异常'
  return ''
}

export function attemptResultLabel(attempt: AttemptDisplayInput | null | undefined, hasFollowingAttempt = false): string {
  if (!attempt) return '—'
  if (attempt.skipped) {
    const label = SKIP_REASON_RESULT_LABELS[String(attempt.skipReason ?? '').trim()]
    return label ? `跳过（${label}）` : '路由跳过'
  }
  if (attempt.errorCode === 'client_disconnect') return '客户端断开'
  if (attempt.errorCode === 'client_cancelled') return '客户端取消'
  // 缺少状态码只说明没收到响应：连接失败与超时前都已发出请求，不能一律判为未到达上游。
  if (attempt.statusCode == null && attempt.errorCode) {
    return attempt.errorCode === 'upstream_unreachable' ? '未连接到上游' : '未收到上游响应'
  }
  if (attemptHasError(attempt)) return hasFollowingAttempt ? '失败，已切换' : '失败，终止'
  return attempt.committed ? '成功' : '完成'
}

export function attemptFailureReason(attempt: AttemptDisplayInput | null | undefined): string {
  if (!attempt) return '—'
  if (attempt.skipped) return skipReasonLabel(attempt.skipReason) || '路由跳过'
  return attempt.errorMessage || attempt.upstreamErrorCode || attempt.errorCode || '—'
}

export function failoverReasonLabel(value: string | null | undefined): string {
  const normalized = String(value ?? '').trim()
  if (!normalized) return ''
  return FAILOVER_REASON_LABELS[normalized] || normalized
}

export function attemptFailoverLabel(attempt: AttemptDisplayInput | null | undefined): string {
  if (!attempt || attempt.skipped || attempt.failoverFromIndex == null && !attempt.failoverReason) return ''
  const from = attempt.failoverFromIndex != null ? '#' + attempt.failoverFromIndex : '上一候选'
  const reason = failoverReasonLabel(attempt.failoverReason)
  return reason ? '故障切换自 ' + from + ' · ' + reason : '故障切换自 ' + from
}

export function hasFollowingAttempt(attempts: AttemptDisplayInput[], attemptIndex: number): boolean {
  return attempts.slice(attemptIndex + 1).some(attempt => !attempt.skipped)
}

export function summarizeRouteTrace(attempts: AttemptDisplayInput[]) {
  const calls = attempts.filter(attempt => !attempt.skipped)
  const failoverCount = calls.reduce((count, attempt, index) => {
    if (!attemptHasError(attempt)) return count
    return count + (calls.slice(index + 1).length > 0 ? 1 : 0)
  }, 0)
  return {
    callCount: calls.length,
    skippedCount: attempts.length - calls.length,
    failoverCount,
  }
}
