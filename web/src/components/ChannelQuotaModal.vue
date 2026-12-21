<script setup lang="ts">
import { computed, onMounted, reactive, ref, toRef, watch } from 'vue'
import { api } from '../api'
import type { Channel, ChannelQuotaSettings, ChannelQuotaSnapshot, QuotaProvider } from '../types/api'
import { buildQuotaDraftSettings, createQuotaDraft, quotaBalance, quotaStatus, validateQuotaDraft } from '../utils/channelQuota'
import { formatTime } from '../utils/format'
import Modal from './Modal.vue'
import ChannelQuotaFields from './ChannelQuotaFields.vue'

const props = defineProps<{ channel: Channel }>()
const emit = defineEmits<{
  (event: 'close'): void
  (event: 'saved', channel: Channel): void
}>()
const providers = ref<QuotaProvider[]>([])
const loading = ref(true)
const saving = ref(false)
const querying = ref(false)
const error = ref('')
const result = ref<ChannelQuotaSnapshot | null>(null)
const targetKeyId = ref(props.channel.keys?.[0]?.id || '')
const selectedKey = computed(() => props.channel.keys?.find((key) => key.id === targetKeyId.value))
const currentQuota = computed(() => selectedKey.value?.quota)
const draft = reactive(createQuotaDraft())
const providerId = toRef(draft, 'providerId')
const credentialSet = computed(() => draft.providerId === draft.savedProviderId && draft.savedCredentialSet)
const dedicatedMode = computed(() => draft.providerId === 'new-api' ? draft.newApiMode === 'system' : draft.credentialSource === 'DEDICATED')
const missing = computed(() => providerId.value && !providers.value.some(provider => provider.id === providerId.value))
function settingsSignature() {
  try { return JSON.stringify(buildQuotaDraftSettings(draft)) } catch { return null }
}
const savedSettings = ref<string | null>(settingsSignature())
function syncForm(quota: ChannelQuotaSettings | null | undefined) {
  Object.assign(draft, createQuotaDraft(quota))
  result.value = null
  error.value = ''
  savedSettings.value = settingsSignature()
}
function resetForm() { syncForm(currentQuota.value) }
resetForm()
watch(targetKeyId, resetForm)
const dirty = computed(() => {
  const signature = settingsSignature()
  return signature == null || signature !== savedSettings.value
})
const state = computed(() => result.value ? quotaStatus(result.value) : null)

async function loadProviders() {
  error.value = ''
  loading.value = true
  try { providers.value = await api.listQuotaProviders() }
  catch (cause) { error.value = cause instanceof Error ? cause.message : String(cause) }
  finally { loading.value = false }
}

async function save() {
  const keyId = selectedKey.value?.id
  if (!keyId) return
  error.value = ''
  saving.value = true
  try {
    const settings = validateQuotaDraft(draft)
    const channel = await api.updateChannelKeyQuota(props.channel.id, keyId, settings)
    const quota = channel.keys.find((key) => key.id === keyId)?.quota
    if (!quota) throw new Error('保存成功，但未返回目标密钥的额度配置')
    syncForm(quota)
    emit('saved', channel)
  } catch (cause) { error.value = cause instanceof Error ? cause.message : String(cause) }
  finally { saving.value = false }
}

async function query() {
  const keyId = selectedKey.value?.id
  if (!keyId) return
  querying.value = true
  error.value = ''
  result.value = null
  try { result.value = await api.queryChannelKeyQuota(props.channel.id, keyId) }
  catch (cause) { error.value = cause instanceof Error ? cause.message : String(cause) }
  finally { querying.value = false }
}

onMounted(loadProviders)
</script>

