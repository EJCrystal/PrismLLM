<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { RedactionBodyComparison } from '../types/api'
import { formatTime } from '../utils/format'
import { buildRedactionDiff, MAX_DIFF_PREVIEW_CHARS, MAX_DIFF_PREVIEW_LINES } from '../utils/redactionDiff'
import type { RedactionDiffAlignedRow } from '../utils/redactionDiff'
import CopyButton from './CopyButton.vue'
import Icon from './Icon.vue'

const props = defineProps<{ comparison: RedactionBodyComparison }>()
const showFullContext = ref(false)
const activeDiffIndex = ref(0)
const nowTick = ref(Date.now())
const diffPane = ref<HTMLElement | null>(null)
let tickTimer: ReturnType<typeof setInterval> | undefined

const diff = computed(() => buildRedactionDiff(props.comparison.before, props.comparison.after))
const allAlignedRows = computed<RedactionDiffAlignedRow[]>(() => {
  if (diff.value.alignedRows) return diff.value.alignedRows
  const maxLen = Math.max(diff.value.before.length, diff.value.after.length)
  const rows: RedactionDiffAlignedRow[] = []
  for (let i = 0; i < maxLen; i++) {
    const before = diff.value.before[i] ?? null
    const after = diff.value.after[i] ?? null
    rows.push({ before, after, changed: Boolean(before?.changed || after?.changed) })
  }
  return rows
})
const changedRows = computed(() => allAlignedRows.value.filter((row) => row.changed))
const visibleRows = computed(() => (showFullContext.value ? allAlignedRows.value : changedRows.value))
const hasHiddenContext = computed(() => changedRows.value.length < allAlignedRows.value.length)
const changedRowIndices = computed(() => {
  const indices: number[] = []
  visibleRows.value.forEach((row, index) => {
    if (row.changed) indices.push(index)
  })
  return indices
})
const expiresAtLabel = computed(() => formatTime(props.comparison.expiresAt, { style: 'timeOnly' }))
const ttlText = computed(() => {
  const remainingMs = props.comparison.expiresAt - nowTick.value
  if (remainingMs <= 0) return '已过期'
  const totalSeconds = Math.ceil(remainingMs / 1000)
  if (totalSeconds < 60) return `剩余 ${totalSeconds} 秒`
  return `剩余 ${Math.ceil(totalSeconds / 60)} 分钟`
})
const ttlExpiringSoon = computed(() => {
  const remainingMs = props.comparison.expiresAt - nowTick.value
  return remainingMs > 0 && remainingMs <= 3 * 60_000
})

watch(() => props.comparison, () => {
  showFullContext.value = false
  activeDiffIndex.value = 0
  nowTick.value = Date.now()
})

watch(showFullContext, () => {
  activeDiffIndex.value = 0
})

onMounted(() => {
  tickTimer = setInterval(() => {
    nowTick.value = Date.now()
  }, 15_000)
})

onBeforeUnmount(() => {
  if (tickTimer != null) clearInterval(tickTimer)
})

function keepArrowKeysInDiff(event: KeyboardEvent) {
  if (event.key === 'ArrowUp' || event.key === 'ArrowDown') event.stopPropagation()
}

function jumpToDiff(delta: number) {
  const indices = changedRowIndices.value
  const pane = diffPane.value
  if (!indices.length || !pane) return
  const next = (activeDiffIndex.value + delta + indices.length) % indices.length
  activeDiffIndex.value = next
  const rowIndex = indices[next]
  const rowEl = pane.querySelector(`[data-row-index="${rowIndex}"]`)
  if (rowEl instanceof HTMLElement) {
    const relativeTop = rowEl.getBoundingClientRect().top - pane.getBoundingClientRect().top + pane.scrollTop
    pane.scrollTop = Math.max(0, relativeTop - pane.clientHeight / 3)
  }
}

function isActiveRow(rowIndex: number): boolean {
  return changedRowIndices.value.length > 0 && changedRowIndices.value[activeDiffIndex.value] === rowIndex
}
</script>

