<script setup lang="ts">
import { computed } from 'vue'
import type { ChannelHealthSummary } from '../types/api'
import { HEALTH_LABELS, channelListHealthState, channelHealthSuccessRateText, failureSummary, healthAttemptTitle, healthTrendSlots, recentFailureStreak, sampleLabel } from '../utils/channelHealth'
import { formatDuration, formatTime } from '../utils/format'
import Icon from './Icon.vue'

const props = defineProps<{
  channel: { name: string; enabled: boolean }
  summary?: ChannelHealthSummary
  loading: boolean
  error: string
  observedAt?: number
  minimumSamples?: number
  compact?: boolean
}>()
defineEmits<{ open: [] }>()
const recent = computed(() => props.summary?.recent)
const current = computed(() => recent.value ?? props.summary)
const state = computed(() => channelListHealthState(props.channel, current.value?.state))
const stateText = computed(() => {
  if (!props.channel.enabled) return HEALTH_LABELS.DISABLED
  if (!current.value) return props.loading ? '汇总中…' : props.error ? '读取失败' : '未知'
  return sampleLabel(state.value, current.value.metrics.attempts, props.minimumSamples)
})
const tone = computed(() => stateText.value === '样本不足' ? 'UNKNOWN' : state.value)
const rate = computed(() => channelHealthSuccessRateText(props.summary, props.loading, props.error))
const p95 = computed(() => formatDuration(props.summary?.metrics.p95FirstTokenMs))
const streak = computed(() => recentFailureStreak(props.summary))
const signal = computed(() => {
  if (!props.channel.enabled || !current.value) return ''
  if (state.value === 'UNKNOWN' || state.value === 'NO_CREDENTIALS') return current.value.reason
  if (streak.value >= 3) return '连续失败 ' + streak.value + ' 次'
  const metrics = current.value.metrics
  if (metrics.attempts < 5) return metrics.attempts + ' 次中 ' + metrics.failures + ' 次失败'
  return failureSummary(metrics) || (state.value === 'WARNING' ? current.value.reason : '')
})
const slots = computed(() => healthTrendSlots(props.summary?.recentAttempts))
const attempts = computed(() => props.summary?.recentAttempts ?? [])
const failureCount = computed(() => attempts.value.filter(attempt => attempt.outcome === 'FAILURE').length)
const historyText = computed(() => attempts.value.length ? '最近 ' + attempts.value.length + ' 次' : props.loading ? '汇总中…' : props.error && !props.summary ? '读取失败' : '暂无记录')
const reason = computed(() => props.summary?.reason || (props.error ? '健康度读取失败，请刷新重试' : '暂无 24 小时观测'))
const trendLabel = computed(() => attempts.value.length
  ? '24 小时内最近 ' + attempts.value.length + ' 次有效上游尝试，' + failureCount.value + ' 次失败；从左到右由早到晚'
  : props.loading ? '正在汇总近期尝试' : props.error && !props.summary ? '近期尝试读取失败，请刷新重试' : '24 小时内暂无有效上游尝试')
const actionLabel = computed(() => [props.channel.name, recent.value ? '近 1 小时' : '24 小时', stateText.value,
  recent.value && channelHealthSuccessRateText(recent.value, false, ''), signal.value,
  '24 小时成功率 ' + rate.value, props.compact && '24 小时首 Token P95 ' + p95.value, trendLabel.value, '查看健康详情'].filter(Boolean).join('，'))
const freshness = computed(() => props.error && props.summary ? '刷新失败 · 显示上次数据' : '')
const observationTitle = computed(() => [
  props.summary ? '24h：' + props.summary.metrics.attempts + ' 次尝试 / ' + props.summary.metrics.failures + ' 失败；成功率 ' + rate.value + '；' + reason.value : reason.value,
  recent.value && '近 1 小时 ' + recent.value.metrics.attempts + ' 次尝试，' + recent.value.reason,
  trendLabel.value,
  props.observedAt ? '上次更新：' + formatTime(props.observedAt) : '',
  freshness.value,
].filter(Boolean).join('；'))
</script>

