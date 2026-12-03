<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import { notify } from '../toast'
import { ApiError } from '../types/api'
import type { Channel, FingerprintCandidate, FingerprintRun, FingerprintRunRequest, ModelTestTarget } from '../types/api'
import {
  fingerprintBarWidths,
  fingerprintDecisionLabel,
  fingerprintDecisionTone,
  fingerprintSampleStatus,
  formatFingerprintProbability,
  formatFingerprintScore,
  parseFingerprintBankTime,
} from '../utils/fingerprint'
import { formatIqLatency, formatIqTime } from '../utils/iqTest'
import { modelTestProtocolLabel, modelTestTargetKey } from '../utils/modelTest'
import { errorMessage } from '../utils/errorMessage'
import Icon from './Icon.vue'
import TestWorkbench from './TestWorkbench.vue'
import TestEmptyState from './TestEmptyState.vue'

interface PendingFingerprintJob {
  jobId: string
  model: string
  accepted: boolean
}

class FingerprintJobFailedError extends Error {}
class FingerprintDetailPrunedError extends Error {}

/** 后台任务最长等待 4 分钟；提交只负责登记任务，等待超过 30 秒即按结果未知处理。 */
const QUERY_TIMEOUT_MS = 420_000
const SUBMIT_TIMEOUT_MS = 30_000
const QUERY_TIMEOUT_MESSAGE = '结果查询等待超时，后台任务可能仍在执行，请稍后继续获取结果；不会重新发起检测'

const props = withDefaults(defineProps<{
  /** run：渠道内发起检测；record：只展示一条历史记录。 */
  mode?: 'run' | 'record'
  channel?: Channel | null
  initialModel?: string
  recordId?: number | null
}>(), {
  mode: 'run',
  channel: null,
  initialModel: '',
  recordId: null,
})
const emit = defineEmits<{
  (event: 'open-record', id: number): void
}>()

const targets = ref<ModelTestTarget[]>([])
const detectorInfo = ref<{ modelCount: number; bankBuiltAt: string; detectorSha256: string } | null>(null)
const loading = ref(true)
const loadError = ref('')
const running = ref(false)
const runError = ref('')
const pendingJob = ref<PendingFingerprintJob | null>(null)
const detailLoading = ref(false)
const result = ref<FingerprintRun | null>(null)
const selectedTargetKey = ref('')
const selectedKeyId = ref('')
const selectedProtocol = ref('')
const showAllCandidates = ref(false)
const elapsed = ref(0)
const workbench = ref<InstanceType<typeof TestWorkbench> | null>(null)
let timer: ReturnType<typeof setInterval> | null = null
let runController: AbortController | null = null
const pendingStorageKey = 'prismllm:fingerprint-job:' + (props.channel?.id ?? 'all')

const recordMode = computed(() => props.mode === 'record')
const compact = computed(() => props.mode === 'run')
const scopedTargets = computed(() =>
  props.channel ? targets.value.filter((target) => target.channelId === props.channel?.id) : targets.value,
)
const targetGroups = computed(() => {
  const groups = new Map<string, { channelId: string; channelName: string; channelEnabled: boolean; items: ModelTestTarget[] }>()
  for (const target of scopedTargets.value) {
    const group = groups.get(target.channelId)
    if (group) {
      group.items.push(target)
    } else {
      groups.set(target.channelId, {
        channelId: target.channelId,
        channelName: target.channelName,
        channelEnabled: target.channelEnabled,
        items: [target],
      })
    }
  }
  return [...groups.values()]
})
const selectedTarget = computed(() =>
  scopedTargets.value.find((item) => modelTestTargetKey(item.channelId, item.model) === selectedTargetKey.value) ?? null,
)
const canRun = computed(() =>
  !running.value && !loading.value && (!!pendingJob.value || (!!selectedTarget.value && !!selectedProtocol.value)),
)
const analysis = computed(() => result.value?.analysis ?? null)
const candidates = computed<FingerprintCandidate[]>(() => analysis.value?.results ?? [])
const candidateWidths = computed(() => fingerprintBarWidths(candidates.value))
const visibleCandidates = computed(() =>
  showAllCandidates.value ? candidates.value : candidates.value.slice(0, 10),
)
const visibleWidths = computed(() => candidateWidths.value.slice(0, visibleCandidates.value.length))
const samples = computed(() => result.value?.samples ?? [])
const decisionTone = computed(() => (analysis.value ? fingerprintDecisionTone(analysis.value.decision) : 'warning'))
const evidence = computed(() => analysis.value?.evidenceReason?.trim() || '')
const predictionLabel = computed(() =>
  analysis.value?.decision === 'scored' || analysis.value?.decision === 'partial' ? '排名第一' : '检测结论',
)
const usageText = computed(() => {
  const usage = result.value?.usage
  if (!usage) return '上游未返回用量'
  const parts: string[] = []
  if (usage.inputTokens != null) parts.push(`输入 ${usage.inputTokens.toLocaleString()}`)
  if (usage.outputTokens != null) parts.push(`输出 ${usage.outputTokens.toLocaleString()}`)
  if (usage.totalTokens != null) parts.push(`合计 ${usage.totalTokens.toLocaleString()}`)
  return parts.length ? parts.join(' · ') : '上游未返回用量'
})

