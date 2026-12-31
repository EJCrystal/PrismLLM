import type { ModelRouteCredential, ModelRouteDetail, ModelRouteEditTarget, ModelRouteTarget } from '../types/api'

const reasonLabels: Record<string, string> = {
  channel_missing: '渠道不存在',
  channel_disabled: '渠道已停用',
  model_unmapped: '无有效模型映射',
  credential_missing: '未配置密钥',
  credential_removed: '密钥已删除或不再授权此模型',
  credential_disabled: '密钥已停用',
  model_unsupported: '密钥未授权此模型',
  protocol_unsupported: '没有可用协议',
  route_disabled: '仅此模型已禁用',
}

export function isRouteAvailable(key: ModelRouteCredential): boolean {
  return key.selectable && !key.routeDisabled
}

export function reasonLabel(key: ModelRouteCredential): string {
  if (isRouteAvailable(key)) return '可参与路由'
  if (key.reason === 'credential_disabled') {
    switch (key.credentialState) {
      case 'MANUAL_DISABLED': return '密钥已手动停用'
      case 'AUTO_TEMPORARY': return '密钥已临时停用'
      case 'AUTO_PERMANENT': return '密钥已自动永久停用'
    }
  }
  return reasonLabels[key.reason ?? ''] ?? (key.routeDisabled ? '仅此模型已禁用' : '当前不可用')
}

const channelActions: Record<string, { label: string; section: ModelRouteEditTarget['section'] }> = {
  channel_disabled: { label: '管理渠道', section: 'routing' },
  model_unmapped: { label: '查看映射', section: 'models' },
  protocol_unsupported: { label: '管理协议', section: 'protocols' },
}

/** 仅在没有可选密钥时汇总原因。一个密钥可以同时拥有多个上游映射。 */
export function preferredChannelIssue(detail: ModelRouteDetail, { channelId, credentialId }: ModelRouteTarget) {
  const channel = detail.preferredChannels?.find(item => item.channelId === channelId)
  const pool = detail.availableCredentials.filter(item => item.channelId === channelId)
  const keys = credentialId ? pool.filter(item => item.credentialId === credentialId) : pool
  const channelName = channel?.channelName ?? pool[0]?.channelName ?? channelId
  const first = keys[0]
  const name = credentialId ? channelName + ' / ' + (first?.credentialName ?? credentialId) : channelName
  const sharedReason = first && keys.every(key => key.reason === first.reason) ? first.reason : null
  const reason = channel?.reason ?? sharedReason ?? (credentialId && !first ? 'credential_removed' : null)
  const commonLabel = first && keys.every(key => reasonLabel(key) === reasonLabel(first)) ? reasonLabel(first) : null
  const label = reasonLabels[channel?.reason ?? ''] ?? commonLabel ?? reasonLabels[reason ?? ''] ??
    (keys.length ? '无可用密钥' : '当前不可用')
  const shortLabel = reason === 'credential_disabled' ? '密钥停用' : label
  const messages: string[] = []
  if (channel?.enabled) messages.push('渠道已启用')
  if (channel && channel.totalKeys > 0) messages.push('共 ' + channel.totalKeys + ' 把密钥')
  if (pool.length) messages.push(pool.length + ' 把已授权此模型')
  if (reason === 'model_unmapped') messages.push('请检查上游模型与对外模型的映射')
  if (reason === 'model_unsupported') messages.push('请在上游密钥中授权此模型')
  if (reason === 'credential_removed') messages.push('请移除此顺位，或检查渠道中的模型授权')

  const action = channelActions[reason ?? ''] ?? { label: '管理密钥', section: 'keys' as const }
  const target: ModelRouteEditTarget = { modelId: detail.modelId, channelId, section: action.section }
  if (action.section === 'keys') {
    const keyId = credentialId ?? keys.find(key => key.reason === 'credential_disabled')?.credentialId ?? first?.credentialId
    if (keyId && first) target.keyId = keyId
  }
  return {
    channelId, credentialId, name, label, shortLabel, keys, action, target,
    description: messages.join('，'),
    policyOnly: reason === 'route_disabled',
    canEdit: !!channel || pool.length > 0,
  }
}
