<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import type {
  RedactionAction,
  RedactionBodyComparison,
  RedactionPreview,
  RedactionRequest,
  RedactionSettings,
  RedactionStats,
  RedactionValue,
} from '../types/api'
import { formatNumber, formatTime } from '../utils/format'
import { createLatestRequestGuard } from '../utils/latestRequest'
import { redactionDayBuckets } from '../utils/redactionDays'
import CursorLoadMore from './CursorLoadMore.vue'
import Icon from './Icon.vue'
import RedactionBodyComparisonPanel from './RedactionBodyComparisonPanel.vue'
import RedactionSettingsModal from './RedactionSettingsModal.vue'

const days = ref(7)
const settings = ref<RedactionSettings | null>(null)
const stats = ref<RedactionStats | null>(null)
const requests = ref<RedactionRequest[]>([])
const values = ref<RedactionValue[]>([])
const loading = ref(true)
const refreshing = ref(false)
const listLoading = ref(false)
const loadingMore = ref(false)
const hasMoreRequests = ref(false)
const requestPageSize = ref(25)
const error = ref('')
const tab = ref<'requests' | 'values'>('requests')
const modelFilter = ref('')
const clientKeyFilter = ref('')
const kindFilter = ref('')
const searchQuery = ref('')
const expandedRequestId = ref<number | null>(null)
const showSettings = ref(false)
const toggling = ref(false)
const previewing = ref(false)
const previewResult = ref<RedactionPreview | null>(null)
const redactionComparison = ref<RedactionBodyComparison | null>(null)
const redactionComparisonLoading = ref(false)
const redactionComparisonError = ref('')
const statsRequests = createLatestRequestGuard()
const listRequests = createLatestRequestGuard()
let listAbort: AbortController | null = null
let filterTimer: number | null = null
let redactionComparisonGeneration = 0
let redactionComparisonExpiryTimer: ReturnType<typeof setTimeout> | undefined
const allowlistingKey = ref('')
const previewText = ref(
  [
    '请检查这段日志：',
    'Authorization: Bearer sk-demo-1234567890abcdefghijklmnop',
    '邮箱：alice@acme-corp.cn',
    '手机号：13800138000',
    'db_{{PASSWORD_bb2frhqd}}=hunter2',
  ].join('\n'),
)

const protocolLabels: Record<string, string> = {
  chat_completions: 'Chat Completions',
  responses: 'Responses',
  messages: 'Messages',
  gemini: 'Gemini',
}

const actionLabels: Record<string, string> = {
  mask: '脱敏',
  warn: '仅提醒',
  block: '拦截',
}

const kindLabels = computed<Record<string, string>>(() => {
  const map: Record<string, string> = {}
  for (const kind of settings.value?.kinds || []) map[kind.id] = kind.label
  map.TERM = map.TERM || '自定义词'
  for (const rule of settings.value?.rules || []) map[rule.kind] = map[rule.kind] || rule.kind
  return map
})

const kindGroups = computed<Record<string, string>>(() => {
  const map: Record<string, string> = {}
  for (const kind of settings.value?.kinds || []) map[kind.id] = kind.group
  map.TERM = 'custom'
  for (const rule of settings.value?.rules || []) map[rule.kind] = 'custom'
  return map
})

const dailySeries = computed(() => {
  return redactionDayBuckets(days.value).map(({ label, localMidnight }) => {
    const value = stats.value?.daily.find((item) => item.bucketStart === localMidnight)?.maskedCount ?? 0
    return {
      label,
      value,
      fullLabel: `${label}：${formatNumber(value)} 处`,
    }
  })
})

const dailyMax = computed(() => Math.max(1, ...dailySeries.value.map((point) => point.value)))

const activeTabCount = computed(() => (tab.value === 'requests' ? requests.value.length : values.value.length))

const modelOptions = computed(() => stats.value?.byModel || [])
const clientKeyOptions = computed(() =>
  (stats.value?.byClientKey || []).map((item) => ({ ...item, id: item.id || '__unassigned_key__' })),
)
const kindOptions = computed(() => stats.value?.byKind || [])

const enabledSummary = computed(() => {
  const current = settings.value
  if (!current) return '加载中'
  if (!current.enabled) return '已关闭'
  if (current.secretsEnabled && current.personalEnabled) return '机密与个人信息'
  if (current.secretsEnabled) return '仅机密信息'
  if (current.personalEnabled) return '仅个人信息'
  if (current.customWords.length || current.rules.length) return '仅自定义规则'
  return '已开启（未选择类型）'
})

function kindLabel(kind: string): string {
  return kindLabels.value[kind] || kind
}

function kindGroup(kind: string): string {
  return kindGroups.value[kind] || 'custom'
}

function protocolLabel(protocol: string): string {
  return protocolLabels[protocol] || protocol
}

function actionLabel(action: string): string {
  return actionLabels[action] || action
}

function requestKindEntries(row: RedactionRequest): Array<[string, number]> {
  return Object.entries(row.kinds).sort((left, right) => right[1] - left[1])
}

function toggleRequest(id: number): void {
  clearRedactionComparison()
  expandedRequestId.value = expandedRequestId.value === id ? null : id
}

