<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import { errorMessage } from '../utils/errorMessage'
import type { Channel, ModelRouteCredential, ModelRouteProfile, ModelRouteRule, ModelRouteSelector } from '../types/api'

const props = defineProps<{ modelId?: string; readOnly: boolean }>()
const emit = defineEmits<{ changed: [] }>()

const channels = ref<Channel[]>([])
const profiles = ref<ModelRouteProfile[]>([])
const rules = ref<ModelRouteRule[]>([])
const loading = ref(false)
const error = ref('')
const preview = ref<ModelRouteCredential[]>([])

const profileName = ref('')
const profileSelectors = ref<ModelRouteSelector[]>([{ type: 'channel', channelId: '' }])
const ruleName = ref('')
const rulePattern = ref('')
const ruleMatchType = ref('exact')
const rulePriority = ref(0)
const ruleStop = ref(false)
const ruleProfileId = ref('')

const channelOptions = computed(() => channels.value.slice().sort((a, b) => a.name.localeCompare(b.name)))
const profileNameById = computed(() => new Map(profiles.value.map(profile => [profile.id, profile.name])))

function selectorLabel(selector: ModelRouteSelector): string {
  if (selector.type === 'channel_tag') return `标签 ${selector.tag || ''}`
  const channel = channels.value.find(item => item.id === selector.channelId)
  if (selector.type === 'channel_key') return `${channel?.name || selector.channelId} / ${selector.keyId || ''}`
  return channel?.name || selector.channelId || ''
}

function addSelector() {
  profileSelectors.value.push({ type: 'channel', channelId: '' })
}

