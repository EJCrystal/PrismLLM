<script setup lang="ts">
import { computed, ref } from 'vue'
import { vScrollHint } from '../directives/scrollHint'
import type { ChannelHealthDetail, HealthWindow } from '../types/api'
import { FAILURE_LABELS, failureKinds, failureSummary, healthBucketState, healthPercent, healthThroughput } from '../utils/channelHealth'
import { formatDuration, formatTime } from '../utils/format'

const props = defineProps<{ detail: ChannelHealthDetail; selected: number | null }>()
const emit = defineEmits<{ select: [index: number]; logs: [from: number, to: number] }>()
type Bucket = ChannelHealthDetail['trend'][number]
const metrics = { rate: '成功率', volume: '请求量', failures: '失败构成', latency: '首 token', speed: '输出速度', retry: '重试率' }
const widths: Record<HealthWindow, string> = {
  '15m': '1 分钟', '1h': '5 分钟', '6h': '15 分钟', '24h': '1 小时', '7d': '6 小时', '15d': '24 小时', '30d': '24 小时',
}
const metric = ref<keyof typeof metrics>('rate')
const buckets = computed(() => props.detail.trend)
const active = computed(() => props.selected == null ? null : buckets.value[props.selected])
const points = computed(() => buckets.value.map(bucket => {
  switch (metric.value) {
    case 'rate': return bucket.metrics.successRate
    case 'volume': return bucket.requests
    case 'failures': return bucket.metrics.failures
    case 'latency': return bucket.metrics.p95FirstTokenMs
    case 'speed': return bucket.metrics.outputTokensPerSecond
    case 'retry': return bucket.failoverRate
  }
}))
const cap = computed(() => metric.value === 'rate' || metric.value === 'retry' ? 1
  : Math.max(1, ...points.value.map(value => value ?? 0)))
const bars = computed(() => metric.value === 'volume' || metric.value === 'failures')
function formatValue(value: number | null | undefined) {
  if (value == null) return '—'
  if (metric.value === 'rate' || metric.value === 'retry') return healthPercent(value)
  if (metric.value === 'latency') return formatDuration(value)
  if (metric.value === 'speed') return healthThroughput(value) + ' tok/s'
  return value + ' 次'
}
function label(bucket: Bucket, index: number) {
  return [formatTime(bucket.from) + ' 至 ' + formatTime(bucket.to), bucket.metrics.attempts + ' 次尝试',
    metrics[metric.value] + ' ' + formatValue(points.value[index]),
    metric.value === 'latency' ? 'P50 ' + formatDuration(bucket.metrics.p50FirstTokenMs) : '',
    metric.value === 'failures' ? failureSummary(bucket.metrics, 6) : ''].filter(Boolean).join('，')
}
function path(values: (number | null | undefined)[]) {
  // 缺测处断开，不把空区间绘成 0 或跨过空区间连接。
  return values.map((value, index) => {
    if (value == null) return ''
    const x = 100 * (index + 0.5) / values.length
    const y = 100 - 100 * value / cap.value
    return (values[index - 1] == null ? 'M' : 'L') + x + ' ' + y + 'h0.01'
  }).join(' ')
}
const intervals = computed(() => buckets.value.map(bucket => props.detail.cooldownEvents?.filter(event =>
  event.at >= bucket.from && event.at < bucket.to) ?? []))
const kinds = computed(() => failureKinds.filter(kind => buckets.value.some(bucket => bucket.metrics.failureKinds?.[kind])))
</script>