function clearRedactionComparison(): void {
  redactionComparisonGeneration++
  if (redactionComparisonExpiryTimer != null) {
    clearTimeout(redactionComparisonExpiryTimer)
    redactionComparisonExpiryTimer = undefined
  }
  redactionComparison.value = null
  redactionComparisonLoading.value = false
  redactionComparisonError.value = ''
}

async function loadRedactionComparison(row: RedactionRequest): Promise<void> {
  if (!row.redactionComparisonAvailable || redactionComparisonLoading.value) return
  const generation = ++redactionComparisonGeneration
  redactionComparisonLoading.value = true
  redactionComparisonError.value = ''
  try {
    const result = await api.getRedactionRequestComparison(row.id)
    if (generation !== redactionComparisonGeneration || expandedRequestId.value !== row.id) return
    const expiresIn = result.expiresAt - Date.now()
    if (expiresIn <= 0) {
      redactionComparisonError.value = '对比内容已过期，请刷新脱敏记录后重试。'
      return
    }
    redactionComparison.value = result
    redactionComparisonExpiryTimer = setTimeout(() => {
      if (generation !== redactionComparisonGeneration) return
      redactionComparison.value = null
      redactionComparisonError.value = '对比内容已过期，请刷新脱敏记录后重试。'
    }, expiresIn)
  } catch (cause) {
    if (generation === redactionComparisonGeneration && expandedRequestId.value === row.id) {
      redactionComparisonError.value = cause instanceof Error ? cause.message : String(cause)
    }
  } finally {
    if (generation === redactionComparisonGeneration) redactionComparisonLoading.value = false
  }
}

function barHeight(value: number): string {
  const percent = Math.max(4, Math.round((value / dailyMax.value) * 100))
  return `${percent}%`
}

function updateSettingsDraft(current: RedactionSettings, patch: Partial<RedactionSettings>): Promise<RedactionSettings> {
  return api.updateRedactionSettings({
    enabled: patch.enabled ?? current.enabled,
    secretsEnabled: patch.secretsEnabled ?? current.secretsEnabled,
    personalEnabled: patch.personalEnabled ?? current.personalEnabled,
    categories: patch.categories ?? current.categories,
    action: (patch.action ?? current.action) as RedactionAction,
    actions: patch.actions ?? current.actions,
    customWords: patch.customWords ?? current.customWords,
    customWordsCaseInsensitive: patch.customWordsCaseInsensitive ?? current.customWordsCaseInsensitive,
    customWordsWhole: patch.customWordsWhole ?? current.customWordsWhole,
    allowlist: patch.allowlist ?? current.allowlist,
    rules: patch.rules ?? current.rules,
  })
}

async function toggleEnabled(): Promise<void> {
  const current = settings.value
  if (!current || toggling.value) return
  toggling.value = true
  try {
    const saved = await updateSettingsDraft(current, { enabled: !current.enabled })
    settings.value = saved
    notify(saved.enabled ? '脱敏已开启，立即生效' : '脱敏已关闭')
    await loadStats()
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    toggling.value = false
  }
}

function isAllowlisted(entry: string): boolean {
  const normalized = entry.trim().toLowerCase()
  if (!normalized) return false
  return (settings.value?.allowlist ?? []).some((item) => item.trim().toLowerCase() === normalized)
}

async function toggleAllowlist(rawEntry: string): Promise<void> {
  const entry = rawEntry.trim()
  const current = settings.value
  if (!entry || !current || allowlistingKey.value) return
  const normalized = entry.toLowerCase()
  const exists = current.allowlist.some((item) => item.trim().toLowerCase() === normalized)
  const next = exists
    ? current.allowlist.filter((item) => item.trim().toLowerCase() !== normalized)
    : [...current.allowlist, entry]
  allowlistingKey.value = normalized
  try {
    const saved = await updateSettingsDraft(current, { allowlist: next })
    settings.value = saved
    notify(exists ? '已移出「从不脱敏」' : '已加入「从不脱敏」，后续请求生效')
    if (previewText.value.trim()) await runPreview()
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    allowlistingKey.value = ''
  }
}

async function loadSettings(): Promise<void> {
  settings.value = await api.getRedactionSettings()
}

async function loadStats(): Promise<void> {
  try {
    const result = await statsRequests.run(() => api.getRedactionStats(
      days.value,
      -new Date().getTimezoneOffset(),
      Intl.DateTimeFormat().resolvedOptions().timeZone || undefined,
    ))
    if (result.isLatest) stats.value = result.value
  } catch (cause) {
    if ((cause as { isLatest?: boolean }).isLatest !== false) throw cause
  }
}

