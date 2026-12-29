<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, onUnmounted, reactive, ref } from 'vue'
import { api } from '../api'
import type {
  EgressPoolEntry,
  ProxyBinding,
  KeyAutoDisableSettingsResponse,
  ModelTestSettings,
  UpstreamModelSyncSettings,
  SystemPromptSettings,
  NotificationSettings,
  RetentionPolicy,
  UpstreamRequestSettings,
  WebSearchApiKeySource,
  WebSearchSettings,
} from '../types/api'
import { formatTime } from '../utils/format'
import { countUpstreamOverrides } from '../utils/systemConfig'
import { clearAllUpstreamModelCache } from '../upstreamModelCache'
import Icon from './Icon.vue'
import RuntimeStatusPanel from './RuntimeStatusPanel.vue'

const EgressProxyPoolModal = defineAsyncComponent(() => import('./EgressProxyPoolModal.vue'))
const KeyAutoDisableSettingsModal = defineAsyncComponent(() => import('./KeyAutoDisableSettingsModal.vue'))
const ModelTestSettingsModal = defineAsyncComponent(() => import('./ModelTestSettingsModal.vue'))
const ModelSyncSettingsModal = defineAsyncComponent(() => import('./ModelSyncSettingsModal.vue'))
const NotificationSettingsModal = defineAsyncComponent(() => import('./NotificationSettingsModal.vue'))
const RetentionSettingsModal = defineAsyncComponent(() => import('./RetentionSettingsModal.vue'))
const UpstreamRequestSettingsModal = defineAsyncComponent(() => import('./UpstreamRequestSettingsModal.vue'))
const WebSearchSettingsModal = defineAsyncComponent(() => import('./WebSearchSettingsModal.vue'))

const emit = defineEmits<{ (event: 'edit-binding', binding: ProxyBinding): void }>()
const runtimePanel = ref<InstanceType<typeof RuntimeStatusPanel> | null>(null)
const refreshing = ref(false)

const cards = reactive({
  modelTest: { loading: true, error: '', data: null as ModelTestSettings | null },
  modelSync: { loading: true, error: '', data: null as UpstreamModelSyncSettings | null },
  upstream: { loading: true, error: '', data: null as UpstreamRequestSettings | null },
  systemPrompt: { loading: true, error: '', data: null as SystemPromptSettings | null },
  webSearch: { loading: true, error: '', data: null as WebSearchSettings | null },
  egressPool: { loading: true, error: '', data: null as EgressPoolEntry[] | null },
  autoDisable: { loading: true, error: '', data: null as KeyAutoDisableSettingsResponse | null },
  notification: { loading: true, error: '', data: null as NotificationSettings | null },
  retention: { loading: true, error: '', data: null as RetentionPolicy | null },
})

const showModelTest = ref(false)
const showModelSync = ref(false)
const showUpstream = ref(false)
const showWebSearch = ref(false)
const showProxyPool = ref(false)
const showAutoDisable = ref(false)
const showNotification = ref(false)
const showRetention = ref(false)
let disposed = false
onUnmounted(() => { disposed = true })

type SettingRowGroup = 'request' | 'channel' | 'ops'

interface SettingRow {
  id: string
  title: string
  description: string
  icon: string
  group: SettingRowGroup
  loading: boolean
  error: string
  value: string
  valueTitle: string
  meta: string
  alert: string
  tone?: 'success' | 'muted' | 'info'
  onAction: () => void
  onRetry: () => void
}

function errorMessage(cause: unknown): string {
  return cause instanceof Error && cause.message ? cause.message : String(cause)
}

async function loadModelTest() {
  cards.modelTest.loading = true
  cards.modelTest.error = ''
  try {
    cards.modelTest.data = await api.getModelTestSettings()
  } catch (cause) {
    cards.modelTest.error = errorMessage(cause)
  } finally {
    cards.modelTest.loading = false
  }
}

async function loadModelSync() {
  cards.modelSync.loading = true
  cards.modelSync.error = ''
  try {
    cards.modelSync.data = await api.getUpstreamModelSyncSettings()
  } catch (cause) {
    cards.modelSync.error = errorMessage(cause)
  } finally {
    cards.modelSync.loading = false
  }
}

