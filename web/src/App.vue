<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from './api'
import type { HealthLogFilter, MeResponse, ModelRouteEditTarget, ProxyBinding, RetentionPolicy } from './types/api'
import { useAdminNavigation, type ViewState } from './composables/useAdminNavigation'
import { logViewState, type LogPosition } from './utils/requestLogQuery'
import GatewayStatus from './components/GatewayStatus.vue'
import CopyButton from './components/CopyButton.vue'
import Icon from './components/Icon.vue'
import ToastStack from './components/ToastStack.vue'
import LoginView from './components/LoginView.vue'
import ThemeToggle from './components/ThemeToggle.vue'
import InfoPopover from './components/InfoPopover.vue'

const importChannelsView = () => import('./components/ChannelsView.vue')
const preloadChannelsView = () => importChannelsView().catch(() => null)
let channelsPreload: ReturnType<typeof preloadChannelsView> | undefined
const ChannelsView = defineAsyncComponent(async () => (await channelsPreload) ?? importChannelsView())
const ModelRoutesView = defineAsyncComponent(() => import('./components/ModelRoutesView.vue'))
const ModelRouteLiveView = defineAsyncComponent(() => import('./components/ModelRouteLiveView.vue'))
const ClientKeysView = defineAsyncComponent(() => import('./components/ClientKeysView.vue'))
const LogsView = defineAsyncComponent(() => import('./components/LogsView.vue'))
const UsageReportsView = defineAsyncComponent(() => import('./components/UsageReportsView.vue'))
const AdminAuditLogsView = defineAsyncComponent(() => import('./components/AdminAuditLogsView.vue'))
const SystemSettingsView = defineAsyncComponent(() => import('./components/SystemSettingsView.vue'))
const AccountSettingsModal = defineAsyncComponent(() => import('./components/AccountSettingsModal.vue'))

const navGroups = [
  {
    id: 'routing',
    label: '接入与路由',
    items: [
      { id: 'channels', label: '提供商', icon: 'channels' },
      { id: 'model-routes', label: '模型路由', icon: 'list' },
      { id: 'live-routing', label: '实时路由', icon: 'activity' },
    ],
  },
  {
    id: 'security',
    label: '访问与安全',
    items: [
      { id: 'client-keys', label: '调用方密钥', icon: 'keys' },
      { id: 'audit-logs', label: '操作审计', icon: 'shield' },
    ],
  },
  {
    id: 'ops',
    label: '观测与配置',
    items: [
      { id: 'logs', label: '请求日志', icon: 'logs' },
      { id: 'usage-reports', label: '用量报表', icon: 'chart' },
      { id: 'system-config', label: '系统配置', icon: 'settings' },
    ],
  },
] as const

const primaryMobileTabs = [
  { id: 'channels', label: '提供商', icon: 'channels' },
  { id: 'model-routes', label: '路由', icon: 'list' },
  { id: 'logs', label: '日志', icon: 'logs' },
  { id: 'usage-reports', label: '报表', icon: 'chart' },
] as const

const secondaryMobileViews = new Set(['live-routing', 'client-keys', 'audit-logs', 'system-config'])

const meta = {
  channels: {
    title: '提供商',
    desc: '统一管理 API 接入点，集中维护密钥、模型映射、单价与健康度。',
  },
  'model-routes': {
    title: '模型路由',
    desc: '模型候选池由渠道映射和密钥授权自动生成；可设置最多 3 个首选渠道、按模型调整密钥权重或禁用，并查看评分与实际路由过程。',
  },
  'live-routing': {
    title: '实时路由',
    desc: '实时查看网关正在做的路由决定：请求从调用方进入，经模型路由选择凭据，再到上游尝试、故障切换与恢复。',
  },
  'client-keys': {
    title: '调用方密钥',
    desc: '调用方凭据只在创建或轮换时显示一次，请立即保存。服务端仅保存 SHA-256 哈希与展示前缀。',
  },
  logs: {
    title: '请求日志',
    desc: '查看请求元数据、路由、用量与失败详情。失败正文会截断脱敏保存。',
  },
  'usage-reports': {
    title: '用量报表',
    desc: '查看请求、token、费用、延迟与故障转移趋势，并按密钥、渠道和模型分析。',
  },
  'audit-logs': {
    title: '操作审计',
    desc: '记录写操作与密钥自动禁用，仅追加、不可修改或删除。名称使用事件快照，不保存请求正文。',
  },
  'system-config': {
    title: '系统配置',
    desc: '集中管理模型测试、上游请求、密钥自动禁用与请求日志清理等全局设置，保存后立即生效。',
  },
}