<template>
  <Modal :title="'渠道额度 · ' + channel.name" @close="$emit('close')">
    <div class="quota-panel">
      <p class="muted small">按密钥配置其所属上游账户，分别查询余额。同一账户的多个密钥可能显示相同余额，请勿相加。</p>
      <label class="field">
        <span>查询密钥</span>
        <select v-model="targetKeyId" :disabled="!selectedKey || saving || querying || dirty">
          <option v-if="!channel.keys?.length" value="" disabled>暂无已保存密钥</option>
          <option v-for="key in channel.keys" :key="key.id" :value="key.id">{{ key.name }}{{ key.quota?.providerId ? '（已配置）' : '（未启用）' }}</option>
        </select>
        <small v-if="selectedKey">此密钥独立保存账户配置和查询令牌，查询失败时不会切换到其他密钥。</small>
        <small v-else>请先为此渠道添加并保存密钥，再配置和查询额度。</small>
      </label>
      <ChannelQuotaFields :draft="draft" :providers="providers" :loading="loading" :disabled="!selectedKey || saving || querying" @reload="loadProviders" />
      <div v-if="dirty" class="quota-unsaved">
        <p class="muted small">配置已修改，请保存后查询。保存或放弃修改后可切换密钥。</p>
        <button type="button" class="button ghost mini" :disabled="saving || querying" @click="resetForm">放弃修改</button>
      </div>
      <p v-if="error" class="callout danger" role="alert">{{ error }}</p>
      <div v-if="querying" class="callout" role="status">正在查询上游账户额度…</div>
      <section v-else-if="result && !dirty" class="quota-result" aria-live="polite">
        <div class="quota-result-head">
          <span>上游账户剩余额度</span>
          <span class="badge" :class="state?.className || 'neutral'">{{ state?.label || '未知状态' }}</span>
        </div>
        <strong class="quota-balance">{{ quotaBalance(result) }}</strong>
        <dl class="quota-facts">
          <template v-if="result.targetKeyId">
            <dt>所属密钥</dt><dd>{{ selectedKey?.name }}<small class="muted quota-key-id">ID：{{ result.targetKeyId }}</small></dd>
          </template>
          <template v-if="result.credentialSource === 'DEDICATED'">
            <dt>查询凭据</dt><dd>{{ result.providerId === 'new-api' && currentQuota?.config.authMode === 'system' ? '系统访问令牌' : '独立查询凭据' }}</dd>
            <template v-if="result.providerId === 'new-api' && currentQuota?.config.userId">
              <dt>账户用户 ID</dt><dd>{{ currentQuota.config.userId }}</dd>
            </template>
          </template>
          <template v-if="result.queryKey">
            <dt>查询密钥</dt>
            <dd>
              <span>{{ result.queryKey.name }}</span>
              <small class="muted quota-key-id">ID：{{ result.queryKey.id }}</small>
            </dd>
          </template>
          <template v-if="result.used != null"><dt>已用</dt><dd>{{ result.used }} {{ result.unit }}</dd></template>
          <template v-if="result.limit != null"><dt>总额度</dt><dd>{{ result.limit }} {{ result.unit }}</dd></template>
          <template v-if="result.planName"><dt>套餐</dt><dd>{{ result.planName }}</dd></template>
          <dt>查询时间</dt><dd>{{ formatTime(result.checkedAt) }}</dd>
        </dl>
        <p v-if="result.message" class="small" :class="'text-' + (state?.className || 'neutral')">{{ result.message }}</p>
        <p class="muted small">{{ result.cached ? '已使用最近查询的缓存。' : '' }}结果缓存 60 秒，再次查询会复用有效缓存。</p>
      </section>
    </div>
    <template #footer>
      <button type="button" class="button ghost" @click="$emit('close')">关闭</button>
      <button type="button" class="button subtle" :disabled="!selectedKey || !dirty || saving || querying || loading" @click="save">{{ saving ? '保存中…' : '保存设置' }}</button>
      <button type="button" class="button primary" :disabled="!selectedKey || !providerId || dirty || missing || saving || querying || loading || (dedicatedMode && !credentialSet)" @click="query">{{ querying ? '查询中…' : '查询额度' }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.quota-panel { display: grid; gap: 16px; min-width: 0; }
.quota-panel p { margin: 0; overflow-wrap: anywhere; }
.quota-unsaved { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.quota-result {
  display: grid;
  gap: 14px;
  padding: 16px;
  border: 1px solid var(--glass-line);
  border-radius: 12px;
  background: var(--glass-field);
}
.quota-result-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.quota-balance { font-size: 28px; line-height: 1.3; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
.quota-facts { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 9px 20px; margin: 0; font-size: 13px; }
.quota-facts dt { color: var(--muted); }
.quota-facts dd { margin: 0; text-align: right; overflow-wrap: anywhere; }
.quota-key-id { display: block; margin-top: 4px; font-size: 11px; line-height: 1.5; }
@media (prefers-reduced-transparency: reduce) {
  .quota-result {
    background: var(--panel);
    border-color: var(--line);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>
