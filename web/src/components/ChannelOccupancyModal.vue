<script setup lang="ts">
import { computed } from 'vue'
import type { Channel, ChannelOccupancy, OAuthAccount } from '../types/api'
import { formatTime } from '../utils/format'
import Icon from './Icon.vue'
import Modal from './Modal.vue'

const props = withDefaults(defineProps<{
  channel: Channel
  accounts?: OAuthAccount[]
  occupancy?: ChannelOccupancy | null
  sampledAt?: number
  refreshing?: boolean
  error?: string
  automaticRefresh?: boolean
  realtime?: boolean
}>(), { accounts: () => [], occupancy: null, error: '', automaticRefresh: true })
defineEmits<{ close: []; refresh: [] }>()

const subscription = computed(() => props.channel.kind === 'provider')
const groups = computed(() => (props.occupancy?.keys ?? [])
  .filter(key => key.concurrentRequests > 0 || (key.waitingRequests ?? 0) > 0)
  .map(key => {
    const account = props.accounts.find(account => account.id === key.keyId)
    const channelKey = props.channel.keys.find(item => item.id === key.keyId)
    return {
      ...key,
      name: channelKey?.name || account?.name || (subscription.value ? '未知订阅账号' : '未知密钥'),
      isAccount: Boolean(account) || subscription.value,
      models: [...(key.models ?? [])]
        .filter(model => model.concurrentRequests > 0)
        .sort((left, right) => right.concurrentRequests - left.concurrentRequests || left.upstreamModel.localeCompare(right.upstreamModel))
        .map(model => ({
          ...model,
          publicModel: props.channel.modelMappings?.find(mapping => mapping.upstreamModel === model.upstreamModel)?.canonicalModelId,
        })),
    }
  })
  .sort((left, right) => right.concurrentRequests - left.concurrentRequests
    || (right.waitingRequests ?? 0) - (left.waitingRequests ?? 0)
    || left.name.localeCompare(right.name)
    || left.keyId.localeCompare(right.keyId)))
const total = computed(() => props.sampledAt == null ? null : props.occupancy?.concurrentRequests ?? 0)
const waiting = computed(() => props.sampledAt == null ? null : props.occupancy?.waitingRequests ?? 0)
</script>

<template>
  <Modal title="在途请求" :eyebrow="channel.name" mobile-fullscreen @close="$emit('close')">
    <template #subhead>
      <dl class="occupancy-summary">
        <div><dt>正在请求上游</dt><dd class="occupancy-active">{{ total ?? '—' }}<span>个</span></dd></div>
        <div><dt>排队等待</dt><dd :class="{ 'occupancy-waiting': waiting }">{{ waiting ?? '—' }}<span>个</span></dd></div>
      </dl>
    </template>

    <div v-if="error" class="occupancy-notice" role="status">
      {{ error }}{{ sampledAt != null ? '，当前保留上次快照。' : '，请重试。' }}
    </div>
    <div v-if="sampledAt == null" class="occupancy-empty" role="status">
      {{ refreshing ? '正在读取在途请求…' : '暂时没有可用快照' }}
    </div>
    <template v-else-if="groups.length">
      <div class="occupancy-section-head">
        <h3>{{ subscription ? '订阅账号与模型' : '密钥与模型' }}</h3>
        <span>{{ groups.length }} 个{{ subscription ? '账号' : '密钥' }}有请求</span>
      </div>
      <section v-for="group in groups" :key="group.keyId" class="occupancy-group" :aria-label="group.name">
        <header class="occupancy-group-head">
          <div class="occupancy-key-name" :title="group.keyId">
            <Icon :name="group.isAccount ? 'users' : 'keys'" :size="16" />
            <strong>{{ group.name }}</strong>
          </div>
          <span class="occupancy-key-count">在途 <strong>{{ group.concurrentRequests }}</strong></span>
        </header>
        <div class="occupancy-key-id muted small">{{ group.keyId }}</div>
        <div v-if="group.models.length" class="occupancy-models">
          <div class="occupancy-model-head"><span>实际上游模型</span><span>在途</span></div>
          <div v-for="model in group.models" :key="model.upstreamModel" class="occupancy-model-row">
            <div class="occupancy-model-name">
              <span>{{ model.upstreamModel }}</span>
              <small v-if="model.publicModel && model.publicModel !== model.upstreamModel">对外：{{ model.publicModel }}</small>
            </div>
            <strong class="occupancy-model-count">{{ model.concurrentRequests }}</strong>
          </div>
        </div>
        <p v-else-if="group.concurrentRequests > 0" class="occupancy-missing muted small">此快照未包含模型明细。</p>
        <p v-if="group.waitingRequests" class="occupancy-queue"><span>等待 {{ group.waitingRequests }}</span> 尚未取得上游名额，不计入模型在途数</p>
      </section>
    </template>
    <div v-else class="occupancy-empty" role="status">
      <Icon name="check" :size="24" />
      <strong>当前没有在途或等待请求</strong>
      <span>请求结束后会自动从明细中移除。</span>
    </div>

    <template #footer>
      <div class="occupancy-footer">
        <div class="occupancy-sampling muted small">
          <span v-if="sampledAt">快照 {{ formatTime(sampledAt) }}</span>
          <span>{{ !automaticRefresh ? '自动刷新已暂停' : realtime ? '实时推送' : '每 5 秒刷新' }} · 仅当前实例</span>
        </div>
        <button type="button" class="button ghost small" :disabled="refreshing" @click="$emit('refresh')">
          <Icon name="refresh" :size="14" />{{ refreshing ? '刷新中…' : '刷新' }}
        </button>
      </div>
    </template>
  </Modal>
