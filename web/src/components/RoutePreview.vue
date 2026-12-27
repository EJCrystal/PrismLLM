<script setup lang="ts">
import { ref, watch } from 'vue'
import { api } from '../api'
import { errorMessage } from '../utils/errorMessage'
const props = defineProps<{ clientId: string }>()
const model = ref('')
const protocol = ref('responses')
const results = ref<string[]>([])
const loading = ref(false)
watch([model, protocol], () => { results.value = [] })
async function preview() {
  loading.value = true
  try {
    const data = await api.routePreview(props.clientId, model.value.trim(), protocol.value)
    results.value = data.reason ? [data.reason] : data.candidates
  } catch (cause) { results.value = [errorMessage(cause)] }
  finally { loading.value = false }
}
</script>
<template>
  <details class="field">
    <summary>预览已保存的路由</summary>
    <small>只检查已保存的模型、协议与授权，不调用上游。候选未按实时负载排序，不含 IP、冷却与额度检查。</small>
    <input v-model="model" placeholder="对外模型 ID" aria-label="预览模型" :disabled="loading" @keydown.enter.prevent="preview" />
    <select v-model="protocol" aria-label="预览协议" :disabled="loading">
      <option value="responses">Responses</option><option value="chat_completions">Chat</option>
      <option value="messages">Messages</option><option value="gemini">Gemini</option>
    </select>
    <button type="button" class="button" :disabled="loading || !model.trim()" @click="preview">查看候选</button>
    <ul><li v-for="(entry, i) in results" :key="i">{{ entry }}</li></ul>
  </details>
</template>
