export type ProtocolId = 'chat_completions' | 'responses' | 'messages' | 'gemini'

export type ModelRouteCredentialType = 'static'

/** A credential is ordered once, even when it supports several upstream aliases. */
export interface ModelRouteIdentity {
  channelId: string
  credentialType: ModelRouteCredentialType
  credentialId: string
}

export interface ModelRouteCredential extends ModelRouteIdentity {
  channelName: string
  credentialName: string
  upstreamModels: string[]
  protocols: string[]
  selectable: boolean
  reason: string | null
  origin?: string
}

export interface ModelRouteSummary {
  modelId: string
  configured: boolean
  mode: string
  source: string
  status: string
  entryCount: number
  availableCount: number
  revision: number
}

export interface ModelRouteListOptions {
  status?: string
  q?: string
  offset?: number
  limit?: number
}

export interface ModelRoutePage {
  items: ModelRouteSummary[]
  total: number
  offset: number
  limit: number
}

export interface ModelRouteDetail {
  modelId: string
  revision: number
  configured: boolean
  mode: string
  source: string
  entries: ModelRouteCredential[]
  manualEntries: ModelRouteCredential[]
  availableCredentials: ModelRouteCredential[]
  matchingRules?: ModelRouteRule[]
  policy?: ModelRoutingPolicy | null
  decision?: ModelRouteDecision | null
}

/** 调用方访问范围使用的紧凑路由选项；不包含凭据名称或明文。 */
export interface ModelRouteAccessEntry extends ModelRouteIdentity {
  selectable: boolean
  reason?: string | null
}

export interface ModelRouteAccessOption {
  modelId: string
  revision: number
  entries: ModelRouteAccessEntry[]
}

export interface ModelRouteAccessOptionsResponse {
  models: ModelRouteAccessOption[]
}

export interface ModelRouteUpdateRequest {
  modelId: string
  expectedRevision: number
  entries: ModelRouteIdentity[]
  mode?: string
}

export interface ModelRoutingSettings {
  autoRouteEnabled: boolean
  schedulerEnabled: boolean
  defaultStrategy: string
  defaultPriorityMode: string
  updatedAt: number
}

export interface ModelRouteSelector {
  type: 'channel' | 'channel_key' | 'channel_tag'
  channelId?: string | null
  keyId?: string | null
  tag?: string | null
}

export interface ModelRouteProfile {
  id: string
  name: string
  revision: number
  selectors: ModelRouteSelector[]
}

export interface ModelRouteRule {
  id: string
  name: string
  enabled: boolean
  priority: number
  matchType: string
  modelPattern: string
  profileId: string
  stop: boolean
  revision: number
}

export interface ModelRoutingPolicy {
  modelId: string
  strategy: string
  priorityMode: string
  topK: number
  revision: number
}

export interface SimulatedRouteEntry {
  channelId: string
  channelName: string
  credentialId: string
  credentialName: string
  upstreamModel: string
  position: number
  historicalSamples: number
  liveSamples: number
}

export interface SimulateModelRouteResponse {
  modelId: string
  strategy: string
  priorityMode: string
  topK: number
  schedulerEnabled: boolean
  respectPriority: boolean
  entries: SimulatedRouteEntry[]
  decision?: ModelRouteDecision | null
}

/** 实时路由候选；只包含路由元数据，不包含请求/响应正文或凭据密文。 */
export interface RoutingLiveCandidate {
  score?: RoutingLiveScore | null
  channelId: string
  channelName: string
  credentialId: string
  credentialName: string
  upstreamModel: string
  protocols: string[]
  position: number
  order: number
  state: 'idle' | 'active' | 'success' | 'failed' | 'skipped' | string
  activeRequests: number
  attempts: number
  lastStatusCode: number | null
  lastErrorCode: string | null
  lastElapsedMs: number | null
  lastFirstTokenMs: number | null
  lastUsedAt: number | null
  tokensPerSecond: number | null
  skipReason: string | null
  cooldownUntil: number | null
  cooldownReason: string | null
  cooldownScope: string | null
}

export interface RoutingLiveRoute {
  modelId: string
  mode: string | null
  routeFingerprint: string | null
  strategy: string | null
  priorityMode: string | null
  schedulerEnabled: boolean | null
  activeRequests: number
  lastUsedAt: number | null
  candidates: RoutingLiveCandidate[]
}

export interface RoutingLiveAttempt {
  index: number
  channelId: string
  channelName: string
  credentialId: string
  credentialName: string
  upstreamModel: string
  upstreamProtocol: string | null
  state: 'active' | 'success' | 'failed' | string
  statusCode: number | null
  errorCode: string | null
  failoverFromIndex: number | null
  failoverReason: string | null
  elapsedMs: number | null
  firstTokenMs: number | null
  outputTokens: number | null
  tokensPerSecond: number | null
  startedAt: number
  finishedAt: number | null
}

export interface RoutingLiveSkip {
  channelId: string
  channelName: string
  credentialId: string
  credentialName: string
  upstreamModel: string
  reason: string
  at: number
}

export interface RoutingLiveTrace {
  seq: number
  traceKey: string
  requestId: string
  startedAt: number
  updatedAt: number
  finishedAt: number | null
  clientKeyId: string | null
  clientKeyName: string | null
  modelId: string
  protocol: string
  stream: boolean
  state: 'routing' | 'attempting' | 'streaming' | 'succeeded' | 'failed' | 'cancelled' | string
  statusCode: number | null
  errorCode: string | null
  failureStage: string | null
  routeMode: string | null
  routeFingerprint: string | null
  strategy: string | null
  priorityMode: string | null
  schedulerEnabled: boolean | null
  elapsedMs: number
  firstTokenMs: number | null
  inputTokens: number | null
  outputTokens: number | null
  totalTokens: number | null
  bytesOut: number
  tokensPerSecond: number | null
  candidates: RoutingLiveTraceCandidate[]
  attempts: RoutingLiveAttempt[]
  skipped: RoutingLiveSkip[]
}

