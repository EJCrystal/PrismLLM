<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import type { UpstreamRequestOverrides, UpstreamRequestSettings } from '../types/api'
import { errorMessage } from '../utils/errorMessage'
import Modal from './Modal.vue'
import RequestOverridesEditor from './RequestOverridesEditor.vue'
import HeaderProfileCatalog from './HeaderProfileCatalog.vue'
import SystemPromptSettingsPanel from './SystemPromptSettingsPanel.vue'

interface RequestOverridesEditorExpose {
  getValue: () => UpstreamRequestOverrides
}

interface SystemPromptPanelExpose {
  validate: () => boolean
  save: () => Promise<boolean>
  isDirty: () => boolean
  canSubmit: () => boolean
}

type UpstreamModalTab = 'overrides' | 'prompts'

const props = withDefaults(defineProps<{
  initialTab?: UpstreamModalTab
}>(), {
  initialTab: 'overrides',
})

const emit = defineEmits<{
  (event: 'close'): void
  (event: 'saved'): void
}>()

const activeTab = ref<UpstreamModalTab>(props.initialTab)
const promptsVisited = ref(props.initialTab === 'prompts')
const settings = ref<UpstreamRequestSettings | null>(null)
const editor = ref<RequestOverridesEditorExpose | null>(null)
const promptPanel = ref<SystemPromptPanelExpose | null>(null)
const initialOverridesSnapshot = ref('')
const loading = ref(true)
const saving = ref(false)
const error = ref('')
const promptState = reactive({
  loading: false,
  hasError: false,
  dirty: false,
  ruleCount: 0,
})

const saveDisabled = computed(() => {
  if (saving.value) return true
  if (activeTab.value === 'prompts') {
    return promptState.loading || promptState.hasError
  }
  return loading.value || !!error.value
})

function switchTab(tab: UpstreamModalTab) {
  activeTab.value = tab
  if (tab === 'prompts') promptsVisited.value = true
}

function close() {
  if (!saving.value) emit('close')
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    settings.value = await api.getUpstreamRequestSettings()
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
  await nextTick()
  if (editor.value) {
    initialOverridesSnapshot.value = JSON.stringify(editor.value.getValue())
  }
}

async function save() {
  if (saving.value) return
  const promptsOpen = promptsVisited.value && promptPanel.value?.canSubmit()
  const promptsDirty = Boolean(promptsOpen && promptPanel.value?.isDirty())

  let overrides: UpstreamRequestOverrides | null = null
  let overridesDirty = false
  if (!loading.value && !error.value && editor.value) {
    try {
      overrides = editor.value.getValue()
      overridesDirty = initialOverridesSnapshot.value !== ''
        ? JSON.stringify(overrides) !== initialOverridesSnapshot.value
        : true
    } catch (cause) {
      activeTab.value = 'overrides'
      notify(errorMessage(cause), 'error')
      return
    }
  }

  const shouldSavePrompts = promptsOpen && (promptsDirty || (activeTab.value === 'prompts' && !overridesDirty))
  const shouldSaveOverrides = overrides !== null && (overridesDirty || !shouldSavePrompts)

  if (shouldSavePrompts && !promptPanel.value?.validate()) {
    activeTab.value = 'prompts'
    return
  }

  saving.value = true
  try {
    let savedAny = false
    if (shouldSaveOverrides && overrides !== null) {
      await api.updateUpstreamRequestSettings({ overrides })
      initialOverridesSnapshot.value = JSON.stringify(overrides)
      savedAny = true
    }
    if (shouldSavePrompts) {
      const ok = await promptPanel.value!.save()
      if (!ok) {
        activeTab.value = 'prompts'
        if (savedAny) emit('saved')
        return
      }
      savedAny = true
    }
    if (!savedAny) return
    if (shouldSaveOverrides && shouldSavePrompts) {
      notify('上游请求与系统提示词配置已保存')
    } else if (shouldSavePrompts) {
      notify('系统提示词配置已保存')
    } else {
      notify('全局上游请求配置已保存')
    }
    emit('saved')
    emit('close')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    saving.value = false
  }
}

