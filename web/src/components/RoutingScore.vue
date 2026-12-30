<script setup lang="ts">
import { ref } from 'vue'
import type { RoutingLiveScore } from '../types/api'

defineProps<{ score?: RoutingLiveScore | null; decision?: boolean }>()
const emit = defineEmits<{ layout: [] }>()
const expanded = ref(false)
function handleToggle(event: Event): void {
  expanded.value = (event.currentTarget as HTMLDetailsElement).open
  emit('layout')
}
const points = (value: number) => (value * 100).toFixed(1)
const percent = (value: number) => `${Math.max(0, Math.min(100, Math.round(value * 100)))}%`
const scoreTone = (value: number) => (value >= 0.7 ? 'good' : value >= 0.45 ? 'mid' : 'low')
const sourceLabel = (value: string) => ({ live: '实时 EWMA', historical: '近 24 小时', neutral: '中性值', mixed: '混合来源' }[value] ?? '未知')
const sampledTime = (value: number) => new Date(value).toLocaleTimeString('zh-CN', { hour12: false })
</script>

<template>
  <details v-if="score" class="routing-score" :data-kind="decision ? 'decision' : 'current'" :open="expanded" @toggle="handleToggle">
    <summary class="routing-score-summary">
      <span class="routing-score-label">{{ score.phase === 'cooldown_fallback' ? '冷却兜底' : '' }}{{ decision ? '决策分' : '当前参考分' }}</span>
      <strong class="routing-score-value" :class="'is-' + scoreTone(score.total)">{{ points(score.total) }}<small> / 100</small></strong>
      <span class="routing-score-bar" aria-hidden="true">
        <span :class="'is-' + scoreTone(score.total)" :style="{ width: percent(score.total) }"></span>
      </span>
      <span v-if="!score.applied" class="routing-score-hint">未参与排序</span>
    </summary>
    <div v-if="expanded" class="routing-score-detail">
      <p v-if="score.quality != null && score.routeWeight != null" class="routing-score-caption">
        基础分 {{ points(score.quality) }} × 密钥权重 {{ score.routeWeight }}% ≈ {{ points(score.total) }} 分
      </p>
      <p v-if="score.preferredRank != null" class="routing-score-note">首选渠道第 {{ score.preferredRank }} 位，同一首选渠道内按加权分排序。</p>
      <p v-if="decision && score.affinityPromoted" class="routing-score-note">加权分与空闲度均相同，缓存亲和将此密钥提前到首位。</p>
      <p v-if="score.phase === 'cooldown_fallback'" class="routing-score-note">按完整候选池计算，兜底仅尝试因冷却跳过的候选。</p>
      <p v-if="!decision" class="routing-score-note">按全局候选池与最近请求的协议、流式类型采样，调用方的授权范围可能更小。</p>
      <div class="routing-score-context">
        <span>{{ score.stream ? '流式 · 首 token 延迟' : '非流式 · 总耗时' }} · {{ score.protocol }}</span>
      </div>
      <dl class="routing-score-parts">
        <div>
          <dt>成功率贡献</dt>
          <dd>{{ points(score.success) }}</dd>
          <span class="routing-score-part-bar" aria-hidden="true"><span class="is-success" :style="{ width: percent(score.success) }"></span></span>
        </div>
        <div>
          <dt>延迟贡献</dt>
          <dd>{{ points(score.latency) }}</dd>
          <span class="routing-score-part-bar" aria-hidden="true"><span class="is-latency" :style="{ width: percent(score.latency) }"></span></span>
        </div>
        <div>
          <dt>空闲度（同分参考）</dt>
          <dd>{{ points(score.load) }}</dd>
          <span class="routing-score-part-bar" aria-hidden="true"><span class="is-load" :style="{ width: percent(score.load) }"></span></span>
        </div>
      </dl>
      <p class="routing-score-meta">成功率：{{ sourceLabel(score.successSource) }} · 延迟：{{ sourceLabel(score.latencySource) }}</p>
      <p class="routing-score-meta">历史样本 {{ score.samples }} · 实时样本 {{ score.liveSamples }}<template v-if="score.groupSize > 1"> · {{ score.groupSize }} 个别名取均值，样本数为组内最小值</template></p>
      <p v-if="score.reason === 'cold_start'" class="routing-score-callout">样本不足，成功率和延迟使用中性值。</p>
      <p class="routing-score-note">综合评分由成功率和延迟决定，各占 4/7 和 3/7。贡献分已乘密钥权重，同分时优先选择更空闲的密钥。</p>
      <time class="routing-score-time" :datetime="new Date(score.sampledAt).toISOString()">{{ decision ? '决策采样' : '更新于' }} {{ sampledTime(score.sampledAt) }}</time>
    </div>
  </details>
  <span v-else class="routing-score-unavailable" :title="decision ? '当次未记录决策分。' : '候选已不可用或评分暂时读取失败；不会以历史分数替代。'">{{ decision ? '决策分未记录' : '当前参考分 —' }}</span>