export interface RoutingLiveTraceCandidate {
  score?: RoutingLiveScore | null
  channelId: string
  channelName: string
  credentialId: string
  credentialName: string
  upstreamModel: string
  position: number
  order: number
}

export interface RoutingLiveSnapshot {
  instanceId: string
  sampledAt: number
  activityWindowMs: number
  routes: RoutingLiveRoute[]
  traces: RoutingLiveTrace[]
}

export interface RoutingLiveScore {
  total: number
  success: number
  latency: number
  load: number
  weight: number
  priority: number | null
  samples: number
  liveSamples: number
  successSource: string
  latencySource: string
  groupSize: number
  applied: boolean
  reason: string | null
  sampledAt: number
  stream: boolean
  protocol: string
  strategy: string
  priorityMode: string
}

export interface ModelRouteDecisionSelector {
  type: string
  channelId?: string | null
  keyId?: string | null
  tag?: string | null
  expandedEntries: number
}

export interface ModelRouteDecisionRule {
  id: string
  name: string
  priority: number
  matchType: string
  modelPattern: string
  stop: boolean
  stopped: boolean
  profileId: string
  profileName?: string | null
  selectors: ModelRouteDecisionSelector[]
  expandedEntries: number
}

export interface ModelRouteDecisionEntry {
  channelId: string
  credentialType: string
  credentialId: string
  origin: string
  ruleId?: string | null
  ruleName?: string | null
  profileId?: string | null
  profileName?: string | null
  selectorType?: string | null
  selectorChannelId?: string | null
  selectorKeyId?: string | null
  selectorTag?: string | null
}

export interface ModelRouteDecision {
  modelId: string
  mode: string
  source: string
  configured: boolean
  explicitMode: boolean
  modeSource: string
  routeRevision: number
  effectiveRevision: number
  autoRouteEnabled: boolean
  manualApplied: boolean
  rulesApplied: boolean
  autoApplied: boolean
  manualEntryCount: number
  ruleEntryCount: number
  autoEntryCount: number
  finalEntryCount: number
  deduplicatedCount: number
  matchedRules: ModelRouteDecisionRule[]
  entries: ModelRouteDecisionEntry[]
}

export type HealthWindow = '24h' | '7d' | '15d' | '30d'
export type HealthState = 'HEALTHY' | 'WARNING' | 'CRITICAL' | 'UNKNOWN' | 'DISABLED' | 'NO_CREDENTIALS'
export interface HealthMetrics {
  attempts: number; successes: number; failures: number; excluded: number; successRate: number | null
  firstTokenSamples: number; p50FirstTokenMs: number | null; p95FirstTokenMs: number | null
  p50TotalMs: number | null; p95TotalMs: number | null
  outputTokensPerSecond: number | null; throughputSamples: number
  lastSuccessAt: number | null; lastFailureAt: number | null; lastObservedAt: number | null
}
export interface ChannelHealthSummary {
  channelId: string; metrics: HealthMetrics; state: HealthState; reason: string
  requests: { requests: number; successes: number; successRate: number | null; failoverRequests: number; failoverRate: number | null; legacyRequests: number }
  cooldownUntil?: number | null; cooldownReason?: string | null
  coolingCandidates?: number; totalCandidates?: number
  recent?: { from: number; to: number; metrics: HealthMetrics; state: HealthState; reason: string } | null
  recentAttempts?: HealthRecentAttempt[]
}
export interface HealthRecentAttempt {
  logId: number; attemptIndex: number; createdAt: number; outcome: 'SUCCESS' | 'FAILURE'
  statusCode: number | null; errorCode: string | null; upstreamModel: string | null
  elapsedMs: number; firstTokenMs: number | null
}
export interface ChannelHealthReport {
  window: HealthWindow; from: number; to: number; retentionDays: number; indexing: boolean
  minimumSamples: number; staleAfterMs: number; warningErrorRate: number; criticalErrorRate: number
  slowFirstTokenMs: number; slowP50FirstTokenMs: number
  channels: ChannelHealthSummary[]
}
export interface HealthBreakdown { id: string; name: string; metrics: HealthMetrics }
export interface ChannelHealthDetail {
  report: ChannelHealthReport
  trend: { from: number; to: number; metrics: HealthMetrics }[]
  byModel: HealthBreakdown[]; byProtocol: HealthBreakdown[]; byKey: HealthBreakdown[]
  errors: { code: string; count: number; lastAt: number }[]
  availability: { keyId: string; keyName: string; model: string; state: string; reason: string | null; until: number | null; cooldownScope?: string | null }[]
}

export type ChannelKeyState = 'ACTIVE' | 'MANUAL_DISABLED' | 'AUTO_TEMPORARY' | 'AUTO_PERMANENT'

export interface ApiErrorBody {
  error?: {
    code?: string
    message?: string
  }
}

export class ApiError extends Error {
  status: number
  code?: string

  constructor(message: string, status: number, code?: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
  }
}

export interface LoginRequest {
  username: string
  password: string
}

export interface MeResponse {
  username: string
  avatarDataUrl: string | null
}

export interface AvatarRequest {
  avatarDataUrl: string | null
}

export interface ChangePasswordRequest {
  currentPassword: string
  newPassword: string
}

export interface ChannelKeyRateLimit {
  enabled: boolean
  requestsPerMinute: number | null
  maxConcurrentRequests: number | null
  dailyRequestLimit: number | null
  dailyTokenLimit: number | null
  dailyUsdLimit: string | null
  dailyResetTimezone: string
  dailyResetTime: string
}