<template>
  <section class="redaction-diff" aria-label="脱敏前后请求正文比对">
    <div class="redaction-diff-summary muted small">
      <span>{{ diff.truncated ? '差异行（预览）' : '差异行' }}：{{ diff.changedLines }}</span>
      <span :class="{ 'is-expiring': ttlExpiringSoon }">
        过期时间：{{ expiresAtLabel }}（{{ ttlText }}）
      </span>
    </div>
    <p v-if="diff.truncated" class="redaction-diff-truncation muted small" role="status">
      正文较长，仅比较并显示每侧前 {{ MAX_DIFF_PREVIEW_LINES.toLocaleString() }} 行、{{ MAX_DIFF_PREVIEW_CHARS.toLocaleString() }} 个字符内的内容；未显示部分不参与差异高亮。
    </p>
    <div class="redaction-diff-toolbar">
      <div class="redaction-diff-toolbar-left">
        <span class="muted small">{{ showFullContext ? '完整上下文' : '仅显示脱敏差异位置' }}</span>
        <button
          v-if="hasHiddenContext"
          type="button"
          class="button subtle mini"
          :aria-expanded="showFullContext"
          @click="showFullContext = !showFullContext"
        >
          {{ showFullContext ? '收起完整上下文' : '展开完整上下文' }}
        </button>
      </div>
      <div class="redaction-diff-toolbar-right">
        <template v-if="changedRowIndices.length > 1">
          <span class="muted small diff-cursor">{{ activeDiffIndex + 1 }} / {{ changedRowIndices.length }}</span>
          <button type="button" class="button ghost mini" aria-label="上一处差异" @click="jumpToDiff(-1)">
            <Icon name="up" :size="13" />
          </button>
          <button type="button" class="button ghost mini" aria-label="下一处差异" @click="jumpToDiff(1)">
            <Icon name="down" :size="13" />
            下一处
          </button>
        </template>
        <CopyButton
          :text="comparison.after"
          variant="subtle"
          title="复制脱敏后正文"
          success-tip="已复制脱敏后正文"
        />
      </div>
    </div>
    <p v-if="!showFullContext && visibleRows.length === 0" class="muted small" role="status">
      {{ hasHiddenContext ? '当前预览范围内没有发现脱敏差异，可展开完整上下文查看。' : '脱敏前后内容一致。' }}
    </p>
    <div v-if="visibleRows.length" class="redaction-diff-columns">
      <div class="redaction-diff-headers" aria-hidden="true">
        <h3>脱敏前 · Prism 收到</h3>
        <h3>脱敏后 · 协议转换前</h3>
      </div>
      <div
        ref="diffPane"
        class="redaction-diff-code"
        role="region"
        tabindex="0"
        aria-label="脱敏前后请求正文"
        @keydown="keepArrowKeysInDiff"
      >
        <div
          v-for="(row, rowIndex) in visibleRows"
          :key="rowIndex"
          :data-row-index="rowIndex"
          class="redaction-diff-pair"
          :class="{ 'is-active-diff': isActiveRow(rowIndex) }"
        >
          <div class="redaction-diff-cell is-before">
            <div v-if="row.before" class="redaction-diff-line" :class="{ 'is-changed': row.before.changed }">
              <span class="redaction-diff-line-number" aria-hidden="true">{{ row.before.number }}</span>
              <span class="redaction-diff-line-content">
                <template v-for="(segment, index) in row.before.segments" :key="index">
                  <mark v-if="segment.changed" class="redaction-diff-mark">{{ segment.text || ' ' }}</mark>
                  <span v-else>{{ segment.text }}</span>
                </template>
              </span>
            </div>
            <div v-else class="redaction-diff-spacer" aria-hidden="true"></div>
          </div>
          <div class="redaction-diff-cell is-after">
            <div v-if="row.after" class="redaction-diff-line" :class="{ 'is-changed': row.after.changed }">
              <span class="redaction-diff-line-number" aria-hidden="true">{{ row.after.number }}</span>
              <span class="redaction-diff-line-content">
                <template v-for="(segment, index) in row.after.segments" :key="index">
                  <mark v-if="segment.changed" class="redaction-diff-mark">{{ segment.text || ' ' }}</mark>
                  <span v-else>{{ segment.text }}</span>
                </template>
              </span>
            </div>
            <div v-else class="redaction-diff-spacer" aria-hidden="true"></div>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.redaction-diff {
  display: grid;
  gap: 8px;
  margin-top: 12px;
}

.redaction-diff-summary {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 12px;
}

.redaction-diff-summary .is-expiring {
  color: var(--danger);
  font-weight: 600;
}

.redaction-diff-truncation {
  margin: 0;
}

.redaction-diff-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.redaction-diff-toolbar-left,
.redaction-diff-toolbar-right {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.diff-cursor {
  font-variant-numeric: tabular-nums;
}

.redaction-diff-columns {
  display: grid;
  gap: 6px;
  min-width: 0;
}

.redaction-diff-headers {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.redaction-diff-headers h3 {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
}

.redaction-diff-code {
  position: relative;
  max-height: 420px;
  overflow: auto;
  padding: 6px 0;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
  color: var(--ink);
  font-family: "SFMono-Regular", ui-monospace, Menlo, Consolas, monospace;
  font-size: 11px;
  line-height: 1.55;
  tab-size: 2;
}

.redaction-diff-code:focus-visible {
  outline: 2px solid var(--muted);
  outline-offset: 2px;
}

.redaction-diff-pair {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  align-items: stretch;
}

.redaction-diff-pair.is-active-diff {
  box-shadow: inset 2px 0 0 var(--brand);
  background: color-mix(in srgb, var(--brand) 10%, transparent);
}

.redaction-diff-cell {
  display: flex;
  min-width: 0;
}

.redaction-diff-cell.is-after {
  border-left: 1px solid var(--glass-line);
}

.redaction-diff-line,
.redaction-diff-spacer {
  flex: 1 1 auto;
  min-height: 1.55em;
}

.redaction-diff-line {
  display: grid;
  grid-template-columns: 3.5em minmax(0, 1fr);
}

.redaction-diff-spacer {
  background: repeating-linear-gradient(
    -45deg,
    transparent,
    transparent 5px,
    color-mix(in srgb, var(--muted) 8%, transparent) 5px,
    color-mix(in srgb, var(--muted) 8%, transparent) 10px
  );
}

.redaction-diff-line.is-changed {
  background: color-mix(in srgb, var(--brand) 7%, transparent);
}

.redaction-diff-line-number {
  padding-right: 0.75em;
  color: var(--muted);
  opacity: 0.7;
  text-align: right;
  user-select: none;
}

.redaction-diff-line-content {
  min-width: 0;
  padding-right: 8px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.redaction-diff-mark {
  border-radius: 2px;
  color: inherit;
}

.is-before .redaction-diff-mark {
  background: var(--danger-soft);
}

.is-after .redaction-diff-mark {
  background: var(--success-soft);
}

@media (max-width: 760px) {
  .redaction-diff-headers {
    display: none;
  }

  .redaction-diff-pair {
    grid-template-columns: minmax(0, 1fr);
    border-bottom: 1px dashed var(--glass-line);
  }

  .redaction-diff-cell.is-after {
    border-left: 0;
  }
}
</style>
