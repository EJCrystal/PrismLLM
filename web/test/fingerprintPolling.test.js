import { after, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate as flushPromises } from 'node:timers/promises'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createRenderer, createSSRApp, ssrContextKey } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'
import { modelTestTargetKey } from '../src/utils/modelTest'

describe('fingerprint background job recovery', () => {
  let server
  let component
  let api
  let ApiError
  let toasts
  let originalMethods
  let storage
  const globals = { window: globalThis.window, document: globalThis.document, sessionStorage: globalThis.sessionStorage }
  const result = { id: 42, usedOutputs: 3, samples: [], analysis: null }
  const target = { channelId: 'channel-1', channelName: '测试渠道', channelEnabled: true, model: 'model-1', protocols: ['chat_completions'], credentials: [{ id: 'key-1', name: '测试凭据' }] }

  before(async () => {
    server = await createServer({ configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/FingerprintTestView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    ApiError = (await server.ssrLoadModule('/src/types/api.ts')).ApiError
    toasts = (await server.ssrLoadModule('/src/toast.ts')).toasts
    originalMethods = { submit: api.runFingerprintTest, status: api.getFingerprintTestJob, detail: api.getFingerprintRun }
    globalThis.window = { setTimeout: () => 0 }
    globalThis.document = { cookie: '' }
  })

  beforeEach((context) => {
    context.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: 1_800_000_000_000 })
    storage = new Map()
    globalThis.sessionStorage = { getItem: (key) => storage.get(key) ?? null, setItem: (key, value) => storage.set(key, value), removeItem: (key) => storage.delete(key) }
    toasts.length = 0
  })

  after(async () => {
    for (const [key, value] of Object.entries(globals)) {
      if (value === undefined) delete globalThis[key]
      else globalThis[key] = value
    }
    await server?.close()
  })

  async function prepare(context) {
    let state
    const wrapper = { ...component, setup(props, setupContext) {
      state = component.setup(props, setupContext)
      return state
    } }
    await renderToString(createSSRApp(wrapper))
    state.loading.value = false
    state.targets.value = [target]
    state.selectedTargetKey.value = modelTestTargetKey(target.channelId, target.model)
    state.selectedProtocol.value = 'chat_completions'
    state.selectedKeyId.value = 'key-1'
    const submit = context.mock.method(api, 'runFingerprintTest', async (request) => ({ jobId: request.jobId, status: 'running' }))
    const status = context.mock.method(api, 'getFingerprintTestJob', async (jobId) => ({ jobId, status: 'completed', runId: result.id, error: null }))
    const detail = context.mock.method(api, 'getFingerprintRun', async () => result)
    return { state, submit, status, detail }
  }

  async function finishAfterRetry(context, pending) {
    await flushPromises()
    context.mock.timers.tick(2_000)
    await pending
  }

  function mountView(context) {
    context.mock.method(api, 'listModelTestTargets', async () => [target])
    context.mock.method(api, 'getFingerprintInfo', async () => ({ modelCount: 1, bankBuiltAt: '', detectorSha256: '' }))
    let state
    const renderer = createRenderer({
      createElement: () => ({ children: [] }),
      createText: () => ({}),
      createComment: () => ({}),
      insert: (node, parent) => { node.parent = parent; parent.children.push(node) },
      remove: (node) => { node.parent.children = node.parent.children.filter((child) => child !== node) },
      parentNode: (node) => node.parent,
      nextSibling: () => null,
      setText() {},
      setElementText() {},
      patchProp() {},
    })
    const mounted = renderer.createApp({ ...component, setup(props, setupContext) {
      state = component.setup(props, setupContext)
      return state
    }, render: () => null })
    mounted.provide(ssrContextKey, { modules: new Set() })
    mounted.mount({ children: [] })
    return { state, unmount: () => mounted.unmount() }
  }

  it('queries the submitted job after an interrupted status response, without another POST', async (context) => {
    const { state, submit, status } = await prepare(context)
    let reads = 0
    status.mock.mockImplementation(async (jobId) => {
      if (++reads === 1) throw new ApiError('响应体读取中断', 0, 'network_error')
      return { jobId, status: 'completed', runId: 42 }
    })
    const pending = state.run()
    await flushPromises()
    assert.equal(state.running.value, true)
    assert.equal(state.runError.value, '')
    context.mock.timers.tick(2_000)
    await pending
    assert.equal(state.result.value.id, 42)
    assert.equal(submit.mock.callCount(), 1)
    assert.equal(status.mock.callCount(), 2)
    assert.equal(status.mock.calls[0].arguments[0], status.mock.calls[1].arguments[0])
    assert.equal(state.pendingJob.value, null)
    assert.equal(storage.size, 0)
  })

  it('retries reading the completed record without rerunning detection', async (context) => {
    const { state, submit, detail } = await prepare(context)
    let reads = 0
    detail.mock.mockImplementation(async () => {
      if (++reads === 1) throw new ApiError('响应正文中断', 0, 'network_error')
      return result
    })
    await finishAfterRetry(context, state.run())
    assert.equal(state.result.value.id, 42)
    assert.equal(submit.mock.callCount(), 1)
    assert.equal(detail.mock.callCount(), 2)
    assert.deepEqual(detail.mock.calls.map((call) => call.arguments[0]), [42, 42])
  })

  for (const stage of ['submit-connection', 'submit-body', 'status-connection', 'status-body', 'detail-body']) {
    it('recovers through the API transport after ' + stage + ' interruption', async (context) => {
      const { state, submit, status, detail } = await prepare(context)
      submit.mock.mockImplementation(originalMethods.submit)
      status.mock.mockImplementation(originalMethods.status)
      detail.mock.mockImplementation(originalMethods.detail)
      let jobId
      let interrupted = false
      const calls = []
      context.mock.method(globalThis, 'fetch', async (url, options) => {
        calls.push({ url, options })
        const endpoint = options.method === 'POST' ? 'submit' : url.includes('/jobs/') ? 'status' : 'detail'
        if (endpoint === 'submit') jobId = JSON.parse(options.body).jobId
        if (!interrupted && stage.startsWith(endpoint + '-')) {
          interrupted = true
          if (stage.endsWith('-connection')) throw new TypeError('Failed to fetch')
          return { status: endpoint === 'submit' ? 202 : 200, text: async () => { throw new TypeError('terminated') } }
        }
        return Response.json(endpoint === 'submit' ? { jobId, status: 'running' }
          : endpoint === 'status' ? { jobId, status: 'completed', runId: 42 } : result)
      })
      const pending = state.run()
      await flushPromises()
      context.mock.timers.tick(2_000)
      await pending
      assert.equal(interrupted, true)
      assert.equal(state.result.value.id, 42)
      assert.equal(calls.filter((call) => call.options.method === 'POST').length, 1)
      assert.ok(calls.filter((call) => call.url.includes('/jobs/')).every((call) => call.url.endsWith('/' + jobId)))
    })
  }

  it('tolerates a not-yet-visible task only when the submission outcome is unknown', async (context) => {
    const { state, submit, status } = await prepare(context)
    submit.mock.mockImplementation(async () => { throw new ApiError('响应中断', 0, 'network_error') })
    let reads = 0
    status.mock.mockImplementation(async (jobId) => {
      if (++reads === 1) throw new ApiError('任务不存在', 404)
      return { jobId, status: 'completed', runId: 42 }
    })
    await finishAfterRetry(context, state.run())
    assert.equal(state.result.value.id, 42)
    assert.equal(submit.mock.callCount(), 1)
  })

  for (const statusCode of [502, 503, 504]) {
    it('continues querying the same job after HTTP ' + statusCode, async (context) => {
      const { state, submit, status } = await prepare(context)
      let reads = 0
      status.mock.mockImplementation(async (jobId) => {
        if (++reads === 1) throw new ApiError('暂时不可用', statusCode)
        return { jobId, status: 'completed', runId: 42 }
      })
      await finishAfterRetry(context, state.run())
      assert.equal(state.result.value.id, 42)
      assert.equal(submit.mock.callCount(), 1)
    })
  }

  it('keeps a timed-out task available for explicit resume even if the selected target changes', async (context) => {
    const { state, submit, status } = await prepare(context)
    status.mock.mockImplementation(async () => { throw new ApiError('连接中断', 0, 'network_error') })
    const pending = state.run()
    await flushPromises()
    for (let attempt = 0; attempt < 210; attempt++) {
      context.mock.timers.tick(2_000)
      await flushPromises()
    }
    await pending
    const jobId = state.pendingJob.value.jobId
    assert.match(state.runError.value, /继续获取结果/)
    assert.equal(storage.size, 1)
    const html = await renderToString(createSSRApp({ ...component, setup: () => state }))
    const error = new JSDOM(html).window.document.querySelector('.fingerprint-run-error')
    assert.ok(error.classList.contains('warning'))
    assert.equal(error.querySelector('button').textContent, '继续获取结果')
    state.selectedTargetKey.value = 'other-target'
    state.selectedProtocol.value = ''
    status.mock.mockImplementation(async (id) => ({ jobId: id, status: 'completed', runId: 42 }))
    await state.run()
    assert.equal(state.result.value.id, 42)
    assert.equal(submit.mock.callCount(), 1)
    assert.equal(status.mock.calls.at(-1).arguments[0], jobId)
  })

  it('aborts a hanging query at the deadline and keeps the task resumable', async (context) => {
    const { state, submit, status } = await prepare(context)
    let querySignal
    status.mock.mockImplementation(async (_jobId, { signal }) => {
      querySignal = signal
      return new Promise((resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }))
    })
    const pending = state.run()
    await flushPromises()
    assert.equal(state.running.value, true)
    context.mock.timers.tick(420_000)
    await flushPromises()
    await pending
    assert.equal(querySignal.aborted, true)
    assert.match(state.runError.value, /继续获取结果/)
    assert.ok(state.pendingJob.value)
    assert.equal(storage.size, 1)
    assert.equal(submit.mock.callCount(), 1)
    const html = await renderToString(createSSRApp({ ...component, setup: () => state }))
    const error = new JSDOM(html).window.document.querySelector('.fingerprint-run-error')
    assert.deepEqual([...error.querySelectorAll('button')].map((button) => button.textContent), ['继续获取结果', '放弃查询'])
  })

  it('bounds the submit wait and keeps querying the saved job id without another POST', async (context) => {
    const { state, submit, status } = await prepare(context)
    let submitSignal
    submit.mock.mockImplementation(async (_payload, { signal }) => {
      submitSignal = signal
      return new Promise((resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }))
    })
    let reads = 0
    status.mock.mockImplementation(async (jobId) => {
      if (++reads === 1) throw new ApiError('任务不存在', 404)
      return { jobId, status: 'completed', runId: 42 }
    })
    const pending = state.run()
    await flushPromises()
    const jobId = state.pendingJob.value.jobId
    assert.equal(state.pendingJob.value.accepted, false)
    context.mock.timers.tick(30_000)
    await flushPromises()
    assert.equal(submitSignal.aborted, true)
    assert.equal(status.mock.callCount(), 1)
    assert.equal(status.mock.calls[0].arguments[0], jobId)
    context.mock.timers.tick(2_000)
    await pending
    assert.equal(state.result.value.id, 42)
    assert.equal(state.pendingJob.value, null)
    assert.equal(submit.mock.callCount(), 1)
  })

  it('clears a completed task whose record was pruned instead of querying it forever', async (context) => {
    const { state, submit, status, detail } = await prepare(context)
    detail.mock.mockImplementation(async () => { throw new ApiError('记录不存在', 404) })
    await state.run()
    assert.equal(state.pendingJob.value, null)
    assert.match(state.runError.value, /淘汰/)
    assert.equal(submit.mock.callCount(), 1)
    assert.equal(status.mock.callCount(), 1)
    detail.mock.mockImplementation(async () => result)
    await state.run()
    assert.equal(submit.mock.callCount(), 2)
  })

  it('lets the user confirm abandoning an unknown submission before starting a new detection', async (context) => {
    const { state, submit } = await prepare(context)
    submit.mock.mockImplementation(async () => { throw new ApiError('提交结果未知', 408) })
    const messages = []
    globalThis.window.confirm = (message) => { messages.push(message); return false }
    try {
      await state.run()
      const jobId = state.pendingJob.value.jobId
      state.abandonPendingJob()
      assert.equal(state.pendingJob.value.jobId, jobId)
      assert.equal(storage.size, 1)
      globalThis.window.confirm = (message) => { messages.push(message); return true }
      state.abandonPendingJob()
      assert.equal(state.pendingJob.value, null)
      assert.equal(storage.size, 0)
      assert.match(messages.at(-1), /费用/)
      await state.run()
      assert.equal(submit.mock.callCount(), 2)
      assert.notEqual(submit.mock.calls[1].arguments[0].jobId, jobId)
    } finally {
      delete globalThis.window.confirm
    }
  })

  it('restores a saved task after reopening and only queries it', async (context) => {
    const { state, submit, status } = await prepare(context)
    const jobId = 'restored-job-00000001'
    state.setPendingJob({ jobId, model: 'old-model', accepted: true })
    state.pendingJob.value = null
    state.restorePendingJob()
    await state.run()
    assert.equal(state.result.value.id, 42)
    assert.equal(submit.mock.callCount(), 0)
    assert.equal(status.mock.calls[0].arguments[0], jobId)
    assert.equal(storage.size, 0)
  })

  it('mounting the panel automatically resumes a saved task without submitting it', async (context) => {
    const { state, submit, status } = await prepare(context)
    state.setPendingJob({ jobId: 'mounted-job-00000001', model: 'old-model', accepted: true })
    const panel = mountView(context)
    await flushPromises()
    assert.equal(panel.state.result.value.id, 42)
    assert.equal(submit.mock.callCount(), 0)
    assert.equal(status.mock.calls[0].arguments[0], 'mounted-job-00000001')
    assert.equal(storage.size, 0)
    const showResults = context.mock.fn()
    panel.state.workbench.value = { showResults, scrollResults() {} }
    await flushPromises()
    assert.equal(showResults.mock.callCount(), 1)
    panel.unmount()
  })

  it('closing a panel aborts only its query and reopening queries the same persisted task', async (context) => {
    const { state, submit, status } = await prepare(context)
    const jobId = 'reopened-job-00000001'
    state.setPendingJob({ jobId, model: 'old-model', accepted: true })
    let querySignal
    status.mock.mockImplementation(async (_jobId, { signal }) => {
      querySignal = signal
      return new Promise((resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }))
    })
    const panel = mountView(context)
    await flushPromises()
    assert.equal(panel.state.running.value, true)
    panel.unmount()
    await flushPromises()
    assert.equal(querySignal.aborted, true)
    assert.equal(storage.size, 1)
    assert.equal(panel.state.runError.value, '')
    status.mock.mockImplementation(async (id) => ({ jobId: id, status: 'completed', runId: 42 }))
    const reopened = mountView(context)
    await flushPromises()
    assert.equal(reopened.state.result.value.id, 42)
    assert.equal(submit.mock.callCount(), 0)
    assert.equal(status.mock.calls.at(-1).arguments[0], jobId)
    reopened.unmount()
  })

  it('ignores repeated start clicks while the original job is running', async (context) => {
    const { state, submit, status } = await prepare(context)
    let reads = 0
    status.mock.mockImplementation(async (jobId) => ({ jobId, status: ++reads === 1 ? 'running' : 'completed', runId: 42 }))
    const pending = state.run()
    await flushPromises()
    await state.run()
    assert.equal(submit.mock.callCount(), 1)
    context.mock.timers.tick(2_000)
    await pending
    assert.equal(state.result.value.id, 42)
  })

  it('only permits a new detection after a confirmed failure and another explicit click', async (context) => {
    const { state, submit, status } = await prepare(context)
    status.mock.mockImplementation(async (jobId) => ({ jobId, status: 'failed', error: '采样失败' }))
    await state.run()
    assert.equal(state.runError.value, '采样失败')
    assert.equal(state.pendingJob.value, null)
    assert.equal(submit.mock.callCount(), 1)
    status.mock.mockImplementation(async (jobId) => ({ jobId, status: 'completed', runId: 42 }))
    await state.run()
    assert.equal(submit.mock.callCount(), 2)
    assert.notEqual(submit.mock.calls[0].arguments[0].jobId, submit.mock.calls[1].arguments[0].jobId)
  })

  for (const statusCode of [408, 500]) {
    it('preserves an unknown submission outcome after HTTP ' + statusCode + ' and only queries on resume', async (context) => {
      const { state, submit, status } = await prepare(context)
      submit.mock.mockImplementation(async () => { throw new ApiError('提交结果未知', statusCode) })
      await state.run()
      const jobId = state.pendingJob.value.jobId
      assert.equal(status.mock.callCount(), 0)
      assert.equal(storage.size, 1)
      await state.run()
      assert.equal(state.result.value.id, 42)
      assert.equal(submit.mock.callCount(), 1)
      assert.equal(status.mock.calls[0].arguments[0], jobId)
    })
  }

  it('clears a definitively rejected submission without querying or automatically retrying it', async (context) => {
    const { state, submit, status } = await prepare(context)
    submit.mock.mockImplementation(async () => { throw new ApiError('模型未授权', 400) })
    await state.run()
    assert.equal(state.pendingJob.value, null)
    assert.equal(storage.size, 0)
    assert.equal(state.runError.value, '模型未授权')
    assert.equal(submit.mock.callCount(), 1)
    assert.equal(status.mock.callCount(), 0)
  })

  for (const statusCode of [401, 403, 404, 429, 500]) {
    it('does not automatically retry HTTP ' + statusCode + ' or resubmit an accepted task', async (context) => {
      const { state, submit, status } = await prepare(context)
      status.mock.mockImplementation(async () => { throw new ApiError('请求失败', statusCode) })
      await state.run()
      assert.equal(submit.mock.callCount(), 1)
      assert.equal(status.mock.callCount(), 1)
      assert.ok(state.pendingJob.value)
    })
  }
})
