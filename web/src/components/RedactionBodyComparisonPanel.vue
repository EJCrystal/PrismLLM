<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { RedactionBodyComparison } from '../types/api'
import { buildRedactionDiff, MAX_DIFF_PREVIEW_CHARS, MAX_DIFF_PREVIEW_LINES } from '../utils/redactionDiff'

const props = defineProps<{ comparison: RedactionBodyComparison }>()
const showFullContext = ref(false)
const diff = computed(() => buildRedactionDiff(props.comparison.before, props.comparison.after))
const changedBefore = computed(() => diff.value.before.filter(line => line.changed))
const changedAfter = computed(() => diff.value.after.filter(line => line.changed))
const visibleBefore = computed(() => showFullContext.value ? diff.value.before : changedBefore.value)
const visibleAfter = computed(() => showFullContext.value ? diff.value.after : changedAfter.value)
const hasHiddenContext = computed(() => changedBefore.value.length < diff.value.before.length || changedAfter.value.length < diff.value.after.length)
const expiresAtLabel = computed(() => new Date(props.comparison.expiresAt).toLocaleTimeString())

watch(() => props.comparison, () => {
  showFullContext.value = false
})

function keepArrowKeysInDiff(event: KeyboardEvent) {
  if (event.key === 'ArrowUp' || event.key === 'ArrowDown') event.stopPropagation()
}
</script>

<template>
  <section class="redaction-diff" aria-label="脱敏前后请求正文比对">
    <div class="redaction-diff-summary muted small">
      <span>{{ diff.truncated ? '差异行（预览）' : '差异行' }}：{{ diff.changedLines }}</span>
      <span>过期时间：{{ expiresAtLabel }}</span>
    </div>
    <p v-if="diff.truncated" class="redaction-diff-truncation muted small" role="status">
      正文较长，仅比较并显示每侧前 {{ MAX_DIFF_PREVIEW_LINES }} 行、{{ MAX_DIFF_PREVIEW_CHARS.toLocaleString() }} 个字符内的内容；未显示部分不参与差异高亮。
    </p>
    <div class="redaction-diff-toolbar">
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
    <p v-if="!showFullContext && visibleBefore.length === 0 && visibleAfter.length === 0" class="muted small" role="status">
      {{ hasHiddenContext ? '当前预览范围内没有发现脱敏差异，可展开完整上下文查看。' : '脱敏前后内容一致。' }}
    </p>
    <div v-if="visibleBefore.length || visibleAfter.length" class="redaction-diff-columns">
      <section class="redaction-diff-column" aria-label="脱敏前内容">
        <h3>脱敏前 · Prism 收到</h3>
        <div class="redaction-diff-code is-before" role="region" tabindex="0" aria-label="脱敏前请求正文" @keydown="keepArrowKeysInDiff">
          <div v-for="line in visibleBefore" :key="line.number" class="redaction-diff-line" :class="{ 'is-changed': line.changed }">
            <span class="redaction-diff-line-number" aria-hidden="true">{{ line.number }}</span>
            <span class="redaction-diff-line-content">
              <template v-for="(segment, index) in line.segments" :key="index">
                <mark v-if="segment.changed" class="redaction-diff-mark">{{ segment.text || ' ' }}</mark>
                <span v-else>{{ segment.text }}</span>
              </template>
            </span>
          </div>
        </div>
      </section>
      <section class="redaction-diff-column" aria-label="脱敏后内容">
        <h3>脱敏后 · 协议转换前</h3>
        <div class="redaction-diff-code is-after" role="region" tabindex="0" aria-label="脱敏后请求正文" @keydown="keepArrowKeysInDiff">
          <div v-for="line in visibleAfter" :key="line.number" class="redaction-diff-line" :class="{ 'is-changed': line.changed }">
            <span class="redaction-diff-line-number" aria-hidden="true">{{ line.number }}</span>
            <span class="redaction-diff-line-content">
              <template v-for="(segment, index) in line.segments" :key="index">
                <mark v-if="segment.changed" class="redaction-diff-mark">{{ segment.text || ' ' }}</mark>
                <span v-else>{{ segment.text }}</span>
              </template>
            </span>
          </div>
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
  justify-content: space-between;
  gap: 12px;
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

.redaction-diff-line {
  display: grid;
  grid-template-columns: 3.5em minmax(0, 1fr);
  min-height: 1.55em;
}

.redaction-diff-line.is-changed {
  background: rgba(255, 255, 255, 0.035);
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
