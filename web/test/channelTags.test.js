import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { parseChannelTags } from '../src/utils/channelTags.ts'

describe('parseChannelTags', () => {
  it('splits English and Chinese commas, trims values, and preserves first-seen order', () => {
    assert.deepEqual(parseChannelTags('prod, high-performance，prod,  fast , '), ['prod', 'high-performance', 'fast'])
  })

  it('returns an empty list for empty input', () => {
    assert.deepEqual(parseChannelTags(''), [])
  })
})
