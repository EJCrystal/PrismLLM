<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useAutoRefresh } from '../composables/useAutoRefresh'
import { adminConnection } from '../utils/adminEvents'
import InfoPopover from './InfoPopover.vue'

const status = ref('状态未知')
const checkedAt = ref('')
const interval = ref(0)
const connection = computed(() => ({ idle: '未订阅', connecting: '连接中', connected: '已连接' })[adminConnection.value])
const detail = computed(() => status.value + ' · 实时推送' + connection.value + ' · 最近检查 ' + (checkedAt.value || '等待响应'))
let pending: AbortController | undefined

async function check() {
  if (pending || document.hidden) return
  const request = new AbortController()
  pending = request
  const timeout = setTimeout(() => request.abort(), 8000)
  try {
    const response = await fetch('/health/ready', { cache: 'no-store', signal: request.signal })
    const body = (await response.text()).trim()
    if (response.ok && body === 'ok') status.value = '网关就绪'
    else if (body === 'database unavailable') status.value = '数据库异常'
    else if (body === 'durable storage unavailable') status.value = '存储异常'
    else status.value = response.status === 503 ? '网关未就绪' : '状态未知'
  } catch {
    status.value = '状态未知'
  } finally {
    checkedAt.value = new Date().toLocaleTimeString()
    clearTimeout(timeout)
    pending = undefined
  }
}

useAutoRefresh(interval, check, () => Boolean(pending) || document.hidden, { refreshOnVisible: true })
onMounted(() => {
  interval.value = 30_000
  void check()
})
onBeforeUnmount(() => pending?.abort())
</script>

<template>
  <div class="runtime-note" :title="detail">
    <InfoPopover label="运行状态">
      <template #trigger>
        <span class="health-dot" :class="{ ready: status === '网关就绪', unknown: status === '状态未知' }"></span>
        {{ status }}
      </template>
      <p>{{ status === '网关就绪' ? '网关、数据库和持久化存储就绪' : status }}</p>
      <p>实时推送{{ connection }} · 最近检查 {{ checkedAt || '等待响应' }}</p>
    </InfoPopover>
  </div>
</template>

<style scoped>
.runtime-note { padding: 3px 6px; }
.runtime-note :deep(button.info-popover-trigger) { width: 100%; display: flex; justify-content: center; gap: 6px; color: inherit; font-size: 11px; }
.health-dot { width: 7px; height: 7px; background: var(--danger); border-radius: 50%; }
.health-dot.ready { background: var(--success); }
.health-dot.unknown { background: var(--muted); }
</style>
