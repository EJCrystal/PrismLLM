import type { Channel, ChannelEgressProxy, ChannelEgressProxyRequest, ChannelKeyState, ChannelRequest, ProtocolId } from '../types/api'
import { buildChannelKeyRateLimitPayload } from './channelKeyRateLimit'
import { quotaDraftSignature, validateQuotaDraft, type ChannelQuotaDraft } from './channelQuota'

/**
 * 将渠道编辑表单转换为管理 API 请求体。
 *
 * @param {object} form 渠道表单
 * @param {string[]} authorizedModels 已授权上游模型
 * @param {Record<string, string>} canonicalModels 上游模型到对外 ID 的映射
 * @param {Record<string, {canonicalModelId: string|null, mappingSource: string|null}>} originalMappings 编辑前的映射
 * @param {Array<object>} keys 渠道密钥草稿；为空时回退到旧版单凭据字段
 * @returns {object}
 */
export interface ChannelFormDraft {
  name: string
  baseUrl: string
  credential?: string | null
  authType?: string | null
  protocolAuthTypes?: Record<string, string> | null
  protocolBaseUrls?: Record<string, string> | null
  protocols: string[]
  enabled: boolean
  requestPassthrough?: boolean
  requestPassthroughHeadersText?: string
  responsesWebSocket?: boolean
  requestOverrides?: ChannelRequest['requestOverrides'] | null
  egressProxies?: ChannelEgressProxyDraft[]
}

export interface ChannelEgressProxyDraft extends ChannelEgressProxy {
  authenticationEnabled?: boolean
  password?: string
}

export function proxyAuthenticationEnabled(proxy: ChannelEgressProxyDraft): boolean {
  return proxy.authenticationEnabled ?? Boolean(proxy.username || proxy.passwordSet || proxy.password)
}

export function channelProxyConfigurationSnapshot(proxies: ChannelEgressProxyDraft[]): string {
  return JSON.stringify(proxies.map(proxy => ({
    id: proxy.id, name: proxy.name, url: proxy.url,
    username: proxyAuthenticationEnabled(proxy) ? proxy.username || null : null,
    passwordSet: proxyAuthenticationEnabled(proxy) && Boolean(proxy.passwordSet),
    password: proxyAuthenticationEnabled(proxy) ? proxy.password || '' : '',
  })))
}

