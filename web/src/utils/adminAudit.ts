import type { KeyAutoDisableSettingsResponse, JsonObject } from '../types/api'
import { keyAutoDisableRuleLabel } from './keyAutoDisable'

const activeActionLabels: Record<string, string> = {
  'admin.login': '管理员登录',
  'admin.logout': '管理员退出',
  'admin.model_suggestions': '匹配参考模型',
  'admin.write': '其他管理操作',
  'egress_proxy.create': '添加出口代理',
  'egress_proxy.update': '更新出口代理',
  'egress_proxy.delete': '删除出口代理',
  'egress_proxy.test': '测试出口代理',
  'account.avatar.update': '更新管理员头像',
  'account.password.update': '修改管理员密码',
  'model_route.update': '更新模型路由',
  'model_route.pin.update': '更新模型首选渠道',
  'model_route.credential_policy.update': '更新模型密钥路由策略',
  'model_routing_settings.update': '更新模型调度设置',
  'model_routing_policy.update': '更新模型调度策略',
  'model_route_profile.create': '创建路由规则组',
  'model_route_profile.update': '更新路由规则组',
  'model_route_profile.delete': '删除路由规则组',
  'model_route_rule.create': '创建路由规则',
  'model_route_rule.update': '更新路由规则',
  'model_route_rule.delete': '删除路由规则',
  'channel.discover_models': '发现渠道模型',
  'channel.probe_protocols': '探测渠道协议',
  'channel.model_test': '测试渠道模型',
  'channel.cooldown.clear': '清除渠道冷却',
  'channel.key_disable_policy.update': '更新渠道密钥禁用策略',
  'iq_question.create': '新增检测题目',
  'iq_question.update': '修改检测题目',
  'iq_question.delete': '删除检测题目',
  'iq_test.run': '运行智商检测',
  'iq_test.manual_verdict': '保存智商检测人工判定',
  'model_test.fingerprint_run': '运行指纹检测',
  'channel.create': '创建渠道',
  'channel.update': '更新渠道',
  'channel.delete': '删除渠道',
  'channel_key.auto_disable': '自动禁用上游密钥',
  'channel_key.auto_recover': '自动恢复上游密钥',
  'channel_key.models.refresh': '立即同步密钥模型',
  'key_auto_disable_settings.update': '更新密钥自动禁用规则',
  'client_key.create': '创建调用方密钥',
  'client_key.update': '更新调用方密钥',
  'client_key.delete': '删除调用方密钥',
  'client_key.rotate': '轮换调用方密钥',
  'client_key.revoke': '撤销调用方密钥',
  'model_price.create': '创建模型单价',
  'model_price.batch': '批量套用模型单价',
  'model_price.update': '更新模型单价',
  'model_price.delete': '删除模型单价',
  'model_default_price.create': '创建模型默认价',
  'model_default_price.update': '更新模型默认价',
  'model_default_price.delete': '删除模型默认价',
  'model_test_settings.update': '更新模型测试设置',
  'upstream_request_settings.update': '更新上游请求配置',
  'system_prompt_settings.update': '更新系统提示词配置',
  'redaction.settings.update': '更新请求脱敏设置',
  'notification.settings.update': '更新通知全局设置',
  'notification.target.create': '创建通知目标',
  'notification.target.update': '更新通知目标',
  'notification.target.delete': '删除通知目标',
  'notification.test': '发送测试通知',
  'request_log.retention.update': '更新请求日志保留策略',
  'request_log.cleanup': '清理请求日志',
  'request_body_compression.verify': '验证历史请求正文压缩',
  'request_body_compression.start': '开始历史请求正文压缩',
  'request_body_compression.stop': '暂停历史请求正文压缩',
  'request_body_compression.resume': '继续历史请求正文压缩',
}

