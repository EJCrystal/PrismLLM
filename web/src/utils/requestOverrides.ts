import type { JsonObject, ProtocolId, UpstreamHeaderProfile, UpstreamProtocolOverrides, UpstreamRequestOverrides } from '../types/api'

export const REQUEST_OVERRIDE_SCOPES = [
  { id: 'common', label: '通用配置（所有协议）', errorLabel: '通用配置' },
  { id: 'chat_completions', label: 'Chat Completions（仅该协议）', errorLabel: 'Chat Completions' },
  { id: 'responses', label: 'Responses（仅该协议）', errorLabel: 'Responses' },
  { id: 'messages', label: 'Anthropic Messages（仅该协议）', errorLabel: 'Anthropic Messages' },
  { id: 'gemini', label: 'Gemini（仅该协议）', errorLabel: 'Gemini' },
]

const PROFILES = new Set(['auto', 'none', 'claude', 'codex', 'google'])
const CODEX_USER_AGENT = /^(codex_cli_rs|codex_vscode|codex-tui)\/([0-9]+(?:\.[0-9]+){1,3}(?:-[0-9A-Za-z.]+)?)(?:\s|$)/
const RESERVED_EXTRA_BODY_FIELDS = new Set([
  'model', 'stream', 'messages', 'input', 'contents', 'system', 'systemInstruction', 'system_instruction', 'instructions', 'tools',
])
const MANAGED_HEADERS = new Set([
  'authorization', 'proxy-authorization', 'x-api-key', 'x-goog-api-key', 'cookie', 'set-cookie',
  'host', 'content-length', 'content-type', 'content-encoding', 'transfer-encoding', 'connection', 'te', 'trailer',
  'accept-encoding', 'upgrade', 'expect', 'traceparent',
])

export interface RequestOverrideDraft {
  headerProfile: string | null
  userAgent: string | null
  headers: Record<string, string | null>
  body: JsonObject
  extraBody: JsonObject
}

export interface RequestOverrideEditorDraft {
  headerProfile: string
  userAgent: string
  headersText: string
  bodyText: string
  extraBodyText: string
  omitUserAgent: boolean
}

export type RequestOverrideDrafts = Record<string, RequestOverrideEditorDraft>

export interface InheritedOverridePreview {
  sources: string[]
  headerProfile: string | null
  userAgent: string | null
  headers: Record<string, string | null>
  body: JsonObject
  extraBody: JsonObject
  fieldLabels: string[]
}

export interface EffectiveRequestOverridePreview {
  headerProfile: string
  resolvedProfileId: string | null
  userAgent: string | null
  headers: Record<string, string | null>
  body: JsonObject
  extraBody: JsonObject
  invalidFields: string[]
}

/** Snapshot raw editor text too, so invalid or partially typed JSON remains dirty. */
export function requestOverrideDraftSnapshot(
  drafts: RequestOverrideDrafts,
  inheritGlobal: boolean,
): string {
  return JSON.stringify({ drafts, inheritGlobal })
}

function isObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function normalizeLayer(value: unknown = {}): RequestOverrideDraft {
  return {
    headerProfile: (value as Partial<RequestOverrideDraft>).headerProfile ?? null,
    userAgent: (value as Partial<RequestOverrideDraft>).userAgent ?? null,
    headers: { ...((value as Partial<RequestOverrideDraft>).headers ?? {}) },
    body: { ...((value as Partial<RequestOverrideDraft>).body ?? {}) },
    extraBody: { ...((value as Partial<RequestOverrideDraft>).extraBody ?? {}) },
  }
}

function hasOverrides(layer: RequestOverrideDraft): boolean {
  return layer.headerProfile != null || layer.userAgent != null ||
    Object.keys(layer.headers).length > 0 || Object.keys(layer.body).length > 0 || Object.keys(layer.extraBody).length > 0
}

