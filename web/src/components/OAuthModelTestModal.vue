<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import type { ChannelModelTestResult, OAuthAccount } from '../types/api'
import { ApiError } from '../types/api'
import { runOAuthModelTest } from '../utils/oauthModelTest'
import {
  buildModelTestRequest,
  formatModelTestUsage,
  modelTestErrorView,
  modelTestProtocolLabel,
  modelTestResultTitle,
  modelTestResultTone,
  normalizeModelTestSettings,
} from '../utils/modelTest'
import { oauthProviderLabel, oauthProviderProtocols } from '../utils/oauthAccount'
import { formatDuration } from '../utils/format'
import { errorMessage } from '../utils/errorMessage'
import Modal from './Modal.vue'

const props = defineProps<{
  account: OAuthAccount
  models: string[]
}>()
const emit = defineEmits<{
  (event: 'close'): void
}>()

const protocols = computed(() => oauthProviderProtocols(props.account.provider))
const settings = ref(normalizeModelTestSettings(null))
const loadingSettings = ref(true)
const testing = ref(false)
const result = ref<ChannelModelTestResult | null>(null)
const resultUnknown = ref(false)
let testController: AbortController | null = null
const usageText = computed(() => formatModelTestUsage(result.value?.usage))
const errorView = computed(() => modelTestErrorView(result.value))
const form = reactive({
  model: props.models[0] ?? '',
  protocol: protocols.value[0] ?? '',
  prompt: settings.value.defaultPrompt,
})

onMounted(async () => {
  try {
    settings.value = normalizeModelTestSettings(await api.getModelTestSettings())
  } catch (cause) {
    notify(errorMessage(cause), 'warning')
  } finally {
    form.prompt = settings.value.defaultPrompt
    loadingSettings.value = false
  }
})

function resetPrompt() {
  form.prompt = settings.value.defaultPrompt
}

async function runTest() {
  if (testing.value) return
  const prompt = form.prompt.trim()
  if (!prompt) {
    notify('请输入测试提示词', 'error')
    return
  }
  if (!form.model) {
    notify('请选择要测试的模型', 'error')
    return
  }
  testing.value = true
  result.value = null
  resultUnknown.value = false
  const startedAt = performance.now()
  const controller = new AbortController()
  testController = controller
  try {
    result.value = await runOAuthModelTest(
      props.account.id,
      buildModelTestRequest({ model: form.model, protocol: form.protocol, prompt }),
      { background: props.account.authMethod === 'agy', signal: controller.signal },
    )
    notify(result.value.success ? '模型连通性测试成功' : '模型连通性测试失败', result.value.success ? 'success' : 'error')
  } catch (cause) {
    if (controller.signal.aborted) return
    resultUnknown.value = !(cause instanceof ApiError && cause.status >= 400)
    result.value = {
      success: false,
      model: form.model,
      protocol: form.protocol,
      keyId: null,
      keyName: props.account.name,
      statusCode: null,
      latencyMs: Math.round(performance.now() - startedAt),
      prompt,
      reasoningEffort: null,
      responseText: null,
      errorMessage: errorMessage(cause),
      usage: null,
    }
    notify(errorMessage(cause), 'error')
  } finally {
    if (testController === controller) testController = null
    testing.value = false
  }
}

onBeforeUnmount(() => testController?.abort())
</script>

