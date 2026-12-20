<script setup lang="ts">
import { ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import { formatNumber } from '../utils/format'
import type { RetentionPolicy } from '../types/api'
import Icon from './Icon.vue'
import Modal from './Modal.vue'

const props = defineProps<{ policy: RetentionPolicy }>()
const emit = defineEmits<{
  (event: 'close'): void
  (event: 'saved'): void
}>()

const enabled = ref(props.policy.cleanupEnabled)
const bodyLoggingEnabled = ref(props.policy.requestBodyLoggingEnabled ?? false)
const bodyLogLimitKiB = ref(props.policy.requestBodyLogLimitKiB ?? 64)
const bodyLogLimitOptions = [
  { label: '64 KiB', value: 64 },
  { label: '128 KiB', value: 128 },
  { label: '256 KiB', value: 256 },
  { label: '512 KiB', value: 512 },
  { label: '1 MiB', value: 1024 },
  { label: '2 MiB', value: 2048 },
]
const saving = ref(false)
const cleaning = ref(false)
const lastCleanup = ref<number | null>(null)

async function save(): Promise<void> {
  if (saving.value) return
  saving.value = true
  try {
    await api.updateRetentionPolicy({
      cleanupEnabled: enabled.value,
      requestBodyLoggingEnabled: bodyLoggingEnabled.value,
      requestBodyLogLimitKiB: bodyLogLimitKiB.value,
    })
    notify('请求日志设置已保存')
    emit('saved')
    emit('close')
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    saving.value = false
  }
}

async function cleanup(): Promise<void> {
  if (cleaning.value) return
  if (!window.confirm('清理超过保留期的请求日志？当天的额度账本不会删除。')) return
  cleaning.value = true
  try {
    const result = await api.cleanupRequestLogs()
    lastCleanup.value = result.deleted
    notify(`已清理 ${formatNumber(result.deleted)} 条请求日志`)
    emit('saved')
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    cleaning.value = false
  }
}
</script>

<template>
  <Modal title="请求日志" eyebrow="全局业务设置" @close="$emit('close')">
    <form id="retention-settings-form" class="form-grid" @submit.prevent="save">
      <label class="switch-row">
        <input v-model="bodyLoggingEnabled" type="checkbox" :disabled="saving" />
        <span class="switch"></span>
        <span>
          <strong>记录请求正文</strong>
          <small>默认关闭。开启后，普通模型代理已鉴权并读取到的正文（包括解析失败的内容）会保存到日志详情，最多保留前 {{ bodyLogLimitKiB }} KiB。</small>
        </span>
      </label>

      <label class="field">
        <span>请求正文保存上限</span>
        <select v-model.number="bodyLogLimitKiB" :disabled="saving">
          <option v-for="option in bodyLogLimitOptions" :key="option.value" :value="option.value">
            {{ option.label }}
          </option>
        </select>
        <small>仅影响新请求；上限越高，可能占用越多数据库空间。开启脱敏后，保存的是替换占位符后的正文。</small>
      </label>

      <div class="callout warning">
        正文可能包含提示词、个人信息和业务秘密，数据库中以 gzip 压缩后的二进制保存（不是加密，旧记录仍兼容读取）。开启脱敏后，请求正文日志会保存替换后的版本；关闭脱敏时仍保存原始正文。此开关不采集 Authorization、Cookie 等请求头或成功响应正文。
        开启正文记录且请求实际发生脱敏替换时，脱敏前后正文可在日志详情中比对；脱敏前原文仅在 Prism 进程内存中暂存，最长 30 分钟，容量限制或服务重启可能使其提前失效，不会写入数据库。脱敏后的正文仍按上方设置保存。
        关闭后仅停止新记录，不补录历史；已保存正文随请求日志一起清理。
      </div>

      <label class="switch-row">
        <input v-model="enabled" type="checkbox" :disabled="saving" />
        <span class="switch"></span>
        <span>
          <strong>自动清理过期请求日志</strong>
          <small>开启后网关会定期删除超过保留期限的请求日志明细，每日额度账本不受影响。</small>
        </span>
      </label>

      <div class="callout info">
        保留期限与清理批次由部署配置决定，保存后立即生效。关闭自动清理不会删除已有日志。
      </div>

      <div class="retention-manual">
        <div>
          <strong>立即清理</strong>
          <small>手动执行一次过期日志清理，可用于释放存储空间。</small>
        </div>
        <button type="button" class="button subtle" :disabled="cleaning || saving" @click="cleanup">
          <Icon name="trash" :size="14" />
          {{ cleaning ? '清理中…' : '立即清理' }}
        </button>
      </div>

      <p v-if="lastCleanup !== null" class="muted small">
        最近一次清理删除了 {{ formatNumber(lastCleanup) }} 条请求日志。
      </p>
    </form>

    <template #footer>
      <button type="button" class="button ghost" :disabled="saving" @click="$emit('close')">取消</button>
      <button type="submit" form="retention-settings-form" class="button primary" :disabled="saving || cleaning">
        {{ saving ? '保存中…' : '保存设置' }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.retention-manual {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
}

.retention-manual div {
  display: grid;
  gap: 3px;
  min-width: 0;
}

.retention-manual strong {
  font-size: 13px;
  font-weight: 650;
}

.retention-manual small {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
}

.retention-manual .button {
  flex: 0 0 auto;
}

@media (max-width: 520px) {
  .retention-manual {
    align-items: stretch;
    flex-direction: column;
  }
}
</style>
