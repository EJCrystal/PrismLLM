import { after, afterEach, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate as flush } from 'node:timers/promises'
import { createRenderer, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

const channel = { id: 'a', name: '提供商 A', models: ['model'], keys: [], enabled: true }
const version = 'gateway:42'
const channelPrice = { channelId: channel.id, upstreamModel: 'model' }
const reportVersion = (options, value = version) => options?.onProviderVersion?.(value)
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
    window.setTimeout = () => 0
    globalThis.document = Object.assign(new EventTarget(), { hidden: false, visibilityState: 'visible' })
    globalThis.EventSource = class extends EventTarget {
      constructor() { super(); source = this }
      send(type, providerVersion = version) {
        this.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ providerVersion }) }))
      }
      close() {}
    }
    for (const [name, value] of Object.entries(endpoints)) t.mock.method(api, name, async options => {
      reportVersion(options)
      return value
    })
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

  function deferInitialList() {
    const list = Promise.withResolvers()
    api.listChannels.mock.mockImplementationOnce(async options => {
      const data = await list.promise
      reportVersion(options)
      return data
    })
    return list
  }

  for (const timing of ['前', '后']) {
    it('首次 ready 在列表返回' + timing + '到达时只加载一轮，重连后仍补刷', async () => {
      const list = deferInitialList()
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

  for (const changed of [false, true]) {
    it('首轮版本一致时' + (changed ? '收到 providers 会补刷' : '仅收到 ready 不补刷'), async () => {
      const list = deferInitialList()
      mount()
      source.send('ready')
      if (changed) source.send('providers')
      list.resolve([channel])
      await flush()
      assert.equal(api.listChannels.mock.callCount(), changed ? 2 : 1)
    })
  }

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

  for (const name of ['listChannels', 'listModelPrices', 'listModelDefaultPrices']) {
    it(name + ' 在 ready 后失败会补刷一次', async () => {
      const slow = Promise.withResolvers()
      api[name].mock.mockImplementationOnce(() => slow.promise)
      const state = mount()
      source.send('ready')
      await flush()
      assert.equal(api[name].mock.callCount(), 1)
      slow.reject(new Error('读取超时'))
      await flush()
      assert.equal(api[name].mock.callCount(), 2)
      assert.equal(state.error.value, '')
      assert.equal(state.priceError.value, '')
      assert.equal(state.pricesReady.value, true)
    })

    it(name + ' 的快照早于首次订阅时重新同步', async () => {
      api[name].mock.mockImplementationOnce(async options => {
        reportVersion(options, 'gateway:41')
        return endpoints[name]
      })
      mount()
      await flush()
      source.send('ready')
      await flush()
      assertRequests(2)
    })
  }

  it('旧服务未提供握手版本时保留校准', async () => {
    mount()
    await flush()
    source.send('ready', null)
    await flush()
    assertRequests(2)
  })

  it('价格慢于轮询时列表照常更新，价格复用在途请求', async t => {
    t.mock.timers.enable({ apis: ['setInterval'] })
    const slow = Promise.withResolvers()
    api.listModelPrices.mock.mockImplementationOnce(() => slow.promise)
    const state = mount()
    state.autoRefreshInterval.value = 5000
    await flush()
    for (let i = 0; i < 2; i++) {
      t.mock.timers.tick(5000)
      await flush()
    }
    assert.equal(api.listChannels.mock.callCount(), 3)
    assert.equal(api.listModelPrices.mock.callCount(), 1)
    assert.equal(api.listModelDefaultPrices.mock.callCount(), 1)
    slow.resolve([channelPrice])
    await flush()
    assert.equal(state.modelPreviewItems(channel)[0].priceSource, 'channel')
  })

  it('渠道价、默认价和映射仅按数据规模读取并跨布局复用预览，价格变化后失效', async () => {
    const state = mount()
    await flush()
    const models = Array.from({ length: 30 }, (_, index) => 'm' + index)
    let mappingsRead = 0
    let pricesRead = 0
    let defaultsRead = 0
    const provider = { ...channel, models, modelMappings: models.map(model => ({
      get upstreamModel() { mappingsRead++; return model }, canonicalModelId: 'alias-' + model,
    })) }
    state.channels.value = [provider]
    state.prices.value = models.slice(0, 10).map(upstreamModel => ({
      get channelId() { pricesRead++; return provider.id }, upstreamModel,
    }))
    state.defaultPrices.value = models.slice(10, 20).map(model => ({
      get modelId() { defaultsRead++; return 'alias-' + model },
    }))
    const preview = state.modelPreviewItems(provider)
    assert.equal(state.priceSummary(provider).count, 10)
    assert.deepEqual([preview[0].priceSource, preview[10].priceSource, preview[20].priceSource], ['channel', 'default', 'none'])
    assert.ok(pricesRead <= 20 && defaultsRead <= 20 && mappingsRead <= 60)
    state.receiveAdminEvent({ type: 'occupancy', occupancy: { channels: [], clientKeys: [] } })
    assert.equal(state.modelPreviewItems(provider), preview)
    state.defaultPrices.value.push({ modelId: 'alias-m20' })
    assert.equal(state.modelPreviewItems(provider)[20].priceSource, 'default')
    assert.equal(state.priceSummary(provider).count, 9)
    state.channels.value[0].modelMappings[20].canonicalModelId = 'renamed'
    assert.equal(state.modelPreviewItems(provider)[20].displayName, 'renamed')
    assert.equal(state.priceSummary(provider).count, 10)
  })

  it('卡住的价格请求超时后可重试，不影响已展示的列表', async t => {
    t.mock.timers.enable({ apis: ['setTimeout'] })
    api.listModelPrices.mock.mockImplementationOnce(({ signal }) => new Promise((_, reject) => {
      signal.addEventListener('abort', () => reject(signal.reason), { once: true })
    }))
    const state = mount()
    await flush()
    t.mock.timers.tick(15_000)
    await flush()
    assert.match(state.priceError.value, /超时/)
    assert.equal(state.pricesReady.value, false)
    assert.equal(state.displayedProviders.value.length, 1)
    await state.loadPrices()
    assert.equal(state.pricesReady.value, true)
    assert.equal(state.priceError.value, '')
    assert.equal(api.listChannels.mock.callCount(), 1)
  })

  for (const failed of [false, true]) {
    it('默认价刷新' + (failed ? '失败' : '未完成') + '时保留展示，修改渠道价后重新获取默认价', async () => {
      const state = mount()
      await flush()
      const slow = Promise.withResolvers()
      api.listModelDefaultPrices.mock.mockImplementationOnce(() => slow.promise)
      const updating = state.onDefaultPricesSaved()
      if (failed) {
        slow.reject(new Error('默认价超时'))
        await updating
        assert.equal(state.priceError.value, '默认价超时')
      }
      assert.equal(state.pricesReady.value, true)
      assert.equal(state.priceSummary(channel).count, 1)
      api.listModelDefaultPrices.mock.mockImplementationOnce(async () => [{ modelId: 'model' }])
      await state.onPriceChanged()
      if (!failed) slow.resolve([])
      await updating
      assert.equal(state.modelPreviewItems(channel)[0].priceSource, 'default')
      assert.equal(state.priceError.value, '')
    })
  }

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

  async function prepareSave(t) {
    t.mock.method(api, 'listQuotaProviders', async () => [])
    t.mock.method(api, 'listEgressProxies', async () => [])
    t.mock.method(api, 'createChannel', async () => channel)
    api.listModelPrices.mock.mockImplementationOnce(async () => [channelPrice])
    const state = mount()
    await flush()
    state.openCreate()
    Object.assign(state.form, { name: channel.name, baseUrl: 'https://upstream.example/v1' })
    Object.assign(state.channelKeys.value[0], { name: '默认密钥', credential: 'mock', models: channel.models })
    state.overrideEditor.value = { getValue: () => state.form.requestOverrides, getSnapshot: () => '' }
    return state
  }

  it('渠道保存时又删除单价，等待最新读取后再提示未定价', async t => {
    const state = await prepareSave(t)
    const beforeDelete = Promise.withResolvers()
    const afterDelete = Promise.withResolvers()
    api.listModelPrices.mock.mockImplementationOnce(() => beforeDelete.promise)
    const saving = state.save()
    await flush()
    api.listModelPrices.mock.mockImplementationOnce(() => afterDelete.promise)
    const deleting = state.onPriceChanged()
    beforeDelete.resolve([channelPrice])
    await flush()
    assert.equal(state.saving.value, true)
    assert.equal(state.pricePrompt.value, null)
    afterDelete.resolve([])
    await Promise.all([saving, deleting])
    assert.equal(state.pricePrompt.value.channelId, channel.id)
    assert.equal(state.pricePrompt.value.count, 1)
  })

  it('保存渠道后价格加载失败，重试成功后补回定价提醒', async t => {
    const state = await prepareSave(t)
    api.listModelPrices.mock.mockImplementationOnce(async () => { throw new Error('断网') })
    await state.save()
    assert.equal(state.priceError.value, '断网')
    assert.equal(state.pricePrompt.value, null)
    await state.loadPrices()
    assert.equal(state.pricePrompt.value.channelId, channel.id)
  })

  it('保存后原渠道被同名渠道替换，价格重试不会提示给替代渠道定价', async t => {
    const state = await prepareSave(t)
    const replacement = { ...channel, id: 'replacement' }
    api.listChannels.mock.mockImplementationOnce(async () => [replacement])
    api.listModelPrices.mock.mockImplementationOnce(async () => { throw new Error('断网') })
    await state.save()
    assert.equal(state.priceError.value, '断网')
    await state.loadPrices()
    assert.equal(state.priceSummary(replacement).count, 1)
    assert.equal(state.pricePrompt.value, null)
  })
})