const booting = ref(true)
const user = ref<MeResponse | null>(null)
const { view, initialState, navigation, currentLink, limitedLink, selectView, saveState, reset } = useAdminNavigation<keyof typeof meta>(meta, 'channels', canLeaveCurrentView, () => {
  pendingBinding.value = null
  if (!user.value || (view.value !== 'channels' && view.value !== 'model-routes')) returnModelId.value = undefined
  healthId.value = ''
  closeNav()
})
const collapsed = ref(false)
const narrow = ref(false)
let narrowScreen: MediaQueryList | undefined
function syncWidth() { narrow.value = Boolean(narrowScreen?.matches) }
function toggleSidebar() {
  collapsed.value = !collapsed.value
  try { localStorage.setItem('prism-llm.sidebar.collapsed', String(collapsed.value)) } catch { /* 会话内生效 */ }
}
const navOpen = ref(false)
const sidebarEl = ref<HTMLElement | null>(null)
let navTriggerEl: HTMLElement | null = null
const accountOpen = ref(false)
const loggingOut = ref(false)
const modelRoutesView = ref<InstanceType<typeof ModelRoutesView> | null>(null)
const channelsView = ref<InstanceType<typeof ChannelsView> | null>(null)
const clientKeysView = ref<InstanceType<typeof ClientKeysView> | null>(null)
const pendingBinding = ref<ProxyBinding | ModelRouteEditTarget | null>(null)
const returnModelId = ref<string>()
const healthId = ref('')
let lastLogs: LogPosition | undefined
const resume = computed(() => {
  const state = initialState.value
  if (!lastLogs) return
  const previous = lastLogs.state
  if (Object.keys(state).length === Object.keys(previous).length && Object.entries(state).every(([key, value]) => previous[key] === value)) return lastLogs
})
function rememberLogs(position: LogPosition) {
  if (user.value) lastLogs = position
}
watch(user, account => { if (!account) lastLogs = undefined })
const reportState = ref<ViewState | null>(null)
watch([view, initialState, user], ([page, state, account]) => {
  if (!account) reportState.value = null
  else if (page === 'usage-reports') reportState.value = state
})
const retention = ref<RetentionPolicy | null>(null)
watch([view, user], ([page, account], _, onCleanup) => {
  retention.value = null
  if (!account || page !== 'logs') return
  let current = true
  onCleanup(() => { current = false })
  void api.getRetentionPolicy().then(policy => { if (current) retention.value = policy }).catch(() => {})
})
const retentionText = computed(() => {
  const policy = retention.value
  if (policy?.requestBodyLoggingEnabled == null) return '请求正文留存状态未知。'
  return policy.requestBodyLoggingEnabled ? '已启用请求正文留存，单条上限 ' + policy.requestBodyLogLimitKiB + ' KiB。' : '请求正文留存已关闭。'
})

function showHealthLogs(query: HealthLogFilter) {
  selectView('logs', logViewState({ from: query.from, to: query.to, failedAttemptChannel: query.channelId,
    attemptModel: query.model, attemptKeyId: query.keyId, attemptError: query.code, logId: query.logId }, 'custom', query.channelName))
}
function showReportLogs(query: { from: number; to: number; model?: string; channelId?: string; clientKeyId?: string; protocol?: string; errorCode?: string }) {
  const { model, ...filters } = query
  selectView('logs', logViewState({ ...filters, upstreamModel: model }, 'custom'))
}
function showChannelHealth(id: string) {
  selectView('channels')
  healthId.value = id
}
const currentMeta = computed(() => meta[view.value] || meta.channels)
const isDataView = computed(() => view.value === 'channels' || view.value === 'model-routes' || view.value === 'live-routing' || view.value === 'logs' || view.value === 'audit-logs')
/** 列表/分栏视图：固定视口框架 + 内部滚动，避免外层出现多余滚动条。 */
const isListView = computed(
  () =>
    isDataView.value ||
    view.value === 'client-keys',
)

async function restoreSession() {
  try {
    user.value = await api.me()
  } catch {
    user.value = null
  } finally {
    booting.value = false
  }
}

function canLeaveCurrentView(): boolean {
  if (view.value === 'model-routes') {
    if (modelRoutesView.value?.canLeave() === false) return false
    if (modelRoutesView.value?.hasUnsavedChanges() === true) {
      return window.confirm('首选渠道尚未保存，离开页面将丢弃修改。')
    }
  }
  if (view.value === 'channels' && channelsView.value?.canLeave() === false) return false
  if (view.value === 'client-keys' && clientKeysView.value?.canLeave?.() === false) return false
  return true
}

function onAuthenticated(authenticatedUser: MeResponse) {
  user.value = authenticatedUser
  accountOpen.value = false
}

function openNav(event: Event) {
  navTriggerEl = event.currentTarget instanceof HTMLElement ? event.currentTarget : null
  navOpen.value = true
}