export function normalizeRequestOverrides(value: unknown = {}): UpstreamRequestOverrides {
  const protocols: Partial<Record<ProtocolId, UpstreamProtocolOverrides>> = {}
  for (const { id } of REQUEST_OVERRIDE_SCOPES.slice(1)) {
    const layer = normalizeLayer((value as Partial<UpstreamRequestOverrides>).protocols?.[id as ProtocolId])
    if (hasOverrides(layer)) protocols[id as ProtocolId] = layer
  }
  return {
    inheritGlobal: (value as Partial<UpstreamRequestOverrides>).inheritGlobal !== false,
    ...normalizeLayer(value),
    protocols,
  }
}

export function createRequestOverrideDrafts(value: unknown = {}): RequestOverrideDrafts {
  const normalized = normalizeRequestOverrides(value)
  return Object.fromEntries(REQUEST_OVERRIDE_SCOPES.map(({ id }) => {
    const layer = id === 'common' ? normalized : normalizeLayer(normalized.protocols[id as ProtocolId])
    return [id, {
      headerProfile: layer.headerProfile || '',
      userAgent: layer.userAgent ?? '',
      headersText: JSON.stringify(layer.headers, null, 2),
      bodyText: JSON.stringify(layer.body, null, 2),
      extraBodyText: JSON.stringify(layer.extraBody, null, 2),
      omitUserAgent: layer.userAgent === '',
    }]
  }))
}

function parseObject(text: unknown, label: string): Record<string, unknown> {
  let value
  try {
    value = JSON.parse(String(text).trim() || '{}')
  } catch {
    throw new Error(`${label}不是有效的 JSON`)
  }
  if (!isObject(value)) throw new Error(`${label}必须是 JSON 对象`)
  return value
}

function jsonDepth(value: unknown, depth = 0): number {
  if (depth > 32) return depth
  if (value === null || typeof value !== 'object') return depth
  let deepest = depth + 1
  for (const item of Object.values(value)) deepest = Math.max(deepest, jsonDepth(item, depth + 1))
  return deepest
}

function validHeaderValue(value: unknown): value is string {
  return typeof value === 'string' && value.length <= 8192 && /^[\t\x20-\x7e]*$/.test(value)
}

function validateLayer(layer: RequestOverrideDraft, label: string): void {
  if (layer.headerProfile != null && !PROFILES.has(layer.headerProfile)) throw new Error(`${label}请求头预设无效`)
  if (layer.userAgent != null && !validHeaderValue(layer.userAgent)) throw new Error(`${label}UA 包含非法字符或超过 8192 字符`)
  const entries = Object.entries(layer.headers)
  if (entries.length > 64) throw new Error(`${label}自定义请求头不能超过 64 个`)
  const names = new Set()
  for (const [name, value] of entries) {
    if (name.length > 128 || !/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(name)) throw new Error(`${label}请求头名称无效`)
    const lower = name.toLowerCase()
    if (names.has(lower)) throw new Error(`${label}请求头名称不能重复（不区分大小写）`)
    names.add(lower)
    if (MANAGED_HEADERS.has(lower)) throw new Error(`请求头 ${name} 由网关管理`)
    if (value !== null && !validHeaderValue(value)) throw new Error(`请求头 ${name} 的值必须是字符串或 null，且不能包含非法字符`)
  }
  if (Object.hasOwn(layer.body, 'model') || Object.hasOwn(layer.body, 'stream')) {
    throw new Error(`${label}请求体覆盖不能修改 model 或 stream`)
  }
  if (jsonDepth(layer.body) > 32) throw new Error(`${label}请求体覆盖嵌套不能超过 32 层`)
  const extraBodyFields = new Set<string>()
  for (const name of Object.keys(layer.extraBody)) {
    const target = name.trim().replace(/^!/, '').trim()
    if (!target) throw new Error(`${label}请求体补充（extraBody）字段名不能为空`)
    if (extraBodyFields.has(target)) throw new Error(`${label}请求体补充（extraBody）字段名规范化后不能重复：${target}`)
    extraBodyFields.add(target)
    if (RESERVED_EXTRA_BODY_FIELDS.has(target)) throw new Error(`${label}请求体补充（extraBody）不能修改保留字段 ${target}`)
  }
  if (jsonDepth(layer.extraBody) > 32) throw new Error(`${label}请求体补充（extraBody）嵌套不能超过 32 层`)
}

