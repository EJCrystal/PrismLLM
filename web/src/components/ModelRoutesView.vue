<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import { copyText } from '../clipboard'
import { ApiError } from '../types/api'
import type { ModelRouteCredential, ModelRouteDetail, ModelRouteSummary } from '../types/api'
import Icon from './Icon.vue'

const props = defineProps<{ pinEditingDisabled?: boolean }>()
const emit = defineEmits<{ (event: 'open-live-routing'): void }>()

const models = ref<ModelRouteSummary[]>([])
const selectedModelId = ref('')
const detail = ref<ModelRouteDetail | null>(null)
const pinDraft = ref('')
const searchDraft = ref('')
const search = ref('')
const loadingModels = ref(true)
const loadingDetail = ref(false)
const savingPin = ref(false)
const error = ref('')
const notice = ref('')
const pinConflict = ref<'refresh' | 'review' | null>(null)
const offset = ref(0)
const total = ref(0)
const limit = 100
const mobileDetailOpen = ref(false)
const copiedModelId = ref('')
type CredentialFilter = 'all' | 'available' | 'unavailable'
const credentialFilter = ref<CredentialFilter>('all')
let credentialFilterModelId = ''
let copyRequest = 0
let copyTimer: ReturnType<typeof setTimeout> | undefined
let listRequest = 0
let detailRequest = 0
let pendingPage: { query: string; offset: number } | null = null

const selectableChannels = computed(() => {
  const byId = new Map<string, string>()
  for (const credential of detail.value?.availableCredentials ?? []) {
    if (credential.selectable) byId.set(credential.channelId, credential.channelName)
  }
  return Array.from(byId, ([id, name]) => ({ id, name })).sort((left, right) =>
    left.name.localeCompare(right.name) || left.id.localeCompare(right.id),
  )
})
const stalePin = computed(() => {
  const id = detail.value?.pinnedChannelId
  if (!id || selectableChannels.value.some(channel => channel.id === id)) return null
  const credential = detail.value?.availableCredentials.find(entry => entry.channelId === id)
  return { id, name: credential?.channelName ?? id }
})
const pinChanged = computed(() => (pinDraft.value || null) !== (detail.value?.pinnedChannelId || null))
const unavailableDraft = computed(() => pinDraft.value !== '' && pinChanged.value &&
  !selectableChannels.value.some(channel => channel.id === pinDraft.value))
const canSavePin = computed(() => pinChanged.value && !unavailableDraft.value && pinConflict.value !== 'refresh' &&
  !loadingModels.value && !loadingDetail.value && !savingPin.value && !props.pinEditingDisabled)
const savedPinLabel = computed(() => {
  const id = detail.value?.pinnedChannelId
  return id ? channelLabel(id) : '未固定渠道'
})
const availableCount = computed(() => detail.value?.availableCredentials.filter(item => item.selectable).length ?? 0)
const unavailableCount = computed(() => Math.max(0, (detail.value?.availableCredentials.length ?? 0) - availableCount.value))
function compareCredentials(
  left: ModelRouteCredential,
  right: ModelRouteCredential,
  pinnedChannelId: string | null | undefined,
): number {
  if (left.selectable !== right.selectable) return left.selectable ? -1 : 1
  if (pinnedChannelId) {
    const leftPinned = left.channelId === pinnedChannelId
    const rightPinned = right.channelId === pinnedChannelId
    if (leftPinned !== rightPinned) return leftPinned ? -1 : 1
  }
  return (
    left.channelName.localeCompare(right.channelName) ||
    left.channelId.localeCompare(right.channelId) ||
    left.credentialName.localeCompare(right.credentialName) ||
    left.credentialId.localeCompare(right.credentialId)
  )
}
const sortedCredentials = computed(() => {
  const pinnedChannelId = detail.value?.pinnedChannelId
  return [...(detail.value?.availableCredentials ?? [])].sort((left, right) =>
    compareCredentials(left, right, pinnedChannelId),
  )
})
const filteredCredentials = computed(() => {
  if (credentialFilter.value === 'available') return sortedCredentials.value.filter(item => item.selectable)
  if (credentialFilter.value === 'unavailable') return sortedCredentials.value.filter(item => !item.selectable)
  return sortedCredentials.value
})
const pinnedOnPageCount = computed(() => models.value.filter(model => Boolean(model.pinnedChannelId)).length)
const isCurrentModelCopied = computed(() => Boolean(detail.value && copiedModelId.value === detail.value.modelId))

function availabilityTier(available: number, totalCount: number): 'healthy' | 'partial' | 'empty' {
  if (totalCount <= 0 || available <= 0) return 'empty'
  return available >= totalCount ? 'healthy' : 'partial'
}

function availabilityPercent(available: number, totalCount: number): string {
  if (totalCount <= 0 || available <= 0) return '0%'
  return `${Math.min(100, Math.round((available / totalCount) * 100))}%`
}

function protocolLabel(protocol: string): string {
  const labels: Record<string, string> = {
    chat_completions: 'Chat Completions',
    responses: 'Responses',
    messages: 'Messages',
    gemini: 'Gemini',
  }
  return labels[protocol] ?? protocol
}

