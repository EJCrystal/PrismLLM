process.env.TZ = 'America/New_York'
const { redactionDayBuckets } = await import('../src/utils/redactionDays')

import { describe, it } from 'node:test'
import assert from 'node:assert/strict'

describe('redactionDayBuckets DST boundary', () => {
  it('uses local calendar days across the fall-back transition', () => {
    const now = new Date(2026, 10, 1, 23, 30)
    const buckets = redactionDayBuckets(3, now)
    assert.deepEqual(buckets.map((bucket) => bucket.label), ['10/30', '10/31', '11/1'])
    assert.deepEqual(
      buckets.map((bucket) => {
        const date = new Date(bucket.localMidnight)
        return [date.getFullYear(), date.getMonth() + 1, date.getDate(), date.getHours()]
      }),
      [[2026, 10, 30, 0], [2026, 10, 31, 0], [2026, 11, 1, 0]],
    )
    assert.equal(new Set(buckets.map((bucket) => bucket.localMidnight)).size, 3)
  })

  it('keeps consecutive calendar days across the spring-forward transition', () => {
    const now = new Date(2026, 2, 9, 0, 30)
    const buckets = redactionDayBuckets(3, now)
    assert.deepEqual(buckets.map((bucket) => bucket.label), ['3/7', '3/8', '3/9'])
    assert.equal(buckets[2].localMidnight - buckets[1].localMidnight, 23 * 60 * 60 * 1000)
  })
})
