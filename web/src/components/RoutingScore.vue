<script setup lang="ts">
import { ref } from 'vue'
import type { RoutingLiveScore } from '../types/api'
import { priorityModeLabel, routingStrategyLabel } from '../utils/modelRouting'

defineProps<{ score?: RoutingLiveScore | null; decision?: boolean }>()
const emit = defineEmits<{ layout: [] }>()
const expanded = ref(false)
function handleToggle(event: Event): void {
  expanded.value = (event.currentTarget as HTMLDetailsElement).open
  emit('layout')
}
const points = (value: number) => (value * 100).toFixed(1)
const sourceLabel = (value: string) => ({ live: '实时 EWMA', historical: '近 24 小时', neutral: '中性值', mixed: '混合来源' }[value] ?? '未知')
const sampledTime = (value: number) => new Date(value).toLocaleTimeString('zh-CN', { hour12: false })
</script>

<template>
  <details v-if="score" class="routing-score" :data-kind="decision ? 'decision' : 'current'" :open="expanded" @toggle="handleToggle">
    <summary>
      <span>{{ decision ? '决策分' : '当前参考分' }}</span>
      <strong class="routing-score-value">{{ points(score.total) }}<small> / 100</small></strong>
      <span v-if="!score.applied" class="routing-score-hint">未参与排序</span>
    </summary>
    <div v-if="expanded" class="routing-score-detail">
      <p>{{ decision ? '固定为请求调度时的分数，不随刷新改变。' : '按当前配置、负载与指标重新采样；仅供比较，不是下一次命中的概率。' }}</p>
      <p v-if="!decision">采用管理员全局候选池、最近请求的协议与流式类型；具体调用方的授权范围可能更小。</p>
      <p>{{ routingStrategyLabel(score.strategy) }} · {{ priorityModeLabel(score.priorityMode) }} · {{ score.stream ? '流式 · 首 token 延迟' : '非流式 · 总耗时' }} · {{ score.protocol }}</p>
      <dl class="routing-score-parts">
        <div v-if="score.priority != null"><dt>优先级贡献</dt><dd>{{ points(score.priority) }}</dd></div>
        <div><dt>成功率贡献</dt><dd>{{ points(score.success) }}</dd></div>
        <div><dt>延迟贡献</dt><dd>{{ points(score.latency) }}</dd></div>
        <div><dt>空闲度贡献</dt><dd>{{ points(score.load) }}</dd></div>
        <div><dt>权重贡献</dt><dd>{{ points(score.weight) }}</dd></div>
      </dl>
      <p>成功率：{{ sourceLabel(score.successSource) }} · 延迟：{{ sourceLabel(score.latencySource) }}</p>
      <p>历史样本 {{ score.samples }} · 实时样本 {{ score.liveSamples }}<template v-if="score.groupSize > 1"> · {{ score.groupSize }} 个别名取均值，样本数为组内最小值</template></p>
      <p v-if="score.reason === 'cold_start'">冷启动：样本不足且无在途负载，实际按配置顺序调度。</p>
      <p v-else-if="score.reason === 'single_candidate'">仅一个可用候选，无需评分排序。</p>
      <p v-else-if="score.reason === 'single_group'">当前优先级桶只有一个凭据组，无需评分排序；同组的多个别名不会参与凭据间竞争。</p>
      <p v-if="score.priority == null">硬优先级先分桶；手动/增补路由忽略优先级。分数仅在同一候选池内可比。</p>
      <p>评分不等于实际候选顺序；Top-K、加权随机和回退规则仍生效。</p>
      <time :datetime="new Date(score.sampledAt).toISOString()">{{ decision ? '决策采样' : '更新于' }} {{ sampledTime(score.sampledAt) }}</time>
    </div>
  </details>
  <span v-else class="routing-score-unavailable" :title="decision ? '当次未使用评分策略，或未记录决策分。' : '当前策略不评分、候选已不可用或评分暂时读取失败；不会以历史分数替代。'">{{ decision ? '决策分未记录' : '当前参考分 —' }}</span>
</template>

<style scoped>
.routing-score { min-width: 0; font-size: 11px; line-height: 1.5; color: var(--muted); }
.routing-score summary { display: flex; flex-wrap: wrap; align-items: baseline; gap: 3px 7px; cursor: pointer; list-style: none; }
.routing-score summary::-webkit-details-marker { display: none; }
.routing-score summary::after { content: '详情'; font-size: 10px; }
.routing-score[open] summary::after { content: '收起'; }
.routing-score summary:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; border-radius: 3px; }
.routing-score-value { color: var(--ink); font-variant-numeric: tabular-nums; }
.routing-score-value small { color: var(--muted); font-size: 10px; font-weight: 400; }
.routing-score-hint { color: var(--warning); }
.routing-score-detail { display: grid; gap: 5px; margin-top: 6px; padding-top: 6px; border-top: 1px solid var(--glass-line); overflow-wrap: anywhere; }
.routing-score-detail p { margin: 0; }
.routing-score-parts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 3px 10px; margin: 0; }
.routing-score-parts div { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 2px 6px; }
.routing-score-parts dd { margin: 0; font-variant-numeric: tabular-nums; color: var(--ink); }
.routing-score-unavailable { font-size: 10px; color: var(--muted); }
@media (max-width: 380px) { .routing-score-parts { grid-template-columns: minmax(0, 1fr); } }
</style>