export interface ChannelKeyDailyUsage {
  requests: number
  tokens: number
  usdCost: string
}

export interface ChannelKey {
  id: string
  name: string
  egressProxyId?: string | null
  quota?: ChannelQuotaSettings | null
  state: ChannelKeyState
  priority: number
  weight: number
  credentialSet: boolean
  models: string[]
  autoSyncModels?: boolean
  modelsSyncedAt?: number | null
  rateLimit: ChannelKeyRateLimit
  dailyUsage?: ChannelKeyDailyUsage
  stateVersion: number
  autoDisableUntil: number | null
  probeUntil: number | null
  autoDisableReason: string | null
}

export interface ChannelModelMapping {
  upstreamModel: string
  canonicalModelId: string | null
  mappingSource: string | null
}

export interface JsonObject {
  [key: string]: JsonValue
}

export type JsonValue = string | number | boolean | null | JsonObject | JsonValue[]

export interface UpstreamProtocolOverrides {
  headerProfile: string | null
  userAgent: string | null
  headers: Record<string, string | null>
  body: JsonObject
  extraBody: JsonObject
}

export interface UpstreamRequestOverrides extends UpstreamProtocolOverrides {
  inheritGlobal: boolean
  protocols: Partial<Record<ProtocolId, UpstreamProtocolOverrides>>
}

export interface ChannelEgressProxy {
  id: string
  name: string
  url: string
  username?: string | null
  passwordSet?: boolean
}

export interface ProxyBinding {
  channelId: string
  channelName: string
  keyId: string
  keyName: string
  state: ChannelKeyState
}

export interface EgressPoolEntry extends ChannelEgressProxy {
  revision: number
  bindings: ProxyBinding[]
}

export interface ChannelEgressProxyRequest extends Pick<ChannelEgressProxy, 'id' | 'name' | 'url'> {
  expectedRevision?: number
  username?: string | null
  password?: string | null
  clearAuthentication?: boolean
}

export interface ChannelEgressSettings {
  /** 管理台保存的主机，可在管理台增删。 */
  hosts: string[]
  /** 当前实际生效的放行主机。 */
  effectiveHosts: string[]
  /** 白名单版本；保存时回传用于乐观并发校验。 */
  revision: number
  updatedAt: number | null
}

export interface ChannelEgressSettingsRequest {
  hosts: string[]
  expectedRevision?: number | null
}

export interface Channel {
  id: string
  name: string
  baseUrl: string
  authType: string
  protocolAuthTypes: Record<string, string>
  protocolBaseUrls?: Record<string, string>
  protocols: string[]
  enabled: boolean
  credentialSet: boolean
  createdAt: number
  updatedAt: number
  models: string[]
  modelMappings: ChannelModelMapping[]
  modelMappingRevision?: number
  priority: number
  tags?: string[]
  keys: ChannelKey[]
  egressProxies?: ChannelEgressProxy[]
  requestOverrides: UpstreamRequestOverrides
  quota: ChannelQuotaSettings
  /** 是否配置了渠道级密钥自动禁用策略；false 表示继承全局设置。 */
  keyDisablePolicySet?: boolean
  /** 渠道策略形态：inherit（继承）、custom（自定义，未命中回落全局）、disabled（关闭）。 */
  keyDisableMode?: ChannelKeyDisableMode
}

export interface ChannelQuotaSettings {
  providerId: string
  config: JsonObject
  credentialSource?: 'CHANNEL_KEY' | 'DEDICATED'
  credentialSet?: boolean
}

export interface ChannelQuotaSettingsRequest extends Omit<ChannelQuotaSettings, 'credentialSet'> {
  credential?: string
  clearCredential?: boolean
}

export interface QuotaProvider {
  id: string
  displayName: string
  apiVersion: number
}

export type ChannelQuotaStatus = 'AVAILABLE' | 'UNLIMITED' | 'UNSUPPORTED' | 'AUTHENTICATION_FAILED' | 'RATE_LIMITED' | 'ERROR' | 'DISABLED'

export interface ChannelQuotaKeyRef {
  id: string
  name: string
}

export interface ChannelQuotaSnapshot {
  channelId: string
  providerId: string
  status: ChannelQuotaStatus
  scope: 'CHANNEL' | 'KEY'
  targetKeyId?: string | null
  remaining?: string | null
  used?: string | null
  limit?: string | null
  unit?: string | null
  planName?: string | null
  message?: string | null
  checkedAt: number
  sharedKeyCount: number
  cached: boolean
  queryKey?: ChannelQuotaKeyRef | null
  attemptedKeys?: ChannelQuotaKeyRef[]
  credentialSource?: 'CHANNEL_KEY' | 'DEDICATED' | null
}

export interface ChannelKeyRateLimitRequest {
  enabled?: boolean
  requestsPerMinute?: number | null
  maxConcurrentRequests?: number | null
  dailyRequestLimit?: number | null
  dailyTokenLimit?: number | null
  dailyUsdLimit?: string | null
  dailyResetTimezone?: string | null
  dailyResetTime?: string | null
}

export interface ChannelKeyRequest {
  id?: string | null
  name: string
  credential?: string | null
  state?: 'ACTIVE' | 'MANUAL_DISABLED'
  priority?: number | null
  weight?: number | null
  models?: string[]
  autoSyncModels?: boolean
  rateLimit?: ChannelKeyRateLimitRequest | null
  stateVersion?: number
  egressProxyId?: string | null
  clearEgressProxy?: boolean
  quota?: ChannelQuotaSettingsRequest | null
}

export interface ChannelModelMappingRequest {
  upstreamModel: string
  canonicalModelId: string | null
  mappingSource: string | null
}