<template>
  <section class="health-trend" aria-label="健康度历史">
    <div class="health-window-tabs" role="group" aria-label="趋势指标">
      <button v-for="(name, key) in metrics" :key="key" type="button" :aria-pressed="metric === key" :class="{ active: metric === key }" @click="metric = key">{{ name }}</button>
    </div>
    <div class="axis small muted">
      <span>{{ formatValue(cap) }}</span>
      <span v-if="metric === 'latency'">P95 实线　P50 虚线</span>
      <span v-if="metric === 'rate'">虚线为关注阈值 {{ healthPercent(1 - detail.report.warningErrorRate) }}</span>
      <span>每 {{ widths[detail.report.window] }}</span>
    </div>
    <div class="plot-scroll" v-scroll-hint>
      <div class="plot-content" :style="{ '--bucket-count': buckets.length }">
        <div class="plot">
          <svg v-if="!bars" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">
            <path v-if="metric === 'rate'" :d="'M0 ' + detail.report.warningErrorRate * 100 + 'h100'" class="threshold" />
            <path v-if="metric === 'latency'" :d="path(buckets.map(item => item.metrics.p50FirstTokenMs))" class="median" />
            <path :d="path(points)" />
          </svg>
          <button v-for="(bucket, index) in buckets" :key="bucket.from" type="button" class="health-history-bar"
            :data-state="healthBucketState(bucket.metrics, detail.report.warningErrorRate, detail.report.criticalErrorRate)"
            :class="{ selected: selected === index, 'is-empty': bucket.metrics.attempts === 0 }"
            :title="label(bucket, index)" :aria-label="label(bucket, index)" :aria-pressed="selected === index" @click="emit('select', index)">
            <span v-if="metric === 'volume'" class="volume" :style="{ height: (bucket.requests ?? 0) * 100 / cap + '%' }"></span>
            <template v-if="metric === 'failures'">
              <span v-for="kind in kinds" :key="kind" :data-kind="kind" :style="{ height: (bucket.metrics.failureKinds?.[kind] ?? 0) * 100 / cap + '%' }"></span>
            </template>
            <i v-if="intervals[index].length" aria-hidden="true">◆</i>
          </button>
        </div>
        <div class="axis small muted"><span>{{ formatTime(detail.report.from) }}</span><span>{{ formatTime(detail.report.to) }}</span></div>
      </div>
    </div>
    <div v-if="metric === 'failures'" class="health-history-legend">
      <span v-for="kind in kinds" :key="kind"><i :data-kind="kind"></i>{{ FAILURE_LABELS[kind] }}</span>
      <span v-if="!kinds.length">该时段没有失败分类数据</span>
    </div>
    <div v-else class="health-history-legend">
      <span><i class="healthy"></i>正常</span>
      <span><i class="warning"></i>需关注 ≥ {{ healthPercent(detail.report.warningErrorRate) }} 失败</span>
      <span><i class="critical"></i>异常 ≥ {{ healthPercent(detail.report.criticalErrorRate) }} 失败</span>
      <span><i class="empty"></i>无请求</span>
    </div>
    <small v-if="detail.cooldownEvents?.length" class="muted">◆ 本实例近期冷却变更</small>
    <div v-if="active && selected != null" class="health-bucket-detail" role="status">
      <span>{{ label(active, selected) }}，失败 {{ active.metrics.failures }} 次</span>
      <span v-for="(event, index) in intervals[selected]" :key="index">{{ formatTime(event.at) }} {{ event.keyName || '渠道' }} {{ event.model }} {{ event.cleared ? '解除冷却' : '进入冷却' }}</span>
      <button v-if="active.metrics.failures" class="button ghost mini" type="button" @click="emit('logs', active.from, active.to)">查看这段时间的失败尝试</button>
    </div>
    <p v-else class="muted small">选择时段查看样本和失败尝试</p>
  </section>
</template>

<style scoped>
.health-trend { display: grid; gap: 12px; min-width: 0; padding: 15px; }
.health-window-tabs { justify-self: start; }
.axis, .health-history-legend { display: flex; align-items: center; flex-wrap: wrap; justify-content: space-between; gap: 4px 12px; }
.plot-scroll { overflow-x: auto; padding: 12px 0 16px; }
.plot-content { --bucket-width: 22px; min-width: calc(var(--bucket-count) * var(--bucket-width)); }
.plot { margin-bottom: 18px; position: relative; display: flex; height: 150px; background: repeating-linear-gradient(to bottom, var(--glass-line) 0 1px, transparent 1px 25%); }
.plot svg { position: absolute; inset: 0; width: 100%; height: 100%; overflow: visible; pointer-events: none; }
.plot path { stroke: var(--brand); stroke-width: 2.5; vector-effect: non-scaling-stroke; fill: none; stroke-linecap: round; stroke-linejoin: round; }
.plot .threshold, .plot .median { stroke: var(--warning); stroke-dasharray: 5 5; stroke-width: 1.5; }
.health-history-bar { position: relative; display: flex; flex-direction: column-reverse; flex: 1; align-items: center; padding: 0; border: 0; background: transparent; cursor: pointer; }
.health-history-bar:hover, .health-history-bar.selected { background: color-mix(in srgb, var(--brand) 10%, transparent); }
.health-history-bar:focus-visible, .health-history-bar.selected { outline: 2px solid var(--brand); outline-offset: -2px; }
.health-history-bar::after { content: ''; position: absolute; bottom: -9px; width: 88%; height: 5px; border-radius: 2px; background: var(--line); }
.health-history-bar[data-state='HEALTHY']::after, .healthy { background: var(--success-fill); }
.health-history-bar[data-state='WARNING']::after, .warning, [data-kind='limited'] { background: var(--warning-fill); }
.health-history-bar[data-state='CRITICAL']::after, .critical, [data-kind='server'] { background: var(--danger-fill); }
.health-history-bar span { width: 72%; }
.health-history-bar i { position: absolute; top: -14px; font-size: 11px; color: var(--warning); }
.health-history-legend { justify-content: flex-start; font-size: 12px; color: var(--muted); }
.health-history-legend i { display: inline-block; width: 12px; height: 8px; margin-right: 5px; border-radius: 2px; }
.empty, [data-kind='other'] { background: var(--line-strong); }
.volume, [data-kind='timeout'] { background: var(--brand); }
[data-kind='auth'] { background: var(--ink); }
[data-kind='incomplete'] { background: var(--muted); }
.health-bucket-detail { display: grid; justify-items: start; gap: 6px; background: var(--glass-field); border-radius: 8px; padding: 12px; font-size: 13px; overflow-wrap: anywhere; }
@media (max-width: 640px) { .plot-content { --bucket-width: 44px; } .health-trend { padding: 10px; } }
</style>
