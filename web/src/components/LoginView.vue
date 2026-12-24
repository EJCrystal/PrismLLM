<script setup lang="ts">
import { ref } from 'vue'
import { api } from '../api'
import Icon from './Icon.vue'
import SecretInput from './SecretInput.vue'
import ThemeToggle from './ThemeToggle.vue'

const emit = defineEmits(['authenticated'])
const username = ref('')
const password = ref('')
const loading = ref(false)
const error = ref('')

async function submit() {
  if (!username.value.trim() || !password.value) {
    error.value = '请输入用户名和密码'
    return
  }
  loading.value = true
  error.value = ''
  try {
    const user = await api.login(username.value.trim(), password.value)
    emit('authenticated', user)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : String(cause)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <div class="login-topbar-mobile">
      <div class="login-mobile-brand">
        <div class="brand-mark dark">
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
          <small>Control plane</small>
        </div>
      </div>
      <ThemeToggle class="login-theme-toggle" />
    </div>
    <ThemeToggle class="login-theme-toggle login-theme-toggle-desktop" />
    <div class="login-art">
      <div class="login-orbit orbit-one"></div>
      <div class="login-orbit orbit-two"></div>
      <div class="login-copy">
        <div class="login-prism-stage" aria-hidden="true">
          <div class="login-prism-badge">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round">
              <path d="M12 3L4 19h16L12 3z" />
              <path d="M12 3l3.2 16" />
              <path d="M2 13l7.4-2.2" />
              <path d="M14.6 10.8L22 9" />
              <path d="M15.4 13.5L22 14.5" />
            </svg>
          </div>
          <span class="login-prism-beam"></span>
          <span class="login-prism-wordmark">PrismLLM</span>
        </div>
        <h1>把模型接入，<br />收进一个入口。</h1>
        <p>面向内部团队的自托管 LLM 网关。统一管理渠道、自动密钥池、跨协议转换与用量日志，上游凭据始终留在网关内。</p>
        <div class="login-capabilities">
          <div class="login-capability-card">
            <span class="login-capability-icon"><Icon name="layers" :size="17" /></span>
            <div>
              <strong>四协议原生透传与转换</strong>
              <small>覆盖 OpenAI Chat / Responses、Anthropic Messages 与 Gemini。</small>
            </div>
          </div>
          <div class="login-capability-card">
            <span class="login-capability-icon"><Icon name="activity" :size="17" /></span>
            <div>
              <strong>自动密钥池与提交前故障转移</strong>
              <small>按成功率与延迟评分，同分时优先选择空闲候选，响应提交前自动切换候选。</small>
            </div>
          </div>
          <div class="login-capability-card">
            <span class="login-capability-icon"><Icon name="shield-check" :size="17" /></span>
            <div>
              <strong>全链路用量与费用快照</strong>
              <small>记录 Token 与 USD 费用快照，支持多维度用量报表与失败诊断。</small>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div class="login-panel">
      <div class="login-card">
        <div class="login-brand">
          <div class="brand-mark dark">
            <svg viewBox="0 0 24 24" aria-hidden="true">
              <path d="M12 3L4 19h16L12 3z" />
              <path d="M12 3l3.2 16" />
              <path d="M2 13l7.4-2.2" />
              <path d="M14.6 10.8L22 9" />
              <path d="M15.4 13.5L22 14.5" />
            </svg>
          </div>
          <span>管理台</span>
        </div>
        <h2>登录控制面</h2>
        <p class="login-hint">使用首次启动时配置的管理员账号。</p>

        <form @submit.prevent="submit">
          <label class="field">
            <span>用户名</span>
            <input v-model="username" autocomplete="username" placeholder="admin" />
          </label>
          <label class="field">
            <span>密码</span>
            <SecretInput
              v-model="password"
              autocomplete="current-password"
              placeholder="输入管理员密码"
            />
          </label>
          <p v-if="error" class="form-error">{{ error }}</p>
          <button class="button primary full" type="submit" :disabled="loading">
            {{ loading ? '正在登录…' : '进入管理台' }}
          </button>
        </form>
        <p class="login-foot">会话使用 HttpOnly Cookie，写操作需要 CSRF Token。</p>
      </div>
    </div>
  </div>
</template>
