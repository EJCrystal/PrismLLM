<script setup lang="ts">
import { reactive, ref } from 'vue'
import { notify } from '../toast'
import Modal from './Modal.vue'
import SystemPromptSettingsPanel from './SystemPromptSettingsPanel.vue'

interface SystemPromptPanelExpose {
  save: () => Promise<boolean>
}

const emit = defineEmits<{ (event: 'close'): void; (event: 'saved'): void }>()
const panel = ref<SystemPromptPanelExpose | null>(null)
const saving = ref(false)
const panelState = reactive({
  loading: true,
  hasError: false,
})

function close() {
  if (!saving.value) emit('close')
}

async function save() {
  if (saving.value || !panel.value) return
  saving.value = true
  try {
    const saved = await panel.value.save()
    if (!saved) return
    notify('系统提示词配置已保存')
    emit('saved')
    emit('close')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal title="系统提示词" eyebrow="全局业务设置" wide mobile-fullscreen @close="close">
    <SystemPromptSettingsPanel
      ref="panel"
      :disabled="saving"
      @submit="save"
      @state-change="panelState.loading = $event.loading; panelState.hasError = $event.hasError"
    />
    <template #footer>
      <button type="button" class="button ghost" :disabled="saving" @click="close">取消</button>
      <button
        type="submit"
        form="system-prompt-settings-form"
        class="button primary"
        :disabled="panelState.loading || saving || panelState.hasError"
      >
        {{ saving ? '保存中…' : '保存配置' }}
      </button>
    </template>
  </Modal>
</template>
