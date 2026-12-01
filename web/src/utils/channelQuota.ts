import type { ChannelQuotaSettings, ChannelQuotaSettingsRequest, ChannelQuotaSnapshot } from '../types/api'
import { currencySymbol } from './format'

export interface ChannelQuotaDraft {
  providerId: string
  newApiMode: 'system' | 'token'
  credentialSource: NonNullable<ChannelQuotaSettings['credentialSource']>
  userId: string
  credential: string
  clearCredential: boolean
  configText: string
  savedProviderId: string
  savedCredentialSet: boolean
  initialSignature: string
}

export function quotaDraftSignature(draft: ChannelQuotaDraft): string {
  const { providerId, newApiMode, credentialSource, userId, credential, clearCredential, configText } = draft
  return JSON.stringify({ providerId, newApiMode, credentialSource, userId, credential, clearCredential, configText })
}

export function createQuotaDraft(quota?: ChannelQuotaSettings | null): ChannelQuotaDraft {
  const config = { ...(quota?.config || {}) }
  if (quota?.providerId === 'new-api') {
    delete config.authMode
    delete config.userId
  }
  const draft: ChannelQuotaDraft = {
    providerId: quota?.providerId || '',
    newApiMode: quota?.providerId === 'new-api' && quota.config?.authMode !== 'system' ? 'token' : 'system',
    credentialSource: quota?.credentialSource ?? 'CHANNEL_KEY',
    userId: String(quota?.config?.userId || ''),
    credential: '',
    clearCredential: false,
    configText: JSON.stringify(config, null, 2),
    savedProviderId: quota?.providerId || '',
    savedCredentialSet: Boolean(quota?.credentialSet),
    initialSignature: '',
  }
  draft.initialSignature = quotaDraftSignature(draft)
  return draft
}

export function buildQuotaDraftSettings(draft: ChannelQuotaDraft): ChannelQuotaSettingsRequest {
  if (draft.providerId === 'new-api') return buildNewApiQuotaSettings(draft.configText, {
    mode: draft.newApiMode, userId: draft.userId, credential: draft.credential, clearCredential: draft.clearCredential,
  })
  return buildProviderQuotaSettings(draft.providerId, draft.configText, draft)
}

export function validateQuotaDraft(draft: ChannelQuotaDraft): ChannelQuotaSettingsRequest {
  const settings = buildQuotaDraftSettings(draft)
  const credentialSet = draft.providerId === draft.savedProviderId && draft.savedCredentialSet
  if (settings.credentialSource === 'DEDICATED' && !credentialSet && !settings.credential && !settings.clearCredential) {
    throw new Error(draft.providerId === 'new-api' ? '请填写系统访问令牌' : '请填写专用查询凭据')
  }
  return settings
}

export function buildQuotaSettings(providerId: string, configText: string): ChannelQuotaSettings {
  if (!providerId) return { providerId: '', config: {} }
  let config: unknown
  try { config = JSON.parse(configText.trim() || '{}') } catch { throw new Error('插件配置必须是有效的 JSON 对象') }
  if (config === null || typeof config !== 'object' || Array.isArray(config)) throw new Error('插件配置必须是 JSON 对象')
  if (new TextEncoder().encode(JSON.stringify(config)).length > 8192) throw new Error('插件配置不能超过 8 KB')
  return { providerId, config: config as ChannelQuotaSettings['config'] }
}

export function buildProviderQuotaSettings(providerId: string, configText: string, options: {
  credentialSource: NonNullable<ChannelQuotaSettings['credentialSource']>; credential?: string; clearCredential?: boolean
}): ChannelQuotaSettingsRequest {
  const settings: ChannelQuotaSettingsRequest = buildQuotaSettings(providerId, configText)
  if (!providerId) return settings
  settings.credentialSource = options.credentialSource
  if (options.credentialSource === 'DEDICATED') {
    const credential = options.credential?.trim()
    if (credential && options.clearCredential) throw new Error('不能同时更换和清除查询凭据')
    if (credential) settings.credential = credential
    if (options.clearCredential) settings.clearCredential = true
  }
  return settings
}

export function buildNewApiQuotaSettings(configText: string, options: {
  mode: 'token' | 'system'; userId: string; credential?: string; clearCredential?: boolean
}): ChannelQuotaSettingsRequest {
  const settings: ChannelQuotaSettingsRequest = buildQuotaSettings('new-api', configText)
  settings.config.authMode = options.mode
  if (options.mode === 'system') {
    const userId = options.userId.trim()
    if (!/^[0-9]{1,19}$/.test(userId) || BigInt(userId) <= 0n || BigInt(userId) > 9223372036854775807n) {
      throw new Error('New API 用户 ID 必须为正整数')
    }
    settings.config.userId = BigInt(userId).toString()
    settings.credentialSource = 'DEDICATED'
    const credential = options.credential?.trim()
    if (credential) settings.credential = credential
    if (options.clearCredential) settings.clearCredential = true
    if (settings.clearCredential && credential) throw new Error('不能同时更换和清除系统访问令牌')
  } else {
    delete settings.config.userId
    settings.credentialSource = 'CHANNEL_KEY'
  }
  if (new TextEncoder().encode(JSON.stringify(settings.config)).length > 8192) throw new Error('插件配置不能超过 8 KB')
  return settings
}

export function quotaStatus(result: Pick<ChannelQuotaSnapshot, 'status'>): { label: string; className: string } {
  switch (result.status) {
    case 'AVAILABLE': return { label: '已查询', className: 'success' }
    case 'UNLIMITED': return { label: '无限制', className: 'success' }
    case 'UNSUPPORTED': return { label: '无法查询共享额度', className: 'warning' }
    case 'AUTHENTICATION_FAILED': return { label: '上游认证失败', className: 'danger' }
    case 'RATE_LIMITED': return { label: '查询受限', className: 'warning' }
    case 'DISABLED': return { label: '未启用', className: 'neutral' }
    default: return { label: '查询失败', className: 'danger' }
  }
}

export function quotaBalance(result: ChannelQuotaSnapshot): string {
  if (result.status === 'UNLIMITED') return '无限制'
  if (result.status !== 'AVAILABLE' || result.remaining == null) return '—'
  if (!result.unit) return result.remaining
  // USD 显示符号前缀（如 $0）；其余单位（如 quota）保持「数值 单位」。
  const symbol = currencySymbol(result.unit)
  return symbol === result.unit ? `${result.remaining} ${result.unit}` : `${symbol}${result.remaining}`
}
