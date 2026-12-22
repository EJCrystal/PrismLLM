export interface RedactionDayBucket {
  label: string
  localMidnight: number
  bucketEnd: number
}

export interface RedactionHourBucket {
  label: string
  fullDateLabel: string
  bucketStart: number
  bucketEnd: number
}

/** 按本地日历日倒推，跨夏令时切换不会重复或跳过日期。 */
export function redactionDayBuckets(days: number, now = new Date()): RedactionDayBucket[] {
  const count = Math.max(1, Math.floor(days))
  const buckets: RedactionDayBucket[] = []
  for (let offset = count - 1; offset >= 0; offset -= 1) {
    const date = new Date(now.getFullYear(), now.getMonth(), now.getDate() - offset)
    const nextDate = new Date(now.getFullYear(), now.getMonth(), now.getDate() - offset + 1)
    buckets.push({
      label: `${date.getMonth() + 1}/${date.getDate()}`,
      localMidnight: date.getTime(),
      bucketEnd: nextDate.getTime(),
    })
  }
  return buckets
}

export function floorLocalHourMs(instantMs: number): number {
  const date = new Date(instantMs)
  const subHourMs = date.getMinutes() * 60_000 + date.getSeconds() * 1_000 + date.getMilliseconds()
  return instantMs - subHourMs
}

/** 按实际时间戳生成覆盖指定滚动窗口（或截至当前时刻的 24 小时）的小时分桶，保留夏令时回拨偏移。 */
export function redactionHourBuckets(nowOrFrom: Date | number = new Date(), toMs?: number): RedactionHourBucket[] {
  const hasExplicitRange = typeof nowOrFrom === 'number' && typeof toMs === 'number' && Number.isFinite(nowOrFrom) && Number.isFinite(toMs)
  const buckets: RedactionHourBucket[] = []
  if (hasExplicitRange) {
    const startRange = Math.min(nowOrFrom, toMs)
    const endRange = Math.max(nowOrFrom, toMs)
    let cursor = floorLocalHourMs(startRange)
    let guard = 0
    while (cursor <= endRange && guard < 48) {
      const start = new Date(cursor)
      const hh = String(start.getHours()).padStart(2, '0')
      const nextCursor = cursor + 3_600_000
      buckets.push({
        label: `${hh}:00`,
        fullDateLabel: `${start.getMonth() + 1}/${start.getDate()} ${hh}:00`,
        bucketStart: cursor,
        bucketEnd: Math.min(nextCursor, endRange + 1),
      })
      cursor = nextCursor
      guard += 1
    }
    return buckets
  }

  const nowMs = nowOrFrom instanceof Date ? nowOrFrom.getTime() : Number(nowOrFrom)
  const currentHourStart = floorLocalHourMs(nowMs)
  for (let offset = 23; offset >= 0; offset -= 1) {
    const startMs = currentHourStart - offset * 3_600_000
    const start = new Date(startMs)
    const hh = String(start.getHours()).padStart(2, '0')
    buckets.push({
      label: `${hh}:00`,
      fullDateLabel: `${start.getMonth() + 1}/${start.getDate()} ${hh}:00`,
      bucketStart: startMs,
      bucketEnd: startMs + 3_600_000,
    })
  }
  return buckets
}
