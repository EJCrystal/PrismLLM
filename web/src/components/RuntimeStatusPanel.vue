<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { api } from '../api'
import type { RuntimeStatus } from '../types/api'
import { errorMessage } from '../utils/errorMessage'
import { formatDuration, formatTime } from '../utils/format'
import Icon from './Icon.vue'

const expanded = ref(false)
const pending = shallowRef<AbortController | null>(null)
const loading = computed(() => pending.value != null)
const error = ref('')
const sample = ref<RuntimeStatus | null>(null)

/** 仅在展开时刷新，避免与系统设置页的全局刷新重复请求。 */
async function refresh() {
  if (!expanded.value || loading.value) return
  const request = new AbortController()
  pending.value = request
  const timeout = setTimeout(() => request.abort(), 10_000)
  error.value = ''
  try {
    const result = await api.getRuntimeStatus({ signal: request.signal })
    if (pending.value === request) sample.value = result
  } catch (cause) {
    if (pending.value !== request) return
    sample.value = null
    error.value = request.signal.aborted ? '读取超时，请重试' : errorMessage(cause)
  } finally {
    clearTimeout(timeout)
    if (pending.value === request) pending.value = null
  }
}

/** 收起或离开页面后，旧响应不能覆盖下一次展开时的快照。 */
function cancelRefresh() {
  pending.value?.abort()
  pending.value = null
}
onBeforeUnmount(cancelRefresh)

function toggle(event: Event) {
  expanded.value = (event.currentTarget as HTMLDetailsElement).open
  if (expanded.value) void refresh()
  else cancelRefresh()
}

/** 未采集到容量和磁盘已满需要分别展示。 */
function capacity(bytes?: number | null) {
  if (bytes == null) return '未知'
  if (bytes < 1024) return bytes + ' B'
  const index = Math.min(3, Math.floor(Math.log2(bytes) / 10))
  return (bytes / 1024 ** index).toFixed(1) + ' ' + ['B', 'KiB', 'MiB', 'GiB'][index]
}

function uptime(ms: number) {
  const minutes = Math.floor(ms / 60_000)
  if (minutes < 1) return formatDuration(ms)
  return [minutes >= 1440 && Math.floor(minutes / 1440) + ' 天', minutes >= 60 && Math.floor(minutes / 60) % 24 + ' 小时', minutes % 60 + ' 分钟'].filter(Boolean).join(' ')
}

defineExpose({ refresh })
</script>

<template>
  <details class="panel runtime-panel" @toggle="toggle">
    <summary>网关运行状态 <span>当前实例</span></summary>
    <div class="runtime-toolbar">
      <span aria-live="polite">{{ loading ? '正在读取运行状态…' : sample ? '采样于 ' + formatTime(sample.sampledAt, { style: 'medium' }) : '' }}</span>
      <button type="button" class="button ghost mini" :disabled="loading" @click="refresh">
        <Icon name="refresh" :size="13" />{{ error ? '重试' : '刷新状态' }}
      </button>
    </div>
    <p v-if="error" role="alert">无法读取运行状态。{{ error }}</p>
    <template v-else-if="sample">
      <p v-if="sample.unpersistedWrites > 0" role="alert">有 {{ sample.unpersistedWrites }} 条写入尚未确认落盘，请勿强制停止网关。</p>
      <p v-if="!sample.storageReady || sample.diskFreeBytes === 0" role="alert">补偿存储不可用或已满，请检查磁盘空间与目录权限。</p>
      <dl>
        <div>
          <dt>JVM 堆内存</dt>
          <dd>{{ capacity(sample.heapUsedBytes) }} / {{ capacity(sample.heapMaxBytes) }}</dd>
          <dd>运行 {{ uptime(sample.uptimeMs) }} · GC 累计 {{ formatDuration(sample.gcTimeMs) }}</dd>
        </div>
        <div>
          <dt>数据库连接</dt>
          <dd>{{ sample.activeConnections }} / {{ sample.maxConnections }} 使用中</dd>
          <dd :class="{ warn: sample.waitingConnections > 0 }">等待连接 {{ sample.waitingConnections }} · 在途流式请求 {{ sample.activeStreams }}</dd>
        </div>
        <div>
          <dt>补偿队列</dt>
          <dd :class="{ warn: sample.pendingWrites > 0 }">待回放 {{ sample.pendingWrites }} 条</dd>
          <dd>未确认落盘 {{ sample.unpersistedWrites }} 条<span v-if="sample.pendingWrites"> · 最早一条已等待 {{ uptime(sample.oldestPendingMs) }}</span></dd>
        </div>
        <div>
          <dt>补偿存储</dt>
          <dd>{{ sample.storageReady && sample.diskFreeBytes !== 0 ? '可写' : '不可用' }}</dd>
          <dd>可用空间 {{ capacity(sample.diskFreeBytes) }}</dd>
        </div>
      </dl>
    </template>
  </details>
</template>

<style scoped>
.runtime-panel { padding: 0 20px; }
summary { padding: 16px 0; font-size: 15px; font-weight: 650; cursor: pointer; }
summary span, dt, dd + dd, .runtime-toolbar { color: var(--muted); font-size: 12px; font-weight: 400; }
summary span { margin-left: 6px; }
.runtime-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding-bottom: 12px; }
dl { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 215px), 1fr)); gap: 16px; margin: 0; padding: 16px 0; border-top: 1px solid var(--line); }
dd { margin: 6px 0 0; font-size: 15px; font-weight: 600; font-variant-numeric: tabular-nums; }
.warn { color: var(--warning); }
[role="alert"] { margin: 0 0 12px; font-size: 13px; color: var(--danger); overflow-wrap: anywhere; }
</style>
