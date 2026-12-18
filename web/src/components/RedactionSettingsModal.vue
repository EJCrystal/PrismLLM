<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import type { RedactionAction, RedactionRule, RedactionSettings } from '../types/api'
import Icon from './Icon.vue'
import Modal from './Modal.vue'

const props = defineProps<{ settings: RedactionSettings }>()
const emit = defineEmits<{
  (event: 'close'): void
  (event: 'saved'): void
}>()

const enabled = ref(props.settings.enabled)
const secretsEnabled = ref(props.settings.secretsEnabled)
const personalEnabled = ref(props.settings.personalEnabled)
const action = ref<RedactionAction>(props.settings.action)
const categories = reactive<Record<string, boolean>>({ ...props.settings.categories })
const customWordsText = ref(props.settings.customWords.join('\n'))
const customWordsCaseInsensitive = ref(props.settings.customWordsCaseInsensitive)
const customWordsWhole = ref(props.settings.customWordsWhole)
const allowlistText = ref(props.settings.allowlist.join('\n'))
const rules = ref<RedactionRule[]>(props.settings.rules.map((rule) => ({ ...rule })))
const saving = ref(false)

function categoryChecked(id: string, defaultOn: boolean): boolean {
  return categories[id] ?? defaultOn
}

function toggleCategory(id: string, defaultOn: boolean): void {
  categories[id] = !categoryChecked(id, defaultOn)
}

function addRule(): void {
  rules.value.push({ kind: 'CUSTOM', prefix: '', regex: '' })
}

function removeRule(index: number): void {
  rules.value.splice(index, 1)
}

function lines(text: string): string[] {
  return text.split(/\r?\n/).map((item) => item.trim()).filter(Boolean)
}

