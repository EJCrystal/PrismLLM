export interface RedactionDiffSegment {
  text: string
  changed: boolean
}

export interface RedactionDiffLine {
  number: number
  changed: boolean
  segments: RedactionDiffSegment[]
}

export interface RedactionDiffAlignedRow {
  before: RedactionDiffLine | null
  after: RedactionDiffLine | null
  changed: boolean
}

export interface RedactionDiff {
  before: RedactionDiffLine[]
  after: RedactionDiffLine[]
  changedLines: number
  truncated: boolean
  alignedRows?: RedactionDiffAlignedRow[]
}

export const MAX_DIFF_PREVIEW_CHARS = 250_000
export const MAX_DIFF_PREVIEW_LINES = 2_000

interface LineAnchor {
  before: number
  after: number
}

function formattedBody(body: string): string | null {
  try {
    JSON.parse(body)
  } catch {
    return null
  }

  let output = ''
  let lineCount = 1
  let indentation = 0
  let inString = false
  let escaped = false
  const append = (value: string): boolean => {
    const nextLineCount = lineCount + (value.includes('\n') ? 1 : 0)
    if (output.length + value.length > MAX_DIFF_PREVIEW_CHARS || nextLineCount > MAX_DIFF_PREVIEW_LINES) {
      return false
    }
    output += value
    lineCount = nextLineCount
    return true
  }

  for (let index = 0; index < body.length; index++) {
    const character = body[index]
    if (inString) {
      if (!append(character)) return null
      if (escaped) escaped = false
      else if (character === '\\') escaped = true
      else if (character === '"') inString = false
      continue
    }
    if (/\s/.test(character)) continue
    if (character === '"') {
      inString = true
      if (!append(character)) return null
    } else if (character === '{' || character === '[') {
      const closing = character === '{' ? '}' : ']'
      let nextIndex = index + 1
      while (nextIndex < body.length && /\s/.test(body[nextIndex])) nextIndex++
      if (body[nextIndex] === closing) {
        if (!append(character + closing)) return null
        index = nextIndex
      } else {
        indentation++
        if (!append(character + '\n' + '  '.repeat(indentation))) return null
      }
    } else if (character === '}' || character === ']') {
      indentation--
      if (!append('\n' + '  '.repeat(indentation) + character)) return null
    } else if (character === ',') {
      if (!append(',\n' + '  '.repeat(indentation))) return null
    } else if (character === ':') {
      if (!append(': ')) return null
    } else {
      if (!append(character)) return null
    }
  }
  return output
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
  const withinCharacterLimit = beforeBody.length <= MAX_DIFF_PREVIEW_CHARS && afterBody.length <= MAX_DIFF_PREVIEW_CHARS
  const beforeFormatted = withinCharacterLimit ? formattedBody(beforeBody) : null
  const afterFormatted = withinCharacterLimit ? formattedBody(afterBody) : null
  const [beforePreview, afterPreview] = beforeFormatted !== null && afterFormatted !== null
    ? [beforeFormatted, afterFormatted]
    : [beforeBody, afterBody]
  const before = beforePreview.slice(0, MAX_DIFF_PREVIEW_CHARS).split('\n', MAX_DIFF_PREVIEW_LINES + 1)
  const after = afterPreview.slice(0, MAX_DIFF_PREVIEW_CHARS).split('\n', MAX_DIFF_PREVIEW_LINES + 1)
  const truncated = beforePreview.length > MAX_DIFF_PREVIEW_CHARS || afterPreview.length > MAX_DIFF_PREVIEW_CHARS
    || before.length > MAX_DIFF_PREVIEW_LINES || after.length > MAX_DIFF_PREVIEW_LINES
  before.length = Math.min(before.length, MAX_DIFF_PREVIEW_LINES)
  after.length = Math.min(after.length, MAX_DIFF_PREVIEW_LINES)
  const anchors = findUniqueLineAnchors(before, after)
  const beforeLines: RedactionDiffLine[] = []
  const afterLines: RedactionDiffLine[] = []
  const alignedRows: RedactionDiffAlignedRow[] = []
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
        const rightLine = { ...afterLine, number: afterCursor + offset + 1 }
        beforeLines.push(beforeLine)
        afterLines.push(rightLine)
        alignedRows.push({ before: beforeLine, after: rightLine, changed })
        if (changed) changedLines++
      }
      return
    }
    const maxCount = Math.max(beforeCount, afterCount)
    for (let offset = 0; offset < maxCount; offset++) {
      const leftLine = offset < beforeCount ? changedLine(before[beforeCursor + offset], beforeCursor + offset + 1) : null
      const rightLine = offset < afterCount ? changedLine(after[afterCursor + offset], afterCursor + offset + 1) : null
      if (leftLine) beforeLines.push(leftLine)
      if (rightLine) afterLines.push(rightLine)
      alignedRows.push({ before: leftLine, after: rightLine, changed: true })
    }
    changedLines += maxCount
  }

  for (const anchor of anchors) {
    appendGap(anchor.before, anchor.after)
    const leftAnchor = unchangedLine(before[anchor.before], anchor.before + 1)
    const rightAnchor = unchangedLine(after[anchor.after], anchor.after + 1)
    beforeLines.push(leftAnchor)
    afterLines.push(rightAnchor)
    alignedRows.push({ before: leftAnchor, after: rightAnchor, changed: false })
    beforeCursor = anchor.before + 1
    afterCursor = anchor.after + 1
  }
  appendGap(before.length, after.length)

  return { before: beforeLines, after: afterLines, changedLines, truncated, alignedRows }
}
