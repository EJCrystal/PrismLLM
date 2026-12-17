import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { buildRedactionDiff } from '../src/utils/redactionDiff'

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
})