export interface ChannelRequest {
  name: string
  baseUrl: string
  credential?: string | null
  authType?: string | null
  protocolAuthTypes?: Record<string, string> | null
  protocolBaseUrls?: Record<string, string> | null
  protocols?: string[]
  enabled?: boolean
  models?: string[]
  modelMappings?: ChannelModelMappingRequest[]
  expectedModelMappingRevision?: number
  priority?: number | null
  tags?: string[] | null
  keys?: ChannelKeyRequest[]
  requestOverrides?: UpstreamRequestOverrides
  quota?: ChannelQuotaSettingsRequest
  egressProxies?: ChannelEgressProxyRequest[]
}

export type KeyRuleMatchLogic = 'AND' | 'OR'

export type KeyRuleRequestAction = 'DEFAULT' | 'FAILOVER' | 'FAIL_FAST'

export type KeyDisableAction = 'NONE' | 'TEMPORARY' | 'PERMANENT'

export interface KeyDisableRule {
  id: string
  name: string
  statusCodes: number[]
  statusCodeAtLeast: number | null
  bodyPatterns: string[]
  matchLogic: KeyRuleMatchLogic
  requestAction: KeyRuleRequestAction
  threshold: number
  windowMinutes: number
  streak: boolean
  action: KeyDisableAction
  disableMinutes: number | null
  includeTransportFailures: boolean
}

export interface KeyAutoDisableSettingsResponse {
  enabled: boolean
  rules: KeyDisableRule[]
  revision: number
  updatedAt: number
  authFailureThreshold: number
  failureThreshold: number
  failureWindowMinutes: number
}

export interface KeyAutoDisableSettingsRequest {
  enabled: boolean
  rules: KeyDisableRule[]
}

/**
 * 渠道策略形态：
 * - inherit：未配置覆盖，完全使用全局规则；
 * - custom：渠道规则在前，未命中时回落全局规则；
 * - disabled：本渠道不执行任何自动禁用（渠道规则和全局规则都不执行）。
 */
export type ChannelKeyDisableMode = 'inherit' | 'custom' | 'disabled'

/** 渠道覆盖的自动禁用策略；`override` 为 null 表示继承全局。 */
export interface ChannelKeyDisablePolicyResponse {
  channelId: string
  mode: ChannelKeyDisableMode
  override: KeyAutoDisableSettingsRequest | null
  globalPolicy: KeyAutoDisableSettingsRequest
  /** 合并渠道规则与全局兜底后的实际策略。 */
  effective: KeyAutoDisableSettingsRequest
}

export interface ChannelKeyDisablePolicyRequest {
  override: KeyAutoDisableSettingsRequest | null
}

export interface UpstreamHeaderProfile {
  id: string
  name: string
  version: string
  headers: Record<string, string>
  source: string
  fetchedAt: number
}

export interface UpstreamHeaderCatalog {
  revision: string
  checkedAt: number
  successAt: number | null
  lastError: string | null
  refreshing: boolean
  autoRefreshEnabled: boolean
  refreshIntervalMs: number
  profiles: UpstreamHeaderProfile[]
  history: Record<string, UpstreamHeaderProfile[]>
  pins: Record<string, string>
}

export interface UpstreamRequestSettings {
  overrides: UpstreamRequestOverrides
  profiles: UpstreamHeaderProfile[]
  updatedAt: number
  headerCatalog: UpstreamHeaderCatalog
}

export type SystemPromptScope = 'global' | 'protocols' | 'channels' | 'channel_protocols'
export type SystemPromptAction = 'replace' | 'preserve'

export interface SystemPromptRule {
  id: string
  name: string
  enabled: boolean
  scope: SystemPromptScope
  protocols: ProtocolId[]
  channelIds: string[]
  priority: number
  action: SystemPromptAction
  prompt: string
}

export interface SystemPromptSettings {
  enabled: boolean
  rules: SystemPromptRule[]
  updatedAt: number
}

export type SystemPromptSettingsRequest = Omit<SystemPromptSettings, 'updatedAt'>

export interface ClientKeyQuotaUsage {
  dailyTokens: number
  dailyUsdCost: string
  dailyRequests: number
  concurrentRequests: number
  currentMinuteRequests: number
}

export interface ChannelKeyOccupancy {
  keyId: string
  concurrentRequests: number
  models?: ChannelModelOccupancy[]
}

export interface ChannelModelOccupancy {
  upstreamModel: string
  concurrentRequests: number
}

export interface ChannelOccupancy {
  channelId: string
  concurrentRequests: number
  keys: ChannelKeyOccupancy[]
}

export interface ClientKeyOccupancy {
  clientKeyId: string
  concurrentRequests: number
}

export interface RuntimeOccupancy {
  sampledAt: number
  channels: ChannelOccupancy[]
  clientKeys: ClientKeyOccupancy[]
}

/** 白名单为空时拒绝该维度的所有对象；不限制模式使用空数组。 */
export type ClientKeyAccessMode = 'unrestricted' | 'allowlist' | 'denylist'

export interface ClientKeyIdScope {
  mode: ClientKeyAccessMode
  ids: string[]
}

export type ClientKeyCredentialType = 'static'

/** 渠道凭据身份；旧数据省略类型时按静态密钥处理。 */
export interface ClientKeyAllowedChannelKey {
  channelId: string
  keyId: string
  credentialType?: ClientKeyCredentialType
}

export interface ClientKeyChannelKeysScope {
  mode: ClientKeyAccessMode
  keys: ClientKeyAllowedChannelKey[]
}

/** 同维度取并集，三个维度取交集；模型 ID 精确匹配。 */
export interface ClientKeyAccessPolicy {
  channels: ClientKeyIdScope
  channelKeys: ClientKeyChannelKeysScope
  models: ClientKeyIdScope
}

export interface ClientKeyIpPolicy {
  allowlist: string[]
  denylist: string[]
}

