<script setup lang="ts">
import AntigravityAgySettingsModal from './AntigravityAgySettingsModal.vue'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api } from '../api'
import type { AntigravityAgyAccount, AntigravityAgySettings } from '../types/api'
import { formatTime } from '../utils/format'
import { oauthAccountPlanBadge } from '../utils/oauthAccount'
import { isAgyEnvironmentPreparing } from '../utils/systemConfig'

export interface AntigravityAgyState {
  configured: boolean
  loading: boolean
  accounts: AntigravityAgyAccount[]
}

const emit = defineEmits<{
  (event: 'reauthorize', account: AntigravityAgyAccount): void
  (event: 'state-change', state: AntigravityAgyState): void
}>()
const accounts = ref<AntigravityAgyAccount[]>([])
const configured = ref(false)
const showSettings = ref(false)
const loading = ref(true)
const error = ref('')
const actionError = ref('')
const deletingId = ref<string | null>(null)
let timer: ReturnType<typeof setTimeout> | undefined
let disposed = false
let requestVersion = 0
let waitingForEnvironment = false

const unregisteredAccounts = computed(() =>
  accounts.value
    .filter((account) => !account.registered)
    .map((account) => ({
      account,
      badge: oauthAccountPlanBadge(account.subscriptionTier, 'antigravity'),
    })),
)

function emitStateChange() {
  emit('state-change', {
    configured: configured.value,
    loading: loading.value,
    accounts: accounts.value,
  })
}

function shouldWatchEnvironment(status: string | undefined): boolean {
  return isAgyEnvironmentPreparing(status) || status === 'READY'
}
async function load(initial = true) {
  if (disposed) return
  const version = ++requestVersion
  clearTimeout(timer)
  if (initial) {
    loading.value = true
    emitStateChange()
  }
  error.value = ''
  try {
    const result = await api.listAntigravityAgyAccounts()
    if (disposed || version !== requestVersion) return
    configured.value = result.configured
    accounts.value = result.accounts
    if (result.configured) {
      waitingForEnvironment = false
    } else {
      waitingForEnvironment = true
      const settings = await api.getAntigravityAgySettings()
      if (disposed || version !== requestVersion) return
      waitingForEnvironment = shouldWatchEnvironment(settings.status)
    }
  } catch (cause) {
    if (!disposed && version === requestVersion) {
      configured.value = false
      error.value = cause instanceof Error ? cause.message : '无法读取 CLI 授权档案'
    }
  } finally {
    if (!disposed && version === requestVersion) {
      loading.value = false
      emitStateChange()
      if (waitingForEnvironment) timer = setTimeout(() => { void load(false) }, 2000)
    }
  }
}
function settingsSaved(settings: AntigravityAgySettings) {
  if (disposed) return
  waitingForEnvironment = shouldWatchEnvironment(settings.status)
  void load()
}
async function cleanOrphan(account: AntigravityAgyAccount) {
  if (!account.cleanupEligible || deletingId.value) return
  const confirmed = window.confirm(
    '将永久删除“' + account.name + '”的孤儿 agy 档案及其本地凭据目录；此操作不可撤销，之后需要重新登录。继续？',
  )
  if (!confirmed) return
  deletingId.value = account.id
  actionError.value = ''
  try {
    await api.deleteAntigravityAgyAccount(account.id)
    await load()
  } catch (cause) {
    actionError.value = cause instanceof Error ? cause.message : '清理 CLI 档案失败'
  } finally {
    deletingId.value = null
  }
}
onMounted(() => { void load() })
onUnmounted(() => { disposed = true; requestVersion++; clearTimeout(timer) })
</script>

<template>
  <section class="card agy-runtime-panel" aria-label="Antigravity agy 授权账号">
    <div
      class="agy-runtime-bar"
      :class="{ 'is-danger': !!error, 'is-warning': !loading && !error && !configured }"
    >
      <div class="agy-runtime-summary">
        <span v-if="loading" class="badge neutral small" role="status">正在读取官方 CLI 配置…</span>
        <span v-else-if="error" class="small text-danger" role="alert">{{ error }}</span>
        <template v-else-if="!configured">
          <span class="badge warning small" data-agy-state="unconfigured">官方 agy 未就绪</span>
          <span class="muted small">运行环境尚未开启或未准备完成，不会退回旧 OAuth 登录。</span>
        </template>
        <template v-else>
          <span class="badge success small" data-agy-state="ready">官方 agy 已就绪</span>
          <span class="muted small">独立 CLI 登录档案；已登记账号统一展示在下方列表。</span>
        </template>
      </div>
      <div class="agy-runtime-actions">
        <button v-if="error" type="button" class="button ghost mini" @click="load()">重试</button>
        <button v-else-if="!loading && !configured" type="button" class="button ghost mini" @click="showSettings = true">配置运行环境</button>
        <button v-else-if="!loading && configured" type="button" class="button ghost mini" @click="showSettings = true">运行环境设置</button>
      </div>
    </div>
    <p v-if="actionError" class="callout danger" role="alert">{{ actionError }}</p>
    <div v-if="configured && unregisteredAccounts.length" class="agy-orphan-list">
      <div class="agy-orphan-head">
        <strong>未登记到账号列表的 CLI 档案（{{ unregisteredAccounts.length }}）</strong>
        <span class="muted small">仅未被订阅账号、迁移来源、已保存路由或进行中的登录使用的孤儿档案可清理；清理会永久删除本地 agy 凭据并释放名额。</span>
      </div>
      <article v-for="{ account, badge } in unregisteredAccounts" :key="account.id" class="agy-orphan-item callout warning">
        <div class="agy-orphan-item-head">
          <div class="agy-orphan-item-title">
            <strong>{{ account.name }}</strong>
            <span class="badge warning small">未登记到普通路由</span>
            <span
              v-if="badge"
              class="subscription-tier-badge"
              :class="`tier-${badge.tier}`"
              :title="badge.title"
            >{{ badge.label }}</span>
          </div>
          <div class="agy-orphan-item-actions">
            <button type="button" class="button ghost mini" :disabled="deletingId !== null" @click="emit('reauthorize', account)">重新登录 CLI</button>
            <button
              v-if="account.cleanupEligible"
              type="button"
              class="button danger mini"
              :disabled="deletingId !== null"
              @click="cleanOrphan(account)"
            >{{ deletingId === account.id ? '正在清理…' : '清理孤儿档案' }}</button>
          </div>
        </div>
        <p class="small">官方档位：{{ account.subscriptionTier || '未确认' }} · 当前模型：{{ account.currentModelId || '未确认' }} · 授权于 {{ formatTime(account.authorizedAt) }}</p>
        <p v-if="account.modelIds?.length" class="muted small">登录确认目录（{{ account.modelIds.length }} 个模型）：{{ account.modelIds.join('、') }}</p>
        <p v-if="account.subscriptionTier !== 'PRO'" class="small text-warning">只有确认的 Google AI Pro 档位会登记为可路由账号。</p>
      </article>
    </div>
    <AntigravityAgySettingsModal v-if="showSettings" @close="showSettings = false" @saved="settingsSaved" />
  </section>
</template>
