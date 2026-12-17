export interface RedactionDiffSegment {
  text: string
  changed: boolean
}

export interface RedactionDiffLine {
  number: number
  changed: boolean
  segments: RedactionDiffSegment[]
}

export interface RedactionDiff {
  before: RedactionDiffLine[]
  after: RedactionDiffLine[]
  changedLines: number
  truncated: boolean
}

export const MAX_DIFF_PREVIEW_CHARS = 100_000
export const MAX_DIFF_PREVIEW_LINES = 500

interface LineAnchor {
  before: number
  after: number
}

function formattedBody(body: string, formatJson: boolean): { text: string; truncated: boolean } {
  if (!formatJson) {
    return { text: body.slice(0, MAX_DIFF_PREVIEW_CHARS), truncated: body.length > MAX_DIFF_PREVIEW_CHARS }
  }

  try {
    JSON.parse(body)
  } catch {
    return { text: body, truncated: false }
  }

  let output = ''
  let truncated = false
  let indentation = 0
  let inString = false
  let escaped = false
  const append = (value: string): boolean => {
    const remaining = MAX_DIFF_PREVIEW_CHARS - output.length
    if (remaining <= 0) {
      truncated = true
      return false
    }
    output += value.slice(0, remaining)
    if (value.length > remaining) {
      truncated = true
      return false
    }
    return true
  }

  for (let index = 0; index < body.length; index++) {
    const character = body[index]
    if (inString) {
      if (!append(character)) break
      if (escaped) escaped = false
      else if (character === '\\') escaped = true
      else if (character === '"') inString = false
      continue
    }
    if (/\s/.test(character)) continue
    if (character === '"') {
      inString = true
      if (!append(character)) break
    } else if (character === '{' || character === '[') {
      const closing = character === '{' ? '}' : ']'
      let nextIndex = index + 1
      while (nextIndex < body.length && /\s/.test(body[nextIndex])) nextIndex++
      if (body[nextIndex] === closing) {
        if (!append(character + closing)) break
        index = nextIndex
      } else {
        indentation++
        if (!append(character + '\n' + '  '.repeat(indentation))) break
      }
    } else if (character === '}' || character === ']') {
      indentation--
      if (!append('\n' + '  '.repeat(indentation) + character)) break
    } else if (character === ',') {
      if (!append(',\n' + '  '.repeat(indentation))) break
    } else if (character === ':') {
      if (!append(': ')) break
    } else {
      if (!append(character)) break
    }
  }
  return { text: output, truncated }
}

function unchangedLine(text: string, number: number): RedactionDiffLine {
  return { number, changed: false, segments: [{ text, changed: false }] }
}

function changedLine(text: string, number: number): RedactionDiffLine {
  return { number, changed: true, segments: [{ text, changed: true }] }
}

function isHighSurrogate(code: number): boolean {
  return code >= 0xd800 && code <= 0xdbff
}

function isLowSurrogate(code: number): boolean {
  return code >= 0xdc00 && code <= 0xdfff
}

function splitChangedLine(before: string, after: string, number: number): [RedactionDiffLine, RedactionDiffLine, boolean] {
  if (before === after) return [unchangedLine(before, number), unchangedLine(after, number), false]

  let prefix = 0
  while (prefix < before.length && prefix < after.length && before.charCodeAt(prefix) === after.charCodeAt(prefix)) prefix++
  if (prefix > 0 && prefix < before.length && isHighSurrogate(before.charCodeAt(prefix - 1))) prefix--

  let suffix = 0
  while (suffix < before.length - prefix && suffix < after.length - prefix
    && before.charCodeAt(before.length - suffix - 1) === after.charCodeAt(after.length - suffix - 1)) suffix++
  if (suffix > 0 && before.length - suffix < before.length && isLowSurrogate(before.charCodeAt(before.length - suffix))) suffix--

  const makeLine = (text: string, lineNumber: number): RedactionDiffLine => ({
    number: lineNumber,
    changed: true,
    segments: [
      { text: text.slice(0, prefix), changed: false },
      { text: text.slice(prefix, text.length - suffix), changed: true },
      { text: text.slice(text.length - suffix), changed: false },
    ].filter(segment => segment.text.length > 0 || segment.changed),
  })
  return [makeLine(before, number), makeLine(after, number), true]
}