</template>

<style scoped>
.occupancy-summary { display: grid; grid-template-columns: 1fr 1fr; gap: 20px; margin: 0; padding: 12px 0; }
.occupancy-summary > div + div { border-left: 1px solid var(--line); padding-left: 24px; }
.occupancy-summary dt { color: var(--muted); font-size: 12px; }
.occupancy-summary dd { display: flex; align-items: baseline; gap: 7px; margin: 4px 0 0; font-size: 30px; font-weight: 650; line-height: 1.2; font-variant-numeric: tabular-nums; }
.occupancy-summary dd span { color: var(--muted); font-size: 12px; font-weight: 400; }
.occupancy-active { color: var(--success); }
.occupancy-waiting { color: var(--warning); }
.occupancy-section-head { display: flex; align-items: baseline; justify-content: space-between; flex-wrap: wrap; gap: 6px 12px; margin-bottom: 4px; }
.occupancy-section-head h3 { margin: 0; font-size: 13px; }
.occupancy-section-head > span { color: var(--muted); font-size: 11px; }
.occupancy-group { padding: 18px 0; }
.occupancy-group + .occupancy-group { border-top: 1px solid var(--line); }
.occupancy-group:last-child { padding-bottom: 0; }
.occupancy-group-head { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
.occupancy-key-name { display: flex; align-items: center; gap: 7px; min-width: 0; }
.occupancy-key-name svg { flex: 0 0 auto; color: var(--muted); }
.occupancy-key-name strong { font-size: 13px; overflow-wrap: anywhere; }
.occupancy-key-count { flex: 0 0 auto; color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }
.occupancy-key-count strong { margin-left: 4px; color: var(--ink); }
.occupancy-key-id { margin: 3px 0 12px 23px; overflow-wrap: anywhere; font-size: 10px; }
.occupancy-models { display: grid; gap: 0; }
.occupancy-model-head, .occupancy-model-row { display: grid; grid-template-columns: minmax(0, 1fr) 40px; align-items: baseline; gap: 16px; }
.occupancy-model-head { color: var(--muted); font-size: 10px; padding: 0 0 4px; }
.occupancy-model-head > :last-child { text-align: right; }
.occupancy-model-row { padding: 8px 0; }
.occupancy-model-name { display: grid; gap: 3px; min-width: 0; font-size: 13px; overflow-wrap: anywhere; }
.occupancy-model-name small { color: var(--muted); font-size: 11px; }
.occupancy-model-count { color: var(--success); font-size: 14px; text-align: right; font-variant-numeric: tabular-nums; }
.occupancy-queue { margin: 10px 0 0; color: var(--muted); font-size: 11px; line-height: 1.7; }
.occupancy-queue span { margin-right: 6px; color: var(--warning); font-weight: 600; }
.occupancy-missing { margin: 10px 0 0; }
.occupancy-notice { margin-bottom: 16px; color: var(--warning); font-size: 12px; line-height: 1.6; }
.occupancy-empty { display: flex; align-items: center; flex-direction: column; gap: 10px; padding: 32px 0; color: var(--muted); text-align: center; font-size: 12px; }
.occupancy-empty svg { color: var(--success); }
.occupancy-empty strong { color: var(--ink); font-size: 14px; }
.occupancy-footer { display: flex; align-items: center; justify-content: space-between; gap: 12px; width: 100%; }
.occupancy-sampling { display: grid; gap: 3px; min-width: 0; font-size: 10px; }
.occupancy-footer button { flex: 0 0 auto; }
</style>