export interface ClientKey {
  id: string
  name: string
  keyPrefix: string
  enabled: boolean
  expiresAt: number | null
  dailyTokenLimit: number | null
  dailyUsdLimit: string | null
  dailyRequestLimit: number | null
  dailyResetTimezone: string
  dailyResetTime: string
  maxConcurrentRequests: number | null
  requestsPerMinute: number | null
  quotaUsage: ClientKeyQuotaUsage
  createdAt: number
  rotatedAt: number | null
  revokedAt: number | null
  accessPolicy: ClientKeyAccessPolicy
  ipPolicy: ClientKeyIpPolicy
}

export interface ClientKeyRequest {
  name: string
  enabled?: boolean
  expiresAt?: number | null
  dailyTokenLimit?: number | null
  dailyUsdLimit?: string | null
  dailyRequestLimit?: number | null
  dailyResetTimezone?: string | null
  dailyResetTime?: string | null
  maxConcurrentRequests?: number | null
  requestsPerMinute?: number | null
  /** 更新省略或传 null 时保留已有范围；完整对象原子替换三个维度。 */
  accessPolicy?: ClientKeyAccessPolicy | null
  ipPolicy?: ClientKeyIpPolicy | null
}

export interface ClientKeyCreated extends Omit<ClientKey, 'quotaUsage'> {
  key: string
}

export interface UsageDimensions {
  requests: number
  errors: number
  inputTokens: number
  outputTokens: number
  cachedTokens: number
  cachedWriteTokens: number
  reasoningTokens: number
  totalTokens: number
}

export interface UsageCosts {
  /** USD 费用合计；没有任何可计费请求时为 null。 */
  costUsd: string | null
}

export interface UsageTotal extends UsageDimensions, UsageCosts {
  activeClientKeys: number
  failovers: number
  avgFirstTokenMs: number | null
  avgTotalMs: number | null
  successfulLatencySamples?: number
  p50TotalMs?: number | null
  p90TotalMs?: number | null
  p99TotalMs?: number | null
}

export interface UsageGroup extends UsageDimensions, UsageCosts {
  id: string
  name: string | null
  failovers: number
  avgFirstTokenMs: number | null
  avgTotalMs: number | null
}

export interface UsageTrend extends UsageDimensions, UsageCosts {
  bucketStart: number
}

export interface UsageReport {
  from: number
  to: number
  granularity: string
  total: UsageTotal
  trend: UsageTrend[]
  byClientKey: UsageGroup[]
  byChannel: UsageGroup[]
  byModel: UsageGroup[]
  byChannelKey: UsageGroup[]
  byProtocol: UsageGroup[]
  byErrorCode: UsageGroup[]
}

export interface RetentionPolicy {
  retentionDays: number
  batchSize: number
  cleanupEnabled: boolean
  requestBodyLoggingEnabled: boolean
  requestBodyLogLimitKiB: number
  cleanupIntervalMs: number
  cutoff: number
}

export interface CleanupResult {
  deleted: number
  cutoff: number
}

export interface AdminAuditLog {
  id: number
  actor: string | null
  action: string
  method: string
  path: string
  statusCode: number
  result: string
  requestId: string
  sourceIp: string | null
  errorCode: string | null
  createdAt: number
  details: JsonObject | null
}

export interface ModelPriceTier {
  upToTokens: number | null
  inputPricePerMillion: string
  outputPricePerMillion: string
  cachedInputPricePerMillion: string | null
  cachedInputWritePricePerMillion: string | null
}

export interface PricingPayload {
  inputPricePerMillion?: string | null
  outputPricePerMillion?: string | null
  cachedInputPricePerMillion?: string | null
  cachedInputWritePricePerMillion?: string | null
  pricingMode?: string
  perRequestPrice?: string | null
  priceTiers?: ModelPriceTier[]
}

export interface ModelPriceRequest extends PricingPayload {
  channelId: string
  upstreamModel: string
  currency: string
}

export interface ModelPrice extends ModelPriceRequest {
  id: string
  channelName: string
  createdAt: number
  updatedAt: number
}

export interface ModelDefaultPriceRequest extends PricingPayload {
  modelId: string
  currency: string
}

export interface ModelDefaultPrice extends ModelDefaultPriceRequest {
  id: string
  createdAt: number
  updatedAt: number
}

export interface ModelPriceReference {
  model: string
  matchedModel: string
  currency: string
  inputPricePerMillion: string
  outputPricePerMillion: string
  cachedInputPricePerMillion: string | null
  provider: string | null
  source: string
}

export type RequestLogOutcome = 'success' | 'recovered' | 'failed' | 'cancelled' | 'other'

export interface RequestLog {
  outcome?: RequestLogOutcome
  id: number
  requestId: string
  traceId: string | null
  clientKeyId: string | null
  clientKeyName: string | null
  clientIp: string | null
  clientUserAgent: string | null
  alias: string
  channelId: string | null
  channelName: string | null
  channelKeyId: string | null
  channelKeyName: string | null
  upstreamModel: string | null
  protocol: string
  upstreamProtocol: string | null
  stream: boolean | null
  statusCode: number
  firstTokenMs: number | null
  totalMs: number
  inputTokens: number | null
  outputTokens: number | null
  cachedTokens: number | null
  cachedWriteTokens: number | null
  reasoningTokens: number | null
  reasoningEffort: string | null
  totalTokens: number | null
  usageKnown: boolean
  costAmount: string | null
  costCurrency: string | null
  inputPricePerMillion: string | null
  outputPricePerMillion: string | null
  cachedInputPricePerMillion: string | null
  cachedInputWritePricePerMillion: string | null
  pricingMode: string
  perRequestPrice: string | null
  priceTiers: ModelPriceTier[]
  errorCode: string | null
  failureStage: string | null
  errorMessage: string | null
  upstreamErrorCode: string | null
  upstreamErrorBody: string | null
  createdAt: number
  upstreamAttempts: number | null
  attempts: RequestLogAttempt[]
  requestBodySizeBytes: number | null
  requestBodySizeExact: boolean
  requestBodyCaptured: boolean
  requestBodyTruncated: boolean
  redactionComparisonAvailable: boolean
}