async function loadCurrentList(append = false): Promise<void> {
  if (append && (tab.value !== 'requests' || loading.value || listLoading.value || loadingMore.value || !hasMoreRequests.value)) return
  if (filterTimer != null) {
    window.clearTimeout(filterTimer)
    filterTimer = null
  }
  if (listAbort != null) {
    listRequests.invalidate()
    listAbort?.abort()
  }
  if (!append) {
    clearRedactionComparison()
    requests.value = []
    hasMoreRequests.value = false
    expandedRequestId.value = null
  }
  const beforeId = append ? requests.value[requests.value.length - 1]?.id : undefined
  const controller = new AbortController()
  listAbort = controller
  listLoading.value = !append
  loadingMore.value = append
  const activeTab = tab.value
  try {
    const result = await listRequests.run(async () => {
      if (activeTab === 'requests') {
        return {
          tab: activeTab,
          requests: await api.listRedactionRequests({
            days: days.value,
            limit: requestPageSize.value + 1,
            beforeId,
            model: modelFilter.value,
            clientKeyId: clientKeyFilter.value,
            q: searchQuery.value,
          }, { signal: controller.signal }),
          values: null as RedactionValue[] | null,
        }
      }
      return {
        tab: activeTab,
        requests: null as RedactionRequest[] | null,
        values: await api.listRedactionValues({
          days: days.value,
          limit: 100,
          kind: kindFilter.value,
          q: searchQuery.value,
        }, { signal: controller.signal }),
      }
    })
    if (!result.isLatest) return
    if (result.value.tab === 'requests') {
      const rows = result.value.requests ?? []
      hasMoreRequests.value = rows.length > requestPageSize.value
      const page = rows.slice(0, requestPageSize.value)
      const existingIds = new Set(append ? requests.value.map((item) => item.id) : [])
      requests.value = [...(append ? requests.value : []), ...page.filter((item) => !existingIds.has(item.id))]
    } else {
      values.value = result.value.values ?? []
    }
  } catch (cause) {
    const stale = (cause as { isLatest?: boolean }).isLatest === false || controller.signal.aborted
    if (!stale) notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    if (listAbort === controller) {
      listAbort = null
      if (!listRequests.hasActive()) {
        listLoading.value = false
        loadingMore.value = false
      }
    }
  }
}

function setRequestPageSize(pageSize: number): void {
  if (![25, 50, 100].includes(pageSize) || pageSize === requestPageSize.value) return
  requestPageSize.value = pageSize
  void loadCurrentList()
}

async function loadAll(refresh = false): Promise<void> {
  if (refresh) refreshing.value = true
  else loading.value = true
  error.value = ''
  try {
    await Promise.all([loadSettings(), loadStats(), loadCurrentList()])
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : String(cause)
  } finally {
    loading.value = false
    refreshing.value = false
  }
}

async function runPreview(): Promise<void> {
  if (!previewText.value.trim() || previewing.value) {
    previewResult.value = null
    return
  }
  previewing.value = true
  try {
    previewResult.value = await api.previewRedaction({ text: previewText.value })
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    previewing.value = false
  }
}

async function onSettingsSaved(): Promise<void> {
  await loadAll(true)
  await runPreview()
}

function scheduleFilterReload(): void {
  listRequests.invalidate()
  listAbort?.abort()
  listAbort = null
  listLoading.value = true
  loadingMore.value = false
  hasMoreRequests.value = false
  if (filterTimer != null) window.clearTimeout(filterTimer)
  filterTimer = window.setTimeout(() => {
    filterTimer = null
    void loadCurrentList()
  }, 240)
}

watch(days, async () => {
  expandedRequestId.value = null
  clearRedactionComparison()
  await Promise.all([loadStats(), loadCurrentList()])
})

watch(tab, async () => {
  expandedRequestId.value = null
  clearRedactionComparison()
  await loadCurrentList()
})

watch([modelFilter, clientKeyFilter, kindFilter, searchQuery], scheduleFilterReload)

onMounted(async () => {
  await loadAll()
  await runPreview()
})

onBeforeUnmount(() => {
  statsRequests.invalidate()
  listRequests.invalidate()
  clearRedactionComparison()
  listAbort?.abort()
  listAbort = null
  if (filterTimer != null) {
    window.clearTimeout(filterTimer)
    filterTimer = null
  }
})
</script>