async function loadUpstream() {
  cards.upstream.loading = true
  cards.upstream.error = ''
  try {
    cards.upstream.data = await api.getUpstreamRequestSettings()
  } catch (cause) {
    cards.upstream.error = errorMessage(cause)
  } finally {
    cards.upstream.loading = false
  }
}

async function loadWebSearch() {
  cards.webSearch.loading = true
  cards.webSearch.error = ''
  try {
    cards.webSearch.data = await api.getWebSearchSettings()
  } catch (cause) {
    cards.webSearch.error = errorMessage(cause)
  } finally {
    cards.webSearch.loading = false
  }
}

let egressPoolRequestId = 0

async function loadEgressPool() {
  const requestId = ++egressPoolRequestId
  cards.egressPool.loading = true
  cards.egressPool.error = ''
  try {
    const data = await api.listEgressProxies(true)
    if (requestId !== egressPoolRequestId) return
    cards.egressPool.data = data
  } catch (cause) {
    if (requestId !== egressPoolRequestId) return
    cards.egressPool.error = errorMessage(cause)
  } finally {
    if (requestId === egressPoolRequestId) {
      cards.egressPool.loading = false
    }
  }
}

async function loadSystemPrompt() {
  cards.systemPrompt.loading = true
  cards.systemPrompt.error = ''
  try {
    cards.systemPrompt.data = await api.getSystemPromptSettings()
  } catch (cause) {
    cards.systemPrompt.error = errorMessage(cause)
  } finally {
    cards.systemPrompt.loading = false
  }
}

async function loadAutoDisable() {
  cards.autoDisable.loading = true
  cards.autoDisable.error = ''
  try {
    cards.autoDisable.data = await api.getKeyAutoDisableSettings()
  } catch (cause) {
    cards.autoDisable.error = errorMessage(cause)
  } finally {
    cards.autoDisable.loading = false
  }
}

async function loadNotification() {
  cards.notification.loading = true
  cards.notification.error = ''
  try {
    cards.notification.data = await api.getNotificationSettings()
  } catch (cause) {
    cards.notification.error = errorMessage(cause)
  } finally {
    cards.notification.loading = false
  }
}

async function loadRetention() {
  cards.retention.loading = true
  cards.retention.error = ''
  try {
    cards.retention.data = await api.getRetentionPolicy()
  } catch (cause) {
    cards.retention.error = errorMessage(cause)
  } finally {
    cards.retention.loading = false
  }
}

async function loadAll(refresh = false) {
  if (refresh) refreshing.value = true
  await Promise.allSettled([
    refresh && runtimePanel.value?.refresh(),
    loadModelTest(),
    loadModelSync(),
    loadUpstream(),
    loadSystemPrompt(),
    loadWebSearch(),
    loadEgressPool(),
    loadAutoDisable(),
    loadNotification(),
    loadRetention(),
  ])
  refreshing.value = false
}

function updatedLabel(timestamp: number): string {
  return timestamp > 0 ? `更新于 ${formatTime(timestamp)}` : '使用默认设置'
}

function promptValue(prompt: string): string {
  const normalized = prompt.replace(/\s+/g, ' ').trim()
  if (!normalized) return '未设置默认提示词'
  return `“${normalized.length > 90 ? `${normalized.slice(0, 90)}…` : normalized}”`
}

function apiKeySourceLabel(source: WebSearchApiKeySource): string {
  if (source === 'settings') return '管理台'
  if (source === 'environment') return '环境变量'
  return '无'
}

function modelTestSummaryValue(settings: ModelTestSettings): string {
  const promptText = promptValue(settings.defaultPrompt)
  const disabled: string[] = []
  if (settings.iqTestEnabled === false || settings.iqTestAvailable === false) disabled.push('智商检测')
  if (settings.fingerprintTestEnabled === false || settings.fingerprintTestAvailable === false) disabled.push('指纹检测')
  return disabled.length ? `${promptText} · 已关闭：${disabled.join('、')}` : promptText
}

function retentionSummary(policy: RetentionPolicy): string {
  const days = `保留 ${policy.retentionDays} 天`
  if (!policy.cleanupEnabled) return `${days} · 自动清理已关闭`
  if (!policy.dailyCleanupTime) return `${days} · 按间隔清理`
  return `${days} · 每天 ${policy.dailyCleanupTime}（${policy.dailyCleanupTimezone}）清理`
}

