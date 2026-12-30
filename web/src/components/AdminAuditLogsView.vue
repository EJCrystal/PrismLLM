<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import type { AdminAuditLog, AuditLogPageOptions } from '../types/api'
import { auditActionLabel, auditActionOptions, auditDetailsRows, auditDetailsSummary, auditResultClass, auditResultLabel } from '../utils/adminAudit'
import { createCursorPager } from '../utils/cursorPager'
import { formatTime } from '../utils/format'
import CopyButton from './CopyButton.vue'
import CursorLoadMore from './CursorLoadMore.vue'
import Icon from './Icon.vue'
import FilterPanel from './FilterPanel.vue'
import { toDatetimeLocalValue, usageReportPresetRange } from '../utils/usageReport'
import { vScrollHint } from '../directives/scrollHint'
import TablePlaceholder from './TablePlaceholder.vue'
import ErrorState from './ErrorState.vue'
import FilterSelect from './FilterSelect.vue'

type AppliedAuditFilters = Pick<AuditLogPageOptions, 'from' | 'to' | 'actor' | 'action' | 'result'>
type AuditDisplayRow =
  | { kind: 'day'; key: string; label: string }
  | { kind: 'entry'; key: string; entry: AdminAuditLog }
  | { kind: 'login-group'; key: string; actor: string; result: string; entries: AdminAuditLog[] }

const filterDraft = ref({ from: '', to: '', actor: '', action: '', result: '' })
const appliedFilters = ref<AppliedAuditFilters>({})
const requestedFilters = ref<AppliedAuditFilters | null>(null)
const filterError = ref('')
const hasAppliedFilters = computed(() => Object.values(appliedFilters.value).some((value) => value != null && value !== ''))

const { items: logs, pageSize, loading, loadingMore, error, hasMore, load, loadMore: nextPage, setPageSize } = createCursorPager<AdminAuditLog>({
  fetchPage: (options) => api.listAuditLogs({ ...options, ...(requestedFilters.value ?? appliedFilters.value) }),
})

// 记录和游标属于上一次成功的查询。新查询失败时仍显示旧页，重试从新条件首页开始。
async function changeFilters(next: AppliedAuditFilters) {
  requestedFilters.value = next
  filterError.value = ''
  await refresh()
}

async function loadMore() {
  if (requestedFilters.value) return false
  return nextPage()
}

const filterChips = computed(() => {
  const result: { key: 'time' | 'actor' | 'action' | 'result'; label: string }[] = []
  const f = appliedFilters.value
  if (f.from || f.to) result.push({ key: 'time', label: `${f.from ? formatTime(f.from) : '不限开始'} — ${f.to ? formatTime(f.to - 60_000) : '不限结束'}` })
  if (f.actor) result.push({ key: 'actor', label: `操作者：${f.actor}` })
  if (f.action) result.push({ key: 'action', label: auditActionLabel(f.action) })
  if (f.result) result.push({ key: 'result', label: f.result === 'success' ? '成功' : '失败' })
  return result
})
async function removeFilter(key: 'time' | 'actor' | 'action' | 'result') {
  if (key === 'time') {
    filterDraft.value.from = ''
    filterDraft.value.to = ''
    return changeFilters({ ...appliedFilters.value, from: null, to: null })
  }
  filterDraft.value[key] = ''
  await changeFilters({ ...appliedFilters.value, [key]: null })
}
function selectAuditPreset(id: string) {
  const range = usageReportPresetRange(id)
  filterDraft.value.from = toDatetimeLocalValue(range.from)
  filterDraft.value.to = toDatetimeLocalValue(range.to)
  applyFilters()
}