<template>
  <section class="page-stack redaction-page">
    <div v-if="error" class="panel error-panel">
      <Icon name="shield-ban" :size="20" />
      <div>
        <strong>脱敏数据加载失败</strong>
        <p>{{ error }}</p>
      </div>
      <button type="button" class="button ghost" @click="loadAll(true)">重试</button>
    </div>

    <div class="panel redaction-hero">
      <div class="hero-copy">
        <div class="hero-kicker">
          <span class="hero-icon"><Icon name="shield-check" :size="17" /></span>
          <span>隐私脱敏</span>
          <span class="status-pill" :class="{ 'is-on': settings?.enabled }">
            {{ settings?.enabled ? '运行中' : '已关闭' }}
          </span>
        </div>
        <div class="hero-number">{{ formatNumber(stats?.maskedCount ?? 0) }}</div>
        <div class="hero-number-label">
          处已脱敏
          <span>· {{ formatNumber(stats?.distinctValues ?? 0) }} 个不同的值</span>
        </div>
        <div class="hero-metrics">
          <div>
            <strong>{{ formatNumber(stats?.requests ?? 0) }}</strong>
            <span>个请求</span>
          </div>
          <div>
            <strong>{{ formatNumber(stats?.restoredCount ?? 0) }}</strong>
            <span>已恢复</span>
          </div>
          <div>
            <strong :class="{ 'is-danger': (stats?.unrecoveredCount ?? 0) > 0 }">{{ formatNumber(stats?.unrecoveredCount ?? 0) }}</strong>
            <span>未恢复</span>
          </div>
          <div>
            <strong>{{ formatNumber(stats?.blockedRequests ?? 0) }}</strong>
            <span>已拦截</span>
          </div>
        </div>
      </div>

      <div class="hero-side">
        <div class="hero-actions">
          <button
            type="button"
            class="button"
            :class="settings?.enabled ? 'subtle' : 'primary'"
            :disabled="!settings || toggling"
            @click="toggleEnabled"
          >
            <Icon :name="settings?.enabled ? 'eye-off' : 'shield-check'" :size="14" />
            {{ toggling ? '保存中…' : (settings?.enabled ? '关闭脱敏' : '开启脱敏') }}
          </button>
          <button type="button" class="button ghost" :disabled="!settings" @click="showSettings = true">
            <Icon name="settings" :size="14" />
            设置
          </button>
        </div>

        <div class="range-tabs" role="tablist" aria-label="统计时间范围">
          <button
            v-for="option in [1, 7, 30]"
            :key="option"
            type="button"
            :class="{ active: days === option }"
            @click="days = option"
          >
            {{ option }} 天
          </button>
        </div>

        <div class="daily-chart" aria-label="每日脱敏数量">
          <div class="daily-bars">
            <div
              v-for="point in dailySeries"
              :key="point.label"
              class="daily-bar"
              :title="point.fullLabel"
            >
              <span :style="{ height: barHeight(point.value) }"></span>
            </div>
          </div>
          <div class="daily-axis">
            <span>{{ dailySeries[0]?.label }}</span>
            <span>今天</span>
          </div>
        </div>

        <div class="kind-summary">
          <span v-for="item in stats?.byKind.slice(0, 5) || []" :key="item.kind" class="kind-pill" :class="kindGroup(item.kind)">
            {{ kindLabel(item.kind) }} {{ formatNumber(item.count) }}
          </span>
          <span v-if="(stats?.byKind.length || 0) === 0" class="muted-copy">尚无命中记录</span>
        </div>
      </div>
    </div>

    <div class="redaction-grid">
      <div class="panel preview-panel">
        <div class="section-head">
          <div>
            <h2>试一试</h2>
            <p>粘贴一段日志或提示词，查看离开网关前的样子和响应还原结果。</p>
          </div>
        </div>
        <label class="field">
          <span>示例文本</span>
          <textarea v-model="previewText" rows="6" :disabled="previewing" @input="previewResult = null"></textarea>
        </label>
        <div class="preview-actions">
          <button type="button" class="button primary mini" :disabled="previewing" @click="runPreview">
            <Icon name="shield-check" :size="13" />
            {{ previewing ? '检测中…' : '预览脱敏' }}
          </button>
          <span v-if="previewResult?.blocked" class="blocked-note">命中拦截策略，真实请求会被直接拒绝。</span>
        </div>
        <div v-if="previewResult" class="preview-result">
          <div class="preview-block">
            <span class="preview-label">离开网关前</span>
            <pre>{{ previewResult.maskedText }}</pre>
          </div>
          <div class="preview-block">
            <span class="preview-label">响应还原后</span>
            <pre>{{ previewResult.restoredText }}</pre>
          </div>
          <div class="preview-hits">
            <div v-for="hit in previewResult.hits" :key="hit.placeholder" class="preview-hit-item">
              <span class="kind-pill" :class="kindGroup(hit.kind)">
                {{ kindLabel(hit.kind) }} ×{{ hit.count }}
              </span>
              <template v-if="hit.values && hit.values.length > 0">
                <button
                  v-for="sample in hit.values"
                  :key="sample"
                  type="button"
                  class="allowlist-chip"
                  :class="{ 'is-active': isAllowlisted(sample) }"
                  :disabled="!settings || allowlistingKey === sample.trim().toLowerCase()"
                  :title="`${sample}（点击加入「从不脱敏」）`"
                  @click="toggleAllowlist(sample)"
                >
                  <span class="allowlist-chip-sample">{{ sample }}</span>
                  <span>{{ isAllowlisted(sample) ? '已加白' : '从不脱敏' }}</span>
                </button>
              </template>
              <button
                v-else
                type="button"
                class="allowlist-chip"
                :class="{ 'is-active': isAllowlisted(hit.placeholder) }"
                :disabled="!settings || allowlistingKey === hit.placeholder.toLowerCase()"
                @click="toggleAllowlist(hit.placeholder)"
              >
                {{ isAllowlisted(hit.placeholder) ? '已加白' : '从不脱敏' }}
              </button>
            </div>
            <span v-if="previewResult.hits.length === 0" class="muted-copy">没有发现需要脱敏的内容</span>
          </div>
        </div>
      </div>

      <div class="panel config-summary">
        <div class="section-head">
          <div>
            <h2>当前策略</h2>
            <p>设置保存后立即作用于新的模型请求。</p>
          </div>
          <button type="button" class="button ghost mini" :disabled="!settings" @click="showSettings = true">
            <Icon name="edit" :size="13" />
            编辑
          </button>
        </div>
        <dl class="summary-list">
          <div>
            <dt>脱敏状态</dt>
            <dd>{{ enabledSummary }}</dd>
          </div>
          <div>
            <dt>发现时</dt>
            <dd>{{ actionLabel(settings?.action || 'mask') }}</dd>
          </div>
          <div>
            <dt>自定义词</dt>
            <dd>{{ settings?.customWords.length || 0 }} 项</dd>
          </div>
          <div>
            <dt>自定义规则</dt>
            <dd>{{ settings?.rules.length || 0 }} 条</dd>
          </div>
          <div>
            <dt>从不脱敏</dt>
            <dd>{{ settings?.allowlist.length || 0 }} 项</dd>
          </div>
        </dl>
        <div class="privacy-note">
          <Icon name="lock" :size="14" />
          <span>原值只在本次请求内存中短暂存在；统计只记录占位符、类型和次数。</span>
        </div>
      </div>
    </div>

    <div class="panel redaction-list">
      <div class="list-head">
        <div class="list-tabs" role="tablist" aria-label="脱敏记录视图">
          <button type="button" :class="{ active: tab === 'requests' }" @click="tab = 'requests'">按请求</button>
          <button type="button" :class="{ active: tab === 'values' }" @click="tab = 'values'">按值</button>
        </div>
        <div class="list-filters">
          <template v-if="tab === 'requests'">
            <select v-model="modelFilter" aria-label="按模型筛选">
              <option value="">所有模型</option>
              <option v-for="item in modelOptions" :key="item.name" :value="item.name">{{ item.name }}</option>
            </select>
            <select v-model="clientKeyFilter" aria-label="按调用方密钥筛选">
              <option value="">所有密钥</option>
              <option v-for="item in clientKeyOptions" :key="item.id || item.name" :value="item.id">{{ item.name }}</option>
            </select>
          </template>
          <select v-else v-model="kindFilter" aria-label="按类型筛选">
            <option value="">所有类型</option>
            <option v-for="item in kindOptions" :key="item.kind" :value="item.kind">{{ kindLabel(item.kind) }}</option>
          </select>
          <div class="search-box">
            <Icon name="search" :size="14" />
            <input v-model="searchQuery" type="search" :placeholder="tab === 'requests' ? '搜索占位符、类型或请求 ID' : '搜索占位符或类型'" />
          </div>
          <button type="button" class="button ghost mini" :disabled="refreshing" @click="loadAll(true)">
            <Icon name="refresh" :size="14" />
            {{ refreshing ? '刷新中…' : '刷新' }}
          </button>
        </div>
      </div>

      <div v-if="loading" class="list-empty">正在读取脱敏记录…</div>
      <div v-else-if="listLoading" class="list-empty">正在刷新列表…</div>
      <div v-else-if="activeTabCount === 0" class="list-empty">
        <Icon name="shield-check" :size="22" />
        <strong>暂无脱敏记录</strong>
        <span>开启脱敏后，经过网关的请求会在这里留下元数据。</span>
      </div>

      <div v-else-if="tab === 'requests'" class="request-list">
        <div v-for="row in requests" :key="row.id" class="request-item" :class="{ expanded: expandedRequestId === row.id }">
          <button type="button" class="request-row" :aria-expanded="expandedRequestId === row.id" @click="toggleRequest(row.id)">
            <div class="request-main">
              <span class="request-time">{{ formatTime(row.createdAt, { style: 'short' }) }}</span>
              <div class="request-route">
                <span class="request-client">{{ row.clientKeyName || '未知密钥' }}</span>
                <Icon name="arrow" :size="12" />
                <span class="request-model">{{ row.modelAlias }}</span>
              </div>
              <span class="protocol-badge">{{ protocolLabel(row.protocol) }}</span>
              <span v-if="row.blocked" class="blocked-badge">已拦截</span>
            </div>
            <div class="request-kinds">
              <span v-for="[kind, count] in requestKindEntries(row).slice(0, 3)" :key="kind" class="kind-pill" :class="kindGroup(kind)">
                {{ kindLabel(kind) }} ×{{ count }}
              </span>
              <span v-if="requestKindEntries(row).length > 3" class="more-kinds">+{{ requestKindEntries(row).length - 3 }}</span>
            </div>
            <div class="request-count">
              <strong>{{ formatNumber(row.hitCount) }}</strong>
              <small>恢复 {{ formatNumber(row.restoredCount) }}</small>
            </div>
            <Icon name="down" :size="15" class="request-chevron" />
          </button>
          <div v-if="expandedRequestId === row.id" class="request-detail">
            <div class="detail-meta">
              <span>请求 ID <code>{{ row.requestId }}</code></span>
              <span>脱敏 {{ formatNumber(row.maskedCount) }} · 提醒 {{ formatNumber(row.warnedCount) }} · 恢复 {{ formatNumber(row.restoredCount) }}</span>
              <span v-if="row.unrecoveredCount > 0" class="danger-text">未恢复 {{ formatNumber(row.unrecoveredCount) }}</span>
            </div>
            <div class="detail-hits">
              <div v-for="hit in row.hits" :key="hit.placeholder" class="detail-hit">
                <code>{{ hit.placeholder }}</code>
                <span class="kind-pill" :class="kindGroup(hit.kind)">{{ kindLabel(hit.kind) }}</span>
                <span class="action-tag" :class="hit.action">{{ actionLabel(hit.action) }}</span>
                <span class="hit-counts">请求 {{ hit.requestCount }} · 恢复 {{ hit.restoredCount }}</span>
                <button
                  type="button"
                  class="allowlist-chip"
                  :class="{ 'is-active': isAllowlisted(hit.placeholder) }"
                  :disabled="!settings || allowlistingKey === hit.placeholder.toLowerCase()"
                  @click="toggleAllowlist(hit.placeholder)"
                >
                  {{ isAllowlisted(hit.placeholder) ? '已加白' : '从不脱敏' }}
                </button>
              </div>
            </div>
            <div v-if="row.redactionComparisonAvailable" class="redaction-comparison">
              <p class="muted small">可查看 Prism 收到的请求与脱敏后的内容；对比仅保存在内存，最长 30 分钟。</p>
              <button v-if="!redactionComparison" type="button" class="button subtle" :disabled="redactionComparisonLoading" @click="loadRedactionComparison(row)">
                {{ redactionComparisonLoading ? '读取对比内容…' : redactionComparisonError ? '重试查看对比' : '查看脱敏前后对比' }}
              </button>
              <p v-if="redactionComparisonError" class="small" role="alert">{{ redactionComparisonError }}</p>
              <RedactionBodyComparisonPanel v-if="redactionComparison" :comparison="redactionComparison" />
            </div>
            <p v-else class="muted small">该请求的脱敏前后对比已过期或不可用（仅保留最近 32 条、30 分钟）。</p>
          </div>
        </div>
      </div>

      <div v-else class="value-list">
        <div v-for="row in values" :key="row.placeholder" class="value-row">
          <code class="value-placeholder">{{ row.placeholder }}</code>
          <span class="kind-pill" :class="kindGroup(row.kind)">{{ kindLabel(row.kind) }}</span>
          <span class="value-count">命中 {{ formatNumber(row.count) }}</span>
          <span class="value-restored">恢复 {{ formatNumber(row.restoredCount) }}</span>
          <span class="value-time">{{ formatTime(row.lastSeenAt, { style: 'short' }) }}</span>
          <button
            type="button"
            class="allowlist-chip"
            :class="{ 'is-active': isAllowlisted(row.placeholder) }"
            :disabled="!settings || allowlistingKey === row.placeholder.toLowerCase()"
            @click="toggleAllowlist(row.placeholder)"
          >
            {{ isAllowlisted(row.placeholder) ? '已加白' : '从不脱敏' }}
          </button>
        </div>
      </div>
      <CursorLoadMore
        v-if="tab === 'requests' && !loading && !listLoading"
        :loaded="requests.length"
        :has-more="hasMoreRequests"
        :loading-more="loadingMore"
        :page-size="requestPageSize"
        @load-more="loadCurrentList(true)"
        @page-size-change="setRequestPageSize"
      />
    </div>

    <RedactionSettingsModal
      v-if="showSettings && settings"
      :settings="settings"
      @close="showSettings = false"
      @saved="onSettingsSaved"
    />
  </section>