function protocolToneClass(protocol: string): string {
  if (protocol === 'chat_completions') return 'is-chat'
  if (protocol === 'responses') return 'is-responses'
  if (protocol === 'messages') return 'is-messages'
  if (protocol === 'gemini') return 'is-gemini'
  return ''
}

function clearCopiedModelId(): void {
  copyRequest++
  copiedModelId.value = ''
  clearTimeout(copyTimer)
}

async function copyModelId(): Promise<void> {
  const modelId = detail.value?.modelId
  if (!modelId) return
  const requestId = ++copyRequest
  try {
    await copyText(modelId)
    if (requestId !== copyRequest || detail.value?.modelId !== modelId) return
    copiedModelId.value = modelId
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => {
      if (copiedModelId.value === modelId) copiedModelId.value = ''
    }, 1600)
  } catch {
    // 剪贴板不可用时静默忽略，避免打断表单状态。
  }
}

function channelLabel(id: string): string {
  return detail.value?.availableCredentials.find(entry => entry.channelId === id)?.channelName ?? id
}

function reasonLabel(credential: ModelRouteCredential): string {
  if (credential.selectable) return '可参与路由'
  const labels: Record<string, string> = {
    channel_missing: '渠道不存在',
    credential_missing: '密钥不存在',
    channel_disabled: '渠道已停用',
    credential_disabled: '密钥已停用',
    model_unsupported: '密钥未授权此模型',
    protocol_unsupported: '没有可用协议',
  }
  return labels[credential.reason ?? ''] ?? '当前不可用'
}

function showError(cause: unknown): string {
  return cause instanceof Error ? cause.message : '请求失败，请重试。'
}

function updatePinSummary(result: ModelRouteDetail): void {
  const index = models.value.findIndex(model => model.modelId === result.modelId)
  if (index >= 0) models.value[index] = { ...models.value[index], pinnedChannelId: result.pinnedChannelId, revision: result.revision }
}

async function loadDetail(modelId: string, preserveDraft = false): Promise<void> {
  const requestId = ++detailRequest
  if (!preserveDraft) {
    if (credentialFilterModelId !== modelId) {
      credentialFilter.value = 'all'
    }
    credentialFilterModelId = modelId
    clearCopiedModelId()
    detail.value = null
    pinDraft.value = ''
    pinConflict.value = null
  }
  loadingDetail.value = !!modelId
  if (!modelId) return
  error.value = ''
  try {
    const result = await api.getModelRoute(modelId)
    if (requestId !== detailRequest) return
    detail.value = result
    if (preserveDraft) {
      updatePinSummary(result)
      pinConflict.value = 'review'
    } else {
      pinDraft.value = result.pinnedChannelId ?? ''
    }
  } catch (cause) {
    if (requestId === detailRequest) {
      error.value = preserveDraft ? '无法读取最新首选渠道：' + showError(cause) : showError(cause)
    }
  } finally {
    if (requestId === detailRequest) loadingDetail.value = false
  }
}

async function loadModels(request = { query: search.value, offset: offset.value }): Promise<void> {
  const requestId = ++listRequest
  const { query } = request
  let requestedOffset = request.offset
  detailRequest++
  loadingDetail.value = false
  loadingModels.value = true
  error.value = ''
  try {
    while (true) {
      pendingPage = { query, offset: requestedOffset }
      const page = await api.listModelRoutes({ q: query, offset: requestedOffset, limit })
      if (requestId !== listRequest) return
      const lastOffset = Math.max(0, Math.floor((page.total - 1) / limit) * limit)
      if (page.total > 0 && requestedOffset > lastOffset) {
        requestedOffset = lastOffset
        continue
      }
      pendingPage = null
      search.value = query
      offset.value = page.total === 0 ? 0 : requestedOffset
      models.value = page.items
      total.value = page.total
      if (!models.value.some(model => model.modelId === selectedModelId.value)) {
        selectedModelId.value = models.value[0]?.modelId ?? ''
      }
      const preserveConflictDraft = detail.value?.modelId === selectedModelId.value && pinConflict.value !== null
      void loadDetail(selectedModelId.value, preserveConflictDraft)
      return
    }
  } catch (cause) {
    if (requestId === listRequest) error.value = showError(cause)
  } finally {
    if (requestId === listRequest) loadingModels.value = false
  }
}

function confirmDiscardDraft(): boolean {
  if (savingPin.value || !pinChanged.value) return true
  if (!window.confirm('首选渠道尚未保存，离开页面将丢弃修改。')) return false
  if (pinConflict.value === 'refresh') {
    detailRequest++
    loadingDetail.value = false
    detail.value = null
  }
  pinConflict.value = null
  pinDraft.value = detail.value?.pinnedChannelId ?? ''
  return true
}

function retry(): void {
  if (pinConflict.value === 'refresh') {
    void loadDetail(selectedModelId.value, true)
  } else if (confirmDiscardDraft()) {
    void loadModels(pendingPage ?? undefined)
  }
}