const failureCount = computed(() => logs.value.filter((item) => item.result === 'failure').length)
function auditDayKey(timestamp: number): string {
  const date = new Date(timestamp)
  return `${date.getFullYear()}-${date.getMonth() + 1}-${date.getDate()}`
}
function auditDayLabel(timestamp: number): string {
  return new Intl.DateTimeFormat('zh-CN', { year: 'numeric', month: 'long', day: 'numeric', weekday: 'short' }).format(new Date(timestamp))
}
const auditRows = computed<AuditDisplayRow[]>(() => {
  const rows: AuditDisplayRow[] = []
  let index = 0
  let lastDay = ''
  while (index < logs.value.length) {
    const entry = logs.value[index]
    const day = auditDayKey(entry.createdAt)
    if (day !== lastDay) {
      rows.push({ kind: 'day', key: `day-${day}`, label: auditDayLabel(entry.createdAt) })
      lastDay = day
    }
    if (entry.action === 'admin.login') {
      let end = index + 1
      while (end < logs.value.length) {
        const candidate = logs.value[end]
        if (auditDayKey(candidate.createdAt) !== day || candidate.action !== entry.action || candidate.actor !== entry.actor || candidate.result !== entry.result) break
        end += 1
      }
      if (end - index > 1) {
        rows.push({ kind: 'login-group', key: `login-${entry.id}`, actor: entry.actor || '未认证请求', result: entry.result, entries: logs.value.slice(index, end) })
        index = end
        continue
      }
    }
    rows.push({ kind: 'entry', key: `entry-${entry.id}`, entry })
    index += 1
  }
  return rows
})
const tableScroll = ref<HTMLDivElement | null>(null)
const expandedEntryIds = ref<number[]>([])

function isSystemAuditEntry(entry: AdminAuditLog): boolean {
  return entry.action === 'channel_key.auto_disable'
    || entry.action === 'channel_key.auto_recover'
    || entry.actor === 'system'
}

function auditActorLabel(entry: AdminAuditLog): string {
  return isSystemAuditEntry(entry) ? '系统' : (entry.actor || '未认证请求')
}

function isEntryExpanded(id: number): boolean {
  return expandedEntryIds.value.includes(id)
}

function toggleEntryDetails(id: number): void {
  expandedEntryIds.value = isEntryExpanded(id)
    ? expandedEntryIds.value.filter((item) => item !== id)
    : [...expandedEntryIds.value, id]
}

async function refresh() {
  const next = requestedFilters.value
  if (!await load() || next !== requestedFilters.value) return
  if (next) {
    appliedFilters.value = next
    requestedFilters.value = null
    expandedEntryIds.value = []
  }
  await nextTick()
  tableScroll.value?.scrollTo({ top: 0 })
}

function dateFilterValue(value: string, includeSelectedMinute = false): number | null {
  if (!value) return null
  const timestamp = new Date(value).getTime()
  if (!Number.isFinite(timestamp)) return Number.NaN
  return timestamp + (includeSelectedMinute ? 60_000 : 0)
}

async function applyFilters() {
  filterError.value = ''
  const from = dateFilterValue(filterDraft.value.from)
  const to = dateFilterValue(filterDraft.value.to, true)
  if (Number.isNaN(from) || Number.isNaN(to)) {
    filterError.value = '时间格式无效，请重新选择时间。'
    return
  }
  if (from != null && to != null && from >= to) {
    filterError.value = '开始时间必须早于结束时间。'
    return
  }
  await changeFilters({
    from,
    to,
    actor: filterDraft.value.actor.trim() || null,
    action: filterDraft.value.action || null,
    result: (filterDraft.value.result || null) as AppliedAuditFilters['result'],
  })
}

async function clearFilters() {
  filterDraft.value = { from: '', to: '', actor: '', action: '', result: '' }
  await changeFilters({})
}

watch(pageSize, async () => {
  await nextTick()
  tableScroll.value?.scrollTo({ top: 0 })
})

onMounted(load)
</script>