</template>

<style scoped>
.redaction-page {
  display: grid;
  gap: 18px;
}

.error-panel {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 16px;
}

.error-panel div {
  flex: 1;
  min-width: 0;
}

.error-panel strong {
  display: block;
  margin-bottom: 2px;
}

.error-panel p {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
}

.redaction-hero {
  display: grid;
  grid-template-columns: minmax(0, 1.05fr) minmax(300px, 0.95fr);
  gap: 24px;
  padding: 24px 26px;
}

.hero-copy {
  min-width: 0;
}

.hero-kicker {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--muted);
  font-size: 13px;
  font-weight: 600;
}

.hero-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 9px;
  color: var(--brand);
  background: var(--brand-soft);
}

.status-pill {
  margin-left: 4px;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 650;
  color: var(--muted);
  background: color-mix(in srgb, var(--muted) 12%, transparent);
}

.status-pill.is-on {
  color: var(--success);
  background: var(--success-soft);
}

.hero-number {
  margin-top: 14px;
  font-size: clamp(38px, 6vw, 56px);
  line-height: 1;
  font-weight: 760;
  letter-spacing: -0.04em;
  font-variant-numeric: tabular-nums;
  color: var(--ink);
}

.hero-number-label {
  margin-top: 8px;
  color: var(--ink-soft);
  font-size: 14px;
  font-weight: 600;
}

