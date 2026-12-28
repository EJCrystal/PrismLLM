import { after, afterEach, before, beforeEach, describe, it, mock } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp, nextTick } from 'vue'
import { renderToString } from '@vue/server-renderer'

describe('channel health refresh isolation', () => {
  let server
  let component
  let api
  let originalGetHealth
  const originalDocument = globalThis.document
  before(async () => {
    server = await createServer({ configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    originalGetHealth = api.getChannelHealth
    globalThis.document = { hidden: false, addEventListener() {}, removeEventListener() {} }
  })
  beforeEach(() => { mock.timers.enable({ apis: ['setInterval'] }) })
  afterEach(() => { mock.timers.reset() })
  after(async () => {
    if (api) api.getChannelHealth = originalGetHealth
    globalThis.document = originalDocument
    await server?.close()
  })

  const report = {
    window: '24h', to: 1_800_000_000_000,
    channels: [{ channelId: 'test', state: 'HEALTHY', reason: '', requests: {}, metrics: { successRate: 0.96 }, coolingCandidates: 1, cooldownUntil: 1_800_000_060_000, recentAttempts: [{ outcome: 'FAILURE' }] }],
  }
  const setup = async () => {
    let bindings
    const wrapper = {
      ...component,
      setup(props, context) {
        bindings = component.setup(props, context)
        return bindings
      },
    }
    await renderToString(createSSRApp(wrapper))
    return bindings
  }

  it('filters operational issues and sorts by recent rates and latency with missing samples last', async () => {
    const state = await setup()
    const ids = () => state.displayedProviders.value.map(item => item.key)
    state.channels.value = ['a', 'b', 'c', 'd'].map(id => ({ id, name: id, enabled: true, models: [], keys: [], protocols: [] }))
    const row = (channelId, status, successRate, p95FirstTokenMs, coolingCandidates = 0) => ({ channelId, state: status, coolingCandidates,
      metrics: {}, recent: { state: status, metrics: { attempts: 50, successRate, p95FirstTokenMs } } })
    state.healthReport.value = { ...report, channels: [row('a', 'HEALTHY', 1, 500), row('b', 'CRITICAL', 0.6, 200),
      row('c', 'NO_CREDENTIALS', null, null), row('d', 'WARNING', 0.9, 600, 1)] }
    state.healthFilter.value = 'abnormal'
    state.healthSort.value = 'severity'
    assert.deepEqual(ids(), ['c', 'd', 'b'])
    state.healthFilter.value = 'cooling'
    assert.deepEqual(ids(), ['d'])
    state.healthFilter.value = 'credentials'
    assert.deepEqual(ids(), ['c'])
    state.healthFilter.value = ''
    state.healthSort.value = 'rate'
    assert.deepEqual(ids(), ['b', 'd', 'a', 'c'])
    state.healthSort.value = 'latency'
    assert.deepEqual(ids(), ['d', 'a', 'b', 'c'])
  })

  it('retains display history but clears live cooldowns and stops the timer on a failed refresh', async () => {
    const state = await setup()
    try {
      state.autoRefreshInterval.value = 30_000
      await nextTick()
      api.getChannelHealth = async () => report
      await state.loadHealth()
      assert.equal(state.healthByChannel.value.get('test').coolingCandidates, 1)
      assert.notEqual(state.cooldownTimer, null)

      api.getChannelHealth = async () => { throw new Error('网络异常') }
      await state.loadHealth()
      assert.equal(state.healthReport.value, null)
      assert.equal(state.healthByChannel.value.size, 0)
      assert.equal(state.cooldownTimer, null)
      assert.equal(state.healthError.value, '网络异常')
      assert.equal(state.healthDisplayReport.value.to, report.to)
      assert.equal(state.healthDisplayByChannel.value.get('test').metrics.successRate, 0.96)
      assert.equal(state.healthDisplayByChannel.value.get('test').recentAttempts[0].outcome, 'FAILURE')

      const recovered = { ...report, to: report.to + 60_000, channels: [{ ...report.channels[0], coolingCandidates: 0 }] }
      api.getChannelHealth = async () => recovered
      await state.loadHealth()
      assert.equal(state.healthError.value, '')
      assert.equal(state.healthReport.value.to, recovered.to)
      assert.equal(state.healthDisplayReport.value.to, recovered.to)
      assert.equal(state.cooldownTimer, null)
    } finally {
      if (state.cooldownTimer != null) clearInterval(state.cooldownTimer)
    }
  })

  it('只在可见且冷却到期时刷新，同一份过期报告至少间隔十秒重试', async t => {
    const state = await setup()
    let now = report.to
    let calls = 0
    t.mock.method(Date, 'now', () => now)
    t.after(() => { document.hidden = false })
    const tick = async ms => {
      now += ms
      mock.timers.tick(ms)
      await nextTick()
    }
    state.autoRefreshInterval.value = 30_000
    api.getChannelHealth = async () => {
      calls++
      const row = report.channels[0]
      return { ...report, channels: [
        { ...row, channelId: 'recovered', coolingCandidates: 0, cooldownUntil: report.to - 1 },
        row,
        { ...row, channelId: 'soon', cooldownUntil: report.to + 2000 },
      ] }
    }
    await state.loadHealth()
    await tick(1000)
    assert.equal(calls, 1)
    document.hidden = true
    await tick(1000)
    assert.equal(calls, 1)
    assert.equal(state.cooldownNow.value, report.to + 1000)
    document.hidden = false
    await tick(1000)
    assert.equal(calls, 2)
    await tick(9000)
    assert.equal(calls, 2)
    await tick(1000)
    assert.equal(calls, 3)
    state.autoRefreshInterval.value = 0
    state.syncCooldownTimer()
    assert.equal(state.cooldownTimer, null)
    await tick(10_000)
    assert.equal(calls, 3)
  })

  it('关闭自动刷新时手动刷新健康度仍校准冷却时钟但不启动计时器', async () => {
    const state = await setup()
    state.cooldownNow.value = 1
    api.getChannelHealth = async () => report
    const startedAt = Date.now()
    await state.loadHealth()
    assert.ok(state.cooldownNow.value >= startedAt)
    assert.equal(state.cooldownTimer, null)
  })

  it('does not reuse a display snapshot from a different health window', async () => {
    const state = await setup()
    state.healthDisplayReport.value = { ...report, window: '7d' }
    api.getChannelHealth = async () => { throw new Error('网络异常') }
    await state.loadHealth()
    assert.equal(state.healthDisplayByChannel.value.size, 0)
    assert.equal(state.healthReport.value, null)
    assert.equal(state.cooldownTimer, null)
  })
})