const settingRows = computed<SettingRow[]>(() => {
  const modelTest = cards.modelTest
  const modelSync = cards.modelSync
  const upstream = cards.upstream
  const systemPrompt = cards.systemPrompt
  const webSearch = cards.webSearch
  const egressPool = cards.egressPool
  const autoDisable = cards.autoDisable
  const notification = cards.notification
  const retention = cards.retention
  return [
    {
      id: 'model-test',
      title: '模型测试',
      description: '全局默认测试提示词与检测开关',
      icon: 'models',
      group: 'request',
      loading: modelTest.loading,
      error: modelTest.error,
      value: modelTest.data ? modelTestSummaryValue(modelTest.data) : '',
      valueTitle: modelTest.data?.defaultPrompt ?? '',
      meta: modelTest.data ? updatedLabel(modelTest.data.updatedAt) : '',
      alert: '',
      tone: modelTest.data ? 'info' : undefined,
      onAction: () => { showModelTest.value = true },
      onRetry: loadModelTest,
    },
    {
      id: 'model-sync',
      title: '模型目录同步',
      description: '定时读取上游模型目录的 cron 计划',
      icon: 'refresh',
      group: 'channel',
      loading: modelSync.loading,
      error: modelSync.error,
      value: modelSync.data?.cronExpression ?? '',
      valueTitle: '五段式 cron：分 时 日 月 周',
      meta: modelSync.data ? updatedLabel(modelSync.data.updatedAt) : '',
      alert: '',
      tone: modelSync.data ? (modelSync.data.updatedAt > 0 ? 'info' : 'muted') : undefined,
      onAction: () => { showModelSync.value = true },
      onRetry: loadModelSync,
    },
    {
      id: 'upstream',
      title: '上游请求与系统提示词',
      description: '请求头预设、全局覆盖与系统提示词规则',
      icon: 'channels',
      group: 'request',
      loading: upstream.loading || systemPrompt.loading,
      error: upstream.error || systemPrompt.error,
      value: upstream.data && systemPrompt.data
        ? `${upstream.data.profiles.length} 个模板 · 覆盖 ${countUpstreamOverrides(upstream.data.overrides)} 项 · 提示词${systemPrompt.data.enabled ? '已启用' : '已关闭'}（${systemPrompt.data.rules.length} 条）`
        : '',
      valueTitle: '',
      meta: upstream.data && systemPrompt.data
        ? updatedLabel(Math.max(upstream.data.updatedAt, systemPrompt.data.updatedAt))
        : '',
      alert: upstream.data?.headerCatalog.lastError
        ? `最近刷新失败：${upstream.data.headerCatalog.lastError}`
        : '',
      tone: systemPrompt.data?.enabled
        ? 'success'
        : (upstream.data && (countUpstreamOverrides(upstream.data.overrides) > 0 || upstream.data.profiles.length > 0 || (systemPrompt.data?.rules.length ?? 0) > 0)
            ? 'info'
            : (upstream.data ? 'muted' : undefined)),
      onAction: () => { showUpstream.value = true },
      onRetry: () => {
        if (upstream.error) void loadUpstream()
        if (systemPrompt.error) void loadSystemPrompt()
      },
    },
    {
      id: 'web-search',
      title: 'Web 搜索',
      description: '内置 web_search 的搜索后端',
      icon: 'globe',
      group: 'request',
      loading: webSearch.loading,
      error: webSearch.error,
      value: webSearch.data
        ? `${webSearch.data.enabled ? '已启用' : '已关闭'} · ${webSearch.data.provider}`
        : '',
      valueTitle: '',
      meta: webSearch.data
        ? [
            webSearch.data.apiKeySet
              ? `密钥已配置（${apiKeySourceLabel(webSearch.data.apiKeySource)}）`
              : '密钥未配置',
            webSearch.data.source === 'settings'
              ? updatedLabel(webSearch.data.updatedAt)
              : '使用环境变量默认值',
          ].join(' · ')
        : '',
      alert: '',
      tone: webSearch.data ? (webSearch.data.enabled ? 'success' : 'muted') : undefined,
      onAction: () => { showWebSearch.value = true },
      onRetry: loadWebSearch,
    },
    {
      id: 'egress-pool',
      title: '出口代理池',
      description: '管理跨渠道共享出口代理及关联密钥，入池即可使用',
      icon: 'layers',
      group: 'channel',
      loading: egressPool.loading,
      error: egressPool.error,
      value: egressPool.data
        ? egressPool.data.length > 0
          ? `${egressPool.data.length} 个代理 · ${egressPool.data.reduce((total, item) => total + item.bindings.length, 0)} 个绑定密钥`
          : '尚未配置代理'
        : '',
      valueTitle: egressPool.data?.map(item => `${item.name} (${item.url})`).join('\n') || '',
      meta: egressPool.data
        ? (() => {
            const boundChannelCount = new Set(egressPool.data.flatMap(item => item.bindings.map(binding => binding.channelId))).size
            return boundChannelCount > 0 ? `已关联 ${boundChannelCount} 个提供商 · HTTP / SOCKS5` : 'HTTP / SOCKS5'
          })()
        : 'HTTP / SOCKS5',
      alert: '',
      tone: egressPool.data ? (egressPool.data.length > 0 ? 'success' : 'muted') : undefined,
      onAction: () => { showProxyPool.value = true },
      onRetry: loadEgressPool,
    },
    {
      id: 'auto-disable',
      title: '密钥自动禁用',
      description: '渠道密钥失败保护规则',
      icon: 'shield',
      group: 'channel',
      loading: autoDisable.loading,
      error: autoDisable.error,
      value: autoDisable.data
        ? `${autoDisable.data.enabled ? '已启用' : '已关闭'} · ${autoDisable.data.rules.length} 条规则`
        : '',
      valueTitle: '',
      meta: autoDisable.data ? updatedLabel(autoDisable.data.updatedAt) : '',
      alert: '',
      tone: autoDisable.data ? (autoDisable.data.enabled ? 'success' : 'muted') : undefined,
      onAction: () => { showAutoDisable.value = true },
      onRetry: loadAutoDisable,
    },
    {
      id: 'notifications',
      title: '运行通知',
      description: '渠道、密钥及连续失败事件的通知目标',
      icon: 'bell',
      group: 'ops',
      loading: notification.loading,
      error: notification.error,
      value: notification.data
        ? `${notification.data.enabled ? '已启用' : '已关闭'} · ${notification.data.consecutiveFailureThreshold} 次连续失败阈值`
        : '',
      valueTitle: '',
      meta: notification.data ? updatedLabel(notification.data.updatedAt) : '',
      alert: '',
      tone: notification.data ? (notification.data.enabled ? 'success' : 'muted') : undefined,
      onAction: () => { showNotification.value = true },
      onRetry: loadNotification,
    },
    {
      id: 'retention',
      title: '请求日志',
      description: '请求正文记录与过期日志清理',
      icon: 'logs',
      group: 'ops',
      loading: retention.loading,
      error: retention.error,
      value: retention.data ? retentionSummary(retention.data) : '',
      valueTitle: '',
      meta: retention.data
        ? `正文记录${retention.data.requestBodyLoggingEnabled ? '已开启' : '已关闭'} · 保存上限 ${retention.data.requestBodyLogLimitKiB} KiB`
        : '',
      alert: '',
      tone: retention.data ? (retention.data.cleanupEnabled ? 'success' : 'muted') : undefined,
      onAction: () => { showRetention.value = true },
      onRetry: loadRetention,
    },
  ]
})