async function save(): Promise<void> {
  if (saving.value) return
  saving.value = true
  try {
    const saved = await api.updateRedactionSettings({
      enabled: enabled.value,
      secretsEnabled: secretsEnabled.value,
      personalEnabled: personalEnabled.value,
      categories: { ...categories },
      action: action.value,
      actions: { ...props.settings.actions },
      customWords: lines(customWordsText.value),
      customWordsCaseInsensitive: customWordsCaseInsensitive.value,
      customWordsWhole: customWordsWhole.value,
      allowlist: lines(allowlistText.value),
      rules: rules.value
        .map((rule) => ({ kind: rule.kind.trim(), prefix: rule.prefix.trim(), regex: rule.regex.trim() }))
        .filter((rule) => rule.prefix || rule.regex),
    })
    notify(saved.enabled ? '脱敏设置已保存并生效' : '脱敏已关闭，设置已保存')
    emit('saved')
    emit('close')
  } catch (cause) {
    notify(cause instanceof Error ? cause.message : String(cause), 'error')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal title="隐私脱敏设置" eyebrow="数据面隐私" wide @close="$emit('close')">
    <form id="redaction-settings-form" class="redaction-form" @submit.prevent="save">
      <label class="switch-row">
        <input v-model="enabled" type="checkbox" :disabled="saving" />
        <span class="switch"></span>
        <span>
          <strong>启用请求脱敏</strong>
          <small>请求离开网关前把敏感值替换为占位符，响应回来后再换回原值。原值只保存在本次请求的内存中，不写入日志或数据库。</small>
        </span>
      </label>

      <section class="redaction-section">
        <div class="redaction-section-head">
          <h3>检测范围</h3>
          <p>选择要识别的敏感信息类型。</p>
        </div>

        <label class="switch-row">
          <input v-model="secretsEnabled" type="checkbox" :disabled="saving || !enabled" />
          <span class="switch"></span>
          <span>
            <strong>机密信息</strong>
            <small>API 密钥、私钥、密码、令牌，以及配置和连接串里的密钥字段。</small>
          </span>
        </label>

        <label class="switch-row">
          <input v-model="personalEnabled" type="checkbox" :disabled="saving || !enabled" />
          <span class="switch"></span>
          <span>
            <strong>个人信息</strong>
            <small>邮箱、手机号、身份证号、银行卡号，以及下方选中的细分类型。</small>
          </span>
        </label>

        <div class="category-grid" :class="{ 'is-disabled': !personalEnabled || !enabled }">
          <label v-for="category in settings.categoryOptions" :key="category.id" class="category-chip">
            <input
              type="checkbox"
              :checked="categoryChecked(category.id, category.defaultOn)"
              :disabled="saving || !enabled || !personalEnabled"
              @change="toggleCategory(category.id, category.defaultOn)"
            />
            <span>{{ category.label }}</span>
          </label>
        </div>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head">
          <h3>发现敏感信息时</h3>
          <p>默认把值换成占位符；也可以只记录提醒，或直接拦截请求。</p>
        </div>
        <label class="field">
          <span>处理方式</span>
          <select v-model="action" :disabled="saving">
            <option value="mask">脱敏并继续发送</option>
            <option value="warn">仅提醒，原样发送</option>
            <option value="block">拦截请求，不发送上游</option>
          </select>
          <small>选择“拦截”时，命中的请求会返回 400，且不会调用上游模型。</small>
        </label>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head">
          <h3>自定义词</h3>
          <p>每行一个词，例如项目代号、内部主机名或人名。命中后统一标记为 TERM。</p>
        </div>
        <label class="field">
          <span>敏感词列表</span>
          <textarea v-model="customWordsText" rows="4" :disabled="saving || !enabled" placeholder="Project Nightjar&#10;内部项目代号"></textarea>
        </label>
        <div class="inline-options">
          <label class="check-row">
            <input v-model="customWordsCaseInsensitive" type="checkbox" :disabled="saving || !enabled" />
            <span>忽略大小写</span>
          </label>
          <label class="check-row">
            <input v-model="customWordsWhole" type="checkbox" :disabled="saving || !enabled" />
            <span>仅匹配整词</span>
          </label>
        </div>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head">
          <h3>自定义规则</h3>
          <p>按前缀或正则表达式识别额外密钥。前缀至少 3 个字符，正则最多 300 个字符。</p>
        </div>
        <div v-if="rules.length === 0" class="empty-rules">还没有自定义规则。</div>
        <div v-for="(rule, index) in rules" :key="index" class="rule-row">
          <label class="field rule-kind">
            <span>类型</span>
            <input v-model="rule.kind" type="text" maxlength="24" placeholder="CUSTOM" :disabled="saving || !enabled" />
          </label>
          <label class="field">
            <span>前缀</span>
            <input v-model="rule.prefix" type="text" maxlength="64" placeholder="acme-" :disabled="saving || !enabled" />
          </label>
          <label class="field">
            <span>或正则</span>
            <input v-model="rule.regex" type="text" maxlength="300" placeholder="acme_[A-Za-z0-9]{12,}" :disabled="saving || !enabled" />
          </label>
          <button type="button" class="icon-button rule-remove" aria-label="删除规则" :disabled="saving" @click="removeRule(index)">
            <Icon name="trash" :size="15" />
          </button>
        </div>
        <button type="button" class="button ghost mini" :disabled="saving || !enabled" @click="addRule">
          <Icon name="plus" :size="13" />
          添加规则
        </button>
      </section>

      <section class="redaction-section">
        <div class="redaction-section-head">
          <h3>从不脱敏</h3>
          <p>每行一个值，大小写不敏感；也可用 * 通配符匹配非密钥类名称，或填写历史占位符（如 <span v-pre>{{EMAIL_...}}</span>）实现免明文加白。</p>
        </div>
        <label class="field">
          <span>白名单</span>
          <textarea v-model="allowlistText" rows="3" :disabled="saving || !enabled" placeholder="alice@acme-corp.cn&#10;staging-*.internal"></textarea>
        </label>
      </section>

      <div class="callout info">
        脱敏只作用于模型请求中的文本内容；工具定义、模型名、签名和图片数据保持原样。请求正文日志开启时，保存的也会是替换后的内容。
      </div>
    </form>

    <template #footer>
      <button type="button" class="button ghost" :disabled="saving" @click="$emit('close')">取消</button>
      <button type="submit" form="redaction-settings-form" class="button primary" :disabled="saving">
        {{ saving ? '保存中…' : '保存设置' }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.redaction-form {
  display: grid;
  gap: 18px;
}

.redaction-section {
  display: grid;
  gap: 12px;
  padding-top: 16px;
  border-top: 1px solid var(--glass-line);
}

.redaction-section-head h3 {
  margin: 0 0 4px;
  font-size: 14px;
  font-weight: 650;
}

.redaction-section-head p {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.55;
}

.category-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 8px;
}

.category-grid.is-disabled {
  opacity: 0.55;
}

.category-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 11px;
  border: 1px solid var(--glass-line);
  border-radius: 9px;
  background: var(--glass-field);
  font-size: 13px;
  cursor: pointer;
}

.category-chip input,
.check-row input {
  accent-color: var(--brand);
}

.inline-options {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
}

.check-row {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  color: var(--ink-soft);
  cursor: pointer;
}

.empty-rules {
  color: var(--muted);
  font-size: 12px;
}

.rule-row {
  display: grid;
  grid-template-columns: minmax(90px, 0.7fr) minmax(120px, 1fr) minmax(160px, 1.5fr) auto;
  align-items: end;
  gap: 8px;
}

.rule-remove {
  margin-bottom: 3px;
}

@media (max-width: 720px) {
  .rule-row {
    grid-template-columns: 1fr;
    padding-bottom: 10px;
    border-bottom: 1px dashed var(--glass-line);
  }

  .rule-remove {
    justify-self: end;
    margin-bottom: 0;
  }
}
</style>
