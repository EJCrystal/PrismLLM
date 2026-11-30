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
  const jobId = crypto.randomUUID()
  const options = { signal: controller.signal }
  try {
    controller.signal.throwIfAborted()
    let job: OAuthModelTestJob | undefined
    try {
      job = await api.startOAuthAccountModelTest(accountId, payload, jobId, options)
    } catch (cause) {
      if (!(cause instanceof ApiError && cause.code === 'network_error')) throw cause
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