export function buildRequestOverrides(
  drafts: RequestOverrideDrafts,
  inheritGlobal = true,
): UpstreamRequestOverrides {
  const layers: Record<string, RequestOverrideDraft> = {}
  for (const { id, label, errorLabel } of REQUEST_OVERRIDE_SCOPES) {
    const draft = drafts[id]
    const validationLabel = errorLabel || label
    const layer = {
      headerProfile: draft.headerProfile || null,
      userAgent: draft.omitUserAgent ? '' : (draft.userAgent.trim() || null),
      headers: parseObject(draft.headersText, `${validationLabel}请求头`) as Record<string, string | null>,
      body: parseObject(draft.bodyText, `${validationLabel}请求体`) as JsonObject,
      extraBody: parseObject(draft.extraBodyText, `${validationLabel}请求体补充（extraBody）`) as JsonObject,
    }
    validateLayer(layer, validationLabel)
    layers[id] = layer
  }
  const result: UpstreamRequestOverrides = {
    inheritGlobal,
    ...layers.common,
    protocols: {},
  }
  for (const { id } of REQUEST_OVERRIDE_SCOPES.slice(1)) {
    if (hasOverrides(layers[id])) result.protocols[id as ProtocolId] = layers[id]
  }
  if (new TextEncoder().encode(JSON.stringify(result)).length > 65536) throw new Error('请求覆盖配置不能超过 64KB')
  return result
}

function cloneJson<T>(value: T): T {
  return value === undefined ? value : JSON.parse(JSON.stringify(value))
}

function scopeLayer(overrides: UpstreamRequestOverrides, scope: string): RequestOverrideDraft {
  return scope === 'common'
    ? normalizeLayer(overrides)
    : normalizeLayer(overrides.protocols?.[scope as ProtocolId])
}

function parseDraftObjectSafe(text: string): { ok: true; value: Record<string, unknown> } | { ok: false } {
  try {
    const parsed = JSON.parse(String(text).trim() || '{}')
    return isObject(parsed) ? { ok: true, value: parsed } : { ok: false }
  } catch {
    return { ok: false }
  }
}

function parseDraftLayerSafe(draft: RequestOverrideEditorDraft, scopeLabel: string): { layer: RequestOverrideDraft; invalidFields: string[] } {
  const invalidFields: string[] = []
  const headersParsed = parseDraftObjectSafe(draft.headersText)
  if (!headersParsed.ok) invalidFields.push(`${scopeLabel}请求头`)
  const bodyParsed = parseDraftObjectSafe(draft.bodyText)
  if (!bodyParsed.ok) invalidFields.push(`${scopeLabel}请求体`)
  const extraParsed = parseDraftObjectSafe(draft.extraBodyText)
  if (!extraParsed.ok) invalidFields.push(`${scopeLabel}请求体补充（extraBody）`)
  return {
    layer: {
      headerProfile: draft.headerProfile || null,
      userAgent: draft.omitUserAgent ? '' : (draft.userAgent.trim() || null),
      headers: (headersParsed.ok ? headersParsed.value : {}) as Record<string, string | null>,
      body: (bodyParsed.ok ? bodyParsed.value : {}) as JsonObject,
      extraBody: (extraParsed.ok ? extraParsed.value : {}) as JsonObject,
    },
    invalidFields,
  }
}

/** 合成两层 RFC 7396 补丁，保留 null 删除标记，便于预览运行时会删除的字段。 */
function composeMergePatch(base: JsonObject, patch: JsonObject): JsonObject {
  const result: JsonObject = cloneJson(base)
  for (const [key, value] of Object.entries(patch)) {
    if (isObject(value)) {
      const existing = result[key]
      result[key] = composeMergePatch(isObject(existing) ? existing : {}, value as JsonObject)
    } else {
      result[key] = cloneJson(value)
    }
  }
  return result
}