function closeNav(restoreFocus = false) {
  if (!navOpen.value) return
  const shouldRestore = restoreFocus && Boolean(
    sidebarEl.value && document.activeElement instanceof Node && sidebarEl.value.contains(document.activeElement),
  )
  const trigger = navTriggerEl
  navTriggerEl = null
  navOpen.value = false
  if (shouldRestore && trigger?.isConnected) {
    trigger.focus()
  }
}

function editChannel(binding: ProxyBinding | ModelRouteEditTarget) {
  // 离开保护通过后才暂存编辑目标，避免取消导航后误开编辑器或将密钥标识写入历史记录。
  const before = navigation.value
  selectView('channels')
  if (navigation.value === before) return
  pendingBinding.value = binding
  returnModelId.value = 'modelId' in binding ? binding.modelId : undefined
}

async function logout() {
  if (loggingOut.value || !canLeaveCurrentView()) return
  loggingOut.value = true
  try {
    await api.logout()
  } catch {
    // 会话已经失效时也直接回到登录页。
  } finally {
    user.value = null
    reset()
    loggingOut.value = false
  }
}

function handleUnauthorized() {
  // 首次从查询链接进入时保留导航目标，等待登录成功后挂载对应页面。
  if (!user.value) return
  user.value = null
  accountOpen.value = false
  reset()
}

function onAvatarUpdated(updatedUser: MeResponse) {
  user.value = updatedUser
}

function onPasswordChanged() {
  handleUnauthorized()
}

const isMoreTabActive = computed(() => navOpen.value || secondaryMobileViews.has(view.value))

function onGlobalKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && navOpen.value) {
    closeNav(true)
  }
}

onMounted(() => {
  try { collapsed.value = localStorage.getItem('prism-llm.sidebar.collapsed') === 'true' } catch { /* 使用默认值 */ }
  narrowScreen = window.matchMedia?.('(min-width: 901px) and (max-width: 1199px)')
  syncWidth()
  narrowScreen?.addEventListener('change', syncWidth)
  void restoreSession()
  // 只预加载首页模块，登录确认后才挂载并请求数据。预加载失败时由组件按需重试。
  channelsPreload = preloadChannelsView()
  window.addEventListener('gateway:unauthorized', handleUnauthorized)
  window.addEventListener('keydown', onGlobalKeydown)
})

onBeforeUnmount(() => {
  narrowScreen?.removeEventListener('change', syncWidth)
  window.removeEventListener('gateway:unauthorized', handleUnauthorized)
  window.removeEventListener('keydown', onGlobalKeydown)
})
</script>