function applyCatalog(response: UpstreamRequestSettings) {
  if (!settings.value) return
  settings.value = {
    ...settings.value,
    profiles: response.profiles,
    headerCatalog: response.headerCatalog,
  }
}

onMounted(load)
</script>

<template>
  <Modal title="上游请求与系统提示词" eyebrow="全局业务设置" wide mobile-fullscreen @close="close">
    <template #subhead>
      <nav class="upstream-modal-tabs" role="tablist" aria-label="上游请求配置分区">
        <button
          type="button"
          role="tab"
          class="upstream-modal-tab"
          :class="{ 'is-active': activeTab === 'overrides' }"
          :aria-selected="activeTab === 'overrides'"
          @click="switchTab('overrides')"
        >
          请求头与请求体覆盖
        </button>
        <button
          type="button"
          role="tab"
          class="upstream-modal-tab"
          :class="{ 'is-active': activeTab === 'prompts' }"
          :aria-selected="activeTab === 'prompts'"
          @click="switchTab('prompts')"
        >
          <span>系统提示词规则</span>
          <span v-if="promptsVisited" class="upstream-modal-tab-count">{{ promptState.ruleCount }}</span>
        </button>
      </nav>
    </template>

    <div v-show="activeTab === 'overrides'">
      <p class="muted small">应用于上游请求、模型列表、连通性测试和协议探测，保存后立即生效。渠道可单独覆盖。</p>
      <p v-if="loading" class="muted">加载中…</p>
      <div v-else-if="error" role="alert">
        <p class="text-danger">加载失败：{{ error }}</p>
        <button type="button" class="button subtle" @click="load">重新加载</button>
      </div>
      <template v-else-if="settings">
        <HeaderProfileCatalog
          v-if="settings.headerCatalog"
          :catalog="settings.headerCatalog"
          :disabled="saving"
          @updated="applyCatalog"
        />
        <RequestOverridesEditor ref="editor" :value="settings.overrides" :profiles="settings.profiles" global :disabled="saving" />
      </template>
    </div>

    <div v-if="promptsVisited" v-show="activeTab === 'prompts'">
      <SystemPromptSettingsPanel
        ref="promptPanel"
        :disabled="saving"
        @submit="save"
        @state-change="Object.assign(promptState, $event)"
      />
    </div>

    <template #footer>
      <button type="button" class="button ghost" :disabled="saving" @click="close">取消</button>
      <button type="button" class="button primary" :disabled="saveDisabled" @click="save">
        {{ saving ? '保存中…' : '保存设置' }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.upstream-modal-tabs {
  display: flex;
  align-items: stretch;
  gap: 2px;
}

.upstream-modal-tab {
  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 44px;
  padding: 0 14px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: color-mix(in srgb, var(--muted) 80%, var(--ink));
  font: inherit;
  font-size: 13px;
  font-weight: 650;
  white-space: nowrap;
  cursor: pointer;
  transition: color 0.14s ease, border-color 0.14s ease;
}

.upstream-modal-tab:hover {
  color: var(--ink);
}

.upstream-modal-tab.is-active {
  color: var(--brand-deep);
  border-bottom-color: var(--brand);
}

.upstream-modal-tab:focus-visible {
  outline: 2px solid var(--brand);
  outline-offset: -3px;
  border-radius: 8px 8px 0 0;
}

.upstream-modal-tab-count {
  min-width: 18px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--glass-field);
  color: color-mix(in srgb, var(--muted) 80%, var(--ink));
  font-size: 10px;
  font-variant-numeric: tabular-nums;
  line-height: 18px;
  text-align: center;
}

.upstream-modal-tab.is-active .upstream-modal-tab-count {
  background: var(--info-soft);
  color: var(--brand-deep);
}
</style>