function applySearch(): void {
  if (!confirmDiscardDraft()) return
  void loadModels({ query: searchDraft.value.trim(), offset: 0 })
}

function clearSearch(): void {
  if (!confirmDiscardDraft()) return
  searchDraft.value = ''
  void loadModels({ query: '', offset: 0 })
}

function selectModel(modelId: string): void {
  if (modelId === selectedModelId.value) {
    mobileDetailOpen.value = true
    if (!loadingModels.value && !loadingDetail.value && detail.value?.modelId !== modelId) {
      void loadDetail(modelId)
    }
    return
  }
  if (loadingModels.value || !confirmDiscardDraft()) return
  selectedModelId.value = modelId
  mobileDetailOpen.value = true
  clearCopiedModelId()
  notice.value = ''
  void loadDetail(modelId)
}

function backToModelList(): void {
  if (!confirmDiscardDraft()) return
  mobileDetailOpen.value = false
  if (selectedModelId.value && !detail.value && !loadingModels.value && !loadingDetail.value) {
    void loadDetail(selectedModelId.value)
  }
}

function resetPinDraft(): void {
  if (savingPin.value || pinConflict.value === 'refresh') return
  pinDraft.value = detail.value?.pinnedChannelId ?? ''
}

async function savePin(): Promise<void> {
  const current = detail.value
  if (!current || current.modelId !== selectedModelId.value || !canSavePin.value) return
  if (pinConflict.value === 'review' && !window.confirm('当前保存的首选渠道：' + savedPinLabel.value + '。确认覆盖？')) return
  const pinnedChannelId = pinDraft.value || null
  savingPin.value = true
  error.value = ''
  notice.value = ''
  try {
    const saved = await api.updateModelRoutePin({
      modelId: current.modelId,
      pinnedChannelId,
      expectedRevision: current.revision,
    })
    updatePinSummary(saved)
    if (selectedModelId.value === saved.modelId) {
      detailRequest++
      loadingDetail.value = false
      detail.value = saved
      pinDraft.value = saved.pinnedChannelId ?? ''
      pinConflict.value = null
      notice.value = '首选渠道已保存。'
    }
    if (loadingModels.value) {
      void loadModels(pendingPage ?? undefined)
    } else if (pinnedChannelId === null) {
      void loadModels()
    }
  } catch (cause) {
    if (selectedModelId.value === current.modelId) {
      if (cause instanceof ApiError && cause.status === 409 && cause.code === 'model_route_pin_revision_changed') {
        pinConflict.value = 'refresh'
        void loadDetail(current.modelId, true)
      } else {
        error.value = showError(cause)
      }
    }
  } finally {
    savingPin.value = false
  }
}

function pageBy(delta: number): void {
  const nextOffset = offset.value + delta * limit
  if (nextOffset < 0 || nextOffset >= total.value || loadingModels.value || !confirmDiscardDraft()) return
  void loadModels({ query: search.value, offset: nextOffset })
}

defineExpose({ canLeave: () => !savingPin.value, hasUnsavedChanges: () => pinChanged.value })
onMounted(() => {
  watch(() => pinChanged.value || savingPin.value, (shouldWarn, _previous, onCleanup) => {
    if (!shouldWarn) return
    const warnBeforeUnload = (event: BeforeUnloadEvent): void => {
      event.preventDefault()
      event.returnValue = true
    }
    window.addEventListener('beforeunload', warnBeforeUnload)
    onCleanup(() => window.removeEventListener('beforeunload', warnBeforeUnload))
  }, { flush: 'sync' })
  void loadModels()
})
onBeforeUnmount(() => {
  clearTimeout(copyTimer)
})
</script>

