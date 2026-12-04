import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { createMockOAuthChannels, createMockOAuthProviders } from './fixtures/oauth-accounts/accounts.js'

const CHATGPT = 'fixture-chatgpt-channel'
const ANTIGRAVITY = 'fixture-antigravity-channel'
const BASE_ORDER = [CHATGPT, ANTIGRAVITY, 'oauth:unprovisioned', 'custom-a', 'custom-z']

function snapshot(counts, waitingCounts = {}) {
  return {
    sampledAt: Date.now(),
    channels: Object.entries(counts).map(([channelId, concurrentRequests]) => ({ channelId, concurrentRequests, waitingRequests: waitingCounts[channelId] ?? 0, keys: [] })),
    clientKeys: [],
  }
}

const displayedKeys = state => state.displayedProviders.value.map(item => item.key)

describe('提供商列表实时在途与近期路由排序', () => {
  let server
  let component
  let api
  let originalGetOccupancy
  const originalDocument = globalThis.document

  before(async () => {
    server = await createServer({ configFile: false, envFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    originalGetOccupancy = api.getOccupancy
    globalThis.document = { hidden: false, addEventListener() {}, removeEventListener() {} }
  })

  afterEach(() => {
    api.getOccupancy = originalGetOccupancy
  })

  after(async () => {
    globalThis.document = originalDocument
    await server?.close()
  })

  async function setup() {
    let state
    await renderToString(createSSRApp({
      ...component,
      setup(props, context) {
        state = component.setup(props, context)
        return state
      },
    }))
    const [chatgpt, antigravity, custom] = createMockOAuthChannels()
    state.channels.value = [
      chatgpt,
      antigravity,
      { ...custom, id: 'custom-z', name: 'Zeta API' },
      { ...custom, id: 'custom-a', name: 'Alpha API' },
    ]
    state.oauthProviders.value = [
      ...createMockOAuthProviders(),
      { id: 'unprovisioned', label: '未置备订阅', configured: false, managedChannel: true },
    ]
    return state
  }

  it('首次无快照、缺少占用或在途数相同时保留原有顺序', async () => {
    const state = await setup()
    assert.deepEqual(displayedKeys(state), BASE_ORDER)
    state.occupancy.value = snapshot({ [CHATGPT]: 0, 'custom-a': 0 })
    assert.deepEqual(displayedKeys(state), BASE_ORDER)
    state.occupancy.value = snapshot({ [CHATGPT]: 3, [ANTIGRAVITY]: 3, 'custom-a': 3, 'custom-z': 3 })
    assert.deepEqual(displayedKeys(state), [CHATGPT, ANTIGRAVITY, 'custom-a', 'custom-z', 'oauth:unprovisioned'])
  })

  it('实时在途数优先，归零后按近期路由时间混排提供商', async () => {
    const state = await setup()
    const originalChannels = state.channels.value.map(channel => channel.id)
    let counts = { [CHATGPT]: 2, [ANTIGRAVITY]: 5, 'custom-a': 1, 'custom-z': 9 }
    api.getOccupancy = async () => snapshot(counts)
    await state.loadOccupancy()
    assert.deepEqual(displayedKeys(state), ['custom-z', ANTIGRAVITY, CHATGPT, 'custom-a', 'oauth:unprovisioned'])

    const now = Date.now()
    state.healthReport.value = {
      window: '24h',
      channels: [
        { channelId: ANTIGRAVITY, metrics: { lastObservedAt: now - 2_000 } },
        { channelId: 'custom-z', metrics: { lastObservedAt: now - 1_000 } },
        { channelId: 'custom-a', metrics: { lastObservedAt: now - 3_000 } },
      ],
    }
    counts = { [CHATGPT]: 8, 'custom-a': 12 }
    await state.loadOccupancy()
    assert.deepEqual(displayedKeys(state), ['custom-a', CHATGPT, 'custom-z', ANTIGRAVITY, 'oauth:unprovisioned'])
    assert.deepEqual(state.channels.value.map(channel => channel.id), originalChannels)
    assert.deepEqual(state.providerItems.value.map(item => item.key), [CHATGPT, ANTIGRAVITY, 'oauth:unprovisioned', 'custom-z', 'custom-a'])
  })

  it('类型、状态、模型与名称筛选后的列表仍按在途数降序', async () => {
    const state = await setup()
    state.occupancy.value = snapshot({ [CHATGPT]: 2, [ANTIGRAVITY]: 5, 'custom-a': 1, 'custom-z': 9 })
    state.providerKindFilter.value = 'custom'
    state.channelStatusFilter.value = 'enabled'
    state.channelModelFilter.value = 'gpt-5'
    state.channelNameFilter.value = 'API'
    assert.deepEqual(displayedKeys(state), ['custom-z', 'custom-a'])
    state.channelNameFilter.value = 'Alpha'
    assert.deepEqual(displayedKeys(state), ['custom-a'])
  })

  it('刷新失败保留上次在途数及顺序，恢复后重新排序', async () => {
    const state = await setup()
    api.getOccupancy = async () => snapshot({ 'custom-z': 9, [CHATGPT]: 2 })
    await state.loadOccupancy()
    const previousOrder = displayedKeys(state)
    api.getOccupancy = async () => { throw new Error('网络异常') }
    await state.loadOccupancy()
    assert.deepEqual(displayedKeys(state), previousOrder)
    assert.equal(state.channelConcurrent('custom-z'), 9)
    assert.equal(state.occupancyError.value, '读取在途请求失败')
    api.getOccupancy = async () => snapshot({})
    await state.loadOccupancy()
    assert.deepEqual(displayedKeys(state), BASE_ORDER)
    assert.equal(state.occupancyError.value, '')
  })

  it('点击明细立即刷新并保留目标，刷新期间不会重复请求', async () => {
    const state = await setup()
    const channel = state.channels.value.find(channel => channel.id === 'custom-z')
    let finish, calls = 0
    api.getOccupancy = () => { calls++; return new Promise(resolve => { finish = resolve }) }
    let restoredFocus = false
    state.openOccupancy(channel, { currentTarget: { isConnected: true, getClientRects: () => [{ width: 10 }], closest: () => null, focus: () => { restoredFocus = true } } })
    assert.equal(state.occupancyTarget.value.id, channel.id)
    assert.equal(state.occupancyLoading.value, true)
    await state.loadOccupancy()
    assert.equal(calls, 1)
    finish(snapshot({ [channel.id]: 3 }))
    await Promise.resolve()
    assert.equal(state.channelConcurrent(channel.id), 3)
    assert.equal(state.occupancyLoading.value, false)
    api.getOccupancy = async () => snapshot({})
    await state.loadOccupancy()
    assert.equal(state.occupancyTarget.value.id, channel.id)
    assert.equal(state.channelConcurrent(channel.id), 0)
    await state.closeOccupancy()
    assert.equal(state.occupancyTarget.value, null)
    assert.equal(restoredFocus, true)
  })

  it('视口切换后原触发器不可见时，焦点交给当前视口内同一渠道的入口', async () => {
    const state = await setup()
    const channel = state.channels.value.find(channel => channel.id === 'custom-z')
    api.getOccupancy = async () => snapshot({})
    let focused = null
    const hiddenTrigger = {
      isConnected: true,
      dataset: {},
      getClientRects: () => [],
      closest: () => null,
      focus: () => { throw new Error('不可见的触发器不应获得焦点') },
    }
    const visibleEntry = {
      isConnected: true,
      dataset: { occupancyChannel: channel.id },
      getClientRects: () => [{ width: 10 }],
      focus: () => { focused = visibleEntry },
    }
    const originalQuerySelectorAll = globalThis.document.querySelectorAll
    globalThis.document.querySelectorAll = selector => {
      assert.equal(selector, '.channel-occupancy')
      return [hiddenTrigger, visibleEntry]
    }
    try {
      state.openOccupancy(channel, { currentTarget: hiddenTrigger })
      await state.loadOccupancy()
      await state.closeOccupancy()
    } finally {
      globalThis.document.querySelectorAll = originalQuerySelectorAll
    }
    assert.equal(state.occupancyTarget.value, null)
    assert.equal(focused, visibleEntry)
  })

  it('视口切换且占用归零后，焦点交给当前视口内同一渠道的可见按钮', async () => {
    const state = await setup()
    const channel = state.channels.value.find(channel => channel.id === 'custom-z')
    api.getOccupancy = async () => snapshot({})
    let focused = null
    const hiddenTrigger = {
      isConnected: true,
      dataset: {},
      getClientRects: () => [],
      closest: () => null,
      focus: () => { throw new Error('不可见的触发器不应获得焦点') },
    }
    const hiddenRegion = {
      isConnected: true,
      dataset: { occupancyRegion: channel.id },
      getClientRects: () => [],
      querySelectorAll: () => { throw new Error('隐藏布局不应被查询') },
    }
    const visibleButton = {
      isConnected: true,
      getClientRects: () => [{ width: 10 }],
      focus: () => { focused = visibleButton },
    }
    const visibleRegion = {
      isConnected: true,
      dataset: { occupancyRegion: channel.id },
      getClientRects: () => [{ width: 10 }],
      querySelectorAll: selector => {
        assert.equal(selector, 'button:not(:disabled)')
        return [visibleButton]
      },
    }
    const originalQuerySelectorAll = globalThis.document.querySelectorAll
    globalThis.document.querySelectorAll = selector => {
      if (selector === '.channel-occupancy') return []
      assert.equal(selector, '[data-occupancy-region]')
      return [hiddenRegion, visibleRegion]
    }
    try {
      state.openOccupancy(channel, { currentTarget: hiddenTrigger })
      await state.loadOccupancy()
      await state.closeOccupancy()
    } finally {
      globalThis.document.querySelectorAll = originalQuerySelectorAll
    }
    assert.equal(state.occupancyTarget.value, null)
    assert.equal(focused, visibleButton)
  })

  it('推送使 HTTP 快照失效后仍解除刷新状态，并清除旧错误', async () => {
    const state = await setup()
    let finish
    api.getOccupancy = () => new Promise(resolve => { finish = resolve })
    const pending = state.loadOccupancy()
    state.occupancyError.value = '读取在途请求失败'
    state.receiveAdminEvent({ type: 'occupancy', occupancy: snapshot({ 'custom-z': 5 }) })
    assert.equal(state.occupancyError.value, '')
    finish(snapshot({ 'custom-z': 1 }))
    await pending
    assert.equal(state.channelConcurrent('custom-z'), 5)
    assert.equal(state.occupancyLoading.value, false)
    api.getOccupancy = async () => snapshot({ 'custom-z': 2 })
    await state.loadOccupancy()
    assert.equal(state.channelConcurrent('custom-z'), 2)
  })

  it('推送之后的旧 HTTP 错误不覆盖成功状态', async () => {
    const state = await setup()
    let reject
    api.getOccupancy = () => new Promise((resolve, rejectRequest) => { reject = rejectRequest })
    const pending = state.loadOccupancy()
    state.receiveAdminEvent({ type: 'occupancy', occupancy: snapshot({ 'custom-z': 4 }) })
    reject(new Error('旧请求失败'))
    await pending
    assert.equal(state.channelConcurrent('custom-z'), 4)
    assert.equal(state.occupancyError.value, '')
    assert.equal(state.occupancyLoading.value, false)
  })

  it('超时保留旧快照，并允许下一次刷新恢复', async context => {
    const state = await setup()
    state.occupancy.value = snapshot({ 'custom-z': 3 })
    context.mock.timers.enable({ apis: ['setTimeout'] })
    api.getOccupancy = ({ signal }) => new Promise((resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error('超时')), { once: true })
    })
    const pending = state.loadOccupancy()
    context.mock.timers.tick(10_000)
    await pending
    assert.equal(state.occupancyLoading.value, false)
    assert.equal(state.channelConcurrent('custom-z'), 3)
    assert.equal(state.occupancyError.value, '读取在途请求失败')
    api.getOccupancy = async () => snapshot({})
    await state.loadOccupancy()
    assert.equal(state.channelConcurrent('custom-z'), 0)
    assert.equal(state.occupancyError.value, '')
  })

  it('等待数与在途数分开显示，缺少等待字段时兼容旧快照', async () => {
    const state = await setup()
    const channel = state.channels.value.find(channel => channel.id === 'custom-z')
    state.occupancy.value = {
      sampledAt: Date.now(),
      channels: [{ channelId: channel.id, concurrentRequests: 3, waitingRequests: 20, keys: [{ keyId: 'queued-key', concurrentRequests: 3, waitingRequests: 20 }] }],
      clientKeys: [],
    }
    assert.equal(state.channelWaiting(channel.id), 20)
    assert.equal(state.channelOccupancyLabel(channel.id), '在途 3 · 等待 20')
    assert.match(state.channelOccupancyTitle(channel), /当前在途 3 个请求，等待 20 个/)
    assert.ok(state.channelOccupancyTitle(channel).includes('queued-key 在途 3 / 等待 20'))
    api.getOccupancy = async () => { throw new Error('网络异常') }
    await state.loadOccupancy()
    assert.equal(state.channelWaiting(channel.id), 20)
    state.occupancy.value = { sampledAt: 1, channels: [{ channelId: channel.id, concurrentRequests: 3, keys: [] }], clientKeys: [] }
    assert.equal(state.channelWaiting(channel.id), 0)
    assert.equal(state.channelOccupancyLabel(channel.id), '在途 3')
  })

  it('手动刷新会重新读取实时占用并校准相对时间', async () => {
    const state = await setup()
    const saved = {
      listChannels: api.listChannels,
      listModelPrices: api.listModelPrices,
      listModelDefaultPrices: api.listModelDefaultPrices,
      listOAuthProviders: api.listOAuthProviders,
      listOAuthAccounts: api.listOAuthAccounts,
      getChannelHealth: api.getChannelHealth,
    }
    const channels = state.channels.value
    try {
      api.listChannels = async () => channels
      api.listModelPrices = async () => []
      api.listModelDefaultPrices = async () => []
      api.listOAuthProviders = async () => createMockOAuthProviders()
      api.listOAuthAccounts = async () => []
      api.getChannelHealth = async () => ({ window: '24h', channels: [] })
      let occupancyReads = 0
      api.getOccupancy = async () => {
        occupancyReads += 1
        return snapshot({ 'custom-z': 9 })
      }
      state.loading.value = false
      state.relativeNow.value = 1
      await state.refresh()
      await new Promise(resolve => setTimeout(resolve, 0))
      assert.equal(occupancyReads, 1)
      assert.ok(state.relativeNow.value > 1)
      assert.equal(state.channelConcurrent('custom-z'), 9)
      assert.equal(displayedKeys(state)[0], 'custom-z')
    } finally {
      Object.assign(api, saved)
    }
  })

  it('只有等待请求时，桌面列表和手机卡片也显示等待数', async () => {
    const html = await renderToString(createSSRApp({
      ...component,
      setup(props, context) {
        const state = component.setup(props, context)
        const custom = createMockOAuthChannels()[2]
        state.loading.value = false
        state.channels.value = [{ ...custom, id: 'custom-z', name: 'Zeta API' }]
        state.occupancy.value = snapshot({ 'custom-z': 0 }, { 'custom-z': 20 })
        return state
      },
    }))
    assert.equal(html.match(/在途 0 · 等待 20/g)?.length, 2)
    assert.equal(html.match(/aria-haspopup="dialog"/g)?.length, 2)
    assert.equal(html.match(/aria-label="Zeta API的在途请求明细"/g)?.length, 2)
    assert.equal(html.match(/data-occupancy-channel="custom-z"/g)?.length, 2)
    assert.equal(html.match(/data-occupancy-region="custom-z"/g)?.length, 2)
  })

  it('订阅渠道在桌面和手机上都能打开在途明细', async () => {
    const html = await renderToString(createSSRApp({
      ...component,
      setup(props, context) {
        const state = component.setup(props, context)
        state.loading.value = false
        state.channels.value = [createMockOAuthChannels()[0]]
        state.oauthProviders.value = createMockOAuthProviders()
        state.occupancy.value = snapshot({ [CHATGPT]: 2 })
        return state
      },
    }))
    assert.equal(html.match(/aria-label="ChatGPT 订阅渠道的在途请求明细"/g)?.length, 2)
    assert.equal(html.match(/在途 2/g)?.length, 2)
  })
})
