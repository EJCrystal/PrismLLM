<script setup lang="ts">
import { computed, ref } from 'vue'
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
const retentionDays = ref(props.policy.retentionDays)
const daysChanged = computed(() => retentionDays.value !== props.policy.retentionDays)
const cleanupMode = ref(props.policy.dailyCleanupTime ? 'daily' : 'interval')
const dailyTime = ref(props.policy.dailyCleanupTime || '03:00')
const timezone = ref(props.policy.dailyCleanupTimezone || Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC')
const timezoneOptions = computed(() => {
  const supported = (Intl as { supportedValuesOf?: (key: string) => string[] }).supportedValuesOf?.('timeZone') ?? []
  return [...new Set(['UTC', ...supported, ...(props.policy.dailyCleanupTimezone ? [props.policy.dailyCleanupTimezone] : [])])]
})
const intervalLabel = computed(() => {
  const ms = props.policy.cleanupIntervalMs
  if (ms % 3_600_000 === 0) return `${ms / 3_600_000} 小时`
  if (ms % 60_000 === 0) return `${ms / 60_000} 分钟`
  return `${ms / 1000} 秒`
})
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
  if (saving.value || cleaning.value) return
  saving.value = true
  try {
    await api.updateRetentionPolicy({
      cleanupEnabled: enabled.value,
      requestBodyLoggingEnabled: bodyLoggingEnabled.value,
      requestBodyLogLimitKiB: bodyLogLimitKiB.value,
      retentionDays: daysChanged.value ? retentionDays.value : undefined,
      dailyCleanupTime: cleanupMode.value === 'daily' ? dailyTime.value : props.policy.dailyCleanupTime ? '' : undefined,
      dailyCleanupTimezone: cleanupMode.value === 'daily' ? timezone.value.trim() : undefined,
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
  if (cleaning.value || saving.value || daysChanged.value) return
  if (!window.confirm(`确定删除超过 ${props.policy.retentionDays} 天的请求日志及正文吗？此操作无法撤销，每日额度账本不受影响。`)) return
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
        <small>仅影响新请求；上限越高，可能占用越多数据库空间。</small>
      </label>

      <div class="callout warning">
        正文可能包含提示词、个人信息和业务秘密，数据库中以 gzip 压缩后的二进制保存（不是加密，旧记录仍兼容读取）。此开关不采集 Authorization、Cookie 等请求头或成功响应正文。
        关闭后仅停止新记录，不补录历史；已保存正文随请求日志一起清理。
      </div>

      <label class="switch-row">
        <input v-model="enabled" type="checkbox" :disabled="saving" />
        <span class="switch"></span>
        <span>
          <strong>自动清理过期请求日志</strong>
          <small>清理时一并删除过期日志及请求正文，每日额度账本不受影响。</small>
        </span>
      </label>

      <div class="form-grid-two">
        <label class="field">
          <span>日志保留天数</span>
          <input v-model.number="retentionDays" type="number" min="1" max="3650" step="1" required :disabled="saving || cleaning" />
          <small>可填 1 到 3650 天，手动清理也按此期限执行。</small>
        </label>
        <label class="field">
          <span>自动清理方式</span>
          <select v-model="cleanupMode" :disabled="saving">
            <option value="interval">按间隔（每 {{ intervalLabel }}）</option>
            <option value="daily">每天定时</option>
          </select>
          <small v-if="!enabled">自动清理已关闭，开启后才会执行。</small>
          <small v-else-if="cleanupMode === 'daily'">从下一个指定时刻开始执行。</small>
          <small v-else>启用时先执行一次，之后按部署间隔清理。</small>
        </label>
        <template v-if="cleanupMode === 'daily'">
          <label class="field">
            <span>每日清理时间</span>
            <input v-model="dailyTime" type="time" required :disabled="saving" />
          </label>
          <label class="field">
            <span>清理时区</span>
            <input v-model="timezone" list="retention-timezones" maxlength="64" required pattern=".*\S.*" :disabled="saving" />
            <datalist id="retention-timezones">
              <option v-for="zone in timezoneOptions" :key="zone" :value="zone" />
            </datalist>
          </label>
        </template>
      </div>

      <div v-if="retentionDays >= 1 && retentionDays < policy.retentionDays" class="callout warning">
        保留期将从 {{ policy.retentionDays }} 天缩短至 {{ retentionDays }} 天。下次清理会永久删除超过 {{ retentionDays }} 天的日志及正文。
      </div>

      <div class="retention-manual">
        <div>
          <strong>立即清理</strong>
          <small v-if="daysChanged">请先保存新的保留天数，再执行清理。</small>
          <small v-else>删除超过 {{ policy.retentionDays }} 天的日志及正文，无法撤销。</small>
        </div>
        <button type="button" class="button subtle" :disabled="cleaning || saving || daysChanged" @click="cleanup">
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