export interface RedactionBodyComparison {
  before: string
  after: string
  expiresAt: number
}

export interface RequestLogAttempt {
  index: number
  channelId: string | null
  channelName: string | null
  channelKeyId: string | null
  channelKeyName: string | null
  upstreamModel: string | null
  upstreamReportedModel?: string | null
  upstreamProtocol: string | null
  statusCode?: number | null
  upstreamErrorStatusCode?: number | null
  errorCode: string | null
  upstreamErrorCode: string | null
  errorMessage: string | null
  elapsedMs: number
  firstTokenMs: number | null
  committed: boolean
  retryable: boolean
  skipped?: boolean
  skipReason?: string | null
  failoverFromIndex?: number | null
  failoverReason?: string | null
}

export interface ChannelModel {
  id: string
  name: string | null
  ownedBy: string | null
  authorized: boolean
  canonicalModelId: string | null
  mappingSource: string | null
}

export interface ChannelModelsResponse {
  object: string
  data: ChannelModel[]
}

export interface ModelsDevModel {
  id: string
  canonicalId: string
  provider: string
  providerId: string
  developer: string
  developerId: string
}

export interface ModelDiscoveryRequest {
  baseUrl: string
  credential?: string | null
  channelId?: string | null
  keyId?: string | null
  authType?: string | null
  protocolAuthTypes?: Record<string, string> | null
  protocolBaseUrls?: Record<string, string> | null
  protocols?: string[]
  requestOverrides?: UpstreamRequestOverrides
  egressProxyId?: string | null
  clearEgressProxy?: boolean
}

export interface ModelSuggestion {
  model: string
  candidates: ModelsDevModel[]
}

export interface ModelSuggestionsResponse {
  loaded: boolean
  error: string | null
  data: ModelSuggestion[]
}

export interface ProtocolProbeResult {
  protocol: string
  supported: boolean
  statusCode: number | null
  message: string
}

export interface ProtocolProbeResponse {
  model: string
  keyId: string | null
  keyName: string | null
  results: ProtocolProbeResult[]
}

export interface ModelTestSettings {
  defaultPrompt: string
  defaultReasoningEffort: string | null
  iqTestEnabled?: boolean
  fingerprintTestEnabled?: boolean
  iqTestAvailable?: boolean
  fingerprintTestAvailable?: boolean
  updatedAt: number
}

export interface UpstreamModelSyncSettings {
  cronExpression: string
  timeZone: string
  updatedAt: number
}

export interface NotificationSettingsRequest {
  enabled: boolean
  consecutiveFailureThreshold: number
}

export interface NotificationSettings extends NotificationSettingsRequest {
  updatedAt: number
}

export type NotificationTargetType = 'webhook' | 'feishu'
export type NotificationEventType =
  | 'channel.unhealthy' | 'channel.recovered'
  | 'key.disabled' | 'key.recovered'
  | 'attempt.consecutive_failures' | 'attempt.recovered'
export type NotificationDeliveryStatus = 'pending' | 'in_flight' | 'succeeded' | 'failed' | 'cancelled'

/** 只写凭据：留空表示保持不变，clear 标记表示删除。 */
export interface NotificationCredentialWrite {
  url?: string
  bearerToken?: string
  signingSecret?: string
  clearUrl?: boolean
  clearBearerToken?: boolean
  clearSigningSecret?: boolean
}

export interface NotificationTargetRequest {
  name: string
  type: NotificationTargetType
  enabled: boolean
  events: NotificationEventType[]
  /** 空数组订阅全部渠道，包括今后新增的渠道。 */
  channelIds: string[]
  /** 飞书卡片模板；留空使用默认卡片，仅 feishu 目标使用。 */
  templateTitle?: string | null
  templateBody?: string | null
  /** 凭据由管理台录入并加密保存；响应不会回显明文。 */
  credentials?: NotificationCredentialWrite
  revision?: number
}

export interface NotificationCredentials {
  urlConfigured: boolean
  bearerTokenConfigured: boolean
  signingSecretConfigured: boolean
  urlUnreadable: boolean
  bearerTokenUnreadable: boolean
  signingSecretUnreadable: boolean
}

export interface NotificationTargetResponse {
  id: string
  name: string
  type: NotificationTargetType
  enabled: boolean
  events: NotificationEventType[]
  channelIds: string[]
  templateTitle: string | null
  templateBody: string | null
  revision: number
  updatedAt: number
  credentials: NotificationCredentials
  latestDelivery: NotificationDelivery | null
}

export interface NotificationDelivery {
  id: string
  eventId: string
  targetId: string
  targetName: string
  eventType: string
  status: NotificationDeliveryStatus
  attempts: number
  nextAttemptAt: number
  createdAt: number
  updatedAt: number
  lastStatusCode: number | null
  errorCode: string | null
}

export interface NotificationDeliveryPage {
  items: NotificationDelivery[]
  total: number
  page: number
  pageSize: number
}

export interface NotificationDeliveryPageOptions {
  targetId?: string
  page?: number
  pageSize?: number
}

export interface NotificationTestResponse {
  deliveryId: string
  eventId: string
}

export type WebSearchApiKeySource = 'settings' | 'environment' | 'none'
export type WebSearchBaseUrlSource = 'settings' | 'environment' | 'none'
export type WebSearchSettingsSource = 'settings' | 'environment'