<template>
  <section class="model-routes-view">
    <div class="channel-page-head route-page-head">
      <dl class="list-summary" aria-label="模型路由概况">
        <div><dt>对外模型</dt><dd>{{ total }}</dd></div>
        <div><dt>当前页已固定</dt><dd :class="pinnedOnPageCount ? 'text-brand' : ''">{{ pinnedOnPageCount }}</dd></div>
      </dl>
      <div class="section-head-actions channel-page-actions">
        <button class="button subtle" type="button" @click="emit('open-live-routing')">
          <Icon name="activity" :size="15" />实时路由
        </button>
      </div>
    </div>

    <div v-if="error" class="route-message error" role="alert">
      <span>{{ error }}</span>
      <button class="button ghost mini" type="button" @click="retry">重试</button>
    </div>
    <div v-if="notice" class="route-message success" role="status">{{ notice }}</div>

    <div class="route-workspace" :class="{ 'is-mobile-detail': mobileDetailOpen }">
      <aside class="panel route-model-list" aria-label="模型列表">
        <div class="route-list-head">
          <span class="route-list-title">对外模型目录</span>
          <button v-if="search" type="button" class="route-clear-search" :disabled="loadingModels" @click="clearSearch">
            清除「{{ search }}」
          </button>
        </div>
        <form class="route-search" @submit.prevent="applySearch">
          <label class="search-box route-search-box">
            <Icon name="search" :size="15" />
            <input v-model="searchDraft" type="search" placeholder="搜索模型 ID" aria-label="搜索模型 ID" />
          </label>
          <button class="button ghost" type="submit">搜索</button>
        </form>
        <div v-if="loadingModels && !models.length" class="route-empty">正在载入模型…</div>
        <div v-else-if="!models.length" class="route-empty">没有匹配的模型映射。</div>
        <div v-else class="route-model-items">
          <button
            v-for="model in models"
            :key="model.modelId"
            type="button"
            class="route-model-item"
            :class="{ selected: model.modelId === selectedModelId }"
            :aria-pressed="model.modelId === selectedModelId"
            :disabled="loadingModels"
            @click="selectModel(model.modelId)"
          >
            <span class="route-model-head-row">
              <span class="route-avail-dot" :class="'is-' + availabilityTier(model.availableCount, model.totalCount)" aria-hidden="true"></span>
              <span class="route-model-name">{{ model.modelId }}</span>
            </span>
            <span class="route-model-item-foot">
              <span class="route-model-meta">{{ model.availableCount }} / {{ model.totalCount }} 个可用密钥</span>
              <span v-if="model.pinnedChannelId" class="badge info route-pin-badge">已设首选渠道</span>
            </span>
            <span class="route-avail-bar" aria-hidden="true">
              <span
                :class="'is-' + availabilityTier(model.availableCount, model.totalCount)"
                :style="{ width: availabilityPercent(model.availableCount, model.totalCount) }"
              ></span>
            </span>
          </button>
        </div>
        <footer class="route-list-footer">
          <span>{{ total }} 个模型</span>
          <div>
            <button class="button ghost mini" type="button" :disabled="offset === 0 || loadingModels" @click="pageBy(-1)">上一页</button>
            <button class="button ghost mini" type="button" :disabled="offset + limit >= total || loadingModels" @click="pageBy(1)">下一页</button>
          </div>
        </footer>
      </aside>

      <section class="panel route-model-detail" aria-label="模型路由详情">
        <div class="route-mobile-back">
          <button type="button" class="button ghost mini route-mobile-back-btn" @click="backToModelList">
            <Icon name="chevron" :size="14" class="route-back-icon" />返回模型列表
          </button>
          <span class="muted small">{{ total }} 个模型</span>
        </div>
        <div v-if="loadingDetail" class="route-empty">正在载入路由池…</div>
        <div v-else-if="!detail" class="route-empty">选择一个模型查看自动候选池。</div>
        <template v-else>
          <header class="route-detail-head">
            <div class="route-detail-identity">
              <div class="route-detail-title-row">
                <h2>{{ detail.modelId }}</h2>
                <button
                  type="button"
                  class="icon-button route-copy-btn"
                  :title="isCurrentModelCopied ? '已复制模型 ID' : '复制模型 ID'"
                  aria-label="复制模型 ID"
                  @click="copyModelId"
                >
                  <Icon :name="isCurrentModelCopied ? 'check' : 'copy'" :size="14" />
                </button>
              </div>
              <p>{{ availableCount }} / {{ detail.availableCredentials.length }} 个密钥当前可参与路由</p>
              <div class="route-pool-bar" aria-hidden="true">
                <span
                  :class="'is-' + availabilityTier(availableCount, detail.availableCredentials.length)"
                  :style="{ width: availabilityPercent(availableCount, detail.availableCredentials.length) }"
                ></span>
              </div>
            </div>
            <div class="route-detail-badges">
              <span v-if="detail.pinnedChannelId" class="badge info">已固定首选：{{ savedPinLabel }}</span>
              <span v-else-if="availableCount > 0" class="badge success">评分自动路由</span>
              <span class="badge neutral">自动密钥池</span>
            </div>
          </header>

          <section class="route-pin-section" :class="{ 'is-pinned': Boolean(detail.pinnedChannelId), 'is-dirty': pinChanged }" aria-labelledby="pin-title">
            <div class="route-pin-copy">
              <div class="route-pin-heading">
                <h3 id="pin-title">首选渠道</h3>
                <span v-if="pinChanged" class="badge warning route-pin-state-badge">未保存修改</span>
                <span v-else-if="detail.pinnedChannelId" class="badge info route-pin-state-badge">已生效</span>
              </div>
              <p>首选渠道只在有可用密钥时排在最前；不可用或失败时仍会自动回退。</p>
            </div>
            <div class="route-pin-control">
              <select v-model="pinDraft" aria-label="首选渠道" :disabled="savingPin || loadingModels || props.pinEditingDisabled">
                <option value="">不固定渠道，全部候选按评分排序</option>
                <option v-if="stalePin" :value="stalePin.id">{{ stalePin.name }}（当前无可用密钥）</option>
                <option v-if="unavailableDraft" :value="pinDraft" disabled>{{ channelLabel(pinDraft) }}（草稿，已不可用）</option>
                <option v-for="channel in selectableChannels" :key="channel.id" :value="channel.id">{{ channel.name }}</option>
              </select>
              <div class="route-pin-buttons">
                <button v-if="pinChanged && !savingPin && pinConflict !== 'refresh'" class="button ghost" type="button" @click="resetPinDraft">还原</button>
                <button class="button primary" type="button" :disabled="!canSavePin" @click="savePin">
                  {{ savingPin ? '保存中…' : '保存首选渠道' }}
                </button>
              </div>
            </div>
            <div v-if="pinConflict === 'review'" class="route-message error route-pin-conflict" role="alert">
              <span>首选渠道已变更。当前保存值：{{ savedPinLabel }}。<template v-if="unavailableDraft">草稿渠道已不可用，请重新选择。</template></span>
            </div>
          </section>

          <section class="route-pool-section" aria-labelledby="pool-title">
            <div class="route-section-head">
              <div>
                <h3 id="pool-title">自动候选密钥</h3>
                <p>候选根据启用渠道的模型映射和密钥模型授权实时更新。</p>
              </div>
              <div v-if="detail.availableCredentials.length" class="route-pool-filters" role="group" aria-label="按可用状态筛选候选密钥">
                <button
                  type="button"
                  class="route-pool-filter is-all"
                  :class="{ 'is-active': credentialFilter === 'all' }"
                  :aria-pressed="credentialFilter === 'all'"
                  @click="credentialFilter = 'all'"
                >
                  全部 <span class="route-pool-filter-count">{{ detail.availableCredentials.length }}</span>
                </button>
                <button
                  type="button"
                  class="route-pool-filter is-available"
                  :class="{ 'is-active': credentialFilter === 'available' }"
                  :aria-pressed="credentialFilter === 'available'"
                  :disabled="availableCount === 0 && credentialFilter !== 'available'"
                  @click="credentialFilter = 'available'"
                >
                  可用 <span class="route-pool-filter-count">{{ availableCount }}</span>
                </button>
                <button
                  type="button"
                  class="route-pool-filter is-unavailable"
                  :class="{ 'is-active': credentialFilter === 'unavailable' }"
                  :aria-pressed="credentialFilter === 'unavailable'"
                  :disabled="unavailableCount === 0 && credentialFilter !== 'unavailable'"
                  @click="credentialFilter = 'unavailable'"
                >
                  不可用 <span class="route-pool-filter-count">{{ unavailableCount }}</span>
                </button>
              </div>
            </div>

            <div v-if="!detail.availableCredentials.length" class="route-empty">
              目前没有渠道密钥映射到这个模型。到渠道设置中启用模型映射并授权密钥后，候选会自动出现。
            </div>
            <div v-else-if="!filteredCredentials.length" class="route-empty route-filter-empty">
              <span>当前筛选条件下没有候选密钥。</span>
              <button type="button" class="button ghost mini" @click="credentialFilter = 'all'">查看全部</button>
            </div>
            <div v-else class="route-credential-list">
              <article
                v-for="credential in filteredCredentials"
                :key="[credential.channelId, credential.credentialId].join(':')"
                class="route-credential"
                :class="{ unavailable: !credential.selectable, pinned: credential.channelId === detail.pinnedChannelId }"
              >
                <div class="route-credential-title">
                  <div>
                    <strong>{{ credential.channelName }}</strong>
                    <span class="route-key-name"><Icon name="keys" :size="12" />{{ credential.credentialName }}</span>
                  </div>
                  <div class="route-credential-status">
                    <span v-if="credential.channelId === detail.pinnedChannelId" class="badge info">首选渠道</span>
                    <span v-if="!credential.selectable || credential.channelId !== detail.pinnedChannelId" class="route-state" :class="credential.selectable ? 'available' : 'unavailable'">{{ reasonLabel(credential) }}</span>
                  </div>
                </div>
                <p>
                  <span>上游模型</span>
                  <span v-if="credential.upstreamModels.length" class="route-model-chips">
                    <code v-for="(upstreamModel, idx) in credential.upstreamModels" :key="upstreamModel">{{ upstreamModel }}<span v-if="idx < credential.upstreamModels.length - 1" class="route-sr-sep">、</span></code>
                  </span>
                  <span v-else class="muted">未授权</span>
                </p>
                <p class="route-protocol-row">
                  <span>协议</span>
                  <span v-if="credential.protocols.length" class="route-protocol-tags">
                    <span v-for="(protocol, idx) in credential.protocols" :key="protocol" class="route-protocol-tag" :class="protocolToneClass(protocol)">{{ protocolLabel(protocol) }}<span v-if="idx < credential.protocols.length - 1" class="route-sr-sep">、</span></span>
                  </span>
                  <span v-else>无</span>
                </p>
              </article>
            </div>
          </section>
        </template>
      </section>
    </div>
  </section>