<template>
  <section class="page-stack page-compact">
    <div class="channel-page-head">
      <dl class="list-summary" aria-label="审计日志概况">
        <div><dt>当前已加载</dt><dd>{{ logs.length }}</dd></div>
        <div><dt>失败操作</dt><dd :class="failureCount ? 'text-danger' : 'text-success'">{{ failureCount }}</dd></div>
      </dl>
      <div class="section-head-actions channel-page-actions">
        <button type="button" class="button ghost refresh-button" :disabled="loading || loadingMore" :aria-busy="loading" @click="refresh">
          <Icon name="refresh" :size="16" />
          刷新
        </button>
      </div>
    </div>

    <FilterPanel label="审计筛选" :summary="filterChips.length ? '已选 ' + filterChips.length + ' 项条件' : '全部时间与操作'" :count="filterChips.length">
    <form class="audit-filters" @submit.prevent="applyFilters">
      <div class="audit-time-presets"><span class="muted small">快捷时间</span><button v-for="item in [{ id: 'today', label: '今天' }, { id: 'last24h', label: '最近 24 小时' }, { id: 'last7d', label: '最近 7 天' }]" :key="item.id" type="button" class="button ghost mini" :disabled="loading || loadingMore" @click="selectAuditPreset(item.id)">{{ item.label }}</button></div>
      <label class="field">
        <span>开始时间</span>
        <input v-model="filterDraft.from" type="datetime-local" />
      </label>
      <label class="field">
        <span>结束时间</span>
        <input v-model="filterDraft.to" type="datetime-local" />
      </label>
      <label class="field">
        <span>操作者</span>
        <input v-model="filterDraft.actor" type="text" placeholder="输入用户名（精确匹配）" />
      </label>
      <FilterSelect v-model="filterDraft.action" label="操作类型" :disabled="loading || loadingMore" :options="[{ value: '', label: '全部类型' }, ...auditActionOptions]" />
      <FilterSelect v-model="filterDraft.result" label="结果" :disabled="loading || loadingMore" :options="[{ value: '', label: '全部结果' }, { value: 'success', label: '成功' }, { value: 'failure', label: '失败' }]" />
      <div class="audit-filter-actions">
        <button type="submit" class="button primary mini" :disabled="loading || loadingMore">筛选</button>
        <button type="button" class="button ghost mini" :disabled="loading || loadingMore || (!hasAppliedFilters && !requestedFilters)" @click="clearFilters">清除</button>
      </div>
    </form>
    <template #chips>
      <button v-for="chip in filterChips" :key="chip.key" type="button" class="filter-chip" :aria-label="'移除筛选：' + chip.label" :disabled="loading || loadingMore" @click="removeFilter(chip.key)"><span>{{ chip.label }}</span><Icon name="close" :size="13" /></button>
    </template>
    </FilterPanel>
    <div v-if="filterError" class="callout warning">{{ filterError }}</div>

    <ErrorState v-if="error" :title="logs.length ? '读取失败，仍显示上次查询结果' : '读取失败'" :message="error" :busy="loading || loadingMore" @retry="refresh" />

    <div class="panel table-panel">
      <TablePlaceholder
        v-if="!error && logs.length === 0"
        :loading="loading"
        loading-text="正在读取管理操作审计…"
        :empty="logs.length === 0"
        icon="shield"
        :title="hasAppliedFilters ? '没有符合条件的审计记录' : '还没有管理操作记录'"
        :desc="hasAppliedFilters ? '调整时间范围或其他筛选条件后重试。' : '登录、配置变更和密钥生命周期操作会出现在这里。'"
      />
      <div v-else-if="logs.length" ref="tableScroll" v-scroll-hint class="table-scroll table-scroll-paged audit-table-view">
        <table class="data-table audit-table">
          <thead>
            <tr>
              <th>时间 / 操作者</th>
              <th>操作</th>
              <th>结果</th>
              <th>请求路径</th>
              <th>请求 ID</th>
              <th>来源</th>
            </tr>
          </thead>
          <tbody>
            <template v-for="row in auditRows" :key="row.key">
              <tr :class="[`audit-row-${row.kind}`, { 'is-expanded': row.kind === 'entry' && isEntryExpanded(row.entry.id) }]">
                <template v-if="row.kind === 'day'">
                  <td colspan="6" class="audit-day-cell"><span class="audit-day-marker"></span>{{ row.label }}</td>
                </template>
                <template v-else-if="row.kind === 'login-group'">
                  <td colspan="6" class="audit-login-group-cell">
                    <div class="audit-login-group">
                      <span class="badge" :class="auditResultClass(row.result)">{{ auditResultLabel(row.result) }}</span>
                      <strong>{{ row.actor }}</strong>
                      <span>连续登录 {{ row.entries.length }} 次，已折叠</span>
                      <details>
                        <summary>展开记录</summary>
                        <ul><li v-for="entry in row.entries" :key="entry.id">{{ formatTime(entry.createdAt) }} · {{ entry.sourceIp || '—' }} · HTTP {{ entry.statusCode }}<template v-if="entry.errorCode"> · {{ entry.errorCode }}</template> · {{ entry.method }} {{ entry.path }} · {{ entry.requestId }}</li></ul>
                      </details>
                    </div>
                  </td>
                </template>
                <template v-else>
                  <td>
                    <div class="primary-cell">{{ formatTime(row.entry.createdAt) }}</div>
                    <div class="muted small">{{ auditActorLabel(row.entry) }}</div>
                  </td>
                  <td>
                    <div class="audit-action-title">{{ auditActionLabel(row.entry.action) }}</div>
                    <div v-if="auditActionLabel(row.entry.action) !== row.entry.action" class="mono muted small">{{ row.entry.action }}</div>
                    <div v-if="auditDetailsSummary(row.entry)" class="audit-details-summary small">{{ auditDetailsSummary(row.entry) }}</div>
                    <button
                      v-if="auditDetailsRows(row.entry).length"
                      type="button"
                      class="audit-details-toggle"
                      :aria-expanded="isEntryExpanded(row.entry.id)"
                      @click="toggleEntryDetails(row.entry.id)"
                    >
                      <Icon name="chevron" :size="12" class="audit-details-chevron" :class="{ 'is-open': isEntryExpanded(row.entry.id) }" />
                      {{ isEntryExpanded(row.entry.id) ? '收起详情' : '查看详情' }}
                    </button>
                  </td>
                  <td>
                    <span class="badge" :class="auditResultClass(row.entry.result)">
                      {{ auditResultLabel(row.entry.result) }}
                    </span>
                    <div class="muted small">{{ isSystemAuditEntry(row.entry) ? '系统执行' : `HTTP ${row.entry.statusCode}` }}</div>
                    <div v-if="row.entry.errorCode" class="mono muted small">{{ row.entry.errorCode }}</div>
                  </td>
                  <td>
                    <span class="audit-path mono audit-path-line" :title="`${row.entry.method} ${row.entry.path}`">{{ row.entry.method }} {{ row.entry.path }}</span>
                  </td>
                  <td>
                    <div class="audit-request-id-cell">
                      <span class="mono muted small" :title="row.entry.requestId">{{ row.entry.requestId.length > 14 ? row.entry.requestId.slice(0, 12) + '…' : row.entry.requestId }}</span>
                      <CopyButton :text="row.entry.requestId" title="复制请求 ID" :size="12" />
                    </div>
                  </td>
                  <td class="mono muted small">{{ row.entry.sourceIp || '—' }}</td>
                </template>
              </tr>
              <tr v-if="row.kind === 'entry' && isEntryExpanded(row.entry.id) && auditDetailsRows(row.entry).length" class="audit-row-detail">
                <td colspan="6" class="audit-detail-cell">
                  <dl class="audit-detail-grid">
                    <div v-for="[label, value] in auditDetailsRows(row.entry)" :key="label" class="audit-detail-item">
                      <dt>{{ label }}</dt>
                      <dd>{{ value }}</dd>
                    </div>
                  </dl>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>
      <div v-if="logs.length" class="audit-mobile-list" aria-label="操作审计列表">
        <template v-for="row in auditRows" :key="'m-' + row.key">
          <div v-if="row.kind === 'day'" class="audit-mobile-day">
            <span class="audit-day-marker"></span>{{ row.label }}
          </div>
          <article v-else-if="row.kind === 'login-group'" class="audit-mobile-card audit-mobile-login-group">
            <div class="audit-login-group">
              <span class="badge" :class="auditResultClass(row.result)">{{ auditResultLabel(row.result) }}</span>
              <strong>{{ row.actor }}</strong>
              <span>连续登录 {{ row.entries.length }} 次，已折叠</span>
              <details>
                <summary>展开记录</summary>
                <ul><li v-for="entry in row.entries" :key="entry.id">{{ formatTime(entry.createdAt) }} · {{ entry.sourceIp || '—' }} · HTTP {{ entry.statusCode }}<template v-if="entry.errorCode"> · {{ entry.errorCode }}</template> · {{ entry.method }} {{ entry.path }} · {{ entry.requestId }}</li></ul>
              </details>
            </div>
          </article>
          <article v-else class="audit-mobile-card" :class="{ 'is-expanded': isEntryExpanded(row.entry.id) }">
            <header class="audit-mobile-head">
              <div class="audit-mobile-title">
                <strong>{{ auditActionLabel(row.entry.action) }}</strong>
                <span v-if="auditActionLabel(row.entry.action) !== row.entry.action" class="mono muted small">{{ row.entry.action }}</span>
              </div>
              <span class="badge" :class="auditResultClass(row.entry.result)">{{ auditResultLabel(row.entry.result) }}</span>
            </header>
            <div class="audit-mobile-meta muted small">
              <span>{{ formatTime(row.entry.createdAt) }}</span>
              <span>{{ auditActorLabel(row.entry) }}</span>
              <span>{{ isSystemAuditEntry(row.entry) ? '系统执行' : `HTTP ${row.entry.statusCode}` }}</span>
            </div>
            <div v-if="auditDetailsSummary(row.entry)" class="audit-details-summary small">{{ auditDetailsSummary(row.entry) }}</div>
            <div v-if="row.entry.errorCode" class="mono text-danger small">{{ row.entry.errorCode }}</div>
            <div class="audit-mobile-path mono">{{ row.entry.method }} {{ row.entry.path }}</div>
            <div class="audit-mobile-foot">
              <div class="audit-request-id-cell">
                <span class="mono muted small" :title="row.entry.requestId">{{ row.entry.requestId.length > 14 ? row.entry.requestId.slice(0, 12) + '…' : row.entry.requestId }}</span>
                <CopyButton :text="row.entry.requestId" title="复制请求 ID" :size="12" />
              </div>
              <span class="mono muted small audit-mobile-ip">{{ row.entry.sourceIp || '—' }}</span>
            </div>
            <button
              v-if="auditDetailsRows(row.entry).length"
              type="button"
              class="audit-details-toggle"
              :aria-expanded="isEntryExpanded(row.entry.id)"
              @click="toggleEntryDetails(row.entry.id)"
            >
              <Icon name="chevron" :size="13" class="audit-details-chevron" :class="{ 'is-open': isEntryExpanded(row.entry.id) }" />
              {{ isEntryExpanded(row.entry.id) ? '收起详情' : '查看详情' }}
            </button>
            <dl v-if="isEntryExpanded(row.entry.id) && auditDetailsRows(row.entry).length" class="audit-mobile-detail-grid">
              <div v-for="[label, value] in auditDetailsRows(row.entry)" :key="label" class="audit-detail-item">
                <dt>{{ label }}</dt>
                <dd>{{ value }}</dd>
              </div>
            </dl>
          </article>
        </template>
      </div>
      <CursorLoadMore
        v-if="!requestedFilters"
        :loaded="logs.length"
        :has-more="hasMore"
        :loading="loading"
        :loading-more="loadingMore"
        :page-size="pageSize"
        @load-more="loadMore"
        @page-size-change="setPageSize"
      />
    </div>
  </section>