function syncSelectedTarget() {
  const target = selectedTarget.value
  if (!target) {
    selectedKeyId.value = ''
    selectedProtocol.value = ''
    return
  }
  if (!target.credentials.some((credential) => credential.id === selectedKeyId.value)) {
    selectedKeyId.value = target.credentials[0]?.id ?? ''
  }
  if (!selectedProtocol.value || !target.protocols.includes(selectedProtocol.value as (typeof target.protocols)[number])) {
    selectedProtocol.value = target.protocols[0] ?? ''
  }
}

function startTimer() {
  stopTimer()
  elapsed.value = 0
  const startedAt = Date.now()
  timer = setInterval(() => {
    elapsed.value = Math.floor((Date.now() - startedAt) / 1000)
  }, 1000)
}

function stopTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}

async function loadAll() {
  loading.value = true
  loadError.value = ''
  try {
    const [targetList, info] = await Promise.all([
      api.listModelTestTargets(),
      api.getFingerprintInfo(),
    ])
    targets.value = targetList
    detectorInfo.value = info
    const preferred = props.initialModel
      ? scopedTargets.value.find((target) => target.model === props.initialModel)
      : null
    const first = preferred ?? scopedTargets.value[0]
    if (!selectedTargetKey.value && first) {
      selectedTargetKey.value = modelTestTargetKey(first.channelId, first.model)
    }
    syncSelectedTarget()
  } catch (cause) {
    loadError.value = errorMessage(cause)
    notify(loadError.value, 'error')
  } finally {
    loading.value = false
  }
}

async function loadRecord(id: number) {
  detailLoading.value = true
  loadError.value = ''
  try {
    result.value = await api.getFingerprintRun(id)
    showAllCandidates.value = false
  } catch (cause) {
    loadError.value = errorMessage(cause)
    notify(loadError.value, 'error')
  } finally {
    detailLoading.value = false
  }
}

/** 记录模式只需要重试详情本身，不能退回发起页的完整初始化。 */
function retryLoad() {
  if (recordMode.value && props.recordId != null) void loadRecord(props.recordId)
  else void loadAll()
}

function setPendingJob(job: PendingFingerprintJob | null) {
  pendingJob.value = job
  try {
    if (job) sessionStorage.setItem(pendingStorageKey, JSON.stringify(job))
    else sessionStorage.removeItem(pendingStorageKey)
  } catch {}
}

function restorePendingJob() {
  try {
    const saved = JSON.parse(sessionStorage.getItem(pendingStorageKey) || 'null')
    if (saved && typeof saved.jobId === 'string' && /^[A-Za-z0-9_-]{16,64}$/.test(saved.jobId)
      && typeof saved.model === 'string' && typeof saved.accepted === 'boolean') {
      pendingJob.value = saved
    }
  } catch {}
}

/** 首次提交可能根本没到网关；允许用户在明确费用风险后放弃该编号，另行发起检测。 */
function abandonPendingJob() {
  if (!pendingJob.value || running.value) return
  const message = pendingJob.value.accepted
    ? '原检测请求已受理并可能产生费用。放弃后将无法再查询该任务的结果，是否继续？'
    : '提交结果未知，原请求仍可能已到达网关并产生费用。放弃后将无法再查询该任务的结果，是否继续？'
  if (!window.confirm(message)) return
  setPendingJob(null)
  runError.value = ''
}