function mergeExtraBodyRules(layers: RequestOverrideDraft[]): JsonObject {
  const rules = new Map<string, { forced: boolean; value: JsonObject[string] }>()
  for (const layer of layers) {
    for (const [key, value] of Object.entries(layer.extraBody)) {
      const trimmed = key.trim()
      const forced = trimmed.startsWith('!')
      const target = (forced ? trimmed.slice(1) : trimmed).trim()
      if (!target || RESERVED_EXTRA_BODY_FIELDS.has(target)) continue
      rules.set(target, { forced, value: cloneJson(value) })
    }
  }
  const merged: JsonObject = {}
  for (const [target, rule] of rules) {
    merged[rule.forced ? `!${target}` : target] = rule.value
  }
  return merged
}

function mergeRawHeaders(layers: RequestOverrideDraft[]): Record<string, string | null> {
  const map = new Map<string, { name: string; value: string | null }>()
  for (const layer of layers) {
    for (const [name, value] of Object.entries(layer.headers)) {
      map.set(name.toLowerCase(), { name, value })
    }
  }
  const merged: Record<string, string | null> = {}
  for (const { name, value } of map.values()) merged[name] = value
  return merged
}

export function resolveHeaderProfileId(profile: string, scope: string): string | null {
  if (profile === 'none') return null
  if (profile !== 'auto') return profile
  if (scope === 'common') return null
  if (scope === 'messages') return 'claude'
  if (scope === 'gemini') return 'google'
  return 'codex'
}

export function summarizeOverrideLayerFields(layer: {
  headerProfile: string | null
  userAgent: string | null
  headers: Record<string, string | null>
  body: JsonObject
  extraBody: JsonObject
}): string[] {
  const fields: string[] = []
  if (layer.headerProfile) {
    fields.push(layer.headerProfile === 'none' ? '无预设' : layer.headerProfile === 'auto' ? '自动预设' : layer.headerProfile)
  }
  if (layer.userAgent === '') fields.push('清空 UA')
  else if (layer.userAgent?.trim()) fields.push('UA')
  if (Object.keys(layer.headers).length > 0) fields.push('请求头')
  if (Object.keys(layer.body).length > 0) fields.push('请求体')
  if (Object.keys(layer.extraBody).length > 0) fields.push('请求体补充')
  return fields
}

function scopeErrorLabel(scope: string): string {
  return REQUEST_OVERRIDE_SCOPES.find((item) => item.id === scope)?.errorLabel || scope
}

export function resolveInheritedGlobalPreview(
  scope: string,
  globalOverrides: UpstreamRequestOverrides | null,
): InheritedOverridePreview {
  if (!globalOverrides) {
    return { sources: [], headerProfile: null, userAgent: null, headers: {}, body: {}, extraBody: {}, fieldLabels: [] }
  }
  const layers: RequestOverrideDraft[] = []
  const sources: string[] = []
  const common = scopeLayer(globalOverrides, 'common')
  if (hasOverrides(common)) {
    layers.push(common)
    sources.push('全局通用')
  }
  if (scope !== 'common') {
    const protocol = scopeLayer(globalOverrides, scope)
    if (hasOverrides(protocol)) {
      layers.push(protocol)
      sources.push(`全局 ${scopeErrorLabel(scope)}`)
    }
  }
  let headerProfile: string | null = null
  let userAgent: string | null = null
  let body: JsonObject = {}
  for (const layer of layers) {
    if (layer.headerProfile != null) headerProfile = layer.headerProfile
    if (layer.userAgent != null) userAgent = layer.userAgent
    body = composeMergePatch(body, layer.body)
  }
  const headers = mergeRawHeaders(layers)
  const extraBody = mergeExtraBodyRules(layers)
  return {
    sources,
    headerProfile,
    userAgent,
    headers,
    body,
    extraBody,
    fieldLabels: summarizeOverrideLayerFields({ headerProfile, userAgent, headers, body, extraBody }),
  }
}

