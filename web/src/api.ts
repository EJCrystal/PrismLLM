import { ApiError } from './types/api'
import type {
  AntigravityAgyAccounts,
  AntigravityAgyLogin,
  AntigravityAgySettings,
  RequestLogPageOptions,
  RequestLogFilterOptions,
  AdminAuditLog,
  AuditLogPageOptions,
  ApiErrorBody,
  AvatarRequest,
  ChangePasswordRequest,
  Channel,
  ChannelEgressSettings,
  ChannelEgressSettingsRequest,
  ChannelHealthReport,
  ChannelHealthDetail,
  HealthWindow,
  ChannelQuotaSettingsRequest,
  ChannelQuotaSnapshot,
  QuotaProvider,
  ChannelModelTestRequest,
  OAuthModelTestJob,
  ChannelModelTestResult,
  ChannelModelsResponse,
  ChannelKeyDisablePolicyRequest,
  ChannelKeyDisablePolicyResponse,
  ChannelRequest,
  CleanupResult,
  ClientKey,
  ClientKeyCreated,
  ClientKeyRequest,
  FingerprintDetectorInfo,
  FingerprintRun,
  FingerprintRunRequest,
  FingerprintTestJob,
  IqBenchmarkDefinition,
  IqQuestion,
  IqQuestionInput,
  IqJudgesResponse,
  IqTestRunDetail,
  IqTestJob,
  IqTestRunRequest,
  IqTestManualVerdictRequest,
  IqTestRunSummary,
  KeyAutoDisableSettingsRequest,
  KeyAutoDisableSettingsResponse,
  LoginRequest,
  MeResponse,
  ModelDefaultPrice,
  ModelDefaultPriceRequest,
  ModelDiscoveryRequest,
  ModelPrice,
  ModelPriceReference,
  ModelPriceRequest,
  ModelSuggestionsResponse,
  ModelRouteAccessOptionsResponse,
  ModelRouteDetail,
  ModelRouteListOptions,
  ModelRoutePage,
  ModelRouteUpdateRequest,
  ModelTestSettings,
  UpstreamModelSyncSettings,
  SystemPromptSettings,
  SystemPromptSettingsRequest,
  ModelTestTarget,
  NotificationDeliveryPage,
  NotificationDeliveryPageOptions,
  NotificationSettings,
  NotificationSettingsRequest,
  NotificationTargetRequest,
  NotificationTargetResponse,
  NotificationTestResponse,
  WebSearchSettings,
  WebSearchSettingsRequest,
  OAuthAccount,
  OAuthAccountChannelsRequest,
  OAuthAccountModelsRequest,
  OAuthAccountSettingsRequest,
  OAuthAccountPolicyRequest,
  OAuthLoginCompleteRequest,
  OAuthLoginStart,
  OAuthLoginStartRequest,
  OAuthProviderInfo,
  OAuthProviderModelsResponse,
  OAuthProviderModelMappingsResponse,
  OAuthProviderModelMappingsUpdateRequest,
  PageOptions,
  ProtocolProbeResponse,
  RequestLog,
  RetentionPolicy,
  RuntimeOccupancy,
  UpstreamRequestOverrides,
  UpstreamRequestSettings,
  UsageReport,
  UsageReportQuery,
} from './types/api'

const API_BASE = '/admin/api'

function readCookie(name: string): string | null {
  const prefix = `${name}=`
  const item = document.cookie.split('; ').find((value) => value.startsWith(prefix))
  return item ? decodeURIComponent(item.slice(prefix.length)) : null
}

type RequestOptions = Omit<RequestInit, 'body'> & { body?: BodyInit | null }

