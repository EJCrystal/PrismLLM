<script setup lang="ts">
import { Popover, PopoverButton, PopoverPanel } from '@headlessui/vue'
import { useAnchoredPanel } from '../composables/useAnchoredPanel'
import type { TableColumn, useTableColumns } from '../composables/useTableColumns'
import Icon from './Icon.vue'

const props = defineProps<{ settings: ReturnType<typeof useTableColumns>; compact?: boolean }>()
const { anchor, panel, panelStyle, place } = useAnchoredPanel(270, 410)

function resize(column: TableColumn, event: Event) {
  const input = event.target as HTMLInputElement
  props.settings.resize(column, input.valueAsNumber)
  input.value = String(props.settings.sizes[column.id])
}
</script>

<template>
  <Popover class="table-view-menu">
    <PopoverButton as="template">
      <button type="button" ref="anchor" :class="compact ? 'icon-button' : 'button ghost'" aria-label="表格视图" title="表格视图"
        @click="place" @keydown.enter="place" @keydown.space="place">
        <Icon name="sliders" :size="16" /><span v-if="!compact">表格视图</span>
      </button>
    </PopoverButton>
    <Teleport to="body">
      <PopoverPanel as="div" focus>
        <div ref="panel" class="table-view-popover column-options" :style="panelStyle">
          <div class="column-row"><strong>显示列</strong><strong>最小宽度 (px)</strong></div>
          <div v-for="column in settings.columns" :key="column.id" class="column-row">
            <label>
              <input type="checkbox" :checked="settings.visibility[column.id]"
                :disabled="column.required || (settings.visibility[column.id] && settings.visibleColumns.length === 1)"
                @change="settings.toggle(column)" />
              {{ column.label }}
            </label>
            <input type="number" :aria-label="column.label + '最小列宽（像素）'" :disabled="!settings.visibility[column.id]"
              :min="column.min ?? column.width" :max="column.max ?? 600" :value="settings.sizes[column.id]"
              @change="resize(column, $event)" @keydown.enter.prevent="resize(column, $event)" />
          </div>
          <button type="button" class="button subtle mini" @click="settings.reset">恢复默认列</button>
          <slot />
        </div>
      </PopoverPanel>
    </Teleport>
  </Popover>
</template>

<style scoped>
.column-options { z-index: 80; gap: 6px; overflow: auto; overscroll-behavior: contain; }
.column-row { display: grid; grid-template-columns: minmax(0, 1fr) 80px; gap: 8px; align-items: center; }
.column-row input[type="number"] {
  width: 100%;
  min-height: 30px;
  padding: 4px 6px;
  border: 1px solid var(--line-strong);
  border-radius: 6px;
  background: var(--glass-field);
  color: var(--ink);
  font: inherit;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
.column-row input:disabled { opacity: .55; }
.table-view-menu .icon-button { height: 36px; width: 36px; border: 1px solid var(--glass-line); background: var(--glass-field); }
</style>
