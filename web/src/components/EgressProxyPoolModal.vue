<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import { ApiError, type EgressPoolEntry, type ProxyBinding } from '../types/api'
import { clearAllUpstreamModelCache } from '../upstreamModelCache'
import { blockedChannelProxyHosts } from '../utils/channelEgress'
import { buildChannelProxyPayload, proxyAuthenticationEnabled, type ChannelEgressProxyDraft } from '../utils/channelForm'
import { keyStateBadge } from '../utils/channelKey'
import { errorMessage } from '../utils/errorMessage'
import Modal from './Modal.vue'
import SecretInput from './SecretInput.vue'

const emit = defineEmits<{
  (event: 'close'): void
  (event: 'hosts-changed'): void
  (event: 'edit-binding', binding: ProxyBinding): void
}>()
const entries = ref<EgressPoolEntry[]>([])
const loading = ref(false)
const failure = ref('')
const expanded = ref('')
const draft = ref<ChannelEgressProxyDraft | null>(null)
const editing = computed(() => entries.value.find(item => item.id === draft.value?.id))
const busy = ref(false)
const testing = ref('')
const query = ref('')
const filtered = computed(() => {
  const search = query.value.trim().toLowerCase()
  return entries.value.filter(item => !search || [item.name, item.url, item.id].some(field => field.toLowerCase().includes(search)) ||
    item.bindings.some(binding => [binding.channelName, binding.keyName].some(field => field.toLowerCase().includes(search))))
})

