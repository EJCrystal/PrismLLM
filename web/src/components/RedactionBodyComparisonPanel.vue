<script setup lang="ts">
import { computed } from 'vue'
import type { RedactionBodyComparison } from '../types/api'
import { buildRedactionDiff, MAX_DIFF_PREVIEW_CHARS, MAX_DIFF_PREVIEW_LINES } from '../utils/redactionDiff'

const props = defineProps<{ comparison: RedactionBodyComparison }>()
const diff = computed(() => buildRedactionDiff(props.comparison.before, props.comparison.after))
const expiresAtLabel = computed(() => new Date(props.comparison.expiresAt).toLocaleTimeString())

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
    <div class="redaction-diff-columns">
      <section class="redaction-diff-column" aria-label="脱敏前内容">
        <h3>脱敏前 · Prism 收到</h3>
        <div class="redaction-diff-code is-before" role="region" tabindex="0" aria-label="脱敏前请求正文" @keydown="keepArrowKeysInDiff">
          <div v-for="line in diff.before" :key="line.number" class="redaction-diff-line" :class="{ 'is-changed': line.changed }">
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
          <div v-for="line in diff.after" :key="line.number" class="redaction-diff-line" :class="{ 'is-changed': line.changed }">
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