function removeSelector(index: number) {
  profileSelectors.value.splice(index, 1)
  if (!profileSelectors.value.length) addSelector()
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    const [profileResponse, ruleResponse, channelResponse] = await Promise.all([
      api.listModelRouteProfiles(),
      api.listModelRouteRules(),
      api.listChannels(),
    ])
    profiles.value = profileResponse.items
    rules.value = ruleResponse.items
    channels.value = channelResponse
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

async function createProfile() {
  if (props.readOnly) return
  const selectors = profileSelectors.value.filter(selector =>
    selector.type === 'channel_tag' ? !!selector.tag?.trim() : !!selector.channelId?.trim(),
  )
  if (!profileName.value.trim() || !selectors.length) {
    notify('请填写模板名称并至少选择一个渠道或标签', 'warning')
    return
  }
  try {
    await api.createModelRouteProfile({ name: profileName.value.trim(), selectors })
    profileName.value = ''
    profileSelectors.value = [{ type: 'channel', channelId: '' }]
    await load()
    notify('路由模板已创建')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  }
}

async function deleteProfile(profile: ModelRouteProfile) {
  if (props.readOnly) return
  if (!window.confirm(`删除路由模板「${profile.name}」？`)) return
  try {
    await api.deleteModelRouteProfile(profile.id, profile.revision)
    await load()
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  }
}

async function createRule() {
  if (props.readOnly) return
  if (!ruleName.value.trim() || !rulePattern.value.trim() || !ruleProfileId.value) {
    notify('请填写规则名称、匹配表达式并选择模板', 'warning')
    return
  }
  try {
    await api.createModelRouteRule({
      name: ruleName.value.trim(),
      enabled: true,
      priority: rulePriority.value,
      matchType: ruleMatchType.value,
      modelPattern: rulePattern.value.trim(),
      profileId: ruleProfileId.value,
      stop: ruleStop.value,
    })
    ruleName.value = ''
    rulePattern.value = ''
    emit('changed')
    await load()
    notify('路由规则已创建')
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  }
}

async function deleteRule(rule: ModelRouteRule) {
  if (props.readOnly) return
  if (!window.confirm(`删除路由规则「${rule.name}」？`)) return
  try {
    await api.deleteModelRouteRule(rule.id, rule.revision)
    emit('changed')
    await load()
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  }
}

async function runPreview() {
  if (!props.modelId) return
  try {
    preview.value = (await api.previewModelRouteRule(props.modelId)).entries
  } catch (cause) {
    notify(errorMessage(cause), 'error')
  }
}

onMounted(load)
</script>

<template>
  <div class="route-rules-panel">
    <p v-if="loading" class="muted small" role="status">正在读取路由规则…</p>
    <p v-else-if="error" class="text-danger small" role="alert">{{ error }}</p>
    <template v-else>
      <section class="route-rule-section">
        <h3>路由模板</h3>
        <ul class="route-rule-list">
          <li v-for="profile in profiles" :key="profile.id">
            <strong>{{ profile.name }}</strong>
            <span class="muted small">{{ profile.selectors.map(selectorLabel).join(' → ') }}</span>
            <button v-if="!readOnly" type="button" class="button ghost mini" @click="deleteProfile(profile)">删除</button>
          </li>
          <li v-if="!profiles.length" class="muted small">还没有路由模板。</li>
        </ul>
        <div v-if="!readOnly" class="route-rule-form">
          <input v-model="profileName" placeholder="模板名称" />
          <div v-for="(selector, index) in profileSelectors" :key="index" class="route-selector-row">
            <select v-model="selector.type">
              <option value="channel">渠道</option>
              <option value="channel_key">渠道密钥</option>
              <option value="channel_tag">渠道标签</option>
            </select>
            <select v-if="selector.type !== 'channel_tag'" v-model="selector.channelId">
              <option value="">选择渠道</option>
              <option v-for="channel in channelOptions" :key="channel.id" :value="channel.id">{{ channel.name }}</option>
            </select>
            <select v-if="selector.type === 'channel_key'" v-model="selector.keyId">
              <option value="">选择密钥</option>
              <option v-for="key in channelOptions.find(item => item.id === selector.channelId)?.keys || []" :key="key.id" :value="key.id">{{ key.name }}</option>
            </select>
            <input v-if="selector.type === 'channel_tag'" v-model="selector.tag" placeholder="标签" />
            <button type="button" class="button ghost mini" @click="removeSelector(index)">移除</button>
          </div>
          <div class="route-inline-actions">
            <button type="button" class="button ghost mini" @click="addSelector">添加选择器</button>
            <button type="button" class="button primary mini" @click="createProfile">创建模板</button>
          </div>
        </div>
      </section>

      <section class="route-rule-section">
        <h3>路由规则</h3>
        <ul class="route-rule-list">
          <li v-for="rule in rules" :key="rule.id">
            <strong>{{ rule.name }}</strong>
            <span class="muted small">{{ rule.matchType }} {{ rule.modelPattern }} → {{ profileNameById.get(rule.profileId) || rule.profileId }} · P{{ rule.priority }}{{ rule.stop ? ' · stop' : '' }}</span>
            <button v-if="!readOnly" type="button" class="button ghost mini" @click="deleteRule(rule)">删除</button>
          </li>
          <li v-if="!rules.length" class="muted small">还没有路由规则。</li>
        </ul>
        <div v-if="!readOnly" class="route-rule-form">
          <input v-model="ruleName" placeholder="规则名称" />
          <select v-model="ruleMatchType">
            <option value="exact">exact</option>
            <option value="prefix">prefix</option>
            <option value="glob">glob</option>
            <option value="regex">regex</option>
          </select>
          <input v-model="rulePattern" placeholder="模型表达式，例如 claude-*" />
          <select v-model="ruleProfileId">
            <option value="">选择模板</option>
            <option v-for="profile in profiles" :key="profile.id" :value="profile.id">{{ profile.name }}</option>
          </select>
          <input v-model.number="rulePriority" type="number" min="0" placeholder="优先级" />
          <label class="small"><input v-model="ruleStop" type="checkbox" /> stop</label>
          <button type="button" class="button primary mini" @click="createRule">创建规则</button>
        </div>
        <div v-if="modelId" class="route-inline-actions">
          <button type="button" class="button subtle mini" @click="runPreview">预览当前模型</button>
          <span class="muted small">{{ preview.length }} 条有效条目</span>
        </div>
      </section>
    </template>
  </div>
</template>

<style scoped>
.route-rules-panel { display: grid; gap: 14px; margin-top: 12px; }
.route-rule-section { display: grid; gap: 8px; padding: 12px; border: 1px solid var(--glass-line); border-radius: 12px; background: var(--glass-field); }
.route-rule-section h3 { margin: 0; font-size: 13px; }
.route-rule-list { display: grid; gap: 6px; margin: 0; padding: 0; list-style: none; }
.route-rule-list li { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 10px; }
.route-rule-form { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.route-rule-form input, .route-rule-form select { min-height: 30px; padding: 4px 8px; border: 1px solid var(--glass-line); border-radius: 8px; background: var(--panel); color: var(--ink); font: inherit; }
.route-selector-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; width: 100%; }
</style>
