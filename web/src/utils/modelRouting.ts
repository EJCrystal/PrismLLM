import type { ModelRouteSummary, ModelRoutingPolicy } from '../types/api'

export interface SelectOption<T extends string = string> {
  value: T
  label: string
  hint?: string
}

export const ROUTE_MODE_OPTIONS: ReadonlyArray<SelectOption> = [
  { value: 'manual', label: '手动顺序', hint: '拖动、上移/下移或双击序号调整尝试顺序。' },
  { value: 'auto', label: '自动顺序', hint: '按渠道与密钥优先级自动生成候选；手动编辑已禁用。' },
  { value: 'rules', label: '规则匹配', hint: '按命中的路由规则生成候选；手动编辑已禁用。' },
  { value: 'augment', label: '规则 + 手动', hint: '手动条目在前，可编辑并单独保存；规则结果自动追加且不会固化为手动条目。' },
  { value: 'disabled', label: '停用', hint: '保存后该模型停止接收请求，不对外暴露。' },
]

export const ROUTING_STRATEGY_OPTIONS: ReadonlyArray<SelectOption> = [
  { value: 'adaptive', label: '自适应', hint: '综合成功率、P95 延迟、在途并发与权重评分调度' },
  { value: 'ordered', label: '按序', hint: '严格按有效路由顺序尝试' },
  { value: 'weighted', label: '加权', hint: '按密钥权重平滑加权轮询' },
  { value: 'round_robin', label: '轮询', hint: '同优先级分桶内轮流分发' },
  { value: 'least_busy', label: '最少在途', hint: '优先选择当前在途请求最少的凭据' },
]

export const PRIORITY_MODE_OPTIONS: ReadonlyArray<SelectOption> = [
  { value: 'hard', label: '严格分桶', hint: '先按渠道/密钥优先级分桶，同桶内再执行调度策略' },
  { value: 'soft', label: '软权重', hint: '跨优先级按权重与评分综合排序（仅支持加权与自适应）' },
]

export const RULE_MATCH_TYPE_OPTIONS: ReadonlyArray<SelectOption> = [
  { value: 'exact', label: '精确匹配', hint: '模型 ID 完全一致，例如 gpt-5.4' },
  { value: 'prefix', label: '前缀匹配', hint: '以前缀开头，例如 claude-' },
  { value: 'glob', label: '通配符', hint: '支持 * 通配，例如 claude-*' },
  { value: 'regex', label: '正则', hint: 'RE2 正则完整匹配，例如 ^gpt-5\\..*' },
]

export function routeModeLabel(mode: string | null | undefined): string {
  return ROUTE_MODE_OPTIONS.find(option => option.value === mode)?.label ?? mode ?? '手动顺序'
}

export function routeModeHint(mode: string | null | undefined): string {
  return ROUTE_MODE_OPTIONS.find(option => option.value === mode)?.hint ?? '按列表顺序尝试凭据；同一凭据的多个上游模型一起排序。'
}

export function routingStrategyLabel(strategy: string | null | undefined): string {
  return ROUTING_STRATEGY_OPTIONS.find(option => option.value === strategy)?.label ?? strategy ?? '自适应'
}

export function priorityModeLabel(priorityMode: string | null | undefined): string {
  return PRIORITY_MODE_OPTIONS.find(option => option.value === priorityMode)?.label ?? priorityMode ?? '严格分桶'
}

export function supportsSoftPriority(strategy: string | null | undefined): boolean {
  return strategy === 'weighted' || strategy === 'adaptive'
}

export function supportsTopK(strategy: string | null | undefined): boolean {
  return strategy === 'adaptive'
}

export function normalizeTopK(value: unknown): number {
  const numeric = typeof value === 'number' ? value : Number(value)
  if (!Number.isFinite(numeric)) return 0
  return Math.max(0, Math.min(100, Math.trunc(numeric)))
}

export function normalizePolicyDraft(policy: ModelRoutingPolicy): ModelRoutingPolicy {
  const priorityMode = supportsSoftPriority(policy.strategy) ? policy.priorityMode : 'hard'
  return {
    ...policy,
    priorityMode,
    topK: normalizeTopK(policy.topK),
  }
}

export function policySnapshot(policy: ModelRoutingPolicy | null | undefined): string {
  if (!policy) return ''
  return JSON.stringify([policy.strategy, policy.priorityMode, normalizeTopK(policy.topK)])
}

export function ruleMatchTypeLabel(matchType: string | null | undefined): string {
  return RULE_MATCH_TYPE_OPTIONS.find(option => option.value === matchType)?.label ?? matchType ?? '精确匹配'
}

export function rulePatternPlaceholder(matchType: string | null | undefined): string {
  if (matchType === 'prefix') return '例如 claude-'
  if (matchType === 'glob') return '例如 claude-*'
  if (matchType === 'regex') return '例如 ^claude-.*'
  return '例如 gpt-5.4'
}

export function credentialOriginLabel(origin: string | null | undefined): string {
  if (origin === 'manual') return '手动'
  if (origin === 'rule') return '规则'
  if (origin === 'auto') return '自动'
  return ''
}

export function modelRouteStatusTone(model: Pick<ModelRouteSummary, 'configured' | 'entryCount' | 'status'>): 'warning' | 'neutral' {
  if (!model.status) return !model.configured || !model.entryCount ? 'warning' : 'neutral'
  if (model.status === 'pending' || model.status === 'no_credentials' || model.status === 'model_removed') return 'warning'
  return 'neutral'
}

export function parseChannelTags(raw: string): string[] {
  const seen = new Set<string>()
  const tags: string[] = []
  for (const part of raw.split(/[,，]/)) {
    const trimmed = part.trim()
    if (!trimmed || seen.has(trimmed)) continue
    seen.add(trimmed)
    tags.push(trimmed)
  }
  return tags
}