<template>
  <Modal title="订阅账号连通性测试" wide @close="emit('close')">
    <form class="form-grid model-test-form" @submit.prevent="runTest">
      <div class="model-test-summary">
        <div>
          <span class="muted small">测试账号</span>
          <code>{{ account.accountEmail || account.name }}</code>
        </div>
        <span class="badge neutral">{{ oauthProviderLabel(account.provider) }}</span>
      </div>

      <div class="model-test-grid">
        <label class="field">
          <span>测试模型</span>
          <select v-model="form.model" :disabled="testing || models.length === 0">
            <option v-for="model in models" :key="model" :value="model">{{ model }}</option>
          </select>
          <small v-if="models.length === 0 && account.authMethod === 'agy' && !account.modelCatalog?.length">该账号还没有登录确认的 CLI 模型目录；请重新登录官方 agy 后重试。</small>
          <small v-else-if="models.length === 0 && account.authMethod === 'agy'">该账号的模型授权与 CLI 模型目录没有匹配项；请在账号设置的「模型授权」里勾选目录内的模型。</small>
          <small v-else-if="models.length === 0">该账号还没有可测试的模型；请先在账号设置的「模型授权」里同步目录并勾选模型。</small>
        </label>
        <label class="field">
          <span>协议</span>
          <select v-model="form.protocol" :disabled="testing || protocols.length === 0">
            <option v-for="protocol in protocols" :key="protocol" :value="protocol">
              {{ modelTestProtocolLabel(protocol) }}
            </option>
          </select>
        </label>
      </div>

      <label class="field">
        <span>测试提示词</span>
        <textarea
          v-model="form.prompt"
          rows="5"
          maxlength="4000"
          placeholder="输入用于测试的提示词"
          :disabled="loadingSettings || testing"
        ></textarea>
        <small>
          {{ form.prompt.length }}/4000 · 使用账号自己的凭据与官方端点发送一次真实请求，最多 128 输出 token，超时 45 秒。
          <button type="button" class="link-button" @click="resetPrompt">恢复全局默认</button>
        </small>
      </label>

      <div v-if="result" class="callout model-test-result" :class="modelTestResultTone(result)">
        <div class="model-test-result-head">
          <strong>{{ resultUnknown ? '测试结果未确认' : modelTestResultTitle(result) }}</strong>
          <span v-if="result.statusCode" class="badge" :class="modelTestResultTone(result)">HTTP {{ result.statusCode }}</span>
          <span class="muted small">{{ formatDuration(result.latencyMs) }}</span>
        </div>
        <div v-if="result.success" class="model-test-reported-model">
          <span class="muted small">上游响应中的模型标识</span>
          <code>{{ result.upstreamReportedModel || '上游未返回' }}</code>
          <small class="muted">这是上游响应声明的值，不能独立证明实际执行的模型。</small>
        </div>
        <div v-if="errorView" class="model-test-error">
          <strong>{{ errorView.title }}</strong>
          <p v-if="errorView.hint" class="model-test-error-hint">{{ errorView.hint }}</p>
          <code v-if="errorView.detail" class="model-test-error-detail">{{ errorView.detail }}</code>
        </div>
        <pre v-if="result.responseText" class="model-test-response">{{ result.responseText }}</pre>
        <small v-if="usageText" class="muted">{{ usageText }}</small>
      </div>
    </form>
    <template #footer>
      <button type="button" class="button ghost" @click="emit('close')">关闭</button>
      <button
        type="button"
        class="button primary"
        :disabled="loadingSettings || testing || models.length === 0 || protocols.length === 0"
        @click="runTest"
      >
        {{ testing ? '测试中…' : '开始测试' }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.model-test-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px;
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
}

.model-test-summary > div {
  display: grid;
  min-width: 0;
  gap: 4px;
}

.model-test-summary code {
  overflow-wrap: anywhere;
}

.model-test-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  align-items: start;
  gap: 12px;
}

.model-test-result {
  display: grid;
  gap: 8px;
}

.model-test-result-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.model-test-error {
  display: grid;
  gap: 5px;
  margin: 0;
  overflow-wrap: anywhere;
}

.model-test-error-hint {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.55;
}

.model-test-error-detail {
  justify-self: start;
  padding: 3px 7px;
  border: 1px solid var(--glass-line);
  border-radius: 6px;
  background: var(--glass-field);
  color: var(--muted);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  overflow-wrap: anywhere;
}

.model-test-reported-model {
  display: grid;
  min-width: 0;
  gap: 4px;
}

.model-test-reported-model code {
  overflow-wrap: anywhere;
}

.model-test-response {
  max-height: 220px;
  margin: 0;
  padding: 10px;
  overflow: auto;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--glass-field);
  color: var(--ink);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

@media (max-width: 600px) {
  .model-test-summary {
    align-items: flex-start;
    flex-direction: column;
  }

  .model-test-grid {
    grid-template-columns: 1fr;
  }
}
</style>