.hero-number-label span {
  color: var(--muted);
  font-weight: 450;
}

.hero-metrics {
  display: flex;
  flex-wrap: wrap;
  gap: 20px;
  margin-top: 22px;
  padding-top: 16px;
  border-top: 1px solid var(--glass-line);
}

.hero-metrics div {
  display: grid;
  gap: 2px;
  min-width: 72px;
}

.hero-metrics strong {
  font-size: 17px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--ink);
}

.hero-metrics strong.is-danger,
.danger-text {
  color: var(--danger);
}

.hero-metrics span {
  color: var(--muted);
  font-size: 12px;
}

.hero-side {
  display: grid;
  align-content: start;
  gap: 14px;
  min-width: 0;
}

.hero-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
}

.range-tabs {
  display: inline-flex;
  justify-self: end;
  padding: 3px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
}

.range-tabs button {
  padding: 5px 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 12px;
  cursor: pointer;
}

.range-tabs button.active {
  background: var(--panel);
  color: var(--ink);
  font-weight: 650;
  box-shadow: var(--shadow-soft);
}

.daily-chart {
  display: grid;
  gap: 6px;
}

.daily-bars {
  display: flex;
  align-items: flex-end;
  gap: 3px;
  height: 72px;
  padding: 8px 10px 6px;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: linear-gradient(180deg, color-mix(in srgb, var(--brand) 7%, transparent), transparent);
}