function waitForRetry(delayMs: number, signal?: AbortSignal | null): Promise<void> {
  signal?.throwIfAborted()
  return new Promise((resolve, reject) => {
    const onAbort = () => {
      clearTimeout(timer)
      signal?.removeEventListener('abort', onAbort)
      reject(signal?.reason)
    }
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, delayMs)
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

async function request<T>(path: string, options: RequestOptions = {}, maxRetries = 0): Promise<T> {
  const method = (options.method || 'GET').toUpperCase()
  const retryDelays = maxRetries > 0 && (method === 'GET' || method === 'HEAD') ? [300, 900].slice(0, maxRetries) : []
  for (let attempt = 0; ; attempt++) {
    options.signal?.throwIfAborted()
    try {
      return await requestOnce<T>(path, options)
    } catch (cause) {
      const retryDelay = retryDelays[attempt]
      if (options.signal?.aborted || !(cause instanceof ApiError) || ![0, 502, 503, 504].includes(cause.status) || retryDelay === undefined) {
        throw cause
      }
      await waitForRetry(retryDelay, options.signal)
    }
  }
}

async function requestOnce<T>(path: string, options: RequestOptions): Promise<T> {
  const method = (options.method || 'GET').toUpperCase()
  const headers = new Headers(options.headers || {})
  if (options.body != null && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }
  if (method !== 'GET' && method !== 'HEAD') {
    const csrf = readCookie('gw_csrf')
    if (csrf) headers.set('X-CSRF-Token', csrf)
  }

  let response: Response
  let text: string
  try {
    response = await fetch(`${API_BASE}${path}`, {
      ...options,
      method,
      headers,
      credentials: 'include',
    })
    text = response.status === 204 ? '' : await response.text()
  } catch (cause) {
    if (options.signal?.aborted) throw cause
    throw new ApiError('未能收到完整的网关响应，请检查网络连接；服务端可能仍在处理请求', 0, 'network_error')
  }

  if (response.status === 204) return null as T

  let data: unknown = null
  let parseFailed = false
  if (text) {
    try {
      data = JSON.parse(text)
    } catch {
      parseFailed = true
    }
  }

  if (!response.ok) {
    if (response.status === 401 && path !== '/login') {
      window.dispatchEvent(new CustomEvent('gateway:unauthorized'))
    }
    const body = data as ApiErrorBody | null
    throw new ApiError(
      body?.error?.message || `请求失败（${response.status}）`,
      response.status,
      body?.error?.code,
    )
  }

  if (parseFailed) {
    throw new ApiError('网关返回了无效的 JSON 响应', response.status, 'invalid_response')
  }

  return data as T
}

async function requestList<T>(path: string, options: RequestOptions = {}): Promise<T[]> {
  const data = await request<T[] | null>(path, options)
  if (data === null) return []
  if (!Array.isArray(data)) {
    throw new ApiError('网关返回的列表格式无效', 200, 'invalid_response')
  }
  return data
}

export const api = {
  login: (username: string, password: string) =>
    request<MeResponse>('/login', { method: 'POST', body: JSON.stringify({ username, password } satisfies LoginRequest) }),
  logout: () => request<null>('/logout', { method: 'POST' }),
  me: () => request<MeResponse>('/me'),
  updateAccountAvatar: (payload: AvatarRequest) =>
    request<MeResponse>('/account/avatar', { method: 'PUT', body: JSON.stringify(payload) }),
  changePassword: (payload: ChangePasswordRequest) =>
    request<null>('/account/password', { method: 'PUT', body: JSON.stringify(payload) }),

  listModelRoutes: (options: ModelRouteListOptions = {}) => {
    const params = new URLSearchParams({ offset: String(options.offset ?? 0), limit: String(options.limit ?? 100) })
    if (options.q?.trim()) params.set('q', options.q.trim())
    return request<ModelRoutePage>('/model-routes?' + params)
  },
  getModelRoute: (modelId: string) =>
    request<ModelRouteDetail>('/model-routes/detail?' + new URLSearchParams({ modelId })),
  listModelRouteAccessOptions: () =>
    request<ModelRouteAccessOptionsResponse>('/model-routes/options'),
  updateModelRoute: (payload: ModelRouteUpdateRequest) =>
    request<ModelRouteDetail>('/model-routes', { method: 'PUT', body: JSON.stringify(payload) }),

  listChannels: () => requestList<Channel>('/channels'),
  getOccupancy: (options: RequestOptions = {}) => request<RuntimeOccupancy>('/occupancy', options),
  getChannelHealth: (window: HealthWindow = '24h', options: RequestOptions = {}) => request<ChannelHealthReport>('/channel-health?' + new URLSearchParams({ window }), options, 2),
  getChannelHealthDetail: (id: string, window: HealthWindow = '24h', options: RequestOptions = {}) => request<ChannelHealthDetail>(`/channels/${encodeURIComponent(id)}/health?` + new URLSearchParams({ window }), options, 2),
  clearChannelCooldown: (id: string, payload: { scope: 'channel' | 'key' | 'candidate'; keyId?: string; upstreamModel?: string }, options: RequestOptions = {}) =>
    request<null>(`/channels/${encodeURIComponent(id)}/cooldown/clear`, { ...options, method: 'POST', body: JSON.stringify(payload) }),
  listQuotaProviders: () => requestList<QuotaProvider>('/quota-providers'),
  updateChannelQuota: (id: string, payload: ChannelQuotaSettingsRequest) =>
    request<Channel>('/channels/' + encodeURIComponent(id) + '/quota-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  queryChannelQuota: (id: string) => request<ChannelQuotaSnapshot>('/channels/' + encodeURIComponent(id) + '/quota', { method: 'POST' }),
  updateChannelKeyQuota: (id: string, keyId: string, payload: ChannelQuotaSettingsRequest) =>
    request<Channel>('/channels/' + encodeURIComponent(id) + '/keys/' + encodeURIComponent(keyId) + '/quota-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  queryChannelKeyQuota: (id: string, keyId: string) =>
    request<ChannelQuotaSnapshot>('/channels/' + encodeURIComponent(id) + '/keys/' + encodeURIComponent(keyId) + '/quota', { method: 'POST' }),
  createChannel: (payload: ChannelRequest) => request<Channel>('/channels', { method: 'POST', body: JSON.stringify(payload) }),
  updateChannel: (id: string, payload: ChannelRequest) =>
    request<Channel>(`/channels/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) }),
  deleteChannel: (id: string) => request<null>(`/channels/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  listOAuthProviders: () => requestList<OAuthProviderInfo>('/oauth-providers'),
  updateOAuthProviderEnabled: (provider: string, enabled: boolean) =>
    request<Channel>(`/oauth-providers/${encodeURIComponent(provider)}/enabled`, {
      method: 'PUT',
      body: JSON.stringify({ enabled }),
    }),
  getOAuthProviderModelMappings: (provider: string) =>
    request<OAuthProviderModelMappingsResponse>(`/oauth-providers/${encodeURIComponent(provider)}/model-mappings`),
  updateOAuthProviderModelMappings: (provider: string, payload: OAuthProviderModelMappingsUpdateRequest) =>
    request<OAuthProviderModelMappingsResponse>(`/oauth-providers/${encodeURIComponent(provider)}/model-mappings`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  refreshOAuthAccountModels: (id: string) =>
    request<OAuthProviderModelsResponse>(`/oauth-accounts/${encodeURIComponent(id)}/models/refresh`, {
      method: 'POST',
    }),
  listOAuthAccounts: () => requestList<OAuthAccount>('/oauth-accounts'),
  deleteOAuthAccount: (id: string) =>
    request<null>(`/oauth-accounts/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  updateOAuthAccountSettings: (id: string, payload: OAuthAccountSettingsRequest) =>
    request<OAuthAccount>(`/oauth-accounts/${encodeURIComponent(id)}/settings`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  updateOAuthAccountChannels: (id: string, payload: OAuthAccountChannelsRequest) =>
    request<OAuthAccount>(`/oauth-accounts/${encodeURIComponent(id)}/channels`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  updateOAuthAccountModels: (id: string, payload: OAuthAccountModelsRequest) =>
    request<OAuthAccount>(`/oauth-accounts/${encodeURIComponent(id)}/models`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  updateOAuthAccountPolicy: (id: string, payload: OAuthAccountPolicyRequest) =>
    request<OAuthAccount>(`/oauth-accounts/${encodeURIComponent(id)}/policy`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  refreshOAuthAccount: (id: string) =>
    request<OAuthAccount>(`/oauth-accounts/${encodeURIComponent(id)}/refresh`, { method: 'POST' }),
  refreshOAuthAccountQuota: (id: string) =>
    request<OAuthAccount>(`/oauth-accounts/${encodeURIComponent(id)}/quota/refresh`, { method: 'POST' }),
  startOAuthLogin: (payload: OAuthLoginStartRequest) =>
    request<OAuthLoginStart>('/oauth-login/start', { method: 'POST', body: JSON.stringify(payload) }),
  listAntigravityAgyAccounts: () => request<AntigravityAgyAccounts>('/antigravity/agy/accounts'),
  getAntigravityAgySettings: () => request<AntigravityAgySettings>('/antigravity-agy-settings'),
  updateAntigravityAgySettings: (payload: {
    enabled: boolean
    proxy: string
    username?: string | null
    password?: string | null
    clearAuthentication?: boolean
  }) =>
    request<AntigravityAgySettings>('/antigravity-agy-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  deleteAntigravityAgyAccount: (profileId: string) =>
    request<void>(`/antigravity/agy/accounts/${encodeURIComponent(profileId)}`, { method: 'DELETE' }),
  startAntigravityAgyLogin: (payload: { name?: string; sourceAccountId?: string | null; accountId?: string | null }) =>
    request<AntigravityAgyLogin>('/antigravity/agy/logins', { method: 'POST', body: JSON.stringify(payload) }),
  getAntigravityAgyLogin: (loginId: string) =>
    request<AntigravityAgyLogin>(`/antigravity/agy/logins/${encodeURIComponent(loginId)}`),
  submitAntigravityAgyCode: (loginId: string, code: string) =>
    request<AntigravityAgyLogin>(`/antigravity/agy/logins/${encodeURIComponent(loginId)}/code`, {
      method: 'POST', body: JSON.stringify({ code }),
    }),
  cancelAntigravityAgyLogin: (loginId: string) =>
    request<void>(`/antigravity/agy/logins/${encodeURIComponent(loginId)}`, { method: 'DELETE' }),
  completeOAuthLogin: (loginId: string, payload: OAuthLoginCompleteRequest) =>
    request<OAuthAccount>(`/oauth-login/${encodeURIComponent(loginId)}/complete`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  clearOAuthAccountCooldown: (id: string) =>
    request<null>(`/oauth-accounts/${encodeURIComponent(id)}/cooldown/clear`, { method: 'POST' }),
  listChannelModels: (id: string) => request<ChannelModelsResponse>(`/channels/${encodeURIComponent(id)}/models`),
  discoverChannelModels: (payload: ModelDiscoveryRequest) =>
    request<ChannelModelsResponse>('/channels/model-discovery', { method: 'POST', body: JSON.stringify(payload) }),
  refreshChannelKeyModels: (channelId: string, keyId: string) =>
    request<Channel>(`/channels/${encodeURIComponent(channelId)}/keys/${encodeURIComponent(keyId)}/models/refresh`, { method: 'POST' }),
  getModelSuggestions: (models: string[]) =>
    request<ModelSuggestionsResponse>('/model-suggestions', { method: 'POST', body: JSON.stringify({ models }) }),
  probeChannelProtocols: (id: string, model: string | null = null, keyId: string | null = null) =>
    request<ProtocolProbeResponse>(`/channels/${encodeURIComponent(id)}/probe-protocols`, {
      method: 'POST',
      body: JSON.stringify({ model, keyId }),
    }),
  testChannelModel: (id: string, payload: ChannelModelTestRequest) =>
    request<ChannelModelTestResult>(`/channels/${encodeURIComponent(id)}/model-test`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  testOAuthAccountModel: (id: string, payload: ChannelModelTestRequest, options: { signal?: AbortSignal } = {}) =>
    request<ChannelModelTestResult>(`/oauth-accounts/${encodeURIComponent(id)}/model-test`, {
      ...options,
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  startOAuthAccountModelTest: (id: string, payload: ChannelModelTestRequest, jobId: string, options: { signal?: AbortSignal } = {}) =>
    request<OAuthModelTestJob>(`/oauth-accounts/${encodeURIComponent(id)}/model-test`, {
      ...options,
      method: 'POST',
      headers: { Prefer: 'respond-async', 'X-Model-Test-Id': jobId },
      body: JSON.stringify(payload),
    }),
  getOAuthAccountModelTest: (id: string, jobId: string, options: { signal?: AbortSignal } = {}) =>
    request<OAuthModelTestJob>(`/oauth-accounts/${encodeURIComponent(id)}/model-tests/${encodeURIComponent(jobId)}`, options),
  listIqQuestions: async (): Promise<IqQuestion[]> => {
    const questions: IqQuestion[] = []
    for (let offset = 0; ; offset += 200) {
      const page = await requestList<IqQuestion>('/iq-tests/questions?limit=200&offset=' + offset)
      questions.push(...page)
      if (page.length < 200) return questions
    }
  },
  createIqQuestion: (payload: IqQuestionInput) =>
    request<IqQuestion>('/iq-tests/questions', { method: 'POST', body: JSON.stringify(payload) }),
  updateIqQuestion: (id: number, payload: IqQuestionInput) =>
    request<IqQuestion>('/iq-tests/questions/' + id, { method: 'PUT', body: JSON.stringify(payload) }),
  deleteIqQuestion: (id: number) => request<void>('/iq-tests/questions/' + id, { method: 'DELETE' }),
  listIqBenchmarks: () => request<IqBenchmarkDefinition[]>('/iq-tests/benchmarks'),
  listIqJudges: () => request<IqJudgesResponse>('/iq-tests/judges'),
  listIqTargets: () => requestList<ModelTestTarget>('/iq-tests/targets'),
  listIqRuns: (limit = 50) => requestList<IqTestRunSummary>(`/iq-tests?limit=${limit}`),
  getIqRun: (id: number) => request<IqTestRunDetail>(`/iq-tests/${id}`),
  runIqTest: (payload: IqTestRunRequest) =>
    request<IqTestJob>('/iq-tests', { method: 'POST', body: JSON.stringify(payload) }),
  getIqTestJob: (jobId: string) => request<IqTestJob>('/iq-tests/jobs/' + jobId),
  submitIqManualVerdict: (id: number, payload: IqTestManualVerdictRequest) =>
    request<IqTestRunDetail>(`/iq-tests/${id}/manual-verdict`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  listModelTestTargets: () => requestList<ModelTestTarget>('/model-tests/targets'),
  getFingerprintInfo: () => request<FingerprintDetectorInfo>('/model-tests/fingerprint/info'),
  listFingerprintRuns: (limit = 20) => requestList<FingerprintRun>(`/model-tests/fingerprint?limit=${limit}`),
  getFingerprintRun: (id: number, options: RequestOptions = {}) => request<FingerprintRun>(`/model-tests/fingerprint/${id}`, options),
  runFingerprintTest: (payload: FingerprintRunRequest, options: RequestOptions = {}) =>
    request<FingerprintTestJob>('/model-tests/fingerprint', { ...options, method: 'POST', body: JSON.stringify(payload) }),
  getFingerprintTestJob: (jobId: string, options: RequestOptions = {}) =>
    request<FingerprintTestJob>('/model-tests/fingerprint/jobs/' + encodeURIComponent(jobId), options),
  getModelTestSettings: () => request<ModelTestSettings>('/model-test-settings'),
  getUpstreamModelSyncSettings: () => request<UpstreamModelSyncSettings>('/upstream-model-sync-settings'),
  updateUpstreamModelSyncSettings: (payload: { cronExpression: string }) =>
    request<UpstreamModelSyncSettings>('/upstream-model-sync-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  getSystemPromptSettings: () => request<SystemPromptSettings>('/system-prompt-settings'),
  updateSystemPromptSettings: (payload: SystemPromptSettingsRequest) =>
    request<SystemPromptSettings>('/system-prompt-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  getUpstreamRequestSettings: () => request<UpstreamRequestSettings>('/upstream-request-settings'),
  updateUpstreamRequestSettings: (payload: { overrides: UpstreamRequestOverrides }) =>
    request<UpstreamRequestSettings>('/upstream-request-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  refreshUpstreamHeaderCatalog: () =>
    request<UpstreamRequestSettings>('/upstream-request-settings/header-catalog/refresh', { method: 'POST' }),
  pinUpstreamHeaderProfile: (profileId: string, version: string) =>
    request<UpstreamRequestSettings>(`/upstream-request-settings/header-profiles/${encodeURIComponent(profileId)}/pin`, {
      method: 'PUT',
      body: JSON.stringify({ version }),
    }),
  unpinUpstreamHeaderProfile: (profileId: string) =>
    request<UpstreamRequestSettings>(`/upstream-request-settings/header-profiles/${encodeURIComponent(profileId)}/pin`, {
      method: 'DELETE',
    }),
  updateModelTestSettings: (payload: { defaultPrompt: string }) =>
    request<ModelTestSettings>('/model-test-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  getNotificationSettings: (options: RequestOptions = {}) => request<NotificationSettings>('/notification-settings', options),
  updateNotificationSettings: (payload: NotificationSettingsRequest) =>
    request<NotificationSettings>('/notification-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  listNotificationTargets: (options: RequestOptions = {}) => requestList<NotificationTargetResponse>('/notification-targets', options),
  createNotificationTarget: (payload: NotificationTargetRequest) =>
    request<NotificationTargetResponse>('/notification-targets', { method: 'POST', body: JSON.stringify(payload) }),
  updateNotificationTarget: (id: string, payload: NotificationTargetRequest) =>
    request<NotificationTargetResponse>(`/notification-targets/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) }),
  deleteNotificationTarget: (id: string) =>
    request<null>(`/notification-targets/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  testNotificationTarget: (id: string, options: RequestOptions = {}) =>
    request<NotificationTestResponse>(`/notification-targets/${encodeURIComponent(id)}/test`, { ...options, method: 'POST' }),
  listNotificationDeliveries: ({ targetId, page = 1, pageSize = 20 }: NotificationDeliveryPageOptions = {}, options: RequestOptions = {}) => {
    const params = new URLSearchParams({ page: String(page), pageSize: String(pageSize) })
    if (targetId) params.set('targetId', targetId)
    return request<NotificationDeliveryPage>('/notification-deliveries?' + params, options)
  },
  getWebSearchSettings: () => request<WebSearchSettings>('/web-search-settings'),
  updateWebSearchSettings: (payload: WebSearchSettingsRequest) =>
    request<WebSearchSettings>('/web-search-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  getChannelEgressSettings: () => request<ChannelEgressSettings>('/channel-egress-settings'),
  updateChannelEgressSettings: (payload: ChannelEgressSettingsRequest) =>
    request<ChannelEgressSettings>('/channel-egress-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  getKeyAutoDisableSettings: () => request<KeyAutoDisableSettingsResponse>('/key-auto-disable-settings'),
  updateKeyAutoDisableSettings: (payload: KeyAutoDisableSettingsRequest) =>
    request<KeyAutoDisableSettingsResponse>('/key-auto-disable-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  getChannelKeyDisablePolicy: (channelId: string) =>
    request<ChannelKeyDisablePolicyResponse>(`/channels/${encodeURIComponent(channelId)}/key-disable-policy`),
  updateChannelKeyDisablePolicy: (channelId: string, payload: ChannelKeyDisablePolicyRequest) =>
    request<ChannelKeyDisablePolicyResponse>(`/channels/${encodeURIComponent(channelId)}/key-disable-policy`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),

  listClientKeys: () => requestList<ClientKey>('/client-keys'),
  createClientKey: (payload: ClientKeyRequest) =>
    request<ClientKeyCreated>('/client-keys', { method: 'POST', body: JSON.stringify(payload) }),
  updateClientKey: (id: string, payload: ClientKeyRequest) =>
    request<ClientKey>(`/client-keys/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) }),
  deleteClientKey: (id: string) =>
    request<null>(`/client-keys/${encodeURIComponent(id)}`, { method: 'DELETE' }),

  rotateClientKey: (id: string) =>
    request<ClientKeyCreated>('/client-keys/' + encodeURIComponent(id) + '/rotate', { method: 'POST' }),
  revokeClientKey: (id: string) =>
    request<ClientKey>('/client-keys/' + encodeURIComponent(id) + '/revoke', { method: 'POST' }),

  listAuditLogs: ({ limit = 100, beforeId = null, from = null, to = null, actor = null, action = null, result = null }: AuditLogPageOptions = {}) => {
    const params = new URLSearchParams({ limit: String(limit) })
    if (beforeId != null) params.set('beforeId', String(beforeId))
    if (from != null) params.set('from', String(from))
    if (to != null) params.set('to', String(to))
    if (actor) params.set('actor', actor)
    if (action) params.set('action', action)
    if (result) params.set('result', result)
    return requestList<AdminAuditLog>('/audit-logs?' + params)
  },

  listModelPrices: () => requestList<ModelPrice>('/model-prices'),
  getModelPrices: () => requestList<ModelPrice>('/model-prices'),
  getModelPriceReference: (model: string) =>
    request<ModelPriceReference>(`/model-prices/reference?model=${encodeURIComponent(model)}`),
  createModelPrice: (payload: ModelPriceRequest) =>
    request<ModelPrice>('/model-prices', { method: 'POST', body: JSON.stringify(payload) }),
  updateModelPrice: (id: string, payload: ModelPriceRequest) =>
    request<ModelPrice>(`/model-prices/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) }),
  deleteModelPrice: (id: string) =>
    request<null>(`/model-prices/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  listModelDefaultPrices: () => requestList<ModelDefaultPrice>('/model-default-prices'),
  createModelDefaultPrice: (payload: ModelDefaultPriceRequest) =>
    request<ModelDefaultPrice>('/model-default-prices', { method: 'POST', body: JSON.stringify(payload) }),
  updateModelDefaultPrice: (id: string, payload: ModelDefaultPriceRequest) =>
    request<ModelDefaultPrice>(`/model-default-prices/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) }),
  deleteModelDefaultPrice: (id: string) =>
    request<null>(`/model-default-prices/${encodeURIComponent(id)}`, { method: 'DELETE' }),

  listRequestLogs: ({ limit = 100, beforeId = null, ...filters }: RequestLogPageOptions = {}) => {
    const params = new URLSearchParams({ limit: String(limit) })
    if (beforeId != null) params.set('beforeId', String(beforeId))
    for (const [key, value] of Object.entries(filters)) {
      if (value != null && value !== '') params.set(key, String(value))
    }
    return requestList<RequestLog>('/request-logs?' + params)
  },
  listRequestLogFilterOptions: ({ from, to }: Pick<RequestLogPageOptions, 'from' | 'to'> = {}) => {
    const params = new URLSearchParams()
    if (from != null) params.set('from', String(from))
    if (to != null) params.set('to', String(to))
    return request<RequestLogFilterOptions>('/request-logs/filter-options?' + params)
  },
  getRequestLogBody: (id: number) => request<{ body: string }>('/request-logs/' + id + '/body'),
  getUsageReport: ({ from, to, clientKeyId = null, channelId = null, model = null, protocol = null, timezoneOffsetMinutes = 0 }: UsageReportQuery, options: RequestOptions = {}) => {
    const params = new URLSearchParams({ from: String(from), to: String(to) })
    if (clientKeyId) params.set('clientKeyId', clientKeyId)
    if (channelId) params.set('channelId', channelId)
    if (model) params.set('model', model)
    if (protocol) params.set('protocol', protocol)
    if (timezoneOffsetMinutes) params.set('timezoneOffsetMinutes', String(timezoneOffsetMinutes))
    return request<UsageReport>(`/usage-report?${params}`, options)
  },
  getRetentionPolicy: () => request<RetentionPolicy>('/request-log-retention'),
  updateRetentionPolicy: (payload: { cleanupEnabled: boolean; requestBodyLoggingEnabled: boolean; requestBodyLogLimitKiB?: number }) =>
    request<RetentionPolicy>('/request-log-retention', { method: 'PUT', body: JSON.stringify(payload) }),
  cleanupRequestLogs: () => request<CleanupResult>('/request-log-retention/cleanup', { method: 'POST' }),
}