const settingGroups = computed(() => {
  const groups: { id: SettingRowGroup; title: string; rows: SettingRow[] }[] = [
    { id: 'request', title: '请求与模型', rows: [] },
    { id: 'channel', title: '渠道与密钥', rows: [] },
    { id: 'ops', title: '运维监控', rows: [] },
  ]
  for (const row of settingRows.value) {
    groups.find(group => group.id === row.group)?.rows.push(row)
  }
  return groups
})

function openRow(row: SettingRow) {
  if (row.error) {
    row.onRetry()
    return
  }
  if (row.loading) return
  row.onAction()
}

function onUpstreamSaved() {
  clearAllUpstreamModelCache()
  void Promise.allSettled([loadUpstream(), loadSystemPrompt()])
}

onMounted(() => { void loadAll() })
</script>

<template>
  <section class="page-stack system-config-page">
    <div class="section-head system-config-head">
      <p class="system-config-lead">按模块管理全局运行策略，编辑后即时生效。</p>
      <button
        type="button" class="button ghost" :disabled="refreshing"
        title="重新读取全局设置"
        @click="loadAll(true)"
      >
        <Icon name="refresh" :size="15" />
        {{ refreshing ? '刷新中…' : '刷新' }}
      </button>
    </div>

    <RuntimeStatusPanel ref="runtimePanel" />

    <div v-for="group in settingGroups" :key="group.id" class="panel system-config-group">
      <div class="system-config-group-head">
        <h2>{{ group.title }}</h2>
        <span>{{ group.rows.length }} 个模块</span>
      </div>
      <div class="system-config-grid">
        <div v-for="row in group.rows" :key="row.id" class="system-config-setting">
          <button
            type="button"
            class="system-config-setting-trigger"
            :disabled="row.loading"
            :aria-label="`${row.error ? '重新加载' : '编辑'}：${row.title}`"
            @click="openRow(row)"
          ></button>
          <div class="system-config-card-head">
            <span class="system-config-icon">
              <Icon :name="row.icon" :size="18" />
            </span>
            <div class="system-config-setting-copy">
              <h3>{{ row.title }}</h3>
              <p>{{ row.description }}</p>
            </div>
            <div class="system-config-setting-action">
              <button v-if="row.error" type="button" class="button ghost mini" @click="row.onRetry">重新加载</button>
              <button
                v-else
                type="button" class="button ghost mini" :disabled="row.loading"
                @click="row.onAction"
              >
                <Icon name="edit" :size="13" />
                编辑
              </button>
            </div>
          </div>
          <div class="system-config-setting-state">
            <span v-if="row.error" class="text-danger" role="alert">{{ row.error }}</span>
            <span v-else-if="row.loading" class="system-config-setting-muted">加载中…</span>
            <template v-else>
              <div class="system-config-state-main">
                <span v-if="row.tone" class="system-config-dot" :class="'is-' + row.tone" aria-hidden="true"></span>
                <strong :title="row.valueTitle || undefined">{{ row.value }}</strong>
              </div>
              <small v-if="row.meta">{{ row.meta }}</small>
              <small v-if="row.alert" class="text-danger">{{ row.alert }}</small>
            </template>
          </div>
        </div>
      </div>
    </div>

    <p class="system-config-footnote">
      部署级环境变量不在管理台展示，请通过部署配置调整，重启网关后生效。
    </p>

    <ModelTestSettingsModal v-if="showModelTest" @close="showModelTest = false" @saved="loadModelTest" />
    <ModelSyncSettingsModal v-if="showModelSync" @close="showModelSync = false" @saved="loadModelSync" />
    <UpstreamRequestSettingsModal v-if="showUpstream" @close="showUpstream = false" @saved="onUpstreamSaved" />
    <WebSearchSettingsModal v-if="showWebSearch" @close="showWebSearch = false" @saved="loadWebSearch" />
    <EgressProxyPoolModal
      v-if="showProxyPool"
      @close="showProxyPool = false"
      @edit-binding="emit('edit-binding', $event)"
      @changed="loadEgressPool"
    />
    <KeyAutoDisableSettingsModal v-if="showAutoDisable" @close="showAutoDisable = false" @saved="loadAutoDisable" />
    <NotificationSettingsModal
      v-if="showNotification"
      @close="showNotification = false"
      @saved="loadNotification"
    />
    <RetentionSettingsModal
      v-if="showRetention && cards.retention.data"
      :policy="cards.retention.data"
      @close="showRetention = false"
      @saved="loadRetention"
    />
  </section>