function transientQueryError(cause: unknown): boolean {
  return cause instanceof ApiError && [0, 502, 503, 504].includes(cause.status)
}

/** 区分外部取消和本次截止：截止时中止正在等待的请求，但保留任务编号供继续查询。 */
function deadlineSignal(signal: AbortSignal, timeoutMs: number) {
  const controller = new AbortController()
  let timedOut = false
  const onAbort = () => controller.abort()
  if (signal.aborted) controller.abort()
  else signal.addEventListener('abort', onAbort, { once: true })
  const timer = setTimeout(() => {
    timedOut = true
    controller.abort()
  }, Math.max(0, timeoutMs))
  return {
    signal: controller.signal,
    timedOut: () => timedOut,
    dispose() {
      clearTimeout(timer)
      signal.removeEventListener('abort', onAbort)
    },
  }
}

async function waitForFingerprintJob(jobId: string, signal: AbortSignal): Promise<FingerprintRun> {
  const deadline = Date.now() + QUERY_TIMEOUT_MS
  while (Date.now() < deadline) {
    signal.throwIfAborted()
    const budget = deadlineSignal(signal, deadline - Date.now())
    try {
      const job = await api.getFingerprintTestJob(jobId, { signal: budget.signal })
      if (job.jobId !== jobId) throw new Error('检测任务编号不一致，请继续查询原任务')
      if (pendingJob.value && !pendingJob.value.accepted) setPendingJob({ ...pendingJob.value, accepted: true })
      if (job.status === 'completed') {
        if (!Number.isSafeInteger(job.runId) || job.runId == null || job.runId <= 0) throw new Error('检测任务未返回有效记录 id')
        try {
          return await api.getFingerprintRun(job.runId, { signal: budget.signal })
        } catch (cause) {
          if (cause instanceof ApiError && cause.status === 404) {
            throw new FingerprintDetailPrunedError('检测结果已被淘汰（只保留最近 100 条），无法再获取；如需检测请重新发起')
          }
          throw cause
        }
      }
      if (job.status === 'failed') throw new FingerprintJobFailedError(job.error || '指纹检测任务失败')
      if (job.status !== 'running') throw new Error('指纹检测任务状态无效')
    } catch (cause) {
      if (signal.aborted) throw cause
      if (budget.timedOut()) throw new Error(QUERY_TIMEOUT_MESSAGE)
      const awaitingAcceptance = !pendingJob.value?.accepted && cause instanceof ApiError && cause.status === 404
      if (!transientQueryError(cause) && !awaitingAcceptance) throw cause
    } finally {
      budget.dispose()
    }
    await new Promise((resolve) => setTimeout(resolve, 2_000))
  }
  throw new Error(QUERY_TIMEOUT_MESSAGE)
}

async function run() {
  if (!canRun.value) return
  if (pendingJob.value) return executeRun()
  const target = selectedTarget.value
  if (!target) return
  const jobId = globalThis.crypto.randomUUID?.()
    ?? Array.from(globalThis.crypto.getRandomValues(new Uint8Array(16)), (value) => value.toString(16).padStart(2, '0')).join('')
  setPendingJob({ jobId, model: target.model, accepted: false })
  return executeRun({
    channelId: target.channelId,
    model: target.model,
    keyId: selectedKeyId.value || null,
    protocol: (selectedProtocol.value || null) as FingerprintRunRequest['protocol'],
    jobId,
  })
}

async function executeRun(payload?: FingerprintRunRequest) {
  if (running.value || !pendingJob.value) return
  const jobId = pendingJob.value.jobId
  const controller = new AbortController()
  runController = controller
  running.value = true
  runError.value = ''
  workbench.value?.showResults()
  startTimer()
  try {
    if (payload) {
      const submitBudget = deadlineSignal(controller.signal, SUBMIT_TIMEOUT_MS)
      try {
        const started = await api.runFingerprintTest(payload, { signal: submitBudget.signal })
        if (started.jobId !== jobId) throw new Error('检测任务编号不一致，请继续查询原任务')
        setPendingJob({ ...pendingJob.value!, accepted: true })
      } catch (cause) {
        if (controller.signal.aborted) throw cause
        // 提交超时说明结果未知：保留预先保存的任务编号，直接查询，不重新 POST。
        if (!submitBudget.timedOut() && !transientQueryError(cause)) {
          if (cause instanceof ApiError && [400, 401, 403, 404, 409, 413, 415, 422, 429].includes(cause.status)) setPendingJob(null)
          throw cause
        }
      } finally {
        submitBudget.dispose()
      }
    }
    const detail = await waitForFingerprintJob(jobId, controller.signal)
    result.value = detail
    setPendingJob(null)
    showAllCandidates.value = false
    notify(detail.usedOutputs > 0 ? '指纹检测已完成' : '三条回答都不够有效，请查看样本', detail.usedOutputs > 0 ? 'success' : 'error')
    workbench.value?.scrollResults()
  } catch (cause) {
    if (controller.signal.aborted) return
    if (cause instanceof FingerprintJobFailedError || cause instanceof FingerprintDetailPrunedError) setPendingJob(null)
    runError.value = (pendingJob.value ? '检测结果暂未获取，' : '') + errorMessage(cause)
    notify(runError.value, pendingJob.value ? 'warning' : 'error')
  } finally {
    stopTimer()
    running.value = false
    runController = null
  }
}