function findUniqueLineAnchors(before: string[], after: string[]): LineAnchor[] {
  const afterPositions = new Map<string, number[]>()
  after.forEach((line, index) => {
    const positions = afterPositions.get(line) || []
    positions.push(index)
    afterPositions.set(line, positions)
  })

  const beforeCounts = new Map<string, number>()
  before.forEach(line => beforeCounts.set(line, (beforeCounts.get(line) || 0) + 1))
  const candidates: LineAnchor[] = []
  before.forEach((line, index) => {
    const positions = afterPositions.get(line)
    if (beforeCounts.get(line) === 1 && positions?.length === 1) candidates.push({ before: index, after: positions[0] })
  })

  const tails: number[] = []
  const tailCandidateIndexes: number[] = []
  const previousIndexes = new Array<number>(candidates.length).fill(-1)
  candidates.forEach((candidate, index) => {
    let left = 0
    let right = tails.length
    while (left < right) {
      const middle = (left + right) >>> 1
      if (tails[middle] < candidate.after) left = middle + 1
      else right = middle
    }
    if (left > 0) previousIndexes[index] = tailCandidateIndexes[left - 1]
    tails[left] = candidate.after
    tailCandidateIndexes[left] = index
  })

  const anchors: LineAnchor[] = []
  let index = tailCandidateIndexes[tails.length - 1]
  while (index != null && index >= 0) {
    anchors.push(candidates[index])
    index = previousIndexes[index]
  }
  return anchors.reverse()
}

export function buildRedactionDiff(beforeBody: string, afterBody: string): RedactionDiff {
  const formatJson = beforeBody.length <= MAX_DIFF_PREVIEW_CHARS && afterBody.length <= MAX_DIFF_PREVIEW_CHARS
  const beforeFormatted = formattedBody(beforeBody, formatJson)
  const afterFormatted = formattedBody(afterBody, formatJson)
  const before = beforeFormatted.text.split('\n', MAX_DIFF_PREVIEW_LINES + 1)
  const after = afterFormatted.text.split('\n', MAX_DIFF_PREVIEW_LINES + 1)
  const truncated = beforeFormatted.truncated || afterFormatted.truncated
    || before.length > MAX_DIFF_PREVIEW_LINES || after.length > MAX_DIFF_PREVIEW_LINES
  before.length = Math.min(before.length, MAX_DIFF_PREVIEW_LINES)
  after.length = Math.min(after.length, MAX_DIFF_PREVIEW_LINES)
  const anchors = findUniqueLineAnchors(before, after)
  const beforeLines: RedactionDiffLine[] = []
  const afterLines: RedactionDiffLine[] = []
  let beforeCursor = 0
  let afterCursor = 0
  let changedLines = 0

  const appendGap = (beforeEnd: number, afterEnd: number) => {
    const beforeCount = beforeEnd - beforeCursor
    const afterCount = afterEnd - afterCursor
    if (beforeCount === afterCount) {
      for (let offset = 0; offset < beforeCount; offset++) {
        const [beforeLine, afterLine, changed] = splitChangedLine(
          before[beforeCursor + offset], after[afterCursor + offset], beforeCursor + offset + 1,
        )
        beforeLines.push(beforeLine)
        afterLines.push({ ...afterLine, number: afterCursor + offset + 1 })
        if (changed) changedLines++
      }
      return
    }
    for (let index = beforeCursor; index < beforeEnd; index++) beforeLines.push(changedLine(before[index], index + 1))
    for (let index = afterCursor; index < afterEnd; index++) afterLines.push(changedLine(after[index], index + 1))
    changedLines += Math.max(beforeCount, afterCount)
  }

  for (const anchor of anchors) {
    appendGap(anchor.before, anchor.after)
    beforeLines.push(unchangedLine(before[anchor.before], anchor.before + 1))
    afterLines.push(unchangedLine(after[anchor.after], anchor.after + 1))
    beforeCursor = anchor.before + 1
    afterCursor = anchor.after + 1
  }
  appendGap(before.length, after.length)

  return { before: beforeLines, after: afterLines, changedLines, truncated }
}
