process.env.TZ = 'America/New_York'
const { redactionDayBuckets, redactionHourBuckets } = await import('../src/utils/redactionDays')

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

  it('builds 24 hourly buckets ending at the current hour', () => {
    const now = new Date(2026, 5, 10, 14, 45)
    const buckets = redactionHourBuckets(now)
    assert.equal(buckets.length, 24)
    assert.equal(buckets[0].label, '15:00')
    assert.equal(buckets[23].label, '14:00')
    assert.equal(buckets[23].bucketEnd - buckets[23].bucketStart, 3_600_000)
  })

  it('preserves the actual offset during the DST fall-back repeated hour', () => {
    const secondOneThirty = Date.parse('2026-11-01T06:30:00Z')
    const buckets = redactionHourBuckets(secondOneThirty)
    assert.equal(buckets[23].bucketStart, Date.parse('2026-11-01T06:00:00Z'))
    assert.equal(buckets[22].bucketStart, Date.parse('2026-11-01T05:00:00Z'))
    assert.equal(buckets[23].bucketEnd, Date.parse('2026-11-01T07:00:00Z'))
  })

  it('covers partial first and last hours for an explicit rolling 24h window', () => {
    const from = Date.parse('2026-06-10T01:30:00Z')
    const to = from + 24 * 3_600_000
    const buckets = redactionHourBuckets(from, to)
    assert.equal(buckets.length, 25)
    assert.equal(buckets[0].bucketStart, Date.parse('2026-06-10T01:00:00Z'))
    assert.equal(buckets[24].bucketEnd, to + 1)
  })
})
