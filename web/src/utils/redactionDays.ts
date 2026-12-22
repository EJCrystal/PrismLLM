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

/** 最近 24 小时按本地整点生成分桶，用于 1 天视图。 */
export function redactionHourBuckets(now = new Date()): RedactionHourBucket[] {
  const currentHour = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours())
  const buckets: RedactionHourBucket[] = []
  for (let offset = 23; offset >= 0; offset -= 1) {
    const start = new Date(currentHour.getTime() - offset * 3_600_000)
    const hh = String(start.getHours()).padStart(2, '0')
    buckets.push({
      label: `${hh}:00`,
      fullDateLabel: `${start.getMonth() + 1}/${start.getDate()} ${hh}:00`,
      bucketStart: start.getTime(),
      bucketEnd: start.getTime() + 3_600_000,
    })
  }
  return buckets
}