</template>

<style scoped>
.system-config-head {
  align-items: center;
}

.system-config-lead {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
}

.system-config-group {
  display: grid;
  gap: 14px;
  padding: 18px 20px 20px;
}

.system-config-group-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
}

.system-config-group-head h2 {
  margin: 0;
  font-size: 13px;
  font-weight: 650;
  letter-spacing: .02em;
}

.system-config-group-head span {
  color: var(--muted);
  font-size: 11px;
}

.system-config-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.system-config-setting {
  position: relative;
  display: grid;
  gap: 10px;
  padding: 15px 16px;
  border: 1px solid var(--glass-line);
  border-radius: var(--radius-md);
  background: var(--glass-field);
  box-shadow: var(--glass-inset);
  cursor: pointer;
  transition: background .15s ease, border-color .15s ease, box-shadow .15s ease, transform .1s ease;
}

.system-config-setting:hover {
  background: var(--glass-field-strong);
  border-color: color-mix(in srgb, var(--brand) 28%, var(--glass-line));
  box-shadow: var(--shadow-soft), var(--glass-inset);
}

.system-config-setting:active {
  transform: scale(0.992);
}

.system-config-setting-trigger {
  position: absolute;
  inset: 0;
  padding: 0;
  border: 0;
  border-radius: inherit;
  background: transparent;
  cursor: pointer;
}