</template>

<style scoped>
.model-routes-view { display: flex; flex-direction: column; flex: 1 1 auto; gap: 14px; min-height: 0; min-width: 0; }
.route-page-head { flex: 0 0 auto; }
.text-brand { color: var(--brand-deep); }
[data-theme="dark"] .text-brand { color: var(--brand); }
.route-workspace { display: grid; flex: 1 1 auto; grid-template-columns: minmax(284px, 0.8fr) minmax(0, 1.8fr); align-items: stretch; gap: 14px; min-height: 0; min-width: 0; }
.route-model-list, .route-model-detail { min-width: 0; min-height: 0; padding: 14px; }
.route-model-list { display: flex; flex-direction: column; gap: 10px; overflow: hidden; }
.route-list-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 0 2px; }
.route-list-title { color: var(--muted); font-size: 11.5px; font-weight: 650; letter-spacing: 0.01em; }
.route-clear-search { max-width: 60%; padding: 2px 7px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field); color: var(--brand-deep); font: inherit; font-size: 10.5px; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; cursor: pointer; }
[data-theme="dark"] .route-clear-search { color: var(--brand); }
.route-clear-search:hover { background: var(--brand-soft); }
.route-model-detail { overflow-y: auto; overscroll-behavior: contain; padding: 18px 20px; }
.route-mobile-back { display: none; }
.route-back-icon { transform: rotate(90deg); }
.route-search { display: flex; flex: 0 0 auto; gap: 8px; min-width: 0; }
.route-search-box { flex: 1 1 auto; width: auto; min-width: 0; }
.route-search .button { flex: 0 0 auto; min-height: 38px; padding: 0 12px; }
.route-pin-control select { min-width: 0; width: 100%; }
.route-model-items { display: grid; flex: 1 1 auto; align-content: start; gap: 6px; min-height: 0; overflow-y: auto; overscroll-behavior: contain; padding-right: 2px; }
.route-model-item { display: grid; justify-items: stretch; gap: 6px; width: 100%; padding: 10px 12px; border: 1px solid transparent; border-radius: 11px; background: transparent; color: var(--ink); text-align: left; cursor: pointer; transition: background 0.14s ease, border-color 0.14s ease, box-shadow 0.14s ease; }
.route-model-item:hover { border-color: var(--glass-line); background: var(--glass-field); }
.route-model-item.selected { border-color: color-mix(in srgb, var(--brand) 36%, var(--glass-border)); background: var(--brand-soft); box-shadow: inset 3px 0 0 var(--brand); }
.route-model-head-row { display: flex; align-items: center; gap: 7px; min-width: 0; }
.route-avail-dot { width: 7px; height: 7px; flex: 0 0 7px; border-radius: 50%; background: var(--muted); }
.route-avail-dot.is-healthy { background: var(--success-fill); box-shadow: 0 0 0 3px var(--success-soft); }
.route-avail-dot.is-partial { background: var(--warning-fill); box-shadow: 0 0 0 3px var(--warning-soft); }
.route-avail-dot.is-empty { background: var(--danger-fill); box-shadow: 0 0 0 3px var(--danger-soft); }
.route-model-name { min-width: 0; max-width: 100%; font-size: 13px; font-weight: 650; line-height: 1.35; overflow-wrap: anywhere; }
.route-model-item-foot { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 6px; width: 100%; }
.route-model-meta { color: var(--muted); font-size: 11px; font-variant-numeric: tabular-nums; }
.route-pin-badge { padding: 1px 7px; font-size: 10px; }
.route-avail-bar, .route-pool-bar { display: block; width: 100%; height: 3px; border-radius: var(--radius-pill); background: color-mix(in srgb, var(--ink) 8%, transparent); overflow: hidden; }
.route-pool-bar { max-width: 240px; height: 4px; margin-top: 8px; }
.route-avail-bar > span, .route-pool-bar > span { display: block; height: 100%; border-radius: inherit; transition: width 0.25s var(--ease-out); }
.route-avail-bar > span.is-healthy, .route-pool-bar > span.is-healthy { background: var(--success-fill); }
.route-avail-bar > span.is-partial, .route-pool-bar > span.is-partial { background: var(--warning-fill); }
.route-avail-bar > span.is-empty, .route-pool-bar > span.is-empty { background: var(--danger-fill); }
.route-list-footer { display: flex; flex: 0 0 auto; align-items: center; justify-content: space-between; gap: 8px; padding-top: 10px; border-top: 1px solid var(--glass-line); color: var(--muted); font-size: 11.5px; font-variant-numeric: tabular-nums; }
.route-list-footer > div { display: flex; gap: 6px; }
.route-detail-head { display: flex; align-items: flex-start; justify-content: space-between; flex-wrap: wrap; gap: 12px; padding-bottom: 14px; border-bottom: 1px solid var(--glass-line); }
.route-detail-identity { min-width: 0; flex: 1 1 260px; }
.route-detail-title-row { display: flex; align-items: center; gap: 6px; min-width: 0; }
.route-detail-head h2 { margin: 0; min-width: 0; color: var(--ink); font-size: 20px; letter-spacing: -0.025em; overflow-wrap: anywhere; }
.route-copy-btn { width: 28px; height: 28px; flex: 0 0 28px; border-radius: 8px; }
.route-detail-head p { margin: 5px 0 0; color: var(--muted); font-size: 12.5px; font-variant-numeric: tabular-nums; }
.route-detail-badges { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: 6px; }
.route-pin-section { display: grid; grid-template-columns: minmax(0, 1fr) minmax(260px, 1fr); align-items: end; gap: 14px; margin-top: 16px; padding: 15px 16px; border: 1px solid var(--glass-line); border-radius: var(--radius-md); background: var(--glass-field); box-shadow: var(--glass-inset); }
.route-pin-section.is-pinned { border-color: color-mix(in srgb, var(--brand) 32%, var(--glass-border)); background: color-mix(in srgb, var(--brand) 5%, var(--glass-field)); }
.route-pin-section.is-dirty { border-color: color-mix(in srgb, var(--warning) 36%, var(--glass-border)); }
.route-pin-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 7px; }
.route-pin-state-badge { padding: 1px 7px; font-size: 10px; }
.route-pin-section h3, .route-section-head h3 { margin: 0; color: var(--ink); font-size: 14px; font-weight: 650; }
.route-pin-section p, .route-section-head p { margin: 4px 0 0; color: var(--muted); font-size: 12px; line-height: 1.5; }
.route-pin-control { display: flex; align-items: center; gap: 8px; }
.route-pin-buttons { display: flex; align-items: center; gap: 6px; flex: 0 0 auto; }
.route-pin-control .button { flex: 0 0 auto; min-height: 38px; }
.route-pin-conflict { grid-column: 1 / -1; overflow-wrap: anywhere; }
.route-pool-section { display: grid; gap: 12px; padding-top: 18px; }
.route-section-head { display: flex; align-items: flex-start; justify-content: space-between; flex-wrap: wrap; gap: 10px; }
.route-pool-filters { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.route-pool-filter { display: inline-flex; align-items: center; gap: 5px; min-height: 28px; padding: 3px 10px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field); color: var(--muted); font: inherit; font-size: 11.5px; font-weight: 600; cursor: pointer; transition: border-color 0.14s ease, background 0.14s ease, color 0.14s ease; }
.route-pool-filter:hover:not(:disabled) { border-color: var(--glass-highlight); color: var(--ink); }
.route-pool-filter:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; }
.route-pool-filter:disabled { opacity: 0.48; cursor: not-allowed; }
.route-pool-filter-count { font-variant-numeric: tabular-nums; font-weight: 650; opacity: 0.85; }
.route-pool-filter.is-all.is-active { border-color: color-mix(in srgb, var(--brand) 38%, var(--glass-border)); background: var(--brand-soft); color: var(--brand-deep); }
[data-theme="dark"] .route-pool-filter.is-all.is-active { color: var(--brand); }
.route-pool-filter.is-available.is-active { border-color: color-mix(in srgb, var(--success) 32%, transparent); background: var(--success-soft); color: var(--success); }
.route-pool-filter.is-unavailable.is-active { border-color: color-mix(in srgb, var(--warning) 34%, transparent); background: var(--warning-soft); color: var(--warning); }
.route-filter-empty { display: grid; justify-items: center; gap: 10px; }
.route-credential-list { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.route-credential { min-width: 0; padding: 13px 14px; border: 1px solid var(--glass-line); border-left: 3px solid var(--success-fill); border-radius: var(--radius-md); background: var(--glass-field); box-shadow: var(--glass-inset); transition: border-color 0.14s ease, background 0.14s ease; }
.route-credential:hover { border-color: color-mix(in srgb, var(--brand) 28%, var(--glass-line)); }
.route-credential.pinned { border-color: color-mix(in srgb, var(--brand) 36%, var(--glass-border)); border-left-color: var(--brand); background: color-mix(in srgb, var(--brand) 7%, var(--glass-field)); }
.route-credential.unavailable { opacity: 0.78; border-style: dashed; border-left: 3px dashed var(--warning-fill); }
.route-credential-title { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; }
.route-credential-title > div { display: grid; min-width: 0; gap: 3px; }
.route-credential-status { justify-items: end; text-align: right; flex: 0 0 auto; }
.route-credential-title strong { color: var(--ink); font-size: 13.5px; font-weight: 650; overflow-wrap: anywhere; }
.route-key-name { display: inline-flex; align-items: center; gap: 4px; color: var(--muted); font-size: 11.5px; overflow-wrap: anywhere; }
.route-state { display: inline-flex; align-items: center; padding: 2px 7px; border-radius: var(--radius-pill); border: 1px solid transparent; flex: 0 0 auto; font-size: 10.5px; font-weight: 650; white-space: nowrap; }
.route-state.available { border-color: color-mix(in srgb, var(--success) 20%, transparent); background: var(--success-soft); color: var(--success); }
.route-state.unavailable { border-color: color-mix(in srgb, var(--warning) 24%, transparent); background: var(--warning-soft); color: var(--warning); }
.route-credential p { display: grid; grid-template-columns: 58px minmax(0, 1fr); align-items: start; gap: 8px; margin: 10px 0 0; color: var(--ink-soft); font-size: 11.5px; line-height: 1.45; overflow-wrap: anywhere; }
.route-credential p > span:first-child { color: var(--muted); font-size: 11px; padding-top: 2px; }
.route-model-chips { display: flex; flex-wrap: wrap; gap: 4px; min-width: 0; }
.route-credential code { padding: 2px 6px; border: 1px solid var(--glass-line); border-radius: 6px; background: var(--glass-field-strong); font-size: 11px; overflow-wrap: anywhere; }
.route-protocol-tags { display: flex; flex-wrap: wrap; gap: 4px; }
.route-protocol-tag { display: inline-flex; align-items: center; padding: 2px 8px; border: 1px solid var(--glass-line); border-radius: var(--radius-pill); background: var(--glass-field-strong); color: var(--ink-soft); font-size: 10.5px; font-weight: 600; line-height: 1.35; }
.route-protocol-tag.is-chat { border-color: rgba(16, 185, 129, 0.28); background: rgba(16, 185, 129, 0.10); color: #047857; }
.route-protocol-tag.is-responses { border-color: rgba(139, 92, 246, 0.28); background: rgba(139, 92, 246, 0.10); color: #6d28d9; }
.route-protocol-tag.is-messages { border-color: rgba(217, 119, 87, 0.30); background: rgba(217, 119, 87, 0.10); color: #b45309; }
.route-protocol-tag.is-gemini { border-color: rgba(59, 130, 246, 0.28); background: rgba(59, 130, 246, 0.10); color: #1d4ed8; }
[data-theme="dark"] .route-protocol-tag.is-chat { color: #6ee7b7; }
[data-theme="dark"] .route-protocol-tag.is-responses { color: #c4b5fd; }
[data-theme="dark"] .route-protocol-tag.is-messages { color: #fdba74; }
[data-theme="dark"] .route-protocol-tag.is-gemini { color: #93c5fd; }
.route-sr-sep { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; }
.route-empty { padding: 28px 14px; color: var(--muted); font-size: 13px; line-height: 1.6; text-align: center; }
.route-message { display: flex; flex: 0 0 auto; align-items: center; justify-content: space-between; gap: 12px; padding: 10px 14px; border: 1px solid var(--glass-line); border-radius: 10px; font-size: 12.5px; }
.route-message.error { border-color: color-mix(in srgb, var(--danger) 24%, var(--glass-line)); background: var(--danger-soft); color: var(--danger); }
.route-message.success { border-color: color-mix(in srgb, var(--success) 24%, var(--glass-line)); background: var(--success-soft); color: var(--success); }
@media (max-width: 1120px) {
  .route-pin-section { grid-template-columns: 1fr; align-items: stretch; }
}
@media (max-width: 850px) {
  .model-routes-view { flex: 0 0 auto; height: auto; }
  .route-workspace { flex: 0 0 auto; grid-template-columns: 1fr; }
  .route-workspace:not(.is-mobile-detail) .route-model-detail { display: none; }
  .route-workspace.is-mobile-detail .route-model-list { display: none; }
  .route-model-items { max-height: none; }
  .route-model-detail { overflow: visible; padding: 14px; }
  .route-mobile-back { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 12px; padding-bottom: 10px; border-bottom: 1px solid var(--glass-line); }
  .route-mobile-back-btn { min-height: 36px; }
}
@media (max-width: 640px) {
  .route-search-box input { min-height: 42px; font-size: 16px; }
  .route-search .button { min-height: 42px; }
  .route-list-footer .button { min-height: 36px; }
  .route-pin-section { padding: 13px; }
  .route-pin-control { align-items: stretch; flex-direction: column; }
  .route-pin-buttons { display: flex; gap: 8px; width: 100%; }
  .route-pin-buttons .button.primary { flex: 1 1 auto; }
  .route-pin-control select { min-height: 44px; font-size: 16px; }
  .route-pin-control .button { min-height: 44px; }
  .route-credential-list { grid-template-columns: 1fr; }
  .route-pool-filter { min-height: 36px; padding: 4px 11px; }
  .route-detail-badges { justify-content: flex-start; }
  .route-copy-btn { width: 34px; height: 34px; flex-basis: 34px; }
}
@media (prefers-reduced-transparency: reduce) {
  .route-model-list,
  .route-model-detail,
  .route-pin-section,
  .route-pool-filter,
  .route-credential,
  .route-credential.pinned,
  .route-message {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }

  .route-pool-filter.is-all.is-active {
    background: color-mix(in srgb, var(--brand) 14%, var(--panel));
    border-color: color-mix(in srgb, var(--brand) 48%, var(--panel));
  }

  .route-pool-filter.is-available.is-active {
    background: color-mix(in srgb, var(--success) 14%, var(--panel));
    border-color: color-mix(in srgb, var(--success) 48%, var(--panel));
  }

  .route-pool-filter.is-unavailable.is-active {
    background: color-mix(in srgb, var(--warning) 16%, var(--panel));
    border-color: color-mix(in srgb, var(--warning) 48%, var(--panel));
  }
}
</style>
