<script setup lang="ts">
import { computed } from 'vue'
import type { QuotaProvider } from '../types/api'
import type { ChannelQuotaDraft } from '../utils/channelQuota'
import SecretInput from './SecretInput.vue'

const props = withDefaults(defineProps<{
  draft: ChannelQuotaDraft
  providers: QuotaProvider[]
  loading?: boolean
  disabled?: boolean
  loadError?: string
  credentialId?: string
}>(), { credentialId: 'quota-query-credential' })
const emit = defineEmits<{ (event: 'reload'): void }>()
const missing = computed(() => props.draft.providerId && !props.providers.some(provider => provider.id === props.draft.providerId))
const systemMode = computed(() => props.draft.providerId === 'new-api' && props.draft.newApiMode === 'system')
const dedicatedMode = computed(() => systemMode.value || Boolean(props.draft.providerId && props.draft.providerId !== 'new-api' && props.draft.credentialSource === 'DEDICATED'))
const credentialSet = computed(() => props.draft.providerId === props.draft.savedProviderId && props.draft.savedCredentialSet)

function resetCredentialInput() {
  props.draft.credential = ''
  props.draft.clearCredential = false
}
function changeProvider() {
  props.draft.credentialSource = 'CHANNEL_KEY'
  resetCredentialInput()
}
</script>

<template>
  <div class="quota-fields">
    <label class="field">
      <span>额度查询插件</span>
      <select v-model="draft.providerId" :disabled="disabled || loading" @change="changeProvider">
        <option value="">不启用</option>
        <option v-if="missing" :value="draft.providerId">{{ draft.providerId }}（未加载）</option>
        <option v-for="provider in providers" :key="provider.id" :value="provider.id">{{ provider.displayName }}</option>
      </select>
    </label>
    <p v-if="loading" class="muted small" role="status">正在读取已安装插件…</p>
    <p v-else-if="loadError" class="callout warning" role="alert">
      无法读取额度查询插件：{{ loadError }}
      <button type="button" class="button ghost mini" :disabled="disabled" @click="emit('reload')">重新读取</button>
    </p>
    <p v-else-if="!providers.length" class="muted small">
      暂无已加载的额度查询插件，不影响创建和使用供应商。管理员可将可信 JAR 放入插件目录后重启服务；默认目录为 plugins，可通过 QUOTA_PLUGIN_DIR 设置。
      <button type="button" class="button ghost mini" :disabled="disabled" @click="emit('reload')">重新读取</button>
    </p>
    <p v-if="missing" class="callout warning">选中的插件尚未加载，请检查服务器插件目录和启动日志。</p>
    <template v-if="draft.providerId === 'new-api'">
      <label class="field">
        <span>查询认证方式</span>
        <select v-model="draft.newApiMode" :disabled="disabled" @change="resetCredentialInput">
          <option value="system">系统访问令牌 + 用户 ID</option>
          <option value="token">渠道模型密钥（需要上游支持账户额度）</option>
        </select>
      </label>
      <label v-if="systemMode" class="field">
        <span>New API 用户 ID</span>
        <input v-model="draft.userId" type="text" inputmode="numeric" maxlength="19" placeholder="例如 123" :disabled="disabled" />
        <small>填写系统访问令牌所属账户的用户 ID，必须与上游账户一致。</small>
      </label>
      <p v-if="!systemMode" class="muted small">仅适用于会返回账户额度的上游版本。若提示不支持，请改用系统访问令牌 + 用户 ID。</p>
    </template>
    <label v-else-if="draft.providerId" class="field">
      <span>查询凭据来源</span>
      <select v-model="draft.credentialSource" :disabled="disabled" @change="resetCredentialInput">
        <option value="CHANNEL_KEY">渠道模型密钥</option>
        <option value="DEDICATED">专用查询凭据</option>
      </select>
      <small>模型密钥受限而无法查询账户余额时，可选择同一上游账户的专用查询凭据。</small>
    </label>
    <template v-if="dedicatedMode">
      <label class="field" :for="credentialId">
        <span>{{ systemMode ? '系统访问令牌' : '专用查询凭据' }} <span v-if="credentialSet && !draft.clearCredential" class="badge success">已保存</span></span>
        <SecretInput :id="credentialId" v-model="draft.credential" :placeholder="credentialSet ? '留空保留原凭据，输入新凭据可替换' : '填写同一上游账户的查询凭据，不含 Bearer 前缀'" autocomplete="new-password" :disabled="disabled || draft.clearCredential" />
        <small v-if="systemMode">从上游账户设置中生成系统访问令牌。令牌单独加密保存，仅用于额度查询。</small>
        <small v-else>凭据独立加密保存，仅用于当前密钥所属账户的额度查询，不参与模型请求。</small>
      </label>
      <div v-if="credentialSet">
        <button type="button" class="button ghost mini" :disabled="disabled || Boolean(draft.credential)" @click="draft.clearCredential = !draft.clearCredential">{{ draft.clearCredential ? '撤销清除' : '清除已保存凭据' }}</button>
        <span v-if="draft.clearCredential" class="muted small">保存设置后清除凭据。</span>
      </div>
    </template>
    <details v-if="draft.providerId" class="quota-config">
      <summary>插件配置（可选）</summary>
      <label class="field">
        <span>JSON 配置</span>
        <textarea v-model="draft.configText" rows="5" spellcheck="false" :disabled="disabled" aria-label="额度插件 JSON 配置" />
        <small>一般保留空对象即可。子路径部署可填写 baseUrl 指定同站点根地址。这里仅保存非敏感参数，上游凭据由网关提供。</small>
      </label>
    </details>
  </div>
</template>

<style scoped>
.quota-fields { display: grid; gap: 16px; min-width: 0; }
.quota-fields p { margin: 0; overflow-wrap: anywhere; }
.quota-config summary { cursor: pointer; margin-bottom: 12px; }
.quota-config textarea { font-family: var(--font-mono, monospace); width: 100%; }
</style>