export function resolveEffectiveRequestOverrides(
  scope: string,
  drafts: RequestOverrideDrafts,
  globalOverrides: UpstreamRequestOverrides | null,
  inheritGlobal: boolean,
  profiles: UpstreamHeaderProfile[],
): EffectiveRequestOverridePreview {
  const layers: RequestOverrideDraft[] = []
  const invalidFields: string[] = []
  if (inheritGlobal && globalOverrides) {
    layers.push(scopeLayer(globalOverrides, 'common'))
    if (scope !== 'common') layers.push(scopeLayer(globalOverrides, scope))
  }
  const commonDraft = parseDraftLayerSafe(drafts.common, scopeErrorLabel('common'))
  layers.push(commonDraft.layer)
  invalidFields.push(...commonDraft.invalidFields)
  if (scope !== 'common' && drafts[scope]) {
    const protocolDraft = parseDraftLayerSafe(drafts[scope], scopeErrorLabel(scope))
    layers.push(protocolDraft.layer)
    invalidFields.push(...protocolDraft.invalidFields)
  }

  let headerProfile = 'auto'
  for (const layer of layers) {
    if (layer.headerProfile != null) headerProfile = layer.headerProfile
  }
  const resolvedProfileId = resolveHeaderProfileId(headerProfile, scope)
  const selectedHeaders = resolvedProfileId
    ? (profiles.find((profile) => profile.id === resolvedProfileId)?.headers || {})
    : {}

  const headerMap = new Map<string, { name: string; value: string | null }>()
  for (const [name, value] of Object.entries(selectedHeaders)) {
    headerMap.set(name.toLowerCase(), { name, value })
  }
  const explicitHeaderKeys = new Set<string>()
  let body: JsonObject = {}
  for (const layer of layers) {
    if (layer.userAgent != null) {
      headerMap.set('user-agent', { name: 'User-Agent', value: layer.userAgent })
    }
    for (const [name, value] of Object.entries(layer.headers)) {
      const lower = name.toLowerCase()
      explicitHeaderKeys.add(lower)
      headerMap.set(lower, { name, value: lower === 'user-agent' && value === null ? '' : value })
    }
    body = composeMergePatch(body, layer.body)
  }
  if (Object.keys(selectedHeaders).some((name) => name.toLowerCase() === 'originator')) {
    const ua = headerMap.get('user-agent')?.value || ''
    const match = CODEX_USER_AGENT.exec(ua)
    if (match) {
      if (!explicitHeaderKeys.has('originator')) headerMap.set('originator', { name: 'originator', value: match[1] })
      if (!explicitHeaderKeys.has('version')) headerMap.set('version', { name: 'version', value: match[2] })
    }
  }
  const headers: Record<string, string | null> = {}
  for (const { name, value } of headerMap.values()) headers[name] = value

  return {
    headerProfile,
    resolvedProfileId,
    userAgent: headerMap.get('user-agent')?.value ?? null,
    headers,
    body,
    extraBody: mergeExtraBodyRules(layers),
    invalidFields,
  }
}

export function resolveInheritedUserAgent(
  scope: string,
  drafts: RequestOverrideDrafts,
  globalOverrides: UpstreamRequestOverrides | null,
  inheritGlobal: boolean,
): string | null {
  const lowerLayers: RequestOverrideDraft[] = []
  if (inheritGlobal && globalOverrides) {
    lowerLayers.push(scopeLayer(globalOverrides, 'common'))
    if (scope !== 'common') lowerLayers.push(scopeLayer(globalOverrides, scope))
  }
  if (scope !== 'common' && drafts.common) {
    lowerLayers.push(parseDraftLayerSafe(drafts.common, scopeErrorLabel('common')).layer)
  }
  let userAgent: string | null = null
  for (const layer of lowerLayers) {
    if (layer.userAgent != null) userAgent = layer.userAgent
  }
  return userAgent
}
