export interface RedactionDayBucket {
  label: string
  localMidnight: number
}

/** 按本地日历日倒推，跨夏令时切换不会重复或跳过日期。 */
export function redactionDayBuckets(days: number, now = new Date()): RedactionDayBucket[] {
  const count = Math.max(1, Math.floor(days))
  const buckets: RedactionDayBucket[] = []
  for (let offset = count - 1; offset >= 0; offset -= 1) {
    const date = new Date(now.getFullYear(), now.getMonth(), now.getDate() - offset)
    buckets.push({
      label: `${date.getMonth() + 1}/${date.getDate()}`,
      localMidnight: date.getTime(),
    })
  }
  return buckets
}
