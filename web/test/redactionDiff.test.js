import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { buildRedactionDiff, MAX_DIFF_PREVIEW_CHARS, MAX_DIFF_PREVIEW_LINES } from '../src/utils/redactionDiff'

describe('redactionDiff: 脱敏正文比较', () => {
  it('highlights changed content while keeping matching JSON lines aligned', () => {
    const before = '{"model":"m","messages":[{"content":"secret-value"}]}'
    const after = '{"model":"m","messages":[{"content":"[MASKED]"}]}'
    const diff = buildRedactionDiff(before, after)

    assert.equal(diff.changedLines, 1)
    assert.equal(diff.before.length, diff.after.length)
    assert.ok(diff.before.some(line => line.segments.some(segment => segment.changed && segment.text.includes('secret-value'))))
    assert.ok(diff.after.some(line => line.segments.some(segment => segment.changed && segment.text.includes('[MASKED]'))))
    assert.ok(diff.before.some(line => !line.changed && line.segments[0].text.includes('"model"')))
  })

  it('marks inserted lines and handles non-JSON content', () => {
    const diff = buildRedactionDiff('first\nremoved\nlast', 'first\nadded\nextra\nlast')
    assert.equal(diff.changedLines, 2)
    assert.equal(diff.before[1].changed, true)
    assert.equal(diff.after[1].changed, true)
    assert.equal(diff.after[2].changed, true)
    assert.equal(diff.before[2].segments[0].text, 'last')
    assert.equal(diff.after[3].segments[0].text, 'last')
  })

  it('limits large previews by characters and lines', () => {
    const characterLimited = buildRedactionDiff('x'.repeat(MAX_DIFF_PREVIEW_CHARS + 1), 'y')
    assert.equal(characterLimited.truncated, true)
    assert.equal(characterLimited.before[0].segments[0].text.length, MAX_DIFF_PREVIEW_CHARS)

    const lines = Array.from({ length: MAX_DIFF_PREVIEW_LINES + 1 }, (_, index) => 'line-' + index).join('\n')
    const lineLimited = buildRedactionDiff(lines, lines)
    assert.equal(lineLimited.truncated, true)
    assert.equal(lineLimited.before.length, MAX_DIFF_PREVIEW_LINES)
    assert.equal(lineLimited.after.length, MAX_DIFF_PREVIEW_LINES)
  })

  it('uses raw previews for both sides when either JSON body exceeds the character limit', () => {
    const belowLimit = JSON.stringify({ text: 'x'.repeat(MAX_DIFF_PREVIEW_CHARS - 12) })
    const aboveLimit = JSON.stringify({ text: 'x'.repeat(MAX_DIFF_PREVIEW_CHARS - 10) })

    for (const [before, after] of [[aboveLimit, belowLimit], [belowLimit, aboveLimit]]) {
      const diff = buildRedactionDiff(before, after)

      assert.equal(diff.truncated, true)
      assert.equal(diff.before.length, 1)
      assert.equal(diff.after.length, 1)
      assert.ok(diff.before[0].segments[0].text.startsWith('{"text":"'))
      assert.ok(diff.after[0].segments[0].text.startsWith('{"text":"'))
      assert.equal(diff.before[0].segments[0].text.includes('\n'), false)
      assert.equal(diff.after[0].segments[0].text.includes('\n'), false)
    }
  })

  it('formats previews that reach exactly the character limit without truncation', () => {
    const body = JSON.stringify({ text: 'x'.repeat(MAX_DIFF_PREVIEW_CHARS - 16) })
    const diff = buildRedactionDiff(body, body)
    const preview = diff.before.map(line => line.segments.map(segment => segment.text).join('')).join('\n')

    assert.equal(diff.truncated, false)
    assert.equal(diff.changedLines, 0)
    assert.equal(diff.before.length, 3)
    assert.equal(preview.length, MAX_DIFF_PREVIEW_CHARS)
    assert.equal(preview, JSON.stringify(JSON.parse(body), null, 2))
    assert.deepEqual(diff.before, diff.after)
  })

  it('uses raw previews for both sides when JSON formatting exceeds the character limit', () => {
    const belowLimit = JSON.stringify({ text: 'x'.repeat(MAX_DIFF_PREVIEW_CHARS - 16) })
    const aboveLimit = JSON.stringify({ text: 'x'.repeat(MAX_DIFF_PREVIEW_CHARS - 12) })

    for (const [before, after] of [[belowLimit, aboveLimit], [aboveLimit, belowLimit]]) {
      const diff = buildRedactionDiff(before, after)

      assert.equal(diff.truncated, false)
      assert.equal(diff.changedLines, 1)
      assert.equal(diff.before.length, 1)
      assert.equal(diff.after.length, 1)
      assert.equal(diff.before[0].segments.map(segment => segment.text).join(''), before)
      assert.equal(diff.after[0].segments.map(segment => segment.text).join(''), after)
    }
  })

  it('formats previews that reach exactly the line limit without truncation', () => {
    const body = JSON.stringify(Array.from({ length: MAX_DIFF_PREVIEW_LINES - 2 }, (_, index) => 'value-' + index))
    const diff = buildRedactionDiff(body, body)
    const preview = diff.before.map(line => line.segments.map(segment => segment.text).join('')).join('\n')

    assert.equal(diff.truncated, false)
    assert.equal(diff.changedLines, 0)
    assert.equal(diff.before.length, MAX_DIFF_PREVIEW_LINES)
    assert.equal(preview, JSON.stringify(JSON.parse(body), null, 2))
    assert.deepEqual(diff.before, diff.after)
  })

  it('uses raw previews for both sides when JSON formatting exceeds the line limit', () => {
    const values = Array.from({ length: MAX_DIFF_PREVIEW_LINES - 2 }, (_, index) => 'value-' + index)
    const belowLimit = JSON.stringify(values)
    const aboveLimit = JSON.stringify([...values, 'extra'])

    for (const [before, after] of [[belowLimit, aboveLimit], [aboveLimit, belowLimit]]) {
      const diff = buildRedactionDiff(before, after)

      assert.equal(diff.truncated, false)
      assert.equal(diff.changedLines, 1)
      assert.equal(diff.before.length, 1)
      assert.equal(diff.after.length, 1)
      assert.equal(diff.before[0].segments.map(segment => segment.text).join(''), before)
      assert.equal(diff.after[0].segments.map(segment => segment.text).join(''), after)
    }
  })

  it('uses raw previews for both sides when only one body is valid JSON', () => {
    const valid = '{"text":"secret-value"}'
    const invalid = '{"text":"[MASKED]"'

    for (const [before, after] of [[valid, invalid], [invalid, valid]]) {
      const diff = buildRedactionDiff(before, after)

      assert.equal(diff.truncated, false)
      assert.equal(diff.changedLines, 1)
      assert.equal(diff.before.length, 1)
      assert.equal(diff.after.length, 1)
      assert.equal(diff.before[0].segments.map(segment => segment.text).join(''), before)
      assert.equal(diff.after[0].segments.map(segment => segment.text).join(''), after)
    }
  })
})
