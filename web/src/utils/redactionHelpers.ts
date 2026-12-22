import type { RedactionRule } from '../types/api'

export const REDACTION_LIMITS = {
  maxRules: 32,
  maxWords: 200,
  maxAllowlist: 200,
  minWordLength: 2,
  maxWordLength: 256,
  maxAllowlistLength: 256,
  minPrefixLength: 3,
  maxPrefixLength: 64,
  maxRegexLength: 300,
} as const

export const PLACEHOLDER_ENTRY_REGEX = /^\{\{\s*[A-Za-z][A-Za-z0-9_]{0,23}_[a-z2-7]{8}\s*\}\}$/i
export const PLACEHOLDER_INLINE_REGEX = /(\{\{\s*[A-Za-z][A-Za-z0-9_]{0,23}_[a-z2-7]{8}\s*\}\})/gi

export const WILDCARD_SUPPORTED_KINDS = new Set([
  'SECRET',
  'EMAIL',
  'PHONE',
  'ID_CARD',
  'BANK_CARD',
  'SSN',
  'PASSPORT',
  'IBAN',
  'BIRTHDAY',
  'MAC',
  'IP',
  'TERM',
])

export function isPlaceholderEntry(value: string): boolean {
  return PLACEHOLDER_ENTRY_REGEX.test(value.trim())
}

export function normalizeRedactionKind(raw: string): string {
  const normalized = raw
    .trim()
    .toUpperCase()
    .split('')
    .map((ch) => ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch === '_' ? ch : '_'))
    .join('')
    .replace(/^_+|_+$/g, '')
  if (!normalized) return 'CUSTOM'
  const first = normalized[0]
  const prefixed = first >= 'A' && first <= 'Z' ? normalized : `CUSTOM_${normalized}`
  return prefixed.slice(0, 24).replace(/_+$/g, '')
}

export interface TextSegment {
  text: string
  isPlaceholder: boolean
}

export function splitPlaceholderSegments(text: string): TextSegment[] {
  if (!text) return []
  const segments: TextSegment[] = []
  let lastIndex = 0
  PLACEHOLDER_INLINE_REGEX.lastIndex = 0
  let match: RegExpExecArray | null
  while ((match = PLACEHOLDER_INLINE_REGEX.exec(text)) !== null) {
    if (match.index > lastIndex) {
      segments.push({ text: text.slice(lastIndex, match.index), isPlaceholder: false })
    }
    segments.push({ text: match[0], isPlaceholder: true })
    lastIndex = match.index + match[0].length
  }
  if (lastIndex < text.length) {
    segments.push({ text: text.slice(lastIndex), isPlaceholder: false })
  }
  return segments
}

export interface RedactionRuleDraft extends RedactionRule {
  uid: string
  matchMode: 'prefix' | 'regex'
}

export function parseUniqueLines(text: string, caseInsensitive: boolean): string[] {
  const seen = new Set<string>()
  const result: string[] = []
  for (const raw of text.split(/\r?\n/)) {
    const trimmed = raw.trim()
    if (!trimmed) continue
    const key = caseInsensitive ? trimmed.toLowerCase() : trimmed
    if (seen.has(key)) continue
    seen.add(key)
    result.push(trimmed)
  }
  return result
}

export function hasUnsupportedRe2Syntax(regex: string): boolean {
  let inCharClass = false
  let inQuote = false
  for (let i = 0; i < regex.length; i += 1) {
    const ch = regex[i]
    if (inQuote) {
      if (ch === '\\' && regex[i + 1] === 'E') {
        inQuote = false
        i += 1
      }
      continue
    }
    if (ch === '\\') {
      const next = regex[i + 1]
      if (next === 'Q') {
        inQuote = true
        i += 1
        continue
      }
      if (!inCharClass && next >= '1' && next <= '9') {
        // RE2 supports 3-digit octal character escapes (e.g. \141), not backreferences.
        if (/^[0-3][0-7]{2}$/.test(regex.slice(i + 1, i + 4))) {
          i += 3
          continue
        }
        return true
      }
      i += 1
      continue
    }
    if (inCharClass) {
      if (ch === ']') inCharClass = false
      continue
    }
    if (ch === '[') {
      inCharClass = true
      if (regex[i + 1] === ']') i += 1
      else if (regex[i + 1] === '^' && regex[i + 2] === ']') i += 2
      continue
    }
    if (ch === '(' && regex[i + 1] === '?') {
      const p1 = regex[i + 2]
      const p2 = regex[i + 3]
      if (p1 === '=' || p1 === '!') return true
      if (p1 === '<' && (p2 === '=' || p2 === '!')) return true
    }
  }
  return false
}