watch(selectedTargetKey, syncSelectedTarget)
watch(workbench, (panel) => {
  if (!recordMode.value && (pendingJob.value || result.value)) panel?.showResults()
})
onMounted(() => {
  if (recordMode.value && props.recordId != null) {
    loading.value = false
    void loadRecord(props.recordId)
    return
  }
  restorePendingJob()
  if (pendingJob.value) void executeRun()
  void loadAll()
})
onBeforeUnmount(() => {
  runController?.abort()
  stopTimer()
})
</script>

<template>
  <section class="page-stack fingerprint-page" :class="{ 'fingerprint-embedded': mode === 'run' }">
    <div v-if="loading" class="panel fingerprint-loading">
      <span class="spinner"></span>
      <p>正在加载参考库与可测试模型…</p>
    </div>

    <div v-else-if="loadError" class="callout danger fingerprint-load-error">
      <span>{{ loadError }}</span>
      <button type="button" class="link-button" @click="retryLoad">重试</button>
    </div>

    <TestWorkbench v-else ref="workbench" :record-mode="recordMode">
      <template #configuration>
        <div class="test-form">
          <p class="test-form-note">
            <Icon name="info" :size="14" />
            结果仅表示与参考库的相似程度，不能确认真实模型来源。
          </p>
          <div class="test-form-section">
            <h3 class="test-form-section-title">检测目标</h3>
            <label v-if="scopedTargets.length" class="field">
              <span>{{ channel ? '模型' : '渠道与模型' }}</span>
              <select v-if="channel" v-model="selectedTargetKey" :disabled="running">
                <option
                  v-for="target in scopedTargets"
                  :key="modelTestTargetKey(target.channelId, target.model)"
                  :value="modelTestTargetKey(target.channelId, target.model)"
                >
                  {{ target.model }}
                </option>
              </select>
              <select v-else v-model="selectedTargetKey" :disabled="running">
                <optgroup
                  v-for="group in targetGroups"
                  :key="group.channelId"
                  :label="group.channelEnabled ? group.channelName : `${group.channelName}（已停用）`"
                >
                  <option
                    v-for="target in group.items"
                    :key="modelTestTargetKey(target.channelId, target.model)"
                    :value="modelTestTargetKey(target.channelId, target.model)"
                  >
                    {{ target.model }}
                  </option>
                </optgroup>
              </select>
            </label>
            <p v-else class="fingerprint-empty-copy">
              还没有可检测的模型。请先在「渠道」中授权模型，并至少配置一个可用凭据。
            </p>

            <div v-if="selectedTarget" class="fingerprint-target-grid">
              <label class="field">
                <span>使用凭据</span>
                <select v-model="selectedKeyId" :disabled="running">
                  <option v-for="credential in selectedTarget.credentials" :key="credential.id" :value="credential.id">
                    {{ credential.name }}
                  </option>
                </select>
              </label>
              <label class="field">
                <span>协议</span>
                <select v-model="selectedProtocol" :disabled="running">
                  <option v-for="protocol in selectedTarget.protocols" :key="protocol" :value="protocol">
                    {{ modelTestProtocolLabel(protocol) }}
                  </option>
                </select>
              </label>
            </div>
          </div>

          <p v-if="selectedTarget && !selectedTarget.channelEnabled" class="test-form-note">
            渠道已停用，仍可用已保存的凭据发起测试。
          </p>
          <div class="test-form-section">
            <h3 class="test-form-section-title">运行说明</h3>
            <p class="fingerprint-run-note">
              三条请求并行，通常需要 30–120 秒，最长等待 4 分钟。
            </p>
            <details class="test-form-help">
              <summary>参考库与结果说明</summary>
              <p v-if="detectorInfo">参考库包含 {{ detectorInfo.modelCount }} 个模型。</p>
              <p>每次重新生成三道随机数题，在本地比对参考库，不调用外部指纹服务。</p>
              <p>结果是参考库内的相对相似度，不应用作封禁或计费的唯一依据。</p>
            </details>
          </div>
        </div>
      </template>
      <template #actions>
        <button type="button" class="button primary full fingerprint-run" :disabled="!canRun" @click="run">
          <Icon :name="running ? 'refresh' : 'fingerprint'" :size="17" :class="{ 'is-spinning': running }" />
          {{ running ? `正在查询… ${elapsed}s` : pendingJob ? '继续获取结果' : '开始指纹检测' }}
        </button>
        <p class="test-action-note">三条真实上游请求，可能产生费用；完成后保存记录。</p>
      </template>

      <div class="fingerprint-main">
        <div v-if="runError" class="callout fingerprint-run-error" :class="pendingJob ? 'warning' : 'danger'">
          <span>{{ runError }}</span>
          <div v-if="pendingJob" class="fingerprint-run-actions">
            <button type="button" class="link-button" :disabled="running" @click="run">继续获取结果</button>
            <button type="button" class="link-button" :disabled="running" @click="abandonPendingJob">放弃查询</button>
          </div>
        </div>

        <section v-if="running" class="panel fingerprint-running">
          <span class="spinner"></span>
          <div>
            <strong>正在查询 {{ pendingJob?.model }} 的指纹检测结果</strong>
            <p>已等待 {{ elapsed }} 秒。检测在后台执行，连接中断后继续查询同一任务，不会重复发起检测。</p>
          </div>
        </section>

        <section v-else-if="detailLoading" class="panel fingerprint-running">
          <span class="spinner"></span>
          <p>正在读取检测详情…</p>
        </section>

        <template v-else-if="result && analysis">
          <section class="panel fingerprint-result">
            <header class="fingerprint-result-head">
              <div class="fingerprint-result-title">
                <span class="badge" :class="decisionTone">{{ fingerprintDecisionLabel(analysis.decision) }}</span>
                <h3>{{ result.model }}</h3>
                <span v-if="analysis.predictionName" class="fingerprint-prediction-inline">
                  → {{ analysis.predictionName }}
                </span>
              </div>
              <div class="fingerprint-result-meta">
                <span>{{ formatIqTime(result.createdAt) }}</span>
                <span>{{ result.channelName }}</span>
                <span>{{ modelTestProtocolLabel(result.protocol) }}</span>
                <span>{{ formatIqLatency(result.latencyMs) }}</span>
              </div>
            </header>

            <div class="fingerprint-summary">
              <div class="fingerprint-summary-main">
                <span>{{ predictionLabel }}</span>
                <strong>{{ analysis.predictionName || '无法判定' }}</strong>
                <small v-if="analysis.prediction">{{ analysis.prediction }}</small>
              </div>
              <div>
                <span>相似概率</span>
                <strong>{{ formatFingerprintProbability(analysis.probability) }}</strong>
                <small>{{ analysis.probabilityStatus === 'reference_calibrated' ? '参考库内相对值' : '校准不可用' }}</small>
              </div>
              <div>
                <span>模型家族</span>
                <strong>{{ analysis.familyPredictionName || '无法判定' }}</strong>
                <small v-if="analysis.familyPrediction">{{ analysis.familyPrediction }}</small>
              </div>
              <div>
                <span>有效样本</span>
                <strong>{{ analysis.usedOutputs }} / {{ analysis.totalOutputs }}</strong>
                <small>{{ analysis.method }}</small>
              </div>
              <div>
                <span>排名分数</span>
                <strong>{{ formatFingerprintScore(analysis.rankingScore) }}</strong>
                <small>越大越接近参考回答</small>
              </div>
              <div>
                <span>上游用量</span>
                <strong>{{ usageText }}</strong>
                <small>{{ result.channelKeyName || '未记录凭据' }}</small>
              </div>
            </div>

            <p v-if="result.errorMessage" class="callout danger fingerprint-error">{{ result.errorMessage }}</p>
            <p v-if="evidence" class="callout info fingerprint-evidence">
              <strong>{{ analysis.evidenceLabel }}：</strong>{{ evidence }}
            </p>

            <div v-if="!compact" class="fingerprint-candidates">
              <div class="fingerprint-section-head">
                <span class="fingerprint-section-label">候选模型</span>
                <span class="muted small">{{ candidates.length }} 个参考模型 · 按分数从近到远</span>
              </div>
              <ol v-if="visibleCandidates.length" class="fingerprint-candidate-list">
                <li v-for="(candidate, index) in visibleCandidates" :key="candidate.model">
                  <span class="fingerprint-rank">{{ index + 1 }}</span>
                  <div class="fingerprint-candidate-body">
                    <div class="fingerprint-candidate-line">
                      <strong>{{ candidate.displayName }}</strong>
                      <span class="badge neutral">{{ candidate.familyName }}</span>
                      <span class="muted small">{{ formatFingerprintScore(candidate.score) }}</span>
                      <span class="fingerprint-candidate-prob">{{ formatFingerprintProbability(candidate.probability) }}</span>
                    </div>
                    <div class="fingerprint-bar" aria-hidden="true">
                      <span :style="{ width: `${visibleWidths[index]}%` }"></span>
                    </div>
                  </div>
                </li>
              </ol>
              <p v-else class="muted small">本次没有达到排名条件，暂无候选列表。可查看下方样本诊断。</p>
              <button
                v-if="candidates.length > 10"
                type="button"
                class="link-button"
                @click="showAllCandidates = !showAllCandidates"
              >
                {{ showAllCandidates ? '收起，只看前 10 名' : `展开全部 ${candidates.length} 个候选` }}
              </button>
            </div>

            <div v-if="!compact" class="fingerprint-detail-grid">
              <details class="fingerprint-detail" open>
                <summary>样本诊断</summary>
                <div class="fingerprint-diagnostic-list">
                  <div v-for="diagnostic in analysis.diagnostics" :key="diagnostic.index" class="fingerprint-diagnostic">
                    <span class="badge" :class="diagnostic.accepted ? 'success' : 'warning'">
                      {{ diagnostic.accepted ? '有效' : '无效' }}
                    </span>
                    <strong>样本 {{ diagnostic.index + 1 }}</strong>
                    <span>{{ diagnostic.parsedNumbers }} / 至少 {{ diagnostic.minimumNumbers }} 个整数</span>
                    <span v-if="diagnostic.rawOutOfRangeCount" class="muted small">
                      越界 {{ diagnostic.rawOutOfRangeCount }} 个
                    </span>
                  </div>
                </div>
              </details>

              <details v-if="analysis.sequence" class="fingerprint-detail">
                <summary>序列特征</summary>
                <div class="fingerprint-sequence">
                  <div><span>一阶自相关</span><strong>{{ analysis.sequence.autocorrelation.toFixed(3) }}</strong></div>
                  <div><span>小步长占比</span><strong>{{ (analysis.sequence.smallStepShare * 100).toFixed(1) }}%</strong></div>
                  <div><span>像模型输出</span><strong>{{ analysis.sequence.modelLike ? '是' : '否' }}</strong></div>
                </div>
              </details>
            </div>

            <div v-if="!compact" class="fingerprint-samples">
              <div class="fingerprint-section-head">
                <span class="fingerprint-section-label">原始回答</span>
                <span class="muted small">保存最近 100 次检测，单条回答截断至 20000 字符</span>
              </div>
              <details v-for="sample in samples" :key="sample.index" class="fingerprint-sample">
                <summary>
                  <span class="badge" :class="sample.accepted ? 'success' : 'warning'">
                    {{ sample.accepted ? '有效' : '无效' }}
                  </span>
                  样本 {{ sample.index + 1 }}
                  <span class="muted small">
                    {{ fingerprintSampleStatus(sample.accepted, sample.parsedNumbers, sample.minimumNumbers) }}
                    · {{ formatIqLatency(sample.latencyMs) }}
                    <template v-if="sample.statusCode"> · HTTP {{ sample.statusCode }}</template>
                  </span>
                </summary>
                <div class="fingerprint-sample-body">
                  <p v-if="sample.reportedModel" class="muted small">上游声明模型：{{ sample.reportedModel }}</p>
                  <p v-if="sample.errorMessage" class="callout danger fingerprint-sample-error">{{ sample.errorMessage }}</p>
                  <details class="fingerprint-prompt">
                    <summary>查看题面（要求 {{ sample.expectedCount }} 个数）</summary>
                    <pre>{{ sample.prompt }}</pre>
                  </details>
                  <pre v-if="sample.text" class="fingerprint-sample-text">{{ sample.text }}</pre>
                  <p v-else class="muted small">上游没有返回文本。</p>
                </div>
              </details>
            </div>

            <p v-if="compact" class="fingerprint-compact-hint muted small">
              候选排名、样本诊断与原始回答可在「检测记录」中查看。
            </p>
            <div v-if="compact" class="fingerprint-result-foot">
              <button type="button" class="button ghost mini" @click="emit('open-record', result.id)">
                查看完整记录
              </button>
            </div>

            <p v-if="!compact" class="fingerprint-footer muted small">
              检测器 {{ analysis.detectorSha256.slice(0, 16) }}… · 参考库构建于
              {{ formatIqTime(parseFingerprintBankTime(analysis.bankBuiltAt)) }} · 基于
              <a href="https://github.com/Ikaleio/lm-detector" target="_blank" rel="noreferrer">lm-detector</a>
              的参考库，MIT 许可。
            </p>
          </section>
        </template>

        <TestEmptyState
          v-else-if="!recordMode"
          icon="fingerprint"
          title="还没有检测结果"
          description="选择检测目标并开始，完成后在这里展示指纹判定与摘要。"
          :steps="['生成三道数字题', '并行请求同一模型', '本地比对参考库']"
        />
      </div>
    </TestWorkbench>
  </section>
