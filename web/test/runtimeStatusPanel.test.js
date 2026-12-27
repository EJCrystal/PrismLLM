import { after, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'

describe('系统设置 · 网关运行状态', () => {
  let server, component, api
  const sample = {
    sampledAt: 1700000000000, uptimeMs: 3600000, heapUsedBytes: 1048576, heapMaxBytes: null, gcTimeMs: 0,
    activeConnections: 4, maxConnections: 10, waitingConnections: 1, activeStreams: 2, pendingWrites: 3,
    unpersistedWrites: 1, oldestPendingMs: 120000, storageReady: false, diskFreeBytes: 0,
  }
  before(async () => {
    server = await createServer({ configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/RuntimeStatusPanel.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
  })
  after(async () => { await server?.close() })

  async function render(configure) {
    const wrapper = { ...component, async setup(props, context) {
      const state = component.setup(props, context)
      await configure(state)
      return state
    } }
    return new JSDOM(await renderToString(createSSRApp(wrapper))).window.document
  }

  it('收起时不请求，展开与全局刷新并发时只读一次，错误后可重试', async t => {
    let resolve
    const fetch = t.mock.method(api, 'getRuntimeStatus', () => new Promise(done => { resolve = done }))
    const doc = await render(async state => {
      await state.refresh()
      assert.equal(fetch.mock.callCount(), 0)
      state.toggle({ currentTarget: { open: true } })
      await state.refresh()
      assert.equal(fetch.mock.callCount(), 1)
      resolve(sample)
      await Promise.resolve()
      assert.equal(state.sample.value.pendingWrites, 3)
      fetch.mock.mockImplementation(async () => { throw new Error('服务暂不可用') })
      await state.refresh()
      assert.equal(state.sample.value, null)
      assert.match(state.error.value, /暂不可用/)
      fetch.mock.mockImplementation(async () => sample)
      await state.refresh()
      assert.equal(state.error.value, '')
    })
    assert.equal(doc.querySelectorAll('[role=alert]').length, 2)
    assert.match(doc.body.textContent, /请勿强制停止/)
    assert.match(doc.body.textContent, /可用空间 0 B/)
    assert.match(doc.body.textContent, /等待连接 1 · 在途流式请求 2/)
    assert.match(doc.body.textContent, /最早一条已等待 2 分钟/)
  })

  it('快速收起再展开时取消旧请求，迟到的旧响应不覆盖新快照', async t => {
    let resolve, signal
    const fetch = t.mock.method(api, 'getRuntimeStatus', options => {
      signal = options.signal
      return new Promise(done => { resolve = done })
    })
    await render(async state => {
      state.toggle({ currentTarget: { open: true } })
      state.toggle({ currentTarget: { open: false } })
      assert.equal(signal.aborted, true)
      assert.equal(state.loading.value, false)
      fetch.mock.mockImplementation(async () => sample)
      state.toggle({ currentTarget: { open: true } })
      await Promise.resolve()
      resolve({ ...sample, activeStreams: 42 })
      await Promise.resolve()
      assert.equal(state.sample.value.activeStreams, sample.activeStreams)
      assert.equal(state.error.value, '')
    })
  })

  it('快照请求超时后解除加载状态，允许单独重试', async t => {
    t.mock.timers.enable({ apis: ['setTimeout'] })
    const fetch = t.mock.method(api, 'getRuntimeStatus', ({ signal }) => new Promise((_, reject) => {
      signal.addEventListener('abort', () => reject(signal.reason), { once: true })
    }))
    await render(async state => {
      state.toggle({ currentTarget: { open: true } })
      t.mock.timers.tick(10_000)
      await Promise.resolve()
      assert.match(state.error.value, /超时/)
      assert.equal(state.loading.value, false)
      fetch.mock.mockImplementation(async () => sample)
      await state.refresh()
      assert.equal(state.error.value, '')
      assert.equal(state.sample.value.sampledAt, sample.sampledAt)
    })
  })

  it('缺失磁盘和堆上限与真实零值分开显示，空队列不展示等待时间', async () => {
    const doc = await render(state => {
      state.sample.value = { ...sample, diskFreeBytes: null, pendingWrites: 0, unpersistedWrites: 0, storageReady: true }
    })
    assert.equal(doc.querySelectorAll('[role=alert]').length, 0)
    assert.match(doc.body.textContent, /可用空间 未知/)
    assert.match(doc.body.textContent, /GC 累计 0 ms/)
    assert.doesNotMatch(doc.body.textContent, /最早一条/)
  })
})
