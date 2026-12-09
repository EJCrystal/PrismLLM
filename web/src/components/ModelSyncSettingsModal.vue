<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import Modal from './Modal.vue'

const emit = defineEmits<{
  (event: 'close'): void
  (event: 'saved'): void
}>()

const form = reactive({ cronExpression: '' })
const timeZone = ref('')
const loading = ref(true)
const saving = ref(false)
const error = ref('')

onMounted(async () => {
  try {
    const settings = await api.getUpstreamModelSyncSettings()
    form.cronExpression = settings.cronExpression
    timeZone.value = settings.timeZone
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : String(cause)
    notify(error.value, 'error')
  } finally {
    loading.value = false
  }
})

function validate(expression: string): string {
  if (!expression) return 'cron 表达式不能为空'
  if (expression.split(/\s+/).length !== 5) {
    return 'cron 表达式必须包含 5 个字段（分 时 日 月 周）'
  }
  return ''
}

function requestClose(): void {
  if (saving.value) return
  emit('close')
}

async function save(): Promise<void> {
  if (saving.value) return
  const expression = form.cronExpression.trim()
  const problem = validate(expression)
  if (problem) {
    error.value = problem
    return
  }
  saving.value = true
  error.value = ''
  try {
    const saved = await api.updateUpstreamModelSyncSettings({ cronExpression: expression })
    form.cronExpression = saved.cronExpression
    timeZone.value = saved.timeZone
    notify('模型目录同步计划已保存')
    emit('saved')
    emit('close')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : String(cause)
    notify(error.value, 'error')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal title="模型目录同步" eyebrow="全局业务设置" @close="requestClose">
    <form id="model-sync-settings-form" class="form-grid" @submit.prevent="save">
      <label class="field">
        <span>cron 表达式</span>
        <input
          v-model="form.cronExpression"
          type="text"
          maxlength="100"
          placeholder="*/5 * * * *"
          autocomplete="off"
          spellcheck="false"
          :disabled="loading || saving"
        />
        <small>
          五段式：分 时 日 月 周。默认 <code>*/5 * * * *</code>（每 5 分钟），按网关服务器时区<template v-if="timeZone">（{{ timeZone }}）</template>解释。
        </small>
        <small>
          示例：<code>0 3 * * *</code> 每天 03:00，<code>0 9 * * 1-5</code> 工作日 09:00。
        </small>
      </label>

      <div class="callout info">
        支持 <code>*</code>、数字、列表、范围和步长；不接受英文缩写或秒字段。保存时校验语法及未来 8 年内是否至少有一次执行机会；保存后按新计划重新排期，不会立即触发同步。
      </div>

      <p v-if="error" class="text-danger small" role="alert">{{ error }}</p>
    </form>

    <template #footer>
      <button type="button" class="button ghost" :disabled="saving" @click="requestClose">取消</button>
      <button type="submit" form="model-sync-settings-form" class="button primary" :disabled="loading || saving">
        {{ saving ? '保存中…' : '保存设置' }}
      </button>
    </template>
  </Modal>
</template>
