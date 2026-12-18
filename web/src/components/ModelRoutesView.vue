<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { api } from '../api'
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
  if (pinConflict.value === 'refresh') detail.value = null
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

function selectModel(modelId: string): void {
  if (modelId === selectedModelId.value || loadingModels.value || !confirmDiscardDraft()) return
  selectedModelId.value = modelId
  notice.value = ''
  void loadDetail(modelId)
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
</script>

<template>
  <section class="model-routes-view">
    <header class="route-page-head">
      <div>
        <h1>模型路由</h1>
        <p>候选密钥池由渠道模型映射自动生成；首选渠道优先尝试，其余候选按评分回退。</p>
      </div>
      <button class="button secondary" type="button" @click="emit('open-live-routing')">
        <Icon name="activity" />实时路由
      </button>
    </header>

    <div v-if="error" class="route-message error" role="alert">
      <span>{{ error }}</span>
      <button class="button secondary" type="button" @click="retry">重试</button>
    </div>
    <div v-if="notice" class="route-message success" role="status">{{ notice }}</div>

    <div class="route-workspace">
      <aside class="panel route-model-list" aria-label="模型列表">
        <form class="route-search" @submit.prevent="applySearch">
          <input v-model="searchDraft" type="search" placeholder="搜索模型 ID" aria-label="搜索模型 ID" />
          <button class="button secondary" type="submit">搜索</button>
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
            <span class="route-model-name">{{ model.modelId }}</span>
            <span class="route-model-meta">{{ model.availableCount }} / {{ model.totalCount }} 个可用密钥</span>
            <span v-if="model.pinnedChannelId" class="badge info">已设首选渠道</span>
          </button>
        </div>
        <footer class="route-list-footer">
          <span>{{ total }} 个模型</span>
          <div>
            <button class="button secondary" type="button" :disabled="offset === 0 || loadingModels" @click="pageBy(-1)">上一页</button>
            <button class="button secondary" type="button" :disabled="offset + limit >= total || loadingModels" @click="pageBy(1)">下一页</button>
          </div>
        </footer>
      </aside>

      <section class="panel route-model-detail" aria-label="模型路由详情">
        <div v-if="loadingDetail" class="route-empty">正在载入路由池…</div>
        <div v-else-if="!detail" class="route-empty">选择一个模型查看自动候选池。</div>
        <template v-else>
          <header class="route-detail-head">
            <div>
              <h2>{{ detail.modelId }}</h2>
              <p>{{ availableCount }} / {{ detail.availableCredentials.length }} 个密钥当前可参与路由</p>
            </div>
            <span class="badge neutral">自动密钥池</span>
          </header>

          <section class="route-pin-section" aria-labelledby="pin-title">
            <div>
              <h3 id="pin-title">首选渠道</h3>
              <p>首选渠道只在有可用密钥时排在最前；不可用或失败时仍会自动回退。</p>
            </div>
            <div class="route-pin-control">
              <select v-model="pinDraft" aria-label="首选渠道" :disabled="savingPin || loadingModels || props.pinEditingDisabled">
                <option value="">不固定渠道，全部候选按评分排序</option>
                <option v-if="stalePin" :value="stalePin.id">{{ stalePin.name }}（当前无可用密钥）</option>
                <option v-if="unavailableDraft" :value="pinDraft" disabled>{{ channelLabel(pinDraft) }}（草稿，已不可用）</option>
                <option v-for="channel in selectableChannels" :key="channel.id" :value="channel.id">{{ channel.name }}</option>
              </select>
              <button class="button primary" type="button" :disabled="!canSavePin" @click="savePin">
                {{ savingPin ? '保存中…' : '保存首选渠道' }}
              </button>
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
              <span class="route-count">{{ detail.availableCredentials.length }}</span>
            </div>

            <div v-if="!detail.availableCredentials.length" class="route-empty">
              目前没有渠道密钥映射到这个模型。到渠道设置中启用模型映射并授权密钥后，候选会自动出现。
            </div>
            <div v-else class="route-credential-list">
              <article
                v-for="credential in detail.availableCredentials"
                :key="[credential.channelId, credential.credentialId].join(':')"
                class="route-credential"
                :class="{ unavailable: !credential.selectable, pinned: credential.channelId === detail.pinnedChannelId }"
              >
                <div class="route-credential-title">
                  <div>
                    <strong>{{ credential.channelName }}</strong>
                    <span class="route-key-name">{{ credential.credentialName }}</span>
                  </div>
                  <div class="route-credential-status">
                    <span v-if="credential.channelId === detail.pinnedChannelId" class="badge info">首选渠道</span>
                    <span v-if="!credential.selectable || credential.channelId !== detail.pinnedChannelId" class="route-state" :class="credential.selectable ? 'available' : 'unavailable'">{{ reasonLabel(credential) }}</span>
                  </div>
                </div>
                <p><span>上游模型</span>{{ credential.upstreamModels.join('、') || '未授权' }}</p>
                <p><span>协议</span>{{ credential.protocols.join('、') || '无' }}</p>
              </article>
            </div>
          </section>
        </template>
      </section>
    </div>
  </section>
</template>

<style scoped>
.model-routes-view { display: grid; gap: 14px; min-width: 0; }
.route-page-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; }
.route-page-head h1 { margin: 0; color: var(--ink); font-size: 24px; line-height: 1.25; }
.route-page-head p { margin: 6px 0 0; color: var(--muted); font-size: 13px; line-height: 1.5; }
.route-page-head > button { flex: 0 0 auto; }
.route-workspace { display: grid; grid-template-columns: minmax(230px, 0.72fr) minmax(0, 1.8fr); align-items: start; gap: 14px; min-width: 0; }
.route-model-list, .route-model-detail { min-width: 0; padding: 14px; }
.route-model-list { display: grid; gap: 12px; }
.route-search { display: flex; gap: 8px; min-width: 0; }
.route-search input, .route-pin-control select { min-width: 0; width: 100%; }
.route-model-items { display: grid; gap: 6px; max-height: min(68vh, 720px); overflow: auto; }
.route-model-item { display: grid; justify-items: start; gap: 4px; width: 100%; padding: 10px 11px; border: 1px solid transparent; border-radius: 9px; background: transparent; color: var(--ink); text-align: left; cursor: pointer; }
.route-model-item:hover { border-color: var(--line); background: var(--glass-field); }
.route-model-item.selected { border-color: var(--line-strong); background: var(--brand-soft); }
.route-model-name { max-width: 100%; font-size: 13px; font-weight: 650; overflow-wrap: anywhere; }
.route-model-meta { color: var(--muted); font-size: 11px; }
.route-list-footer { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding-top: 10px; border-top: 1px solid var(--glass-line); color: var(--muted); font-size: 11px; }
.route-list-footer > div { display: flex; gap: 5px; }
.route-list-footer .button { min-height: 29px; padding: 4px 8px; font-size: 11px; }
.route-detail-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; padding-bottom: 14px; border-bottom: 1px solid var(--glass-line); }
.route-detail-head h2 { margin: 0; color: var(--ink); font-size: 19px; overflow-wrap: anywhere; }
.route-detail-head p { margin: 5px 0 0; color: var(--muted); font-size: 12px; }
.route-pin-section { display: grid; grid-template-columns: minmax(0, 1fr) minmax(240px, 0.8fr); align-items: end; gap: 14px; padding: 16px 0; border-bottom: 1px solid var(--glass-line); }
.route-pin-section h3, .route-section-head h3 { margin: 0; color: var(--ink); font-size: 14px; }
.route-pin-section p, .route-section-head p { margin: 5px 0 0; color: var(--muted); font-size: 12px; line-height: 1.5; }
.route-pin-control { display: flex; align-items: center; gap: 8px; }
.route-pin-control .button { flex: 0 0 auto; }
.route-pin-conflict { grid-column: 1 / -1; overflow-wrap: anywhere; }
.route-pool-section { display: grid; gap: 12px; padding-top: 16px; }
.route-section-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }
.route-count { display: inline-grid; place-items: center; min-width: 26px; height: 26px; padding: 0 7px; border-radius: 7px; background: var(--surface-solid); color: var(--ink-soft); font-size: 12px; font-weight: 650; }
.route-credential-list { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 9px; }
.route-credential { min-width: 0; padding: 11px; border: 1px solid var(--glass-line); border-radius: 10px; background: var(--glass-bg); }
.route-credential.pinned { border-color: var(--line-strong); background: var(--brand-soft); }
.route-credential.unavailable { opacity: 0.72; }
.route-credential-title { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; }
.route-credential-title > div { display: grid; min-width: 0; gap: 3px; }
.route-credential-status { justify-items: end; text-align: right; }
.route-credential-title strong { color: var(--ink); font-size: 13px; overflow-wrap: anywhere; }
.route-key-name { color: var(--muted); font-size: 11px; overflow-wrap: anywhere; }
.route-state { flex: 0 0 auto; font-size: 10px; }
.route-state.available { color: var(--success); }
.route-state.unavailable { color: var(--warning); }
.route-credential p { display: grid; grid-template-columns: 62px minmax(0, 1fr); gap: 7px; margin: 9px 0 0; color: var(--ink-soft); font-size: 11px; line-height: 1.4; overflow-wrap: anywhere; }
.route-credential p span { color: var(--muted); }
.route-empty { padding: 22px 12px; color: var(--muted); font-size: 13px; line-height: 1.55; text-align: center; }
.route-message { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 10px 12px; border: 1px solid var(--glass-line); border-radius: 9px; font-size: 12px; }
.route-message.error { background: var(--danger-soft); color: var(--danger); }
.route-message.success { background: var(--success-soft); color: var(--success); }
@media (max-width: 850px) {
  .route-workspace { grid-template-columns: 1fr; }
  .route-model-items { max-height: 280px; }
}
@media (max-width: 560px) {
  .route-page-head { flex-direction: column; align-items: stretch; }
  .route-page-head > button { align-self: flex-start; }
  .route-pin-section { grid-template-columns: 1fr; align-items: stretch; }
  .route-pin-control { align-items: stretch; flex-direction: column; }
  .route-pin-control .button { width: 100%; }
  .route-credential-list { grid-template-columns: 1fr; }
}
@media (prefers-reduced-transparency: reduce) {
  .route-model-list,
  .route-model-detail,
  .route-credential,
  .route-credential.pinned,
  .route-message {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>