/** 历史 OAuth / Antigravity 及已移除出口代理白名单的审计动作文案（仅用于回显旧日志，不再出现在筛选下拉中）。 */
const legacyActionLabels: Record<string, string> = {
  'channel_egress_settings.update': '更新渠道出口白名单',
  'oauth_provider.enabled.update': '切换订阅提供商启停',
  'oauth_provider.model_mappings.update': '更新订阅提供商共享模型映射',
  'oauth_account.login.start': '发起订阅账号 OAuth 授权',
  'oauth_account.login': '完成订阅账号 OAuth 授权',
  'oauth_account.import': '导入订阅账号',
  'oauth_account.delete': '删除订阅账号',
  'antigravity.agy.profile.delete': '清理孤儿 agy 档案',
  'oauth_account.settings.update': '更新订阅账号设置',
  'oauth_account.policy.update': '更新订阅账号调度策略',
  'oauth_account.refresh': '刷新订阅账号 Token',
  'oauth_account.models.refresh': '同步订阅账号模型',
  'oauth_account.quota.refresh': '读取订阅账号上游额度',
  'oauth_account.cooldown.clear': '解除订阅账号冷却',
}

const actionLabels: Record<string, string> = {
  ...activeActionLabels,
  ...legacyActionLabels,
}

export const auditActionOptions = Object.entries(activeActionLabels)
  .map(([value, label]) => ({ value, label }))
  .sort((left, right) => left.label.localeCompare(right.label, 'zh-CN'))

export function auditActionLabel(action: string): string {
  return actionLabels[action] || action
}

export function auditResultLabel(result: string): string {
  return result === 'success' ? '成功' : result === 'failure' ? '失败' : String(result)
}

export function auditResultClass(result: string): string {
  return result === 'success' ? 'success' : 'danger'
}

interface AuditDetails {
  channelId?: string | number | null
  keyId?: string | number | null
  channelName?: string | null
  keyName?: string | null
  message?: string | null
  reason?: string | null
  ruleName?: string | null
  ruleId?: string | null
  count?: number | null
  authFailureStreak?: number | null
  failureCount?: number | null
  threshold?: number | null
  authFailureThreshold?: number | null
  failureThreshold?: number | null
  action?: string | null
  disableUntil?: number | string | null
  httpStatus?: number | null
  upstreamErrorCode?: string | null
  errorCode?: string | null
  previousState?: string | null
  state?: string | null
  provider?: string | null
  proxyUrl?: string | null
  model?: string | null
  benchmark?: string | null
  protocol?: string | null
  judgeId?: string | null
  judgeVerdict?: string | null
  id?: string | number | null
  verdict?: string | null
  score?: number | null
  decision?: string | null
  prediction?: string | null
  result?: string | null
  windowLimit?: number | null
  windowSeconds?: number | null
  maxConcurrentRequests?: number | null
  before?: KeyAutoDisableSettingsResponse | null
  after?: KeyAutoDisableSettingsResponse | null
}

export interface AuditEntry {
  action: string
  details?: AuditDetails | JsonObject | null
}

export function auditDetailsSummary(entry: AuditEntry | null | undefined): string {
  const details = entry?.details as AuditDetails | undefined
  if (!details) return ''
  if (entry?.action === 'channel_key.auto_disable') {
    return `${details.channelName || '—'} / ${details.keyName || '—'}：${details.message || '已禁用'}`
  }
  if (entry?.action === 'channel_key.auto_recover') {
    const reason = details.reason === 'expired' ? '到期自动恢复' : '探测成功恢复'
    return `${details.channelName || '—'} / ${details.keyName || '—'}：${reason}`
  }
  if (entry?.action === 'key_auto_disable_settings.update') return keyAutoDisableRuleLabel(details.after as KeyAutoDisableSettingsResponse | null | undefined)
  return ''
}

const DAILY_QUOTA_REASON_LABELS: Record<string, string> = {
  daily_request_limit: '每日请求上限已用完',
  daily_token_limit: '每日 token 上限已用完',
  daily_usd_limit: '每日 USD 上限已用完',
}

export type AuditDetailValue = string | number