export interface WebSearchSettings {
  enabled: boolean
  provider: string
  apiKeySet: boolean
  apiKeySource: WebSearchApiKeySource
  apiKeyUnreadable: boolean
  baseUrl: string | null
  baseUrlSource: WebSearchBaseUrlSource
  maxResults: number
  timeoutMs: number
  maxRounds: number
  maxPageChars: number
  source: WebSearchSettingsSource
  updatedAt: number
}

export interface WebSearchSettingsRequest {
  enabled: boolean
  provider: string
  apiKey?: string
  clearApiKey?: boolean
  baseUrl?: string | null
  maxResults: number
  timeoutMs: number
  maxRounds: number
  maxPageChars: number
}

export interface ChannelModelTestRequest {
  model: string
  protocol: string
  keyId?: string | null
  prompt?: string
  reasoningEffort?: string | null
}

export interface ChannelModelTestUsage {
  inputTokens: number | null
  outputTokens: number | null
  cachedTokens: number | null
  reasoningTokens: number | null
  totalTokens: number | null
}

export interface ChannelModelTestResult {
  success: boolean
  model: string
  protocol: string
  keyId: string | null
  keyName: string | null
  statusCode: number | null
  latencyMs: number
  prompt: string
  reasoningEffort: string | null
  responseText: string | null
  upstreamReportedModel?: string | null
  errorMessage: string | null
  usage: ChannelModelTestUsage | null
}

/** 连通性、智商与指纹检测共用的渠道模型目标。 */
export interface ModelTestTargetCredential {
  id: string
  name: string
  priority: number
}

export interface ModelTestTarget {
  channelId: string
  channelName: string
  channelEnabled: boolean
  model: string
  protocols: ProtocolId[]
  credentials: ModelTestTargetCredential[]
}

export type FingerprintDecision = 'scored' | 'partial' | 'not_model' | 'unscorable'

export interface FingerprintCandidate {
  model: string
  displayName: string
  family: string
  familyName: string
  score: number
  probability: number | null
}

export interface FingerprintDiagnostic {
  index: number
  parsedNumbers: number
  minimumNumbers: number
  accepted: boolean
  rawOutOfRangeCount: number
}

export interface FingerprintSequence {
  autocorrelation: number
  smallStepShare: number
  modelLike: boolean
}

export interface FingerprintAnalysis {
  decision: FingerprintDecision
  method: string
  prediction: string | null
  predictionName: string
  familyPrediction: string | null
  familyPredictionName: string
  probability: number | null
  probabilityStatus: 'reference_calibrated' | 'unavailable'
  usedOutputs: number
  totalOutputs: number
  rankingScore: number | null
  results: FingerprintCandidate[]
  diagnostics: FingerprintDiagnostic[]
  sequence: FingerprintSequence | null
  evidenceLabel: string
  evidenceReason: string
  detectorSha256: string
  bankBuiltAt: string
}

export interface FingerprintSample {
  index: number
  expectedCount: number
  prompt: string
  text: string | null
  parsedNumbers: number
  minimumNumbers: number
  accepted: boolean
  statusCode: number | null
  latencyMs: number
  errorMessage: string | null
  reportedModel: string | null
}

export interface FingerprintRunRequest {
  channelId: string
  model: string
  keyId?: string | null
  protocol?: ProtocolId | null
  jobId?: string
}

export interface FingerprintTestJob {
  jobId: string
  status: 'running' | 'completed' | 'failed'
  runId: number | null
  error: string | null
}

export interface FingerprintDetectorInfo {
  modelCount: number
  bankBuiltAt: string
  detectorSha256: string
}

export interface FingerprintRun {
  id: number
  channelId: string
  channelName: string
  channelKeyId: string | null
  channelKeyName: string | null
  model: string
  protocol: string
  success: boolean
  statusCode: number | null
  latencyMs: number
  decision: FingerprintDecision
  prediction: string | null
  predictionName: string | null
  probability: number | null
  usedOutputs: number
  totalOutputs: number
  createdAt: number
  errorMessage: string | null
  usage: ChannelModelTestUsage | null
  analysis?: FingerprintAnalysis | null
  samples?: FingerprintSample[]
}

export type IqBenchmarkId = 'pelican' | 'candy'
export type IqVerdict = 'passed' | 'incorrect' | 'review' | 'failed'

export interface IqBenchmarkDefinition {
  id: IqBenchmarkId
  label: string
  summary: string
  prompt: string
  grading: string
  /** 通常耗时提示。 */
  durationHint: string
  /** 题目默认超时（毫秒）。 */
  defaultTimeoutMs: number
  /** 单次检测允许的最大超时（硬上限）。 */
  maxTimeoutMs: number
  /** 实际生效的默认超时：IQ_TEST_TIMEOUT_MS > 题目默认值。 */
  effectiveTimeoutMs: number
}

export interface IqQuestionInput {
  title: string
  prompt: string
  answerType: 'number' | 'text'
  expectedAnswer: string
  enabled: boolean
}

export interface IqQuestion extends IqQuestionInput {
  id: number
  updatedAt: number
}

export interface IqTestRunRequest {
  channelId: string
  model: string
  benchmark: IqBenchmarkId
  keyId?: string | null
  protocol?: ProtocolId | null
  judgeId?: string | null
  /** 本次使用的提示词；留空时由服务端使用题目内置提示词。 */
  useQuestionBank?: boolean
  prompt?: string | null
  /** 本次超时覆盖（毫秒）；留空使用默认值，最多 600000 毫秒。 */
  timeoutMs?: number | null
}

/** 后台检测任务状态；完成后用 runId 读取完整检测记录。 */
export interface IqTestJob {
  jobId: string
  status: 'running' | 'completed' | 'failed'
  runId: number | null
  error: string | null
}

export interface IqTestCheck {
  id: string
  label: string
  passed: boolean
  detail: string | null
  /** 为 false 时只是提示，不参与自动判定。 */
  decisive?: boolean
}