</template>

<style scoped>
.fingerprint-page {
  width: 100%;
  max-width: 1360px;
  margin: 0 auto;
}

.fingerprint-embedded {
  display: flex;
  flex: 1 1 0;
  flex-direction: column;
  min-height: 0;
}

.fingerprint-compact-hint {
  margin: 0;
}

.fingerprint-result-foot {
  display: flex;
  justify-content: flex-end;
}

.fingerprint-section-label {
  color: var(--muted);
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.1em;
  text-transform: uppercase;
}

.fingerprint-section-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.fingerprint-target-grid {
  display: grid;
  gap: 10px;
}

.fingerprint-empty-copy {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
}

.fingerprint-run {
  min-height: 42px;
}

.is-spinning {
  animation: spin 0.8s linear infinite;
}

@media (prefers-reduced-motion: reduce) {
  .is-spinning {
    animation: none;
  }
}

.fingerprint-run-note {
  margin: 0;
  color: var(--muted);
  font-size: 11.5px;
  line-height: 1.55;
}

.fingerprint-main {
  display: flex;
  flex: 1 0 auto;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.fingerprint-loading,
.fingerprint-running {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 24px;
}

.fingerprint-running p {
  margin: 4px 0 0;
  color: var(--muted);
  font-size: 13px;
}

.fingerprint-result {
  display: grid;
  gap: 16px;
  padding: 20px;
  min-width: 0;
}

.fingerprint-result-head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.fingerprint-result-title {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}

.fingerprint-result-title h3 {
  margin: 0;
  font-size: 17px;
}

.fingerprint-prediction-inline {
  color: var(--brand);
  font-size: 13px;
  font-weight: 650;
}

.fingerprint-result-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  color: var(--muted);
  font-size: 12px;
}

