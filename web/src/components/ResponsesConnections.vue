<script setup lang="ts">
import { ref } from 'vue'
import { api } from '../api'
import { errorMessage } from '../utils/errorMessage'
import { formatDuration } from '../utils/format'
import type { ClientKey } from '../types/api'
const props = defineProps<{ keys: ClientKey[] }>()
const snapshot = ref<Awaited<ReturnType<typeof api.responseConnections>>>()
const error = ref('')
const busy = ref(false)
function keyName(id: string) { return props.keys.find(key => key.id === id)?.name ?? id }
async function refresh(id?: string) {
  if (busy.value || (id && !window.confirm('断开这条连接将中止正在生成的响应，确认断开？'))) return
  busy.value = true
  error.value = ''
  try {
    if (id) await api.disconnectResponse(id)
    snapshot.value = await api.responseConnections()
  } catch (e) { error.value = errorMessage(e) }
  finally { busy.value = false }
}
function toggle(event: Event) {
  if ((event.target as HTMLDetailsElement).open) void refresh()
}
</script>
<template>
  <details class="panel ws-panel" @toggle="toggle">
    <summary>Responses WebSocket 连接</summary>
    <div class="ws-row">
      <span v-if="snapshot">已用 {{ snapshot.sessions.length }} / {{ snapshot.limit }} · 生成中 {{ snapshot.sessions.filter(s => s.active).length }} · 每密钥上限 {{ snapshot.perKeyLimit }}</span>
      <button type="button" class="button" :disabled="busy" @click="refresh()">刷新</button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <div v-for="row in snapshot?.sessions" :key="row.id" class="ws-row">
      <span>{{ keyName(row.clientKeyId) }} · {{ row.channel || '未绑定渠道' }}</span>
      <span class="muted">{{ row.active ? '生成中' : '空闲' }} · {{ row.turns }} 轮 · {{ formatDuration(row.ageMs) }}</span>
      <button type="button" class="button" :disabled="busy" @click="refresh(row.id)">断开</button>
    </div>
  </details>
</template>
<style scoped>
.ws-panel { padding: 14px 18px; margin-bottom: 16px; }
summary { cursor: pointer; font-weight: 600; }
.ws-row { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; padding: 10px 0; overflow-wrap: anywhere; }
.ws-row + .ws-row { border-top: 1px solid var(--glass-line); }
</style>
