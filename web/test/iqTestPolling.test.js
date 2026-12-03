import { after, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate as flushPromises } from 'node:timers/promises'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'

describe('IQ test result polling', () => {
  let server
  let component
  let api
  let ApiError
  let toasts
  const originalWindow = globalThis.window
  const request = { channelId: 'channel-1', model: 'model-1', benchmark: 'candy' }
  const result = { id: 42, benchmark: 'candy', verdict: 'passed', verdictLabel: '通过' }
  const completed = { jobId: 'job-1', status: 'completed', runId: result.id, error: null }

  before(async () => {
    server = await createServer({ configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/IqTestView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    ApiError = (await server.ssrLoadModule('/src/types/api.ts')).ApiError
    toasts = (await server.ssrLoadModule('/src/toast.ts')).toasts
    globalThis.window = { setTimeout: () => 0 }
  })

  beforeEach((context) => {
    context.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: 1_800_000_000_000 })
    toasts.length = 0
  })

  after(async () => {
    if (originalWindow === undefined) delete globalThis.window
    else globalThis.window = originalWindow
    await server?.close()
  })

  async function prepare(context) {
    let state
    const wrapper = { ...component, setup(props, setupContext) {
      state = component.setup(props, setupContext)
      return state
    } }
    await renderToString(createSSRApp(wrapper))
    const job = { id: 1, benchmark: 'candy', benchmarkLabel: '糖果测试', channelId: 'channel-1', channelName: '测试渠道', model: 'model-1', keyName: '测试凭据', startedAt: Date.now() }
    state.activeRuns.value.push(job)
    const submit = context.mock.method(api, 'runIqTest', async () => ({ jobId: 'job-1', status: 'running' }))
    const status = context.mock.method(api, 'getIqTestJob', async () => completed)
    const detail = context.mock.method(api, 'getIqRun', async () => result)
    return { state, job, submit, status, detail }
  }

  async function renderErrors(state) {
    state.loading.value = false
    const wrapper = { ...component, setup: () => state }
    const html = await renderToString(createSSRApp(wrapper))
    return [...new JSDOM(html).window.document.querySelectorAll('.iq-run-error')]
  }

  it('continues polling the original job after an interrupted status response', async (context) => {
    const { state, job, submit, status } = await prepare(context)
    let reads = 0
    status.mock.mockImplementation(async () => {
      if (++reads === 1) throw new ApiError('未能收到完整的网关响应', 0, 'network_error')
      return completed
    })

    const pending = state.executeRun(job, request)
    await flushPromises()
    assert.equal(state.activeRuns.value.length, 1)
    assert.equal(state.failedRuns.value.length, 0)
    context.mock.timers.tick(2_000)
    await pending
    assert.equal(state.detail.value.id, result.id)
    assert.equal(state.failedRuns.value.length, 0)
    assert.equal(submit.mock.callCount(), 1)
    assert.ok(status.mock.calls.every(call => call.arguments[0] === 'job-1'))
    assert.equal(toasts.at(-1).type, 'success')
  })

  it('retries reading a completed record without running the test again', async (context) => {
    const { state, job, submit, detail } = await prepare(context)
    let reads = 0
    detail.mock.mockImplementation(async () => {
      if (++reads === 1) throw new ApiError('响应体读取中断', 0, 'network_error')
      return result
    })

    const pending = state.executeRun(job, request)
    await flushPromises()
    assert.equal(state.activeRuns.value.length, 1)
    assert.equal(state.failedRuns.value.length, 0)
    context.mock.timers.tick(2_000)
    await pending
    assert.equal(state.detail.value.id, result.id)
    assert.equal(submit.mock.callCount(), 1)
    assert.ok(detail.mock.calls.every(call => call.arguments[0] === result.id))
  })

  for (const interruption of ['status connection', 'status body', 'record body']) {
    it('recovers through the API transport after an interrupted ' + interruption, async (context) => {
      const { state, job, submit, status, detail } = await prepare(context)
      const readingRecord = interruption === 'record body'
      if (readingRecord) detail.mock.restore()
      else status.mock.restore()
      let reads = 0
      context.mock.method(globalThis, 'fetch', async () => {
        if (++reads === 1) {
          if (interruption === 'status connection') throw new TypeError('fetch failed')
          return { status: 200, text: async () => { throw new TypeError('terminated') } }
        }
        return new Response(JSON.stringify(readingRecord ? result : completed))
      })

      const pending = state.executeRun(job, request)
      await flushPromises()
      assert.equal(state.activeRuns.value.length, 1)
      assert.equal(state.failedRuns.value.length, 0)
      context.mock.timers.tick(2_000)
      await pending
      assert.equal(state.detail.value.id, result.id)
      assert.equal(reads, 2)
      assert.equal(submit.mock.callCount(), 1)
    })
  }

  for (const statusCode of [502, 503, 504]) {
    it('recovers from temporary HTTP ' + statusCode + ' errors', async (context) => {
      const { state, job, status } = await prepare(context)
      let reads = 0
      status.mock.mockImplementation(async () => {
        if (++reads === 1) throw new ApiError('服务暂时不可用', statusCode)
        return completed
      })
      const pending = state.executeRun(job, request)
      await flushPromises()
      assert.equal(state.failedRuns.value.length, 0)
      context.mock.timers.tick(2_000)
      await pending
      assert.equal(state.detail.value.id, result.id)
    })
  }

  it('keeps the original job available to resume after the polling deadline', async (context) => {
    const { state, job, submit, status } = await prepare(context)
    status.mock.mockImplementation(async () => { throw new ApiError('连接中断', 0, 'network_error') })
    const pending = state.executeRun(job, request)
    await flushPromises()
    context.mock.timers.tick(360_000)
    await pending
    assert.equal(state.failedRuns.value[0].jobId, 'job-1')
    assert.equal(toasts.at(-1).type, 'warning')
    const [warning] = await renderErrors(state)
    assert.equal(warning.classList.contains('warning'), true)
    assert.equal(warning.querySelector('button').textContent, '继续获取结果')

    status.mock.mockImplementation(async () => completed)
    state.retryFailed(job.id)
    await flushPromises()
    assert.equal(state.detail.value.id, result.id)
    assert.equal(state.failedRuns.value.length, 0)
    assert.equal(state.activeRuns.value.length, 0)
    assert.equal(submit.mock.callCount(), 1)
  })

  it('keeps every timed-out job resumable when parallel runs time out', async (context) => {
    const { state, job, submit, status } = await prepare(context)
    const secondJob = { ...job, id: 2, model: 'model-2' }
    let submissions = 0
    submit.mock.mockImplementation(async () => ({ jobId: `job-${++submissions}`, status: 'running' }))
    status.mock.mockImplementation(async (jobId) => {
      if (jobId === 'job-1' || jobId === 'job-2') throw new ApiError('连接中断', 0, 'network_error')
      return completed
    })

    const firstPending = state.executeRun(job, request)
    const secondPending = state.executeRun(secondJob, { ...request, model: 'model-2' })
    await flushPromises()
    context.mock.timers.tick(360_000)
    await Promise.all([firstPending, secondPending])
    assert.deepEqual(state.failedRuns.value.map((failed) => failed.jobId), ['job-1', 'job-2'])
    assert.deepEqual(state.failedRuns.value.map((failed) => failed.job.model), ['model-1', 'model-2'])
    const failures = await renderErrors(state)
    assert.equal(failures.length, 2)

    status.mock.mockImplementation(async () => completed)
    state.retryFailed(job.id)
    await flushPromises()
    assert.equal(state.detail.value.id, result.id)
    assert.deepEqual(state.failedRuns.value.map((failed) => failed.jobId), ['job-2'])
    assert.ok(status.mock.calls.some(call => call.arguments[0] === 'job-1'))

    state.retryFailed(secondJob.id)
    await flushPromises()
    assert.equal(state.failedRuns.value.length, 0)
    assert.ok(status.mock.calls.some(call => call.arguments[0] === 'job-2'))
    assert.equal(submit.mock.callCount(), 2)
  })

  it('keeps a timed-out job resumable after starting a new test', async (context) => {
    const { state, job, submit, status } = await prepare(context)
    status.mock.mockImplementation(async (jobId) => {
      if (jobId === 'job-1') throw new ApiError('连接中断', 0, 'network_error')
      return completed
    })

    const pending = state.executeRun(job, request)
    await flushPromises()
    context.mock.timers.tick(360_000)
    await pending
    assert.equal(state.failedRuns.value.length, 1)

    submit.mock.mockImplementation(async () => ({ jobId: 'job-2', status: 'running' }))
    state.benchmarks.value = [{ id: 'candy', label: '糖果测试', prompt: '' }]
    state.selectedBenchmark.value = 'candy'
    state.targets.value = [{
      channelId: 'channel-1',
      channelName: '测试渠道',
      model: 'model-1',
      credentials: [{ id: 'key-1', name: '凭据' }],
      protocols: [],
      channelEnabled: true,
    }]
    state.selectedTargetKey.value = 'channel-1\u0000model-1'
    state.run()
    await flushPromises()

    assert.deepEqual(state.failedRuns.value.map((failed) => failed.jobId), ['job-1'])
    assert.equal(state.detail.value.id, result.id)
  })

  it('reports a confirmed job failure and permits a new test on explicit retry', async (context) => {
    const { state, job, submit, status } = await prepare(context)
    status.mock.mockImplementation(async () => ({ jobId: 'job-1', status: 'failed', runId: null, error: '上游检测失败' }))
    await state.executeRun(job, request)
    assert.match(state.failedRuns.value[0].message, /上游检测失败/)
    assert.equal(state.failedRuns.value[0].jobId, undefined)
    assert.equal(toasts.at(-1).type, 'error')
    const [failure] = await renderErrors(state)
    assert.equal(failure.classList.contains('danger'), true)
    assert.equal(failure.querySelector('button').textContent, '重试该目标')

    status.mock.mockImplementation(async () => completed)
    state.retryFailed(job.id)
    await flushPromises()
    assert.equal(submit.mock.callCount(), 2)
    assert.equal(state.detail.value.id, result.id)
  })

  for (const statusCode of [401, 403, 404, 429, 500]) {
    it('does not automatically retry HTTP ' + statusCode + ' or resubmit the job', async (context) => {
      const { state, job, submit, status } = await prepare(context)
      status.mock.mockImplementation(async () => { throw new ApiError('状态不可读取', statusCode) })
      await state.executeRun(job, request)
      assert.equal(status.mock.callCount(), 1)
      assert.equal(submit.mock.callCount(), 1)
      assert.equal(state.failedRuns.value[0].jobId, 'job-1')
      assert.match(state.failedRuns.value[0].message, /状态不可读取/)
    })
  }
})
