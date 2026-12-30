<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { UsageTotal } from '../types/api'
import { invoiceDifference } from '../utils/usageReport'
const props = defineProps<{ total: UsageTotal }>()
defineEmits<{ 'open-logs': [] }>()
const invoice = ref('')
watch(() => props.total, () => { invoice.value = '' })
const missing = computed(() => (props.total.unpricedRequests ?? 0) + (props.total.unknownUsageRequests ?? 0))
const coverage = computed(() => {
  const priced = props.total.pricedRequests ?? 0
  return priced + missing.value ? (100 * priced / (priced + missing.value)).toFixed(1) + '%' : '—'
})
const delta = computed(() => invoiceDifference(invoice.value, props.total.costUsd))
</script>
<template>
  <details v-if="total.pricedRequests != null" class="usage-coverage">
    <summary>费用覆盖率 {{ coverage }} · 完整计费 {{ total.pricedRequests }} · 有用量未计费 {{ total.unpricedRequests }} · 用量未知且未计费 {{ total.unknownUsageRequests }} · 账单核对</summary>
    <p class="muted small">仅核对当前筛选范围内的已知费用。请先选择同一渠道和计费周期，再输入同口径账单金额。数据只在本页计算。</p>
    <p v-if="missing" role="status">有 {{ missing }} 条上游请求缺少全部或部分金额，趋势图在相应时段断开。差额可能包含这些请求的费用。</p>
    <label class="field">上游账单（USD）<input v-model="invoice" inputmode="decimal" maxlength="29" placeholder="0.00" /></label>
    <p v-if="invoice" aria-live="polite">{{ !total.costUsd ? '没有已知费用' : delta == null ? '请输入非负金额，最多 8 位小数' : '账单减已知费用 ' + delta + ' USD' }}</p>
    <button v-if="total.requests" type="button" class="button subtle" @click="$emit('open-logs')">查看本期请求与计费明细</button>
  </details>
</template>
<style scoped>
.usage-coverage { margin: 12px 0; line-height: 1.7; }
summary { cursor: pointer; }
.field { max-width: 320px; }
</style>
