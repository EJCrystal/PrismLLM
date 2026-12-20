/**
 * 将数字输入框产生的科学计数法文本规范为普通十进制字符串，
 * 避免 0.00000001 被 JS Number 序列化为 1e-8 后被小数校验误拒绝。
 */
export function normalizeDecimalText(value: unknown): string | null {
  if (value === '' || value === null || value === undefined) return null
  const raw = String(value).trim()
  if (!raw) return null
  const scientific = /^([+-]?)(\d+)(?:\.(\d+))?[eE]([+-]?\d+)$/.exec(raw)
  if (!scientific) return raw
  const [, sign, integer, fraction = '', exponentText] = scientific
  const exponent = Number(exponentText)
  if (!Number.isSafeInteger(exponent) || Math.abs(exponent) > 1000) return raw
  const digits = `${integer}${fraction}`
  const decimalPosition = integer.length + exponent
  let plain: string
  if (decimalPosition <= 0) {
    plain = `0.${'0'.repeat(-decimalPosition)}${digits}`
  } else if (decimalPosition >= digits.length) {
    plain = `${digits}${'0'.repeat(decimalPosition - digits.length)}`
  } else {
    plain = `${digits.slice(0, decimalPosition)}.${digits.slice(decimalPosition)}`
  }
  return `${sign}${plain}`
}
