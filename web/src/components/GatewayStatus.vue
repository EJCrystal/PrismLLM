<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { api } from '../api'
import { useAutoRefresh } from '../composables/useAutoRefresh'
import { adminConnection } from '../utils/adminEvents'
import InfoPopover from './InfoPopover.vue'

const labels = { READY: '网关就绪', SHUTTING_DOWN: '网关停机中', DATABASE_UNAVAILABLE: '数据库异常', STORAGE_UNAVAILABLE: '存储异常' }
const readiness = ref<keyof typeof labels | null>(null)
const status = computed(() => readiness.value && labels[readiness.value] || '状态未知')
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
    const result = await api.getReadiness({ signal: request.signal })
    readiness.value = Object.hasOwn(labels, result.status) ? result.status : null
  } catch {
    readiness.value = null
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
        <span class="health-dot" :class="{ ready: readiness === 'READY', unknown: !readiness }"></span>
        {{ status }}
      </template>
      <p>{{ readiness === 'READY' ? '网关、数据库和持久化存储就绪' : status }}</p>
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