.fingerprint-summary {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 1px;
  overflow: hidden;
  border: 1px solid var(--glass-line);
  border-radius: 12px;
  background: var(--glass-line);
}

.fingerprint-summary > div {
  display: grid;
  gap: 4px;
  min-width: 0;
  padding: 12px 14px;
  background: var(--glass-field);
}

.fingerprint-summary span {
  color: var(--muted);
  font-size: 11.5px;
}

.fingerprint-summary strong {
  overflow-wrap: anywhere;
  font-size: 14px;
  line-height: 1.4;
}

.fingerprint-summary small {
  color: var(--muted);
  font-size: 10.5px;
  line-height: 1.4;
}

.fingerprint-summary-main strong {
  color: var(--brand);
  font-size: 16px;
}

.fingerprint-error,
.fingerprint-evidence,
.fingerprint-sample-error {
  margin: 0;
}

.fingerprint-candidates {
  display: grid;
  gap: 10px;
  min-width: 0;
}

.fingerprint-candidate-list {
  display: grid;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.fingerprint-candidate-list li {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.fingerprint-rank {
  flex: 0 0 22px;
  color: var(--muted);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
  text-align: right;
}

.fingerprint-candidate-body {
  display: grid;
  flex: 1 1 auto;
  gap: 5px;
  min-width: 0;
}

.fingerprint-candidate-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.fingerprint-candidate-line strong {
  overflow: hidden;
  font-size: 13px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.fingerprint-candidate-prob {
  margin-left: auto;
  color: var(--muted);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
}

.fingerprint-bar {
  height: 6px;
  overflow: hidden;
  border-radius: 999px;
  background: var(--glass-line);
}

.fingerprint-bar span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--brand);
  opacity: 0.75;
}

.fingerprint-candidate-list li:first-child .fingerprint-bar span {
  background: var(--brand);
  opacity: 1;
}

.fingerprint-detail-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 10px;
  align-items: start;
}

