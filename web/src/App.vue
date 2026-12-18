<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref } from 'vue'
import { api } from './api'
import type { MeResponse, ProxyBinding } from './types/api'
import Icon from './components/Icon.vue'
import ToastStack from './components/ToastStack.vue'
import LoginView from './components/LoginView.vue'
import ThemeToggle from './components/ThemeToggle.vue'
import InfoPopover from './components/InfoPopover.vue'

const ChannelsView = defineAsyncComponent(() => import('./components/ChannelsView.vue'))
const ModelRoutesView = defineAsyncComponent(() => import('./components/ModelRoutesView.vue'))
const ModelRouteLiveView = defineAsyncComponent(() => import('./components/ModelRouteLiveView.vue'))
const ClientKeysView = defineAsyncComponent(() => import('./components/ClientKeysView.vue'))
const LogsView = defineAsyncComponent(() => import('./components/LogsView.vue'))
const RedactionView = defineAsyncComponent(() => import('./components/RedactionView.vue'))
const UsageReportsView = defineAsyncComponent(() => import('./components/UsageReportsView.vue'))
const AdminAuditLogsView = defineAsyncComponent(() => import('./components/AdminAuditLogsView.vue'))
const SystemSettingsView = defineAsyncComponent(() => import('./components/SystemSettingsView.vue'))
const AccountSettingsModal = defineAsyncComponent(() => import('./components/AccountSettingsModal.vue'))

const navItems = [
  { id: 'channels', label: '提供商', icon: 'channels' },
  { id: 'model-routes', label: '模型路由', icon: 'list' },
  { id: 'live-routing', label: '实时路由', icon: 'activity' },
  { id: 'client-keys', label: '调用方密钥', icon: 'keys' },
  { id: 'logs', label: '请求日志', icon: 'logs' },
  { id: 'redaction', label: '脱敏', icon: 'shield-check' },
  { id: 'usage-reports', label: '用量报表', icon: 'chart' },
  { id: 'audit-logs', label: '操作审计', icon: 'shield' },
  { id: 'system-config', label: '系统配置', icon: 'settings' },
] as const

const meta = {
  channels: {
    title: '提供商',
    desc: '统一管理 API 接入点，集中维护密钥、模型映射、单价与健康度。',
  },
  'model-routes': {
    title: '模型路由',
    desc: '模型候选池由渠道映射和密钥授权自动生成；可设置首选渠道并查看评分与实际路由过程。',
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
    desc: '查看请求元数据、路由、用量与失败详情。日志不保存 Prompt 与成功响应正文；失败正文会截断脱敏保存。',
  },
  redaction: {
    title: '脱敏',
    desc: '请求离开网关前把密钥、密码与个人信息换成占位符，响应回来再换回原值；原值只保存在本次请求的内存中。',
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
    desc: '集中管理模型测试、上游请求、Web 搜索、密钥自动禁用与请求日志清理等全局设置，保存后立即生效。',
  },
}

const booting = ref(true)
const user = ref<MeResponse | null>(null)
const view = ref<keyof typeof meta>('channels')
const navOpen = ref(false)
const accountOpen = ref(false)
const loggingOut = ref(false)
const modelRoutesView = ref<InstanceType<typeof ModelRoutesView> | null>(null)
const channelsView = ref<InstanceType<typeof ChannelsView> | null>(null)
const pendingBinding = ref<ProxyBinding | null>(null)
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
  return true
}

function onAuthenticated(authenticatedUser: MeResponse) {
  user.value = authenticatedUser
  view.value = 'channels'
  accountOpen.value = false
}

function selectView(id: keyof typeof meta) {
  if (id !== view.value && !canLeaveCurrentView()) return
  pendingBinding.value = null
  view.value = id
  navOpen.value = false
}

function editProxyBinding(binding: ProxyBinding) {
  selectView('channels')
  pendingBinding.value = binding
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
    loggingOut.value = false
  }
}

function handleUnauthorized() {
  user.value = null
  accountOpen.value = false
}

function onAvatarUpdated(updatedUser: MeResponse) {
  user.value = updatedUser
}

function onPasswordChanged() {
  accountOpen.value = false
  user.value = null
}

onMounted(() => {
  restoreSession()
  window.addEventListener('gateway:unauthorized', handleUnauthorized)
})

onBeforeUnmount(() => {
  window.removeEventListener('gateway:unauthorized', handleUnauthorized)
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

  <div v-else class="app-shell">
    <aside class="sidebar" :class="{ 'is-open': navOpen }">
      <div class="brand">
        <div class="brand-mark">
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d="M12 3l7 3v5c0 4.5-3 7.5-7 9-4-1.5-7-4.5-7-9V6l7-3z" />
            <path d="M9 12l2 2 4-4" />
          </svg>
        </div>
        <div>
          <strong>PrismLLM</strong>
          <span>Control plane</span>
        </div>
        <button type="button" class="icon-button sidebar-close" aria-label="关闭导航" @click="navOpen = false">
          <Icon name="close" :size="16" />
        </button>
      </div>

      <nav class="nav" aria-label="管理导航">
        <button
          v-for="item in navItems"
          :key="item.id"
          type="button"
          class="nav-item"
          :class="{ active: view === item.id }"
          @click="selectView(item.id)"
        >
          <Icon :name="item.icon" :size="19" />
          <span>{{ item.label }}</span>
          <span v-if="view === item.id" class="nav-indicator"></span>
        </button>
      </nav>

      <div class="sidebar-foot">
        <div class="runtime-note">
          <span class="pulse"></span>
          <span>数据面运行中</span>
        </div>
        <button type="button" class="logout-button" :disabled="loggingOut" @click="logout">
          <Icon name="logout" :size="17" />
          退出登录
        </button>
      </div>
    </aside>

    <div v-if="navOpen" class="sidebar-scrim" @click="navOpen = false"></div>

    <div class="main" :class="{ 'main-data': isDataView, 'main-fill': isListView }">
      <header class="topbar">
        <div class="topbar-left">
          <button type="button" class="icon-button mobile-menu" aria-label="打开导航" @click="navOpen = true">
            <Icon name="menu" :size="20" />
          </button>
          <div class="page-heading">
            <div class="page-title-row">
              <h1>{{ currentMeta.title }}</h1>
              <div class="page-help" :class="{ 'is-visible': view === 'logs' }">
                <InfoPopover :key="view" :label="currentMeta.title + '说明'">
                  <template #trigger><Icon name="info" :size="16" /></template>
                  <p class="page-help-copy">{{ currentMeta.desc }}</p>
                </InfoPopover>
              </div>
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
            @click="accountOpen = true"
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
        <ChannelsView v-if="view === 'channels'" ref="channelsView" :pending-binding="pendingBinding" @binding-opened="pendingBinding = null" />
        <ModelRoutesView v-else-if="view === 'model-routes'" ref="modelRoutesView" :pin-editing-disabled="loggingOut" @open-live-routing="selectView('live-routing')" />
        <ModelRouteLiveView v-else-if="view === 'live-routing'" />
        <ClientKeysView v-else-if="view === 'client-keys'" />
        <LogsView v-else-if="view === 'logs'" />
        <RedactionView v-else-if="view === 'redaction'" />
        <UsageReportsView v-else-if="view === 'usage-reports'" />
        <AdminAuditLogsView v-else-if="view === 'audit-logs'" />
        <SystemSettingsView v-else-if="view === 'system-config'" @edit-binding="editProxyBinding" />
      </main>
    </div>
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