</template>

<style scoped>
.routing-score { min-width: 0; font-size: 11px; line-height: 1.45; color: var(--muted); }
.routing-score-summary { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 5px 7px; max-width: 100%; padding: 3px 8px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field-strong); cursor: pointer; list-style: none; transition: border-color 0.14s ease, background 0.14s ease; }
.routing-score-summary:hover { border-color: color-mix(in srgb, var(--brand) 30%, var(--glass-line)); }
.routing-score-summary::-webkit-details-marker { display: none; }
.routing-score-summary::after { content: '详情'; padding: 0 5px; border-radius: var(--radius-pill); background: color-mix(in srgb, var(--ink) 6%, transparent); color: var(--muted); font-size: 10px; font-weight: 600; line-height: 16px; }
.routing-score[open] .routing-score-summary::after { content: '收起'; color: var(--brand-deep); background: var(--brand-soft); }
[data-theme="dark"] .routing-score[open] .routing-score-summary::after { color: var(--brand); }
.routing-score-summary:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; }
.routing-score-label { color: var(--muted); font-size: 10.5px; }
.routing-score-value { color: var(--ink); font-size: 11.5px; font-weight: 700; font-variant-numeric: tabular-nums; }
.routing-score-value.is-good { color: var(--success); }
.routing-score-value.is-mid { color: var(--brand-deep); }
[data-theme="dark"] .routing-score-value.is-mid { color: var(--brand); }
.routing-score-value.is-low { color: var(--warning); }
.routing-score-value small { color: var(--muted); font-size: 10px; font-weight: 400; }
.routing-score-bar { display: inline-block; width: 44px; height: 5px; flex: 0 0 44px; border-radius: var(--radius-pill); background: color-mix(in srgb, var(--ink) 10%, transparent); overflow: hidden; }
.routing-score-bar > span { display: block; height: 100%; border-radius: inherit; transition: width 0.24s var(--ease-out); }
.routing-score-bar > span.is-good { background: var(--success-fill); }
.routing-score-bar > span.is-mid { background: var(--brand); }
.routing-score-bar > span.is-low { background: var(--warning-fill); }
.routing-score-hint { padding: 0 6px; border-radius: var(--radius-pill); background: var(--warning-soft); color: var(--warning); font-size: 10px; font-weight: 650; line-height: 16px; }
.routing-score-detail { display: grid; gap: 6px; margin-top: 7px; padding: 10px 12px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-field-strong); overflow-wrap: anywhere; }
.routing-score-detail p { margin: 0; }
.routing-score-caption { color: var(--ink-soft); font-size: 11px; font-weight: 600; }
.routing-score-context { display: flex; flex-wrap: wrap; gap: 6px; }
.routing-score-context > span { display: inline-flex; padding: 1px 7px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field); color: var(--ink-soft); font-size: 10.5px; }
.routing-score-parts { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 6px; margin: 2px 0; }
.routing-score-parts div { display: grid; gap: 3px; padding: 7px 8px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--glass-field); }
.routing-score-parts dt { color: var(--muted); font-size: 10px; }
.routing-score-parts dd { margin: 0; font-size: 13px; font-weight: 700; font-variant-numeric: tabular-nums; color: var(--ink); }
.routing-score-part-bar { display: block; width: 100%; height: 3px; border-radius: var(--radius-pill); background: color-mix(in srgb, var(--ink) 8%, transparent); overflow: hidden; }
.routing-score-part-bar > span { display: block; height: 100%; border-radius: inherit; }
.routing-score-part-bar > span.is-success { background: var(--success-fill); }
.routing-score-part-bar > span.is-latency { background: var(--brand); }
.routing-score-part-bar > span.is-load { background: var(--warning-fill); }
.routing-score-meta { color: var(--ink-soft); font-size: 10.5px; }
.routing-score-note { color: var(--muted); font-size: 10.5px; }
.routing-score-callout { padding: 5px 8px; border: 1px solid color-mix(in srgb, var(--warning) 28%, var(--glass-line)); border-radius: 7px; background: var(--warning-soft); color: var(--warning); font-size: 10.5px; font-weight: 500; }
.routing-score-time { color: var(--muted); font-size: 10px; font-variant-numeric: tabular-nums; }
.routing-score-unavailable { display: inline-flex; padding: 2px 7px; border: 1px dashed var(--glass-line); border-radius: var(--radius-pill); font-size: 10px; color: var(--muted); }
@media (max-width: 380px) { .routing-score-parts { grid-template-columns: minmax(0, 1fr); } }
@media (prefers-reduced-transparency: reduce) {
  .routing-score-summary,
  .routing-score-detail,
  .routing-score-parts div {
    background: var(--panel);
    border-color: var(--line);
  }
}
</style>