.daily-bar {
  display: flex;
  flex: 1;
  align-items: flex-end;
  height: 100%;
  min-width: 3px;
}

.daily-bar span {
  display: block;
  width: 100%;
  min-height: 3px;
  border-radius: 4px 4px 1px 1px;
  background: linear-gradient(180deg, var(--brand), color-mix(in srgb, var(--brand) 48%, transparent));
  transition: filter 0.14s ease, opacity 0.14s ease;
}

.daily-bar:hover span {
  filter: brightness(1.12);
}

.daily-axis {
  display: flex;
  justify-content: space-between;
  color: var(--muted);
  font-size: 11px;
}

.kind-summary {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 6px;
}

.redaction-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.35fr) minmax(260px, 0.65fr);
  gap: 18px;
}

.preview-panel,
.config-summary,
.redaction-list {
  display: grid;
  align-content: start;
  gap: 14px;
  padding: 18px 20px;
}

.section-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.section-head h2 {
  margin: 0 0 4px;
  font-size: 15px;
  font-weight: 680;
}

.section-head p {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.55;
}

.preview-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.blocked-note {
  color: var(--danger);
  font-size: 12px;
}

.preview-result {
  display: grid;
  gap: 10px;
}

.preview-block {
  display: grid;
  gap: 5px;
}

.preview-label {
  color: var(--muted);
  font-size: 11px;
  font-weight: 650;
  letter-spacing: 0.02em;
}