export function validateRedactionDraft(input: {
  customWords: string[]
  allowlist: string[]
  rules: RedactionRuleDraft[]
}): { formErrors: string[]; ruleErrors: Record<string, string> } {
  const formErrors: string[] = []
  const ruleErrors: Record<string, string> = {}

  if (input.customWords.length > REDACTION_LIMITS.maxWords) {
    formErrors.push(`自定义词最多 ${REDACTION_LIMITS.maxWords} 项，当前 ${input.customWords.length} 项。`)
  }
  const invalidWord = input.customWords.find(
    (word) => word.length < REDACTION_LIMITS.minWordLength || word.length > REDACTION_LIMITS.maxWordLength,
  )
  if (invalidWord) {
    formErrors.push(`自定义词“${invalidWord.slice(0, 24)}”长度需在 ${REDACTION_LIMITS.minWordLength}..${REDACTION_LIMITS.maxWordLength} 之间。`)
  }

  if (input.allowlist.length > REDACTION_LIMITS.maxAllowlist) {
    formErrors.push(`从不脱敏列表最多 ${REDACTION_LIMITS.maxAllowlist} 项，当前 ${input.allowlist.length} 项。`)
  }
  const invalidAllow = input.allowlist.find((item) => item.length > REDACTION_LIMITS.maxAllowlistLength)
  if (invalidAllow) {
    formErrors.push(`从不脱敏项“${invalidAllow.slice(0, 24)}”不能超过 ${REDACTION_LIMITS.maxAllowlistLength} 个字符。`)
  }

  const activeRules = input.rules.filter((rule) =>
    (rule.matchMode === 'prefix' ? rule.prefix.trim() : rule.regex.trim()).length > 0,
  )
  if (activeRules.length > REDACTION_LIMITS.maxRules) {
    formErrors.push(`自定义规则最多 ${REDACTION_LIMITS.maxRules} 条，当前 ${activeRules.length} 条。`)
  }

  for (const rule of input.rules) {
    const kind = normalizeRedactionKind(rule.kind)
    if (rule.matchMode === 'prefix') {
      const prefix = rule.prefix.trim()
      if (!prefix) continue
      if (prefix.length < REDACTION_LIMITS.minPrefixLength || prefix.length > REDACTION_LIMITS.maxPrefixLength) {
        ruleErrors[rule.uid] = `规则 ${kind} 的前缀长度需在 ${REDACTION_LIMITS.minPrefixLength}..${REDACTION_LIMITS.maxPrefixLength} 之间。`
      }
    } else {
      const regex = rule.regex.trim()
      if (!regex) continue
      if (regex.length > REDACTION_LIMITS.maxRegexLength) {
        ruleErrors[rule.uid] = `规则 ${kind} 的正则不能超过 ${REDACTION_LIMITS.maxRegexLength} 个字符。`
      } else if (hasUnsupportedRe2Syntax(regex)) {
        ruleErrors[rule.uid] = `规则 ${kind} 疑似使用了环视或反向引用（RE2 不支持）。`
      }
    }
  }

  return { formErrors, ruleErrors }
}

export const DEFAULT_PREVIEW_TEXT = [
  '请检查这段日志：',
  'Authorization: Bearer sk-demo-1234567890abcdefghijklmnop',
  '邮箱：alice@acme-corp.cn',
  '手机号：13800138000',
  'db_password=hunter2',
].join('\n')

export const DEFAULT_PREVIEW_JSON = JSON.stringify(
  {
    model: 'gpt-4.1-mini',
    messages: [
      { role: 'system', content: '联系邮箱 alice@acme-corp.cn' },
      { role: 'user', content: '请排查 db_password=hunter2 和 sk-demo-1234567890abcdefghijklmnop' },
    ],
    tools: [
      {
        type: 'function',
        function: {
          name: 'fetch_user',
          description: '支持通过手机号 13800138000 查询用户',
          parameters: { type: 'object', properties: { phone: { type: 'string' } } },
        },
      },
    ],
  },
  null,
  2,
)