async function load() {
  failure.value = ''
  loading.value = true
  try {
    entries.value = await api.listEgressProxies(true)
  } catch (cause) {
    failure.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

function edit(entry?: EgressPoolEntry) {
  draft.value = entry ? { ...entry, authenticationEnabled: proxyAuthenticationEnabled(entry) } : { id: '', name: '', url: '' }
}

async function save() {
  if (busy.value || !draft.value) return
  busy.value = true
  try {
    const payload = buildChannelProxyPayload(draft.value)
    payload.expectedRevision = editing.value?.revision
    try {
      await api.saveEgressProxy(payload)
    } catch (cause) {
      if (!(cause instanceof ApiError) || cause.code !== 'channel_proxy_host_not_allowed') throw cause
      const settings = await api.getChannelEgressSettings()
      const missing = blockedChannelProxyHosts([payload.url], settings.effectiveHosts)
      if (!missing.length) throw cause
      if (!window.confirm('是否将 ' + missing[0] + ' 加入全局代理白名单并重试保存？')) return
      await api.updateChannelEgressSettings({ hosts: [...settings.hosts, ...missing], expectedRevision: settings.revision })
      emit('hosts-changed')
      await api.saveEgressProxy(payload)
    }
    clearAllUpstreamModelCache()
    notify(payload.id ? '出口代理已更新' : '已添加出口代理')
    draft.value = null
    query.value = ''
    await load()
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    busy.value = false
  }
}

async function remove(entry: EgressPoolEntry) {
  if (busy.value || entry.bindings.length || !window.confirm('确定删除出口代理「' + entry.name + '」？')) return
  busy.value = true
  try {
    await api.deleteEgressProxy(entry.id)
    notify('已删除出口代理')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  } finally {
    await load()
    busy.value = false
  }
}

async function test(entry: EgressPoolEntry) {
  if (testing.value) return
  testing.value = entry.id
  try {
    await api.testEgressProxy(entry.id)
    notify(entry.name + ' 已连通 example.com')
  } catch (cause) {
    notify(entry.name + ' · ' + errorMessage(cause), 'error')
  } finally {
    testing.value = ''
  }
}

function close() {
  if (busy.value) return
  if (draft.value) draft.value = null
  else emit('close')
}

onMounted(load)
</script>

<template>
  <Modal :title="draft ? (draft.id ? '编辑出口代理' : '添加出口代理') : '出口代理池'" eyebrow="系统配置" :wide="!draft" mobile-fullscreen @close="close">
    <form v-if="draft" id="pool-editor" class="form-grid" @submit.prevent="save">
      <p v-if="editing?.bindings.length" class="small">保存后将影响使用此代理的 {{ editing.bindings.length }} 个密钥。</p>
      <label class="field">
        <span>代理名称</span>
        <input v-model="draft.name" required maxlength="100" placeholder="例如：东京出口" :disabled="busy" />
      </label>
      <label class="field">
        <span>代理地址</span>
        <textarea v-model="draft.url" required rows="2" maxlength="500" placeholder="http://主机:端口 或 socks5://主机:端口" autocomplete="off" spellcheck="false" :disabled="busy"></textarea>
        <small>账号密码请单独填写。非回环主机需要在代理白名单中放行。</small>
      </label>
      <label class="pool-auth">
        <input v-model="draft.authenticationEnabled" type="checkbox" :disabled="busy" />账号密码认证
      </label>
      <template v-if="draft.authenticationEnabled">
        <label class="field"><span>代理账号</span><input v-model="draft.username" required autocomplete="off" :disabled="busy" /></label>
        <label class="field"><span>代理密码</span>
          <SecretInput v-model="draft.password" :placeholder="draft.passwordSet ? '留空保持原密码' : '输入代理密码'" autocomplete="new-password" :disabled="busy" />
          <small v-if="draft.passwordSet">更换协议、主机或端口时，请重新填写密码或关闭认证。</small>
        </label>
      </template>
    </form>
    <template v-else>
      <div class="pool-tools">
        <label class="search-box">
          <input v-model="query" type="search" aria-label="搜索出口代理" placeholder="搜索代理、地址或密钥" />
        </label>
        <button class="button primary" :disabled="busy || loading" @click="edit()">添加代理</button>
      </div>
      <p v-if="failure" role="alert" class="text-danger">{{ failure }} <button class="button ghost mini" @click="load">重试</button></p>
      <p v-else-if="loading" class="muted">正在加载代理池…</p>
      <p v-else-if="!filtered.length" class="muted">{{ entries.length ? '没有匹配的代理或密钥' : '添加代理后，可在提供商的密钥设置中选择绑定。' }}</p>
      <article v-for="entry in filtered" v-else :key="entry.id" class="pool-entry">
        <div class="pool-row">
          <div class="pool-name">
            <strong>{{ entry.name }}</strong>
            <small class="muted">{{ entry.url }} · {{ entry.id.slice(-8) }}</small>
          </div>
          <button type="button" class="button subtle mini pool-count" :disabled="!entry.bindings.length" :aria-expanded="expanded === entry.id" @click="expanded = expanded === entry.id ? '' : entry.id">
            {{ new Set(entry.bindings.map(key => key.channelId)).size }} 个提供商 · {{ entry.bindings.length }} 个密钥
          </button>
          <div class="pool-actions">
            <button class="button ghost mini" :disabled="busy || !!testing" title="通过代理访问 https://example.com/" @click="test(entry)">{{ testing === entry.id ? '测试中…' : '测试' }}</button>
            <button class="button ghost mini" :disabled="busy || testing === entry.id" @click="edit(entry)">编辑</button>
            <button class="button ghost mini" :disabled="busy || testing === entry.id || !!entry.bindings.length" :title="entry.bindings.length ? '请先解除所有密钥绑定' : '删除出口代理'" @click="remove(entry)">删除</button>
          </div>
        </div>
        <div v-if="expanded === entry.id && entry.bindings.length" class="pool-bindings">
          <div v-for="binding in entry.bindings" :key="binding.keyId" class="pool-binding">
            <span>{{ binding.channelName }}</span><strong>{{ binding.keyName }}</strong>
            <span :class="['badge', keyStateBadge(binding.state).class]">{{ keyStateBadge(binding.state).label }}</span>
            <button class="button ghost mini" @click="emit('edit-binding', binding)">编辑绑定</button>
          </div>
        </div>
      </article>
    </template>
    <template #footer>
      <template v-if="draft">
        <button type="button" class="button ghost" :disabled="busy" @click="close">取消</button>
        <button type="submit" form="pool-editor" class="button primary" :disabled="busy">{{ busy ? '保存中…' : '保存代理' }}</button>
      </template>
      <template v-else>
        <span class="muted small">测试通过代理访问 example.com</span>
        <button type="button" class="button ghost" :disabled="busy || loading" @click="load">刷新</button>
      </template>
    </template>
  </Modal>
</template>

<style scoped>
.pool-tools, .pool-actions, .pool-auth { display: flex; align-items: center; gap: 8px; }
.pool-auth input { width: auto; }
.pool-tools { margin-bottom: 14px; }
.pool-tools .search-box { flex: 1; }
.field textarea { field-sizing: content; overflow-wrap: anywhere; }
.pool-entry { border-top: 1px solid var(--line); padding: 14px 0; }
.pool-row, .pool-binding { display: grid; align-items: center; gap: 10px; grid-template-columns: minmax(0, 1fr) auto auto; }
.pool-name { display: grid; gap: 4px; overflow-wrap: anywhere; }
.pool-name small { font-variant-numeric: tabular-nums; }
.pool-bindings { margin-top: 10px; background: var(--surface-solid); padding: 4px 12px; border-radius: 10px; }
.pool-binding { grid-template-columns: repeat(2, minmax(0, 1fr)) auto auto; padding: 8px 0; font-size: 13px; overflow-wrap: anywhere; }
.pool-binding + .pool-binding { border-top: 1px solid var(--line); }
@media (max-width: 680px) {
  .pool-row { grid-template-columns: minmax(0, 1fr); justify-items: start; }
  .pool-binding { grid-template-columns: minmax(0, 1fr) auto; }
  .pool-binding strong { grid-column: 1; grid-row: 2; }
  .pool-binding .badge { justify-self: end; }
}
</style>
