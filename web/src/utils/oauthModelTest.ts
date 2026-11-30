import { api } from '../api'
import { ApiError } from '../types/api'
import type { ChannelModelTestRequest, ChannelModelTestResult, OAuthModelTestJob } from '../types/api'

function waitForPoll(signal: AbortSignal): Promise<void> {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const onAbort = () => {
      clearTimeout(timer)
      reject(signal.reason)
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort)
      resolve()
    }, 500)
    signal.addEventListener('abort', onAbort, { once: true })
  })
}

// 非安全上下文（例如通过内网 HTTP 地址访问管理台）没有 randomUUID，改用同样可用的 getRandomValues。
function createModelTestId(): string {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

const INDETERMINATE_SUBMIT_STATUSES = new Set([502, 503, 504, 520, 521, 522, 523, 524])

// 反向代理/边缘网关生成的状态码，不能证明网关没有创建任务；本服务返回的结构化错误码才代表明确拒绝。
function isIndeterminateSubmitFailure(cause: unknown): boolean {
  if (!(cause instanceof ApiError)) return false
  if (cause.code === 'network_error') return true
  if (cause.code != null) return false
  return INDETERMINATE_SUBMIT_STATUSES.has(cause.status)
}

export async function runOAuthModelTest(
  accountId: string,
  payload: ChannelModelTestRequest,
  { background = false, signal }: { background?: boolean; signal?: AbortSignal } = {},
): Promise<ChannelModelTestResult> {
  if (!background) return api.testOAuthAccountModel(accountId, payload, { signal })
  const controller = new AbortController()
  const onAbort = () => controller.abort(signal?.reason)
  signal?.addEventListener('abort', onAbort, { once: true })
  if (signal?.aborted) onAbort()
  const deadline = setTimeout(() => controller.abort(), 60_000)
  const jobId = createModelTestId()
  const options = { signal: controller.signal }
  try {
    controller.signal.throwIfAborted()
    let job: OAuthModelTestJob | undefined
    try {
      job = await api.startOAuthAccountModelTest(accountId, payload, jobId, options)
    } catch (cause) {
      if (!isIndeterminateSubmitFailure(cause)) throw cause
    }
    let missingPolls = 0
    while (true) {
      controller.signal.throwIfAborted()
      if (job) {
        if (job.jobId !== jobId || !['running', 'completed', 'failed'].includes(job.status)) {
          throw new Error('网关返回了无效的测试状态，执行结果未确认，请勿重复提交')
        }
        if (job.status === 'completed') {
          if (!job.result) throw new Error('网关未返回测试结果，请勿重复提交')
          return job.result
        }
        if (job.status === 'failed') throw new Error(job.errorMessage || '执行结果未确认，请勿重复提交')
      }
      await waitForPoll(controller.signal)
      try {
        job = await api.getOAuthAccountModelTest(accountId, jobId, options)
      } catch (cause) {
        if (cause instanceof ApiError && cause.code === 'network_error') continue
        if (cause instanceof ApiError && cause.status === 404) {
          if (!job && ++missingPolls <= 6) continue
          throw new Error('测试结果不存在、已过期或服务已重启；执行结果未确认，请勿重复提交')
        }
        // 提交已成功，查询阶段的 HTTP 错误只说明结果暂时取不到，不能宣称为测试失败。
        if (cause instanceof ApiError) {
          throw new Error(`测试结果查询失败（HTTP ${cause.status}）：执行结果未确认，请勿重复提交`)
        }
        throw cause
      }
    }
  } catch (cause) {
    if (!signal?.aborted && controller.signal.aborted) {
      throw new Error('测试结果查询超时，服务端可能仍在处理，请勿重复提交')
    }
    throw cause
  } finally {
    clearTimeout(deadline)
    signal?.removeEventListener('abort', onAbort)
  }
}
