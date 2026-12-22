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
const beforePane = ref<HTMLElement | null>(null)
const afterPane = ref<HTMLElement | null>(null)
let syncLock: 'before' | 'after' | null = null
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
const visibleBefore = computed(() => visibleRows.value.map((row) => row.before))
const visibleAfter = computed(() => visibleRows.value.map((row) => row.after))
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

function syncScroll(source: 'before' | 'after') {
  if (syncLock && syncLock !== source) return
  const from = source === 'before' ? beforePane.value : afterPane.value
  const to = source === 'before' ? afterPane.value : beforePane.value
  if (!from || !to) return
  syncLock = source
  to.scrollTop = from.scrollTop
  to.scrollLeft = from.scrollLeft
  requestAnimationFrame(() => {
    if (syncLock === source) syncLock = null
  })
}

function jumpToDiff(delta: number) {
  const indices = changedRowIndices.value
  if (!indices.length) return
  const next = (activeDiffIndex.value + delta + indices.length) % indices.length
  activeDiffIndex.value = next
  const rowIndex = indices[next]
  const rowEl = beforePane.value?.querySelector(`[data-row-index="${rowIndex}"]`)
  const afterRowEl = afterPane.value?.querySelector(`[data-row-index="${rowIndex}"]`)
  if (rowEl instanceof HTMLElement && beforePane.value) {
    beforePane.value.scrollTop = Math.max(0, rowEl.offsetTop - beforePane.value.clientHeight / 3)
  }
  if (afterRowEl instanceof HTMLElement && afterPane.value) {
    afterPane.value.scrollTop = Math.max(0, afterRowEl.offsetTop - afterPane.value.clientHeight / 3)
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
      <section class="redaction-diff-column" aria-label="脱敏前内容">
        <h3>脱敏前 · Prism 收到</h3>
        <div
          ref="beforePane"
          class="redaction-diff-code is-before"
          role="region"
          tabindex="0"
          aria-label="脱敏前请求正文"
          @keydown="keepArrowKeysInDiff"
          @scroll="syncScroll('before')"
        >
          <template v-for="(line, rowIndex) in visibleBefore" :key="`b-${rowIndex}`">
            <div
              v-if="line"
              :data-row-index="rowIndex"
              class="redaction-diff-line"
              :class="{ 'is-changed': line.changed, 'is-active-diff': isActiveRow(rowIndex) }"
            >
              <span class="redaction-diff-line-number" aria-hidden="true">{{ line.number }}</span>
              <span class="redaction-diff-line-content">
                <template v-for="(segment, index) in line.segments" :key="index">
                  <mark v-if="segment.changed" class="redaction-diff-mark">{{ segment.text || ' ' }}</mark>
                  <span v-else>{{ segment.text }}</span>
                </template>
              </span>
            </div>
            <div v-else :data-row-index="rowIndex" class="redaction-diff-spacer" aria-hidden="true"></div>
          </template>
        </div>
      </section>
      <section class="redaction-diff-column" aria-label="脱敏后内容">
        <h3>脱敏后 · 协议转换前</h3>
        <div
          ref="afterPane"
          class="redaction-diff-code is-after"
          role="region"
          tabindex="0"
          aria-label="脱敏后请求正文"
          @keydown="keepArrowKeysInDiff"
          @scroll="syncScroll('after')"
        >
          <template v-for="(line, rowIndex) in visibleAfter" :key="`a-${rowIndex}`">
            <div
              v-if="line"
              :data-row-index="rowIndex"
              class="redaction-diff-line"
              :class="{ 'is-changed': line.changed, 'is-active-diff': isActiveRow(rowIndex) }"
            >
              <span class="redaction-diff-line-number" aria-hidden="true">{{ line.number }}</span>
              <span class="redaction-diff-line-content">
                <template v-for="(segment, index) in line.segments" :key="index">
                  <mark v-if="segment.changed" class="redaction-diff-mark">{{ segment.text || ' ' }}</mark>
                  <span v-else>{{ segment.text }}</span>
                </template>
              </span>
            </div>
            <div v-else :data-row-index="rowIndex" class="redaction-diff-spacer" aria-hidden="true"></div>
          </template>
        </div>
      </section>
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
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.redaction-diff-column {
  min-width: 0;
}

.redaction-diff-column h3 {
  margin: 0 0 6px;
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
}

.redaction-diff-code {
  max-height: 420px;
  overflow: auto;
  padding: 8px 0;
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

.redaction-diff-line,
.redaction-diff-spacer {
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

.redaction-diff-line.is-active-diff {
  box-shadow: inset 2px 0 0 var(--brand);
  background: color-mix(in srgb, var(--brand) 13%, transparent);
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
  .redaction-diff-columns {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