.preview-block pre {
  margin: 0;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  color: var(--ink-soft);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.preview-hits {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.preview-hit-item {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.allowlist-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border: 1px solid var(--glass-line);
  border-radius: 999px;
  background: var(--glass-field);
  color: var(--ink-soft);
  font-size: 11px;
  line-height: 1.5;
  cursor: pointer;
  white-space: nowrap;
}

.allowlist-chip:hover:not(:disabled) {
  border-color: color-mix(in srgb, var(--brand) 38%, var(--glass-line));
  color: var(--brand-deep);
}

.allowlist-chip.is-active {
  border-color: color-mix(in srgb, var(--success) 38%, var(--glass-line));
  background: var(--success-soft);
  color: var(--success);
}

.allowlist-chip:disabled {
  opacity: 0.55;
  cursor: default;
}

.allowlist-chip-sample {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.summary-list {
  display: grid;
  gap: 0;
  margin: 0;
}

.summary-list div {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px solid var(--glass-line);
}

.summary-list div:last-child {
  border-bottom: 0;
}

.summary-list dt {
  color: var(--muted);
  font-size: 12px;
}

.summary-list dd {
  margin: 0;
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
  text-align: right;
}

.privacy-note {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  color: var(--muted);
  font-size: 12px;
  line-height: 1.55;
}

.list-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.list-tabs {
  display: inline-flex;
  gap: 4px;
  padding: 3px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
}

.list-tabs button {
  padding: 6px 12px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.list-tabs button.active {
  background: var(--panel);
  color: var(--ink);
  box-shadow: var(--shadow-soft);
}

.list-filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.list-filters select,
.search-box input {
  height: 32px;
  padding: 0 10px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--glass-field);
  color: var(--ink);
  font-size: 12px;
  outline: none;
}

.list-filters select:focus,
.search-box input:focus {
  border-color: var(--brand);
}

.search-box {
  display: flex;
  align-items: center;
  gap: 6px;
  padding-left: 9px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--glass-field);
  color: var(--muted);
}

.search-box input {
  width: 190px;
  border: 0;
  background: transparent;
  padding-left: 0;
}

.list-empty {
  display: grid;
  justify-items: center;
  gap: 6px;
  padding: 32px 16px;
  color: var(--muted);
  font-size: 12px;
  text-align: center;
}

.list-empty strong {
  color: var(--ink-soft);
  font-size: 13px;
}

.request-list,
.value-list {
  display: grid;
  gap: 8px;
}

.request-item {
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
  overflow: hidden;
}

.request-item.expanded {
  border-color: var(--line-strong);
}

.request-row {
  display: grid;
  grid-template-columns: minmax(0, 1.5fr) minmax(0, 1fr) auto auto;
  align-items: center;
  gap: 12px;
  width: 100%;
  padding: 11px 12px;
  border: 0;
  background: transparent;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.request-row:hover {
  background: color-mix(in srgb, var(--brand) 5%, transparent);
}

.request-main {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
  min-width: 0;
}

.request-time {
  color: var(--muted);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.request-route {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  color: var(--ink-soft);
  font-size: 12px;
  font-weight: 600;
}

.request-client,
.request-model {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.request-model {
  color: var(--ink);
}

.protocol-badge {
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--brand-soft);
  color: var(--brand-deep);
  font-size: 10px;
  font-weight: 650;
  white-space: nowrap;
}

.blocked-badge {
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 10px;
  font-weight: 650;
}

.request-kinds {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 5px;
}

.request-count {
  display: grid;
  justify-items: end;
  gap: 1px;
  min-width: 56px;
}

.request-count strong {
  font-size: 15px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.request-count small {
  color: var(--muted);
  font-size: 10px;
}

.request-chevron {
  color: var(--muted);
  transition: transform 0.16s ease;
}

.request-item.expanded .request-chevron {
  transform: rotate(180deg);
}

.request-detail {
  display: grid;
  gap: 8px;
  padding: 0 12px 12px;
  border-top: 1px dashed var(--glass-line);
}

.redaction-comparison {
  display: grid;
  gap: 8px;
  margin-top: 4px;
}

.detail-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  padding-top: 10px;
  color: var(--muted);
  font-size: 11px;
}

.detail-meta code,
.detail-hit code,
.value-placeholder {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.detail-hits {
  display: grid;
  gap: 6px;
}

.detail-hit {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 7px 9px;
  border-radius: 8px;
  background: color-mix(in srgb, var(--panel) 70%, transparent);
  font-size: 12px;
}

.detail-hit code {
  color: var(--ink);
  font-size: 11px;
  word-break: break-all;
}

.hit-counts {
  margin-left: auto;
  color: var(--muted);
  font-size: 11px;
}

.action-tag {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--info-soft);
  color: var(--info);
  font-size: 10px;
  font-weight: 650;
}

.action-tag.warn {
  background: var(--warning-soft);
  color: var(--warning);
}

.action-tag.block {
  background: var(--danger-soft);
  color: var(--danger);
}

.value-row {
  display: grid;
  grid-template-columns: minmax(180px, 1.6fr) auto auto auto auto auto;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  font-size: 12px;
}

.value-placeholder {
  color: var(--ink);
  font-size: 12px;
  overflow-wrap: anywhere;
}

.value-count,
.value-restored,
.value-time {
  color: var(--muted);
  font-size: 11px;
  white-space: nowrap;
}

.kind-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 650;
  white-space: nowrap;
}

.kind-pill.secret {
  background: var(--brand-soft);
  color: var(--brand-deep);
}

.kind-pill.personal {
  background: var(--success-soft);
  color: var(--success);
}

.kind-pill.custom {
  background: var(--reasoning-soft);
  color: var(--reasoning);
}

.more-kinds {
  color: var(--muted);
  font-size: 10px;
  font-weight: 600;
}

.muted-copy {
  color: var(--muted);
  font-size: 12px;
}

@media (max-width: 980px) {
  .redaction-hero,
  .redaction-grid {
    grid-template-columns: 1fr;
  }

  .hero-actions,
  .range-tabs,
  .kind-summary {
    justify-self: start;
    justify-content: flex-start;
  }

  .hero-actions {
    justify-content: flex-start;
  }
}

@media (max-width: 720px) {
  .redaction-hero {
    padding: 18px 16px;
  }

  .preview-panel,
  .config-summary,
  .redaction-list {
    padding: 16px;
  }

  .request-row {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 8px;
  }

  .request-kinds {
    grid-column: 1 / -1;
    justify-content: flex-start;
    order: 3;
  }

  .request-chevron {
    display: none;
  }

  .value-row {
    grid-template-columns: 1fr auto;
  }

  .value-placeholder {
    grid-column: 1 / -1;
  }

  .value-time {
    grid-column: 1 / -1;
  }

  .list-filters {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    width: 100%;
    gap: 8px;
  }

  .list-filters select {
    width: 100%;
    min-width: 0;
    height: 40px;
    font-size: 14px;
  }

  .list-filters .search-box {
    grid-column: 1 / -1;
    width: 100%;
    min-height: 40px;
  }

  .list-filters .search-box input {
    flex: 1 1 auto;
    width: 0;
    min-width: 0;
    height: 40px;
    font-size: 16px;
  }

  .list-filters > .button {
    grid-column: 1 / -1;
    justify-self: end;
    min-height: 38px;
  }
}

@media (prefers-reduced-transparency: reduce) {
  .redaction-hero,
  .preview-panel,
  .config-summary,
  .redaction-list,
  .request-item,
  .value-row,
  .privacy-note {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>