export function buildChannelProxyPayload(proxy: ChannelEgressProxyDraft): ChannelEgressProxyRequest {
  const result: ChannelEgressProxyRequest = { id: proxy.id, name: proxy.name.trim(), url: proxy.url.trim() }
  if (!result.name || result.name.length > 100) throw new Error('请填写 1..100 个字符的出口代理名称')
  let address: URL
  try { address = new URL(result.url) } catch { throw new Error('出口代理地址无效') }
  if (result.url.length > 500 || !/^(http|socks5):\/\/[^/?#@\\\s]+\/?$/.test(result.url) || !address.hostname || address.username || address.password || (address.port && Number(address.port) < 1)) {
    throw new Error('出口代理必须是 http://主机:端口 或 socks5://主机:端口；账号密码请单独填写')
  }
  if (!proxyAuthenticationEnabled(proxy)) {
    if (proxy.authenticationEnabled === false || proxy.username || proxy.passwordSet) result.clearAuthentication = true
    return result
  }
  const username = proxy.username?.trim() || ''
  const password = proxy.password || ''
  const bytes = (value: string) => new TextEncoder().encode(value).length
  const controls = /[\u0000-\u001f\u007f-\u009f]/
  if (!username || bytes(username) > 255 || controls.test(username) || (address.protocol === 'http:' && username.includes(':'))) {
    throw new Error('代理账号必须为 1..255 字节，不能包含控制字符；HTTP 代理账号不能包含冒号')
  }
  if ((!password && !proxy.passwordSet) || bytes(password) > 255 || controls.test(password)) {
    throw new Error('请填写 1..255 字节的代理密码；已保存密码可留空保留')
  }
  result.username = username
  if (password) result.password = password
  return result
}

export interface ChannelKeyDraft {
  id?: string | null
  state?: ChannelKeyState
  enabled?: boolean
  name?: string | null
  credential?: string | null
  stateVersion?: number | null
  configVersion?: number | null
  models?: string[] | null
  autoSyncModels?: boolean
  rateLimit?: unknown
  egressProxyId?: string | null
  quota?: ChannelQuotaDraft
}

export interface OriginalModelMapping {
  canonicalModelId: string | null
  mappingSource: string | null
}

/** Canonicalize editor mappings for dirty-state comparisons, not persistence. */
export function canonicalModelSnapshot(canonicalModels: Record<string, string>): Array<[string, string]> {
  return Object.entries(canonicalModels)
    .filter(([, value]) => value.trim() !== '')
    .sort(([left], [right]) => left.localeCompare(right))
}

/** 归一化模型级协议覆盖：仅保留渠道已启用的协议，去重并保留覆盖数组自身顺序（即跨协议转换优先级）；空数组视为继承（null）。 */
export function normalizeModelProtocolList(
  protocols: readonly string[] | null | undefined,
  channelProtocols: readonly string[],
): ProtocolId[] | null {
  if (!Array.isArray(protocols) || !protocols.length) return null
  const allowed = new Set(channelProtocols.map((item) => String(item ?? '').trim()).filter(Boolean))
  const result: ProtocolId[] = []
  for (const raw of protocols) {
    const protocol = String(raw ?? '').trim()
    if (!protocol || !allowed.has(protocol) || result.includes(protocol as ProtocolId)) continue
    result.push(protocol as ProtocolId)
  }
  return result.length ? result : null
}

/** 切换单模型的协议覆盖：继承态点击任意协议即设为仅该协议；覆盖态支持多选，新增协议追加在末尾，取消最后一项后恢复继承。 */
export function toggleModelProtocolOverride(
  current: readonly string[] | null | undefined,
  protocol: string,
  channelProtocols: readonly string[],
): ProtocolId[] | null {
  if (!channelProtocols.includes(protocol)) {
    return normalizeModelProtocolList(current, channelProtocols)
  }
  const active = normalizeModelProtocolList(current, channelProtocols)
  if (!active) return [protocol as ProtocolId]
  const next = active.includes(protocol as ProtocolId)
    ? active.filter((item) => item !== protocol)
    : [...active, protocol]
  return normalizeModelProtocolList(next, channelProtocols)
}

/** 渠道级协议收缩时，同步裁剪各模型的协议覆盖并保留剩余顺序；返回裁剪与恢复继承计数。 */
export function pruneModelProtocolsToChannel(
  modelProtocols: Record<string, string[]>,
  channelProtocols: readonly string[],
): { prunedCount: number; resetCount: number } {
  let prunedCount = 0
  let resetCount = 0
  for (const [modelId, current] of Object.entries(modelProtocols)) {
    const previous = Array.isArray(current) ? current : []
    if (!previous.length) {
      delete modelProtocols[modelId]
      continue
    }
    const next = normalizeModelProtocolList(previous, channelProtocols)
    if (!next) {
      delete modelProtocols[modelId]
      resetCount += 1
    } else if (next.length !== previous.length || next.some((item, index) => item !== previous[index])) {
      modelProtocols[modelId] = next
      prunedCount += 1
    }
  }
  return { prunedCount, resetCount }
}

/** Canonicalize per-model protocol overrides for dirty-state comparisons. */
export function modelProtocolSnapshot(
  modelProtocols: Record<string, string[]>,
  authorizedModels: readonly string[],
  channelProtocols: readonly string[],
): Array<[string, ProtocolId[]]> {
  const authorized = new Set(authorizedModels)
  return Object.entries(modelProtocols)
    .filter(([modelId]) => authorized.has(modelId))
    .map(([modelId, protocols]) => [modelId, normalizeModelProtocolList(protocols, channelProtocols)] as const)
    .filter((entry): entry is readonly [string, ProtocolId[]] => entry[1] !== null)
    .map(([modelId, protocols]) => [modelId, protocols] as [string, ProtocolId[]])
    .sort(([left], [right]) => left.localeCompare(right))
}

export function parseManualModelIds(text: string): string[] {
  const models = [...new Set(text.split(/[\s,，;；]+/u).filter(Boolean))]
  if (!models.length) throw new Error('请填写至少一个上游模型 ID')
  if (models.some((model) => model.length > 200)) {
    throw new Error('每个上游模型 ID 不能超过 200 个字符')
  }
  return models
}

export function normalizeProtocolBaseUrls(input: Record<string, string> | null | undefined): Record<string, string> {
  const result: Record<string, string> = {}
  for (const [protocol, raw] of Object.entries(input || {})) {
    const value = String(raw ?? '').trim()
    if (value) result[protocol] = value
  }
  return result
}

export function sameProtocolBaseUrls(
  left: Record<string, string> | null | undefined,
  right: Record<string, string> | null | undefined,
): boolean {
  const normalizedLeft = normalizeProtocolBaseUrls(left)
  const normalizedRight = normalizeProtocolBaseUrls(right)
  const leftKeys = Object.keys(normalizedLeft).sort()
  const rightKeys = Object.keys(normalizedRight).sort()
  return leftKeys.length === rightKeys.length
    && leftKeys.every((key, index) => key === rightKeys[index] && normalizedLeft[key] === normalizedRight[key])
}

export function buildChannelPayload(
  form: ChannelFormDraft,
  authorizedModels: string[],
  canonicalModels: Record<string, string>,
  originalMappings: Record<string, OriginalModelMapping> = {},
  keys: ChannelKeyDraft[] = [],
  modelProtocols: Record<string, string[]> = {},
): ChannelRequest {
  const proxies = form.egressProxies?.map(buildChannelProxyPayload)
  if (proxies) {
    if (proxies.length > 100) throw new Error('每个渠道最多配置 100 个出口代理')
    if (new Set(proxies.map(proxy => proxy.id)).size !== proxies.length) throw new Error('出口代理 ID 不能重复')
    if (new Set(proxies.map(proxy => proxy.name)).size !== proxies.length) throw new Error('出口代理名称不能重复')
    if (keys.some(key => key.egressProxyId && !proxies.some(proxy => proxy.id === key.egressProxyId))) {
      throw new Error('密钥绑定的出口代理不存在，请重新选择')
    }
  }
  const payload: ChannelRequest = {
    name: form.name.trim(),
    baseUrl: form.baseUrl.trim(),
    credential: keys.length ? null : String(form.credential ?? '').trim() || null,
    authType: form.authType || 'bearer',
    protocolAuthTypes: { ...(form.protocolAuthTypes || {}) },
    protocolBaseUrls: normalizeProtocolBaseUrls(form.protocolBaseUrls),
    protocols: [...form.protocols],
    enabled: form.enabled,
    ...(proxies ? { egressProxies: proxies } : {}),
    modelMappings: authorizedModels.map((upstreamModel) => {
      const canonicalModelId = canonicalModels[upstreamModel]?.trim() || null
      const original = originalMappings[upstreamModel]
      const mappingSource = canonicalModelId
        ? original?.canonicalModelId === canonicalModelId
          ? (original.mappingSource || 'manual')
          : 'manual'
        : null
      const protocols = normalizeModelProtocolList(modelProtocols[upstreamModel], form.protocols) ?? []
      return {
        upstreamModel,
        canonicalModelId,
        mappingSource,
        protocols,
      }
    }),
  }
  if (keys.length) {
    payload.keys = keys.map((key) => {
      const rawState = key.state ?? (key.enabled === false ? 'MANUAL_DISABLED' : key.id ? undefined : 'ACTIVE')
      const isAutoDisabled = rawState === 'AUTO_TEMPORARY' || rawState === 'AUTO_PERMANENT'
      if (!key.id && isAutoDisabled) {
        throw new Error(`密钥「${key.name || ''}」的状态只能提交 ACTIVE 或 MANUAL_DISABLED；自动停用状态由系统维护`)
      }
      if (rawState !== undefined && rawState !== 'ACTIVE' && rawState !== 'MANUAL_DISABLED' && !isAutoDisabled) {
        throw new Error(`密钥「${key.name || ''}」的状态只能提交 ACTIVE 或 MANUAL_DISABLED；自动停用状态由系统维护`)
      }
      const assignableState = (rawState === 'ACTIVE' || rawState === 'MANUAL_DISABLED') ? rawState : undefined
      return {
        id: key.id || null,
        ...(key.id && key.stateVersion != null ? { stateVersion: key.stateVersion } : {}),
        ...(key.id && key.configVersion != null ? { configVersion: key.configVersion } : {}),
        name: String(key.name ?? '').trim(),
        credential: String(key.credential ?? '').trim() || null,
        ...(assignableState ? { state: assignableState } : {}),
        models: [...new Set((key.models || []).map((model) => String(model).trim()).filter(Boolean))],
        ...(key.autoSyncModels != null ? { autoSyncModels: key.autoSyncModels } : {}),
        rateLimit: buildChannelKeyRateLimitPayload(key.rateLimit),
        ...(key.quota && quotaDraftSignature(key.quota) !== key.quota.initialSignature
          ? { quota: validateQuotaDraft(key.quota) } : {}),
        ...(key.egressProxyId !== undefined ? { egressProxyId: key.egressProxyId || null, clearEgressProxy: !key.egressProxyId } : {}),
      }
    })
  }
  if (form.requestOverrides != null) payload.requestOverrides = form.requestOverrides
  if (form.requestPassthrough != null) payload.requestPassthrough = form.requestPassthrough
  if (form.responsesWebSocket != null) payload.responsesWebSocket = form.responsesWebSocket
  // 开关关闭时不提交隐藏的输入，保留服务端已保存的名单。
  if (form.requestPassthrough && form.requestPassthroughHeadersText != null) {
    const names = form.requestPassthroughHeadersText.split(/[,，\r\n]/).map(name => name.trim().toLowerCase()).filter(Boolean)
    payload.requestPassthroughHeaders = [...new Set(names)]
  }
  return payload
}

/**
 * 合并协议探测结果：保留用户已设置的优先级，新探测到的协议追加到末尾。
 *
 * @param {string[]} existing 当前协议顺序
 * @param {string[]} supported 探测到的协议
 * @returns {string[]}
 */
export function mergeProbedProtocols(existing: string[], supported: string[]): string[] {
  const retained = existing.filter((protocol) => supported.includes(protocol))
  return [...retained, ...supported.filter((protocol) => !retained.includes(protocol))]
}

export function removeProbeAddedProtocols(selected: string[], probeAdded: string[]): string[] {
  const probeAddedSet = new Set(probeAdded)
  return selected.filter((protocol) => !probeAddedSet.has(protocol))
}

/**
 * 判断密钥是否可路由，与后端 `ChannelKeyState.isRoutableAt` 保持同一口径。
 * ACTIVE 为真；AUTO_TEMPORARY 需要停用到期且探测租约也已结束；其余为假。
 */
export function isKeyRoutable(
  key: Pick<import('../types/api').ChannelKey, 'state' | 'autoDisableUntil' | 'probeUntil'> | null | undefined,
  now = Date.now(),
): boolean {
  if (!key) return false
  if (key.state === 'ACTIVE') return true
  if (key.state === 'AUTO_TEMPORARY') {
    if (!key.autoDisableUntil || now < key.autoDisableUntil) return false
    // 探测租约未结束时这条密钥只是"到期"，还没有重新参与路由。
    return !key.probeUntil || now >= key.probeUntil
  }
  return false
}

export type ChannelRoutingStatus = 'DISABLED' | 'NO_ROUTABLE_KEYS' | 'ACTIVE'

export function channelRoutingStatus(channel: Pick<Channel, 'enabled' | 'keys'> | null | undefined, now = Date.now()): ChannelRoutingStatus {
  if (!channel?.enabled) return 'DISABLED'
  const keys = channel.keys ?? []
  if (!keys.length) return 'NO_ROUTABLE_KEYS'
  return keys.some((key) => isKeyRoutable(key, now)) ? 'ACTIVE' : 'NO_ROUTABLE_KEYS'
}

export function channelRoutingHint(channel: Pick<Channel, 'enabled' | 'keys'> | null | undefined, now = Date.now()): string {
  if (channelRoutingStatus(channel, now) !== 'NO_ROUTABLE_KEYS') return ''
  return channel?.keys?.length ? '密钥全部停用' : '未配置密钥'
}

export function buildChannelTogglePayload(channel: Pick<Channel, 'name' | 'baseUrl' | 'authType' | 'protocolAuthTypes' | 'protocols'>, enabled: boolean): ChannelRequest {
  return {
    name: channel.name,
    baseUrl: channel.baseUrl,
    authType: channel.authType || 'bearer',
    ...(Object.keys(channel.protocolAuthTypes || {}).length
      ? { protocolAuthTypes: { ...(channel.protocolAuthTypes || {}) } }
      : {}),
    protocols: [...(channel.protocols || [])],
    enabled,
  }
}
