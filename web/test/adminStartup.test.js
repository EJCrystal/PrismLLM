import { after, afterEach, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate as flush } from 'node:timers/promises'
import { createRenderer, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

const channel = { id: 'a', name: '提供商 A', models: ['model'], keys: [], enabled: true }
const endpoints = {
  listChannels: [channel], listModelPrices: [], listModelDefaultPrices: [],
  getOccupancy: { channels: [], clientKeys: [] }, getChannelHealth: { window: '24h', channels: [] },
}

describe('管理台首屏加载', () => {
  const originals = { window: globalThis.window, document: globalThis.document, EventSource: globalThis.EventSource }
  let server, api, app, home, mounted, source
  before(async () => {
    server = await createServer({ configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    api = (await server.ssrLoadModule('/src/api.ts')).api
    app = (await server.ssrLoadModule('/src/App.vue')).default
    home = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
  })
  beforeEach(t => {
    globalThis.window = new EventTarget()
    globalThis.document = Object.assign(new EventTarget(), { hidden: false, visibilityState: 'visible' })
    globalThis.EventSource = class extends EventTarget {
      constructor() { super(); source = this }
      send(type) { this.dispatchEvent(new Event(type)) }
      close() {}
    }
    for (const [name, value] of Object.entries(endpoints)) t.mock.method(api, name, async () => value)
    t.mock.method(api, 'me', async () => ({ username: 'admin' }))
  })
  afterEach(() => {
    mounted?.unmount()
    mounted = source = null
    Object.assign(globalThis, originals)
  })
  after(async () => { await server?.close() })

  function mount(component = home) {
    let state
    const renderer = createRenderer({
      createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null,
    })
    mounted = renderer.createApp({ ...component, setup(props, context) {
      state = component.setup(props, context)
      return state
    }, render: () => null })
    mounted.provide(ssrContextKey, { modules: new Set() })
    mounted.mount({})
    return state
  }
  function assertRequests(count) {
    for (const name of Object.keys(endpoints)) assert.equal(api[name].mock.callCount(), count, name)
  }

  it('会话确认前预加载提供商模块，不提前请求管理数据', async () => {
    const session = Promise.withResolvers()
    api.me.mock.mockImplementation(() => session.promise)
    const state = mount(app)
    assert.equal(api.me.mock.callCount(), 1)
    assert.equal((await state.channelsPreload).default, home)
    assert.equal(state.booting.value, true)
    assertRequests(0)
    session.reject(new Error('未登录'))
    await flush()
    assert.equal(state.booting.value, false)
    assert.equal(state.user.value, null)
    assertRequests(0)
  })

  for (const timing of ['前', '后']) {
    it('首次 ready 在列表返回' + timing + '到达时只加载一轮，重连后仍补刷', async () => {
      const list = Promise.withResolvers()
      api.listChannels.mock.mockImplementationOnce(() => list.promise)
      mount()
      if (timing === '前') source.send('ready')
      list.resolve([channel])
      await flush()
      if (timing === '后') source.send('ready')
      await flush()
      assertRequests(1)
      source.onerror()
      source.send('ready')
      await flush()
      assertRequests(2)
    })
  }

  it('首轮加载期间真正的配置变更不会被 ready 吞掉', async () => {
    const list = Promise.withResolvers()
    api.listChannels.mock.mockImplementationOnce(() => list.promise)
    mount()
    source.send('ready')
    source.send('providers')
    list.resolve([channel])
    await flush()
    assert.equal(api.listChannels.mock.callCount(), 2)
  })

  it('首次握手失败后恢复连接，仍要补刷断线期间的变更', async () => {
    mount()
    await flush()
    source.onerror()
    source.send('ready')
    await flush()
    assertRequests(2)
  })

  it('首次握手前关闭再启用实时刷新，仍要补刷', async () => {
    const state = mount()
    await flush()
    state.autoRefreshInterval.value = 0
    await flush()
    state.autoRefreshInterval.value = -1
    await flush()
    source.send('ready')
    await flush()
    assertRequests(2)
  })

  it('首轮列表失败后收到 ready 可恢复列表', async () => {
    api.listChannels.mock.mockImplementationOnce(async () => { throw new Error('读取超时') })
    const state = mount()
    await flush()
    assert.equal(state.error.value, '读取超时')
    source.send('ready')
    await flush()
    assert.equal(state.error.value, '')
    assert.equal(state.displayedProviders.value.length, 1)
  })

  it('价格延迟时先展示列表和健康度，两份价格齐备前不提示未定价', async () => {
    const defaults = Promise.withResolvers()
    api.listModelDefaultPrices.mock.mockImplementationOnce(() => defaults.promise)
    const state = mount()
    await flush()
    assertRequests(1)
    assert.equal(state.loading.value, false)
    assert.equal(state.displayedProviders.value[0].channel.id, channel.id)
    assert.equal(state.priceSummary(channel).count, 0)
    assert.equal(state.modelPreviewItems(channel)[0].priceSource, 'loading')
    assert.equal(state.channelActionItems(channel).find(item => item.id === 'prices').disabled, true)
    defaults.resolve([{ modelId: 'model' }])
    await flush()
    assert.equal(state.modelPreviewItems(channel)[0].priceSource, 'default')
    assert.equal(state.channelActionItems(channel).find(item => item.id === 'prices').disabled, false)
  })

  it('价格出错不影响提供商，可单独重试并显示真实的未定价提示', async () => {
    api.listModelPrices.mock.mockImplementationOnce(async () => { throw new Error('价格超时') })
    const state = mount()
    await flush()
    assert.equal(state.error.value, '')
    assert.equal(state.displayedProviders.value.length, 1)
    assert.equal(state.priceError.value, '价格超时')
    assert.equal(state.priceSummary(channel).count, 0)
    assert.equal(state.modelPreviewItems(channel)[0].priceSource, 'unavailable')
    await state.loadPrices()
    assert.equal(api.listChannels.mock.callCount(), 1)
    assert.equal(state.priceError.value, '')
    assert.equal(state.priceSummary(channel).count, 1)
  })

  it('旧价格请求晚到不能覆盖新一轮的结果', async () => {
    const stale = Promise.withResolvers()
    api.listModelPrices.mock.mockImplementationOnce(() => stale.promise)
    const state = mount()
    await flush()
    await state.refresh()
    stale.resolve([{ channelId: channel.id, upstreamModel: 'model' }])
    await flush()
    assert.equal(state.priceSummary(channel).count, 1)
  })
})