.system-config-setting-trigger:focus-visible {
  outline: 2px solid var(--brand);
  outline-offset: 2px;
}

.system-config-setting-trigger:disabled {
  cursor: default;
}

.system-config-card-head {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.system-config-icon {
  display: grid;
  width: 38px;
  height: 38px;
  flex: 0 0 auto;
  place-items: center;
  border: 1px solid color-mix(in srgb, var(--brand) 16%, var(--glass-border));
  border-radius: 11px;
  background: linear-gradient(145deg, color-mix(in srgb, var(--brand) 16%, transparent), color-mix(in srgb, var(--brand) 6%, transparent));
  color: var(--brand-deep);
  box-shadow: var(--glass-inset);
}

[data-theme="dark"] .system-config-icon {
  color: var(--brand);
}

.system-config-setting-copy {
  flex: 1 1 auto;
  min-width: 0;
}

.system-config-setting-state {
  min-width: 0;
}

.system-config-setting-copy h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 650;
  letter-spacing: -0.01em;
}

.system-config-setting-copy p {
  margin: 3px 0 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}

.system-config-setting-state {
  display: grid;
  gap: 3px;
  padding-left: 48px;
}

.system-config-state-main {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.system-config-dot {
  width: 7px;
  height: 7px;
  flex: 0 0 7px;
  border-radius: 50%;
  background: var(--line-strong);
}

.system-config-dot.is-success {
  background: var(--success-fill);
  box-shadow: 0 0 0 3px var(--success-soft);
}

.system-config-dot.is-info {
  background: var(--brand);
  box-shadow: 0 0 0 3px var(--info-soft);
}

.system-config-dot.is-muted {
  background: var(--muted);
  opacity: .55;
}

.system-config-state-main strong,
.system-config-setting-state strong {
  display: block;
  min-width: 0;
  flex: 1 1 auto;
  overflow: hidden;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.5;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.system-config-setting-state small {
  color: var(--muted);
  font-size: 11px;
  line-height: 1.5;
}

.system-config-setting-state .text-danger {
  overflow-wrap: anywhere;
  font-size: 12px;
  line-height: 1.55;
}

.system-config-setting-muted {
  color: var(--muted);
  font-size: 12px;
}

.system-config-setting-action {
  position: relative;
  z-index: 1;
  display: flex;
  justify-content: flex-end;
  flex: 0 0 auto;
}

.system-config-setting-action .button {
  min-height: 32px;
}

.system-config-footnote {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
}

@media (max-width: 900px) {
  .system-config-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .system-config-head {
    flex-direction: row;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
  }

  .system-config-head .button {
    width: auto;
    flex: 0 0 auto;
    min-height: 36px;
  }

  .system-config-group {
    padding: 14px 14px 16px;
  }

  .system-config-setting {
    gap: 8px;
    padding: 13px 14px;
  }

  .system-config-setting-state {
    padding-left: 0;
  }

  .system-config-state-main {
    align-items: flex-start;
  }

  .system-config-dot {
    margin-top: 6px;
  }

  .system-config-setting-action .button {
    min-height: 38px;
  }

  .system-config-setting-state strong {
    white-space: normal;
  }
}
</style>