export function auditDetailsRows(entry: AuditEntry | null | undefined): AuditDetailValue[][] {
  const details = entry?.details as AuditDetails | undefined
  if (!details) return []
  if (entry?.action === 'channel_key.auto_disable') {
    const count = details.count ?? details.authFailureStreak ?? details.failureCount
    const threshold = details.threshold ?? details.authFailureThreshold ?? details.failureThreshold
    const action = details.action === 'TEMPORARY'
      ? '临时停用'
      : details.action === 'PERMANENT' ? '永久停用' : '—'
    return [
      ['渠道 ID', displayDetail(details.channelId)],
      ['密钥 ID', displayDetail(details.keyId)],
      ['命中规则', details.ruleName
        ? `${details.ruleName}（${details.ruleId ?? '—'}）`
        : (details.reason ? DAILY_QUOTA_REASON_LABELS[details.reason] ?? displayDetail(details.reason) : '—')],
      ['命中次数', count != null ? `${count} 次 / 阈值 ${threshold ?? '—'} 次` : '—'],
      ['动作', action],
      ['恢复时间', details.disableUntil ? new Date(details.disableUntil).toLocaleString('zh-CN') : '—'],
      ['上游 HTTP', displayDetail(details.httpStatus)],
      ['上游错误码', details.upstreamErrorCode ?? details.errorCode ?? '—'],
    ]
  }
  if (entry?.action === 'channel_key.auto_recover') {
    return [
      ['渠道 ID', displayDetail(details.channelId)],
      ['密钥 ID', displayDetail(details.keyId)],
      ['原状态', displayDetail(details.previousState)],
      ['当前状态', displayDetail(details.state)],
      ['恢复原因', details.reason === 'probe_success' ? '到期探测成功' : details.reason === 'expired' ? '到期自动恢复' : displayDetail(details.reason)],
    ]
  }
  if (entry?.action === 'key_auto_disable_settings.update') {
    return [
      ['修改前', keyAutoDisableRuleLabel(details.before)],
      ['修改后', keyAutoDisableRuleLabel(details.after)],
    ]
  }
  if (entry?.action === 'oauth_account.import') {
    return [
      ['渠道 ID', displayDetail(details.channelId)],
      ['密钥 ID', displayDetail(details.keyId)],
      ['提供方', displayDetail(details.provider)],
      ['账号代理', displayDetail(details.proxyUrl)],
    ]
  }
  if (entry?.action === 'oauth_account.policy.update') {
    return [
      ['密钥 ID', displayDetail(details.keyId)],
      ['窗口请求数', details.windowLimit == null ? '不限制' : details.windowLimit],
      ['窗口时长（秒）', displayDetail(details.windowSeconds)],
      ['单号最大并发', displayDetail(details.maxConcurrentRequests)],
    ]
  }
  if (entry?.action === 'oauth_account.refresh') {
    return [
      ['密钥 ID', displayDetail(details.keyId)],
      ['结果', details.result === 'success' ? '成功' : details.result === 'failed' ? '失败' : displayDetail(details.result)],
      ['错误码', displayDetail(details.errorCode)],
    ]
  }
  if (entry?.action === 'oauth_account.quota.refresh') {
    return [
      ['密钥 ID', displayDetail(details.keyId)],
      ['结果', details.result === 'success' ? '成功' : details.result === 'failed' ? '失败' : displayDetail(details.result)],
      ['错误码', displayDetail(details.errorCode)],
    ]
  }
  if (entry?.action === 'oauth_account.cooldown.clear') {
    return [['密钥 ID', displayDetail(details.keyId)]]
  }
  if (entry?.action === 'iq_test.run') {
    return [
      ['渠道 ID', displayDetail(details.channelId)],
      ['模型', displayDetail(details.model)],
      ['题目', details.benchmark === 'pelican' ? '鹈鹕骑行' : details.benchmark === 'candy' ? '糖果测试' : displayDetail(details.benchmark)],
      ['凭据 ID', displayDetail(details.keyId)],
      ['协议', displayDetail(details.protocol)],
      ['判分器', displayDetail(details.judgeId)],
      ['判分结论', displayDetail(details.judgeVerdict)],
    ]
  }
  if (entry?.action === 'iq_test.manual_verdict') {
    return [
      ['记录 ID', displayDetail(details.id)],
      ['结论', details.verdict === 'passed' ? '通过' : details.verdict === 'incorrect' ? '未通过' : displayDetail(details.verdict)],
      ['评分', details.score == null ? '未评分' : `${details.score} / 5`],
    ]
  }
  if (entry?.action === 'model_test.fingerprint_run') {
    return [
      ['渠道 ID', displayDetail(details.channelId)],
      ['模型', displayDetail(details.model)],
      ['凭据 ID', displayDetail(details.keyId)],
      ['协议', displayDetail(details.protocol)],
      ['判定', displayDetail(details.decision)],
      ['预测模型', displayDetail(details.prediction)],
    ]
  }
  return []
}

function displayDetail(value: string | number | null | undefined): AuditDetailValue {
  return value == null ? '—' : value
}