<template>
  <button v-if="compact" type="button" class="channel-health-overview health-compact" :aria-label="actionLabel" :title="observationTitle" @click="$emit('open')">
    <span class="health-compact-status">
      <span class="health-compact-label">{{ recent ? '近 1h 状态' : '24h 状态' }}</span>
      <span class="health-overview-state" :data-state="tone">
        <span class="health-overview-dot" aria-hidden="true"></span>{{ stateText }}
      </span>
      <span v-if="signal || (tone === 'CRITICAL' && current?.reason)" class="health-compact-reason">{{ signal || current?.reason }}</span>
    </span>
    <span class="health-compact-stat"><span class="health-compact-label">成功率 · 24h</span><strong>{{ rate }}</strong></span>
    <span class="health-compact-stat"><span class="health-compact-label">首 Token P95 · 24h</span><strong>{{ p95 }}</strong></span>
    <span v-if="freshness" class="health-overview-stale">{{ freshness }}</span>
  </button>
  <button v-else type="button" class="channel-health-overview" :aria-label="actionLabel" :title="observationTitle" @click="$emit('open')">
    <span class="health-overview-metrics">
      <span class="health-overview-metric">
        <span class="health-overview-label">{{ recent ? '近 1 小时' : '24h 状态' }}</span>
        <strong v-if="recent">{{ channelHealthSuccessRateText(recent, false, '') }} <small>{{ recent.metrics.attempts }} 次</small></strong>
        <span class="health-overview-state" :data-state="tone" :title="current?.reason || reason">
          <span class="health-overview-dot" aria-hidden="true"></span>{{ stateText }}
        </span>
      </span>
      <span class="health-overview-metric health-overview-rate">
        <span class="health-overview-label">24h 成功率</span>
        <strong>{{ rate }}</strong>
        <span v-if="summary" class="health-overview-label">{{ summary.metrics.attempts }} 次</span>
      </span>
    </span>
    <span v-if="signal" class="health-overview-signal">{{ signal }}</span>
    <span v-if="attempts.length" class="health-overview-trend" role="img" :aria-label="trendLabel">
      <span v-for="(attempt, index) in slots" :key="index" class="health-overview-bar" :data-outcome="attempt?.outcome ?? 'EMPTY'" :title="attempt ? healthAttemptTitle(attempt) : undefined" aria-hidden="true"></span>
    </span>
    <span class="health-overview-footer">
      <span :title="trendLabel">{{ historyText }}<template v-if="attempts.length"> · {{ failureCount }} 失败</template></span>
      <span class="health-overview-link">健康详情<Icon name="chevron" :size="12" /></span>
    </span>
    <span v-if="freshness" class="health-overview-stale" :title="observedAt ? '上次更新：' + formatTime(observedAt) : undefined">{{ freshness }}</span>
  </button>
</template>

<style scoped>
.channel-health-overview { display: grid; gap: 4px; width: 100%; min-width: 0; padding: 0; border: 0; border-radius: 0; background: transparent; color: var(--ink); font: inherit; text-align: left; cursor: pointer; }
.channel-health-overview:hover .health-overview-link { color: var(--brand); opacity: 1; }
.channel-health-overview:focus-visible { outline: 2px solid var(--brand); outline-offset: 3px; border-radius: 4px; }
.health-overview-metrics { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 6px; }
.health-overview-metric { display: grid; align-content: start; justify-items: start; gap: 1px; min-width: 0; }
.health-overview-rate { padding-left: 8px; border-left: 1px solid var(--line); }
.health-overview-label, .health-overview-footer { color: var(--muted); font-size: 10.5px; line-height: 1.35; }
.health-overview-label { display: flex; align-items: center; min-height: 15px; line-height: 15px; font-size: 10px; opacity: .82; white-space: nowrap; }
.health-overview-state { display: inline-flex; align-items: center; justify-content: flex-start; gap: 4px; min-height: 18px; font-size: 11px; white-space: normal; font-weight: 650; line-height: 18px; }
.health-overview-state[data-state='HEALTHY'] { color: var(--success); }
.health-overview-state[data-state='WARNING'] { color: var(--warning); }
.health-overview-state[data-state='CRITICAL'], .health-overview-state[data-state='NO_CREDENTIALS'] { color: var(--danger); }
.health-overview-state[data-state='UNKNOWN'], .health-overview-state[data-state='DISABLED'] { color: var(--muted); }
.health-overview-dot { width: 6px; height: 6px; flex: 0 0 6px; border-radius: 50%; background: currentColor; }
.health-overview-signal { font-size: 11px; overflow-wrap: anywhere; white-space: normal; line-height: 1.4; }
.health-overview-metric strong { min-height: 18px; font-size: 14px; line-height: 18px; font-weight: 700; font-variant-numeric: tabular-nums; }
.health-overview-metric strong small { font-size: 10px; font-weight: 400; color: var(--muted); }
.health-overview-trend { display: grid; grid-template-columns: repeat(30, minmax(0, 1fr)); align-items: end; gap: 2px; height: 10px; }
.health-overview-bar { height: 100%; border-radius: 2px; background: var(--line); }
.health-overview-bar[data-outcome='SUCCESS'] { background: var(--success); }
.health-overview-bar[data-outcome='FAILURE'] { height: 55%; background: var(--danger); }
.health-overview-bar[data-outcome='EMPTY'] { height: 25%; }
.health-overview-footer { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 4px 10px; font-size: 10px; }
.health-overview-link { display: inline-flex; align-items: center; gap: 2px; opacity: .78; transition: opacity .14s ease, color .14s ease; }
.health-overview-stale { color: var(--warning); font-size: 10px; }
.health-compact { grid-template-columns: var(--health-columns); align-items: center; gap: 3px 10px; }
.health-compact:hover .health-overview-state { text-decoration: underline; }
.health-compact-status { display: grid; min-width: 0; gap: 2px; }
.health-compact-status .health-overview-state { gap: 6px; font-size: 12.5px; }
.health-compact-status .health-overview-dot { flex: 0 0 7px; }
.health-compact-reason { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; color: var(--muted); font-size: 11px; }
.health-compact-stat { text-align: right; font-size: 13px; font-variant-numeric: tabular-nums; }
.health-compact-label { display: none; color: var(--muted); font-size: 11px; }
.health-compact .health-overview-stale { grid-column: 1 / -1; }
@media (max-width: 640px) {
  .health-compact { grid-template-columns: minmax(0, 1fr) auto auto; align-items: start; gap: 6px 12px; padding: 3px 0; }
  .health-compact-label { display: block; line-height: 18px; }
  .health-compact-stat { display: grid; gap: 2px; line-height: 18px; }
  .health-compact-reason { white-space: normal; overflow-wrap: anywhere; }
}
</style>