export interface IqJudgeResult {
  judgeId: string
  judgeLabel: string
  verdict: IqVerdict
  label: string
  reason: string | null
  score: number | null
  details: Record<string, string>
  checkedAt: number | null
}

export interface IqJudgeInfo {
  id: string
  label: string
  description: string
  builtIn: boolean
  apiVersion: number
}

export interface IqJudgeFailure {
  source: string
  message: string
}

export interface IqJudgesResponse {
  judges: IqJudgeInfo[]
  failures: IqJudgeFailure[]
  defaultJudgeId: string
}

export interface IqTestManualVerdictRequest {
  verdict: 'passed' | 'incorrect'
  score?: number | null
  note?: string | null
}

export interface IqTestRunSummary {
  id: number
  benchmark: IqBenchmarkId
  benchmarkLabel: string
  verdict: IqVerdict
  verdictLabel: string
  success: boolean
  channelId: string
  channelName: string
  channelKeyId: string | null
  channelKeyName: string | null
  model: string
  upstreamModel: string
  protocol: string
  statusCode: number | null
  latencyMs: number
  questionId?: number | null
  questionTitle?: string | null
  answerType?: 'number' | 'text' | null
  createdAt: number
  errorMessage: string | null
  usage: ChannelModelTestUsage | null
  judgeResult: IqJudgeResult | null
  manualVerdict: 'passed' | 'incorrect' | null
  manualScore: number | null
  manualNote: string | null
  manualUpdatedAt: number | null
}

export interface IqTestRunDetail extends IqTestRunSummary {
  prompt: string | null
  responseText: string | null
  html: string | null
  checks: IqTestCheck[]
  expectedAnswerValue?: string | null
  actualAnswer?: string | null
  expectedAnswer: number | null
  matchedAnswer: number | null
  upstreamReportedModel: string | null
}

export interface PageOptions {
  limit?: number
  beforeId?: number | null
}

export interface AuditLogPageOptions extends PageOptions {
  from?: number | null
  to?: number | null
  actor?: string | null
  action?: string | null
  result?: 'success' | 'failure' | null
}

export interface RequestLogPageOptions extends PageOptions {
  from?: number | null
  to?: number | null
  q?: string
  channelId?: string
  model?: string
  httpStatus?: string
  outcome?: RequestLogOutcome | 'abnormal' | ''
}

export interface RequestLogFilterOptions {
  channels: Array<{ value: string; label: string }>
  models: Array<{ value: string; label: string }>
  statuses: Array<{ value: string; label: string }>
}

export interface UsageReportQuery {
  from: number
  to: number
  clientKeyId?: string | null
  channelId?: string | null
  model?: string | null
  protocol?: string | null
  timezoneOffsetMinutes?: number
}

export interface RedactionRule {
  kind: string
  prefix: string
  regex: string
}

export interface RedactionKindInfo {
  id: string
  label: string
  group: string
}

export interface RedactionCategoryInfo {
  id: string
  label: string
  defaultOn: boolean
}

export type RedactionAction = 'mask' | 'warn' | 'block'

export interface RedactionSettings {
  enabled: boolean
  secretsEnabled: boolean
  personalEnabled: boolean
  categories: Record<string, boolean>
  action: RedactionAction
  actions: Record<string, string>
  customWords: string[]
  customWordsCaseInsensitive: boolean
  customWordsWhole: boolean
  allowlist: string[]
  rules: RedactionRule[]
  updatedAt: number
  kinds: RedactionKindInfo[]
  categoryOptions: RedactionCategoryInfo[]
}

export interface UpdateRedactionSettingsRequest {
  enabled: boolean
  secretsEnabled: boolean
  personalEnabled: boolean
  categories: Record<string, boolean>
  action: RedactionAction
  actions: Record<string, string>
  customWords: string[]
  customWordsCaseInsensitive: boolean
  customWordsWhole: boolean
  allowlist: string[]
  rules: RedactionRule[]
}

export interface RedactionPreviewRequest {
  text: string
  settings?: UpdateRedactionSettingsRequest
}

export interface RedactionPreviewHit {
  kind: string
  placeholder: string
  action: string
  count: number
  values?: string[]
}

export interface RedactionPreview {
  maskedText: string
  restoredText: string
  hits: RedactionPreviewHit[]
  blocked: boolean
}

export interface RedactionKindCount {
  kind: string
  count: number
}

export interface RedactionGroupCount {
  id: string | null
  name: string
  requests: number
  maskedCount: number
}

export interface RedactionDailyPoint {
  bucketStart: number
  requests: number
  maskedCount: number
}

export interface RedactionValue {
  placeholder: string
  kind: string
  count: number
  restoredCount: number
  lastSeenAt: number
}

export interface RedactionStats {
  from: number
  to: number
  days: number
  requests: number
  maskedCount: number
  warnedCount: number
  distinctValues: number
  restoredCount: number
  unrecoveredCount: number
  blockedRequests: number
  byKind: RedactionKindCount[]
  byModel: RedactionGroupCount[]
  byClientKey: RedactionGroupCount[]
  daily: RedactionDailyPoint[]
  topValues: RedactionValue[]
}

export interface RedactionRequestHit {
  placeholder: string
  kind: string
  action: string
  requestCount: number
  restoredCount: number
}

export interface RedactionRequest {
  id: number
  requestId: string
  createdAt: number
  clientKeyId: string | null
  clientKeyName: string | null
  modelAlias: string
  protocol: string
  hitCount: number
  maskedCount: number
  warnedCount: number
  restoredCount: number
  unrecoveredCount: number
  blocked: boolean
  kinds: Record<string, number>
  hits: RedactionRequestHit[]
  redactionComparisonAvailable: boolean
}