</template>

<style scoped>
.audit-filters { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 10px 12px; padding: 12px 14px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--glass-field); min-width: 0; }
.audit-filters .field { flex: 1 1 155px; min-width: 145px; max-width: 220px; margin: 0; }
.audit-filters > .filter-chip-group { flex: 0 0 auto; align-self: flex-end; }
.audit-filters input, .audit-filters select { width: 100%; min-width: 0; }
.audit-time-presets { flex: 1 0 100%; display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding-bottom: 8px; border-bottom: 1px solid var(--glass-line); }
.audit-filter-actions { display: flex; gap: 8px; margin-left: auto; align-self: flex-end; }
.audit-action-title { font-weight: 600; }
.audit-details-summary { margin-top: 3px; white-space: normal; overflow-wrap: anywhere; line-height: 1.45; }
.audit-details-toggle { display: inline-flex; align-items: center; gap: 4px; margin-top: 5px; padding: 2px 0; border: 0; background: transparent; color: var(--info); font: inherit; font-size: 11.5px; font-weight: 500; cursor: pointer; }
.audit-details-toggle:hover { text-decoration: underline; }
.audit-details-chevron { transition: transform .15s ease; }
.audit-details-chevron.is-open { transform: rotate(180deg); }
.audit-row-entry.is-expanded > td { border-bottom-color: transparent; }
.audit-row-detail > td.audit-detail-cell { padding: 10px 16px 14px; background: color-mix(in srgb, var(--brand) 4%, var(--glass-field)); }
.audit-detail-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 8px 20px; margin: 0; font-size: 12px; }
.audit-detail-item { display: grid; gap: 2px; min-width: 0; }
.audit-detail-item dt { color: var(--muted); font-size: 10.5px; }
.audit-detail-item dd { margin: 0; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 11.5px; overflow-wrap: anywhere; }
.audit-path-line { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.audit-request-id-cell { display: inline-flex; align-items: center; gap: 4px; max-width: 100%; }
.audit-request-id-cell :deep(.icon-button) { width: 22px; min-width: 22px; height: 22px; padding: 0; opacity: .72; }
.audit-request-id-cell :deep(.icon-button:hover), .audit-request-id-cell :deep(.icon-button:focus-visible) { opacity: 1; }
.audit-row-day td { padding-top: 10px; padding-bottom: 10px; border-bottom-color: transparent; background: color-mix(in srgb, var(--brand) 7%, transparent); }
.audit-day-cell { color: var(--brand); font-size: 12px; font-weight: 750; letter-spacing: .01em; }
.audit-day-marker { display: inline-block; width: 7px; height: 7px; margin-right: 8px; border-radius: 50%; background: var(--brand); box-shadow: 0 0 0 3px color-mix(in srgb, var(--brand) 14%, transparent); }
.audit-login-group-cell { padding-top: 10px !important; padding-bottom: 10px !important; background: color-mix(in srgb, var(--info) 6%, transparent); }
.audit-login-group { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; color: var(--muted); font-size: 12px; }
.audit-login-group strong { color: var(--ink); }
.audit-login-group details { margin-left: auto; }
.audit-login-group summary { color: var(--info); cursor: pointer; }
.audit-login-group ul { margin: 8px 0 0; padding-left: 18px; font-size: 11px; line-height: 1.7; }
.audit-mobile-list { display: none; }
@media (max-width: 640px) {
  .audit-table-view { display: none; }
  :deep(.table-scroll-hint) { display: none !important; }
  .audit-mobile-list {
    display: grid;
    flex: 1 1 auto;
    align-content: start;
    gap: 10px;
    min-height: 0;
    padding: 12px;
    overflow: auto;
    overscroll-behavior: contain;
  }
  .audit-mobile-day {
    display: flex;
    align-items: center;
    padding: 6px 8px;
    border-radius: 8px;
    background: color-mix(in srgb, var(--brand) 9%, transparent);
    color: var(--brand-deep);
    font-size: 12px;
    font-weight: 700;
  }
  [data-theme="dark"] .audit-mobile-day { color: var(--brand); }
  .audit-mobile-card {
    display: grid;
    gap: 7px;
    padding: 12px 13px;
    border: 1px solid var(--glass-border);
    border-radius: var(--radius-md);
    background: var(--glass-surface-strong);
    box-shadow: var(--shadow-soft), var(--glass-inset);
  }
  .audit-mobile-login-group { background: color-mix(in srgb, var(--info) 6%, var(--glass-surface-strong)); }
  .audit-mobile-login-group .audit-login-group details { margin-left: 0; flex-basis: 100%; }
  .audit-mobile-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; min-width: 0; }
  .audit-mobile-title { display: grid; gap: 2px; min-width: 0; }
  .audit-mobile-title strong { font-size: 13.5px; font-weight: 650; overflow-wrap: anywhere; }
  .audit-mobile-meta { display: flex; flex-wrap: wrap; gap: 4px 10px; font-variant-numeric: tabular-nums; }
  .audit-mobile-path { padding: 6px 8px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--glass-field); color: var(--ink-soft); font-size: 11px; line-height: 1.45; overflow-wrap: anywhere; }
  .audit-mobile-foot { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
  .audit-mobile-ip { overflow-wrap: anywhere; }
  .audit-mobile-detail-grid { display: grid; grid-template-columns: 1fr; gap: 8px; margin: 4px 0 0; padding-top: 10px; border-top: 1px solid var(--glass-line); font-size: 12px; }
  .audit-filters { gap: 10px; padding: 10px 0 0; }
  .audit-filters .field { flex-basis: 100%; max-width: none; }
  .audit-filters input { min-height: 40px; font-size: 16px; }
  .audit-filters > .filter-chip-group { flex: 1 1 calc(50% - 5px); min-width: 0; }
  .audit-filters > .filter-chip-group :deep(.filter-select) { flex: 1; min-width: 0; }
  .audit-filters > .filter-chip-group :deep(.filter-select-trigger) { width: 100%; min-height: 38px; justify-content: flex-start; }
  .audit-filter-actions { display: grid; grid-template-columns: 1fr 1fr; width: 100%; margin-left: 0; }
  .audit-filter-actions .button { min-height: 38px; }
  .audit-details-toggle { min-height: 36px; padding: 6px 2px; font-size: 12px; justify-self: start; }
  .audit-request-id-cell :deep(.icon-button) { width: 34px; min-width: 34px; height: 34px; opacity: .9; }
  .audit-row-detail > td.audit-detail-cell { padding: 10px 12px 12px; }
  .audit-detail-grid { position: sticky; left: 12px; width: min(100%, calc(100vw - 64px)); max-width: calc(100vw - 64px); grid-template-columns: 1fr; gap: 8px; }
}
@media (prefers-reduced-transparency: reduce) {
  .audit-mobile-card {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>