<template>
  <div v-if="booting" class="boot-screen">
    <div class="boot-mark">
      <span></span><span></span><span></span>
    </div>
    <p>正在连接网关</p>
  </div>

  <LoginView v-else-if="!user" @authenticated="onAuthenticated" />

  <div v-else class="app-shell" :inert="loggingOut || undefined">
    <aside ref="sidebarEl" class="sidebar" :class="{ 'is-open': navOpen, 'is-compact': collapsed || narrow }">
      <div class="brand">
        <div class="brand-mark">
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d="M12 3L4 19h16L12 3z" />
            <path d="M12 3l3.2 16" />
            <path d="M2 13l7.4-2.2" />
            <path d="M14.6 10.8L22 9" />
            <path d="M15.4 13.5L22 14.5" />
          </svg>
        </div>
        <div>
          <strong>PrismLLM</strong>
          <span>Control plane</span>
        </div>
        <button type="button" class="icon-button sidebar-close" aria-label="关闭导航" @click="closeNav(true)">
          <Icon name="close" :size="16" />
        </button>
      </div>

      <nav class="nav" aria-label="管理导航">
        <div v-for="group in navGroups" :key="group.id" class="nav-group">
          <span class="nav-group-label">{{ group.label }}</span>
          <button
            v-for="item in group.items"
            :key="item.id"
            type="button"
            class="nav-item"
            :class="{ active: view === item.id }"
            @click="selectView(item.id)"
          >
            <Icon :name="item.icon" :size="18" />
            <span>{{ item.label }}</span>
            <span v-if="view === item.id" class="nav-indicator"></span>
          </button>
        </div>
      </nav>

      <div class="sidebar-foot">
        <GatewayStatus />
        <button type="button" class="logout-button sidebar-toggle" :aria-expanded="!collapsed" @click="toggleSidebar">
          <Icon name="menu" :size="16" /> {{ collapsed ? '展开导航' : '收起导航' }}
        </button>
        <button type="button" class="logout-button" :disabled="loggingOut" @click="logout">
          <Icon name="logout" :size="17" />
          退出登录
        </button>
      </div>
    </aside>

    <div v-if="navOpen" class="sidebar-scrim" @click="closeNav()"></div>

    <div class="main" :class="{ 'main-data': isDataView, 'main-fill': isListView }">
      <header class="topbar">
        <div class="topbar-left">
          <button type="button" class="icon-button mobile-menu" aria-label="打开导航" @click="openNav">
            <Icon name="menu" :size="20" />
          </button>
          <div class="page-heading">
            <div class="page-title-row">
              <h1>{{ currentMeta.title }}</h1>
              <div class="page-help" :class="{ 'is-visible': view === 'logs' }">
                <InfoPopover :key="view" :label="currentMeta.title + '说明'">
                  <template #trigger><Icon name="info" :size="16" /></template>
                  <p class="page-help-copy">{{ currentMeta.desc }}</p>
                  <p v-if="view === 'logs'" class="page-help-copy">{{ retentionText }}</p>
                </InfoPopover>
              </div>
              <CopyButton v-if="view === 'logs' || view === 'usage-reports'" :text="currentLink" :size="15"
                :title="limitedLink ? '复制链接，仅含可分享的筛选条件' : '复制当前查询链接'"
                :success-tip="limitedLink ? '已复制链接，搜索内容、请求与密钥标识仅在当前页面保留' : '查询链接已复制'" />
            </div>
            <p v-if="view !== 'logs'" class="page-desc">{{ currentMeta.desc }}</p>
          </div>
        </div>
        <div class="topbar-right">
          <ThemeToggle />
          <button
            type="button"
            class="user-chip"
            aria-label="打开账户设置"
            aria-haspopup="dialog"
            :aria-expanded="accountOpen"
            @click="accountOpen = view !== 'client-keys' || canLeaveCurrentView()"
          >
            <span class="avatar">
              <img v-if="user.avatarDataUrl" :src="user.avatarDataUrl" alt="" />
              <template v-else>{{ user.username.slice(0, 1).toUpperCase() }}</template>
            </span>
            <span class="user-chip-copy">
              <strong>{{ user.username }}</strong>
              <span>管理员</span>
            </span>
            <Icon name="chevron" :size="14" />
          </button>
        </div>
      </header>

      <main class="content" :class="{ 'content-data': isDataView, 'content-fill': isListView }">
        <ChannelsView v-if="view === 'channels'" ref="channelsView" :initial-health-id="healthId" :pending-binding="pendingBinding" @binding-opened="pendingBinding = null" @health-logs="showHealthLogs" />
        <ModelRoutesView v-else-if="view === 'model-routes'" ref="modelRoutesView" :pin-editing-disabled="loggingOut"
          :initial-model-id="returnModelId" @model-restored="returnModelId = undefined" @edit-channel="editChannel"
          @open-live-routing="selectView('live-routing')" />
        <ModelRouteLiveView v-else-if="view === 'live-routing'" @request-logs="selectView('logs', { requestId: $event, preset: 'all' })" />
        <ClientKeysView v-else-if="view === 'client-keys'" ref="clientKeysView" :logging-out="loggingOut" />
        <LogsView v-else-if="view === 'logs'" :key="navigation" :initial-state="initialState" :resume="resume" @remember="rememberLogs" @state-change="saveState('logs', $event)" @channel-health="showChannelHealth" />
        <AdminAuditLogsView v-else-if="view === 'audit-logs'" />
        <SystemSettingsView v-else-if="view === 'system-config'" @edit-binding="editChannel" />
        <UsageReportsView v-if="reportState" v-show="view === 'usage-reports'" :active="view === 'usage-reports'" :initial-state="reportState" @state-change="saveState('usage-reports', $event)" @open-logs="showReportLogs" />
      </main>
    </div>

    <nav class="mobile-tabbar" aria-label="快捷导航">
      <button
        v-for="tab in primaryMobileTabs"
        :key="tab.id"
        type="button"
        class="mobile-tab-item"
        :class="{ active: view === tab.id }"
        :aria-current="view === tab.id ? 'page' : undefined"
        @click="selectView(tab.id)"
      >
        <Icon :name="tab.icon" :size="19" />
        <span>{{ tab.label }}</span>
      </button>
      <button
        type="button"
        class="mobile-tab-item"
        :class="{ active: isMoreTabActive }"
        :aria-expanded="navOpen"
        aria-label="展开全部导航"
        @click="openNav"
      >
        <Icon name="menu" :size="19" />
        <span>更多</span>
      </button>
    </nav>
  </div>

  <AccountSettingsModal
    v-if="accountOpen && user"
    :user="user"
    @close="accountOpen = false"
    @avatar-updated="onAvatarUpdated"
    @password-changed="onPasswordChanged"
  />

  <ToastStack />
</template>
