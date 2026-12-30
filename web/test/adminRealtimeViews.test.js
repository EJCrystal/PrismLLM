import { after, before, describe, it, mock } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'

describe('提供商和日志实时刷新', () => {
  let server
  let channels
  let logs
  let audit
  let api
  let originalApi
  const originalDocument = globalThis.document
  const originalStorage = globalThis.localStorage
  before(async () => {
    globalThis.document = { hidden: false, addEventListener() {}, removeEventListener() {} }
    server = await createServer({ configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true }, appType: 'custom' })
    channels = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
    logs = (await server.ssrLoadModule('/src/components/LogsView.vue')).default
    audit = (await server.ssrLoadModule('/src/components/AdminAuditLogsView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    originalApi = { ...api }
  })
  after(async () => {
    Object.assign(api, originalApi)
    globalThis.document = originalDocument
    globalThis.localStorage = originalStorage
    await server?.close()
  })
  async function setup(component, interval = null) {
    Object.assign(api, originalApi)
    globalThis.localStorage = { getItem: () => interval, setItem() {} }
    let bindings
    const wrapper = { ...component, setup(props, context) { bindings = component.setup(props, context); return bindings } }
    await renderToString(createSSRApp(wrapper))
    return bindings
  }

  it('没有已保存偏好时默认实时，服务端渲染不创建定时器', async () => {
    const interval = mock.method(globalThis, 'setInterval')
    try {
      for (const component of [channels, logs]) {
        const state = await setup(component)
        assert.equal(state.autoRefreshInterval.value, -1)
        assert.equal(state.realtimeEnabled.value, true)
        assert.equal(state.listRefreshMs.value, 0)
      }
      assert.equal(interval.mock.callCount(), 0)
    } finally { interval.mock.restore() }
  })

  it('保留用户明确选择的关闭设置', async () => {
    for (const component of [channels, logs]) {
      const state = await setup(component, '0')
      assert.equal(state.autoRefreshInterval.value, 0)
      assert.equal(state.realtimeEnabled.value, false)
      assert.equal(state.listRefreshMs.value, 0)
    }
  })

  it('审计筛选失败时保留上次成功的条件和记录，冻结翻页且重试新条件首页', async () => {
    const state = await setup(audit)
    const requests = []
    api.listAuditLogs = async options => {
      requests.push(options)
      if (requests.length === 1) return Array.from({ length: 51 }, (_, i) => ({ id: 100 - i }))
      if (requests.length === 2) throw new Error('retry')
      return [{ id: 110 }, { id: 105 }]
    }
    await state.load()
    assert.equal(state.hasMore.value, true)
    const previous = state.logs.value
    state.toggleEntryDetails(94)
    state.filterDraft.value.actor = 'other'
    await state.applyFilters()
    assert.equal(state.logs.value, previous)
    assert.equal(state.isEntryExpanded(94), true)
    assert.equal(state.appliedFilters.value.actor, undefined)
    assert.equal(await state.loadMore(), false)
    await state.refresh()
    assert.equal(requests.length, 3)
    assert.equal(requests[2].actor, 'other')
    assert.equal(requests[2].beforeId, undefined)
    assert.equal(state.appliedFilters.value.actor, 'other')
    assert.equal(state.isEntryExpanded(94), false)
    assert.deepEqual(state.logs.value.map(item => item.id), [110, 105])
  })

  it('连续筛选审计时只提交最后一次成功的首页，旧请求完成后不覆盖新页', async () => {
    const state = await setup(audit)
    const older = Promise.withResolvers()
    api.listAuditLogs = async ({ actor }) => actor === 'older' ? older.promise : [{ id: 3 }]
    const first = state.changeFilters({ actor: 'older' })
    await state.changeFilters({ actor: 'latest' })
    older.resolve([{ id: 2 }])
    await first
    assert.equal(state.appliedFilters.value.actor, 'latest')
    assert.deepEqual(state.logs.value, [{ id: 3 }])
    api.listAuditLogs = async () => { throw new Error('offline') }
    await state.refresh()
    assert.equal(state.appliedFilters.value.actor, 'latest')
    assert.deepEqual(state.logs.value, [{ id: 3 }])
  })

  it('合并连续日志事件并在五秒后保留尾部刷新，手动刷新跳过缓存', async t => {
    const state = await setup(channels)
    state.loading.value = false
    t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: 100000 })
    const modes = []
    api.getChannelHealth = async (_window, _options, mode) => {
      modes.push(mode)
      return { window: '24h', channels: [] }
    }
    await state.loadHealth()
    for (let i = 0; i < 50; i++) state.receiveAdminEvent({ type: 'request-logs' })
    t.mock.timers.tick(4999)
    assert.deepEqual(modes, ['compact'])
    t.mock.timers.tick(1)
    await Promise.resolve()
    assert.deepEqual(modes, ['compact', 'compact'])
    await state.loadHealth(true)
    assert.equal(modes.at(-1), 'refresh')
  })

  it('日志信号只拉当前筛选首页，不为每条通知重查筛选选项', async () => {
    const state = await setup(logs)
    const calls = []
    api.listRequestLogs = async options => { calls.push(options); return [{ id: 2 }, { id: 1 }] }
    api.listRequestLogFilterOptions = async () => { throw new Error('不应重查筛选选项') }
    state.appliedFilters.value = { channelId: 'channel-a', outcome: 'abnormal' }
    state.loading.value = false
    state.pendingLogs.value = true
    await state.flushRealtimeLogs()
    assert.equal(calls.length, 1)
    assert.equal(calls[0].channelId, 'channel-a')
    assert.equal(calls[0].outcome, 'abnormal')
    assert.equal(state.pendingLogs.value, false)
    assert.deepEqual(state.logs.value.map(item => item.id), [2, 1])
  })

  for (const reason of ['详情', '向下滚动', '已加载历史']) {
    it('阅读' + reason + '时只提示有新日志，不替换列表', async () => {
      const state = await setup(logs)
      let calls = 0
      api.listRequestLogs = async () => { calls++; return [] }
      state.loading.value = false
      state.logs.value = reason === '已加载历史' ? Array.from({ length: 51 }, (_, index) => ({ id: index + 1 })) : [{ id: 1 }]
      if (reason === '详情') state.selected.value = { id: 1 }
      if (reason === '向下滚动') state.tableScroll.value = { scrollTop: 100 }
      state.pendingLogs.value = true
      await state.flushRealtimeLogs()
      assert.equal(calls, 0)
      assert.equal(state.pendingLogs.value, true)
      assert.ok(state.logs.value.length > 0)
    })
  }


  it('移动端卡片列表滚动时也只提示有新日志', async () => {
    const state = await setup(logs)
    let calls = 0
    api.listRequestLogs = async () => { calls++; return [] }
    state.loading.value = false
    state.logs.value = [{ id: 1 }]
    state.cardScroll.value = { scrollTop: 100 }
    state.pendingLogs.value = true
    await state.flushRealtimeLogs()
    assert.equal(calls, 0)
    assert.equal(state.pendingLogs.value, true)
    assert.deepEqual(state.logs.value, [{ id: 1 }])
  })

  it('实时刷新失败时回滚时间范围并保留待刷新提示', async () => {
    const state = await setup(logs)
    api.listRequestLogs = async () => { throw new Error('network') }
    state.loading.value = false
    const previous = { from: 1, to: 2, channelId: 'channel-a' }
    state.appliedFilters.value = previous
    state.pendingLogs.value = true
    await state.flushRealtimeLogs()
    assert.deepEqual(state.appliedFilters.value, previous)
    assert.equal(state.pendingLogs.value, true)
  })

  it('轮询期间开始滚动时保留原列表和查询边界', async () => {
    const state = await setup(logs)
    const page = Promise.withResolvers()
    api.listRequestLogs = () => page.promise
    state.loading.value = false
    const old = [{ id: 5 }]
    state.logs.value = old
    const range = state.appliedFilters.value
    const request = state.autoRefresh()
    state.cardScroll.value = { scrollTop: 120 }
    page.resolve([{ id: 6 }])
    await request
    assert.equal(state.logs.value, old)
    assert.equal(state.appliedFilters.value, range)
  })

  it('实时请求返回前用户开始阅读时保留旧列表', async () => {
    const state = await setup(logs)
    let resolvePage
    api.listRequestLogs = () => new Promise(resolve => { resolvePage = resolve })
    state.loading.value = false
    const previousLogs = [{ id: 1 }]
    state.logs.value = previousLogs
    state.pendingLogs.value = true
    const pending = state.flushRealtimeLogs()
    await new Promise(resolve => setImmediate(resolve))
    state.selected.value = { id: 1 }
    resolvePage([{ id: 2 }])
    await pending
    assert.equal(state.pendingLogs.value, true)
    assert.equal(state.logs.value, previousLogs)
  })

  it('提供商编辑期间延后配置更新，关闭编辑后补刷', async () => {
    const state = await setup(channels)
    let reads = 0
    api.listChannels = async () => { reads++; return [] }
    for (const method of ['listModelPrices', 'listModelDefaultPrices', 'listOAuthProviders', 'listOAuthAccounts']) api[method] = async () => []
    api.getChannelHealth = async () => ({ window: '24h', channels: [] })
    state.loading.value = false
    state.showForm.value = true
    state.receiveAdminEvent({ type: 'providers' })
    assert.equal(reads, 0)
    state.showForm.value = false
    await state.flushRealtimeRefresh()
    assert.equal(reads, 1)
  })

  it('routing 事件只服务实时路由页，不触发渠道配置刷新', async () => {
    const state = await setup(channels)
    let reads = 0
    api.listChannels = async () => { reads++; return [] }
    for (const method of ['listModelPrices', 'listModelDefaultPrices', 'listOAuthProviders', 'listOAuthAccounts']) api[method] = async () => []
    api.getChannelHealth = async () => ({ window: '24h', channels: [] })
    state.loading.value = false
    state.receiveAdminEvent({ type: 'routing' })
    await state.flushRealtimeRefresh()
    assert.equal(reads, 0)

    state.receiveAdminEvent({ type: 'providers' })
    await state.flushRealtimeRefresh()
    assert.equal(reads, 1)
  })

  it('推送占用快照使旧 HTTP 响应失效，归零也能立即应用', async () => {
    const state = await setup(channels)
    let resolveOccupancy
    api.getOccupancy = () => new Promise(resolve => { resolveOccupancy = resolve })
    const pending = state.loadOccupancy()
    const pushed = { sampledAt: 2, channels: [{ channelId: 'live', concurrentRequests: 3, keys: [] }], clientKeys: [] }
    state.receiveAdminEvent({ type: 'occupancy', occupancy: pushed })
    resolveOccupancy({ sampledAt: 1, channels: [], clientKeys: [] })
    await pending
    assert.equal(state.occupancy.value.sampledAt, 2)
    state.receiveAdminEvent({ type: 'occupancy', occupancy: { sampledAt: 3, channels: [], clientKeys: [] } })
    assert.equal(state.occupancy.value.channels.length, 0)
  })
})
