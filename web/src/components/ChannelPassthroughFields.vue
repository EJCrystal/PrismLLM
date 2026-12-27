<script setup lang="ts">
defineProps<{ saving: boolean; hasResponses: boolean }>()
const enabled = defineModel<boolean>('enabled', { required: true })
const socket = defineModel<boolean>('socket', { required: true })
const headers = defineModel<string>('headers', { required: true })
</script>
<template>
  <div class="channel-passthrough">
    <div>
      <strong>请求透传</strong>
      <p id="request-passthrough-hint" class="channel-form-note">
        同协议、同名模型下保留请求体、JSON 类型及普通查询参数。仅转发白名单内的业务请求头，使用渠道密钥鉴权。
      </p>
    </div>
    <button
      type="button"
      class="channel-status-toggle"
      role="switch"
      aria-label="请求透传"
      aria-describedby="request-passthrough-hint"
      :aria-checked="enabled"
      :class="enabled ? 'is-enabled' : 'is-disabled'"
      :disabled="saving"
      @click="enabled = !enabled"
    >
      <span class="channel-status-track" aria-hidden="true"><span></span></span>
      <span class="channel-status-label">{{ enabled ? '开启' : '关闭' }}</span>
    </button>
  </div>

  <div v-if="enabled && hasResponses" class="channel-passthrough">
    <div>
      <strong>原生 Responses WebSocket</strong>
      <p id="responses-ws-hint" class="channel-form-note">
        仅在上游支持 WebSocket 时开启。每条连接固定模型和渠道凭据，逐轮限流与计费。HTTP 请求仍走原通道。
      </p>
    </div>
    <button
      type="button" class="channel-status-toggle" role="switch"
      aria-label="原生 Responses WebSocket" aria-describedby="responses-ws-hint"
      :aria-checked="socket"
      :class="socket ? 'is-enabled' : 'is-disabled'"
      :disabled="saving"
      @click="socket = !socket"
    >
      <span class="channel-status-track" aria-hidden="true"><span></span></span>
      <span class="channel-status-label">{{ socket ? '开启' : '关闭' }}</span>
    </button>
  </div>

  <label v-if="enabled || headers" class="field">
    <span>额外请求头白名单（可选）</span>
    <textarea
      v-model="headers"
      rows="2"
      placeholder="X-Agent-Feature, X-App-Version"
      spellcheck="false"
      :disabled="saving"
    />
    <small>仅在开启透传时生效。仅填本渠道需要的业务头名称，用逗号或换行分隔，最多 64 个。留空仅使用内置白名单。禁止通配符、凭据、Cookie、代理来源及追踪头。</small>
  </label>
</template>
<style scoped>
.channel-passthrough { display: flex; align-items: center; justify-content: space-between; gap: 12px; font-size: 13px; }
.channel-passthrough .channel-status-toggle { flex-shrink: 0; }
.channel-passthrough .channel-form-note { margin-top: 4px; }
.channel-form-note { margin: 0; color: var(--form-muted); font-size: 11px; line-height: 1.6; }
</style>
