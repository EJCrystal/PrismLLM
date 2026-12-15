<script setup lang="ts">
import { ref } from 'vue'
import { notify } from '../toast'
import Icon from './Icon.vue'
import Modal from './Modal.vue'
import ModelRouteRulesPanel from './ModelRouteRulesPanel.vue'
import type { RulesPanelTab } from './ModelRouteRulesPanel.vue'

withDefaults(defineProps<{
  modelId?: string
  modelIds?: string[]
  readOnly?: boolean
  initialTab?: RulesPanelTab
  focusRuleId?: string
}>(), {
  modelId: '',
  modelIds: () => [],
  readOnly: false,
  initialTab: 'rules',
  focusRuleId: '',
})

const emit = defineEmits<{
  (event: 'close'): void
  (event: 'changed'): void
  (event: 'counts', payload: { profiles: number; rules: number }): void
}>()

const panel = ref<InstanceType<typeof ModelRouteRulesPanel> | null>(null)

function isBusy() {
  return panel.value?.isBusy() ?? false
}

defineExpose({ isBusy })

function requestClose() {
  // 写操作完成前卸载面板会丢失 changed/counts 通知，父页将保留过期状态。
  if (isBusy()) {
    notify('规则或模板正在保存，请等待完成后再关闭', 'warning')
    return
  }
  emit('close')
}
</script>

<template>
  <Modal title="路由模板与规则" eyebrow="全局路由配置" roomy mobile-fullscreen @close="requestClose">
    <template #subhead>
      <p class="route-rules-modal-scope muted small">
        全局生效：模板与规则作用于所有匹配的对外模型（规则 / 规则+手动 / 未手动配置时），不会覆盖已显式保存为「手动顺序」的模型。
      </p>
    </template>

    <ModelRouteRulesPanel
      ref="panel"
      :model-id="modelId"
      :model-ids="modelIds"
      :read-only="readOnly"
      :initial-tab="initialTab"
      :focus-rule-id="focusRuleId"
      @changed="$emit('changed')"
      @counts="$emit('counts', $event)"
    />

    <template #footer>
      <div class="route-rules-modal-footer">
        <button type="button" class="button ghost mini" :disabled="!panel?.canReload" @click="panel?.reload()">
          <Icon name="refresh" :size="14" />刷新
        </button>
        <button type="button" class="button ghost" @click="requestClose">关闭</button>
      </div>
    </template>
  </Modal>
</template>

<style scoped>
.route-rules-modal-scope {
  margin: 0;
  padding: 6px 0 10px;
  line-height: 1.55;
}

.route-rules-modal-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
}
</style>