.fingerprint-detail,
.fingerprint-sample {
  border: 1px solid var(--glass-line);
  border-radius: 10px;
  background: var(--glass-field);
}

.fingerprint-detail > summary,
.fingerprint-sample > summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  cursor: pointer;
  font-size: 12.5px;
  font-weight: 650;
  list-style: none;
}

.fingerprint-detail > summary::-webkit-details-marker,
.fingerprint-sample > summary::-webkit-details-marker,
.fingerprint-prompt > summary::-webkit-details-marker {
  display: none;
}

.fingerprint-detail > summary::after,
.fingerprint-sample > summary::after,
.fingerprint-prompt > summary::after {
  content: '▾';
  margin-left: auto;
  color: var(--muted);
  font-size: 11px;
  transition: transform 0.15s ease;
}

.fingerprint-detail[open] > summary::after,
.fingerprint-sample[open] > summary::after,
.fingerprint-prompt[open] > summary::after {
  transform: rotate(180deg);
}

.fingerprint-diagnostic-list {
  display: grid;
  gap: 8px;
  padding: 0 12px 12px;
}

.fingerprint-diagnostic,
.fingerprint-sequence div {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.fingerprint-diagnostic strong {
  font-size: 12px;
}

.fingerprint-sequence {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
  gap: 8px;
  padding: 0 12px 12px;
}

.fingerprint-sequence div {
  justify-content: space-between;
  padding: 8px 10px;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--glass-field);
}

.fingerprint-sequence span {
  color: var(--muted);
}

.fingerprint-samples {
  display: grid;
  gap: 8px;
  min-width: 0;
}

.fingerprint-sample-body {
  display: grid;
  gap: 8px;
  padding: 0 12px 12px;
  min-width: 0;
}

.fingerprint-prompt {
  min-width: 0;
}

.fingerprint-prompt > summary {
  color: var(--muted);
  font-size: 11.5px;
  cursor: pointer;
  list-style: none;
}

.fingerprint-prompt pre,
.fingerprint-sample-text {
  max-height: 280px;
  margin: 8px 0 0;
  padding: 12px;
  overflow: auto;
  border: 1px solid var(--glass-line);
  border-radius: 8px;
  background: var(--glass-field);
  color: var(--ink);
  font-size: 11.5px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.fingerprint-footer {
  margin: 0;
  padding-top: 12px;
  border-top: 1px solid var(--glass-line);
}

.fingerprint-footer a {
  color: var(--brand);
}

.fingerprint-load-error,
.fingerprint-run-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}

.fingerprint-run-actions {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: 12px;
}

@media (max-width: 640px) {
  .fingerprint-candidate-line strong {
    white-space: normal;
  }
}
/* 降低透明度时，本组件优先级更高的玻璃表面单独回退到实色。 */
@media (prefers-reduced-transparency: reduce) {
  .fingerprint-detail,
  .fingerprint-prompt,
  .fingerprint-sample,
  .fingerprint-sample-text,
  .fingerprint-sequence,
  .fingerprint-summary {
    background: var(--panel);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }

  .fingerprint-detail,
  .fingerprint-prompt,
  .fingerprint-sample,
  .fingerprint-sequence,
  .fingerprint-summary {
    border-color: var(--line);
  }
}
</style>
