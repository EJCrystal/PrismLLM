import { after, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp, nextTick } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'
import { formatTime } from '../src/utils/format'

describe('channel health detail dashboard', () => {
  let server
  let component
  let summaryComponent
  let api
  let originals
  let healthCalls
  let usageCalls
  let clearCalls
  const timestamp = 1_800_000_000_000
  const metrics = {
    attempts: 100, successes: 95, failures: 5, excluded: 2, successRate: 0.95,
    firstTokenSamples: 80, p50FirstTokenMs: 12_000, p95FirstTokenMs: 82_000,
    p50TotalMs: 40_000, p95TotalMs: 120_000, outputTokensPerSecond: 22944.4, throughputSamples: 70,
    lastSuccessAt: timestamp - 1000, lastFailureAt: timestamp - 2000, lastObservedAt: timestamp,
  }
  const channel = { id: 'test-channel', name: '测试渠道', enabled: true }
  const active = { keyId: 'key-1', keyName: '主密钥', model: 'long-provider-model-name', state: 'ACTIVE', reason: null, until: null }
  const fixture = () => ({
    report: {
      window: '24h', from: timestamp - 86_400_000, to: timestamp, retentionDays: 30, indexing: false,
      minimumSamples: 20, staleAfterMs: 3_600_000, warningErrorRate: 0.05, criticalErrorRate: 0.2,
      slowFirstTokenMs: 30_000, slowP50FirstTokenMs: 10_000,
      channels: [{ channelId: channel.id, state: 'WARNING', reason: 'P95 首 token 超过阈值', metrics: { ...metrics }, coolingCandidates: 0, requests: { requests: 98, successes: 97, successRate: 0.99, failoverRate: 0.01, legacyRequests: 0 } }],
    },
    trend: [
      { from: timestamp - 4000, to: timestamp - 3000, metrics: { ...metrics, attempts: 1, successes: 1, failures: 0, successRate: 1 } },
      { from: timestamp - 3000, to: timestamp - 2000, metrics: { ...metrics, attempts: 1, successes: 0, failures: 1, successRate: 0 } },
      { from: timestamp - 2000, to: timestamp - 1000, metrics: { ...metrics, attempts: 19, successes: 18, failures: 1, successRate: 18 / 19 } },
      { from: timestamp - 1000, to: timestamp, metrics: { ...metrics, attempts: 0, successes: 0, failures: 0, successRate: null } },
    ],
    byModel: [{ id: 'model', name: 'long-provider-model-name', metrics: { ...metrics } }],
    byProtocol: [{ id: 'responses', name: 'Responses', metrics: { ...metrics } }],
    byKey: [{ id: 'key-1', name: '主密钥', metrics: { ...metrics } }],
    availability: [{ ...active }], errors: [{ code: 'responses_failed', count: 5, lastAt: timestamp }],
  })
  const usageFixture = () => ({
    total: { requests: 90, inputTokens: 1000, cachedTokens: 500, cachedWriteTokens: 20 },
    byModel: [{ id: 'model', name: 'long-provider-model-name', inputTokens: 1000, cachedTokens: 500, cachedWriteTokens: 20 }],
    byChannelKey: [
      { id: 'key-1', name: '主密钥', inputTokens: 700, cachedTokens: 420, cachedWriteTokens: 10 },
      { id: 'key-2', name: '备用账号', inputTokens: 300, cachedTokens: 80, cachedWriteTokens: 10 },
    ],
  })

  before(async () => {
    const modalId = '\0health-test-modal'
    server = await createServer({
      configFile: false,
      plugins: [{ name: 'health-test-modal', enforce: 'pre', resolveId(id, importer) { if (id === './Modal.vue' && importer?.endsWith('ChannelHealthModal.vue')) return modalId }, load(id) { if (id === modalId) return "import { h } from 'vue'; export default { setup(_, { slots }) { return () => h('section', slots.default?.()) } }" } }, vue()],
      optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true }, appType: 'custom',
    })
    component = (await server.ssrLoadModule('/src/components/ChannelHealthModal.vue')).default
    summaryComponent = (await server.ssrLoadModule('/src/components/ChannelHealthSummary.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    originals = { getChannelHealthDetail: api.getChannelHealthDetail, getUsageReport: api.getUsageReport, clearChannelCooldown: api.clearChannelCooldown }
  })
  beforeEach(() => {
    healthCalls = []; usageCalls = []; clearCalls = []
    api.getChannelHealthDetail = async (...args) => { healthCalls.push(args); return fixture() }
    api.getUsageReport = async (...args) => { usageCalls.push(args); return usageFixture() }
    api.clearChannelCooldown = async (...args) => { clearCalls.push(args) }
  })
  after(async () => { if (api) Object.assign(api, originals); await server?.close() })

  const render = async ({ data, interact, ...props } = {}) => {
    let state
    const events = []
    const wrapper = { ...component, async setup(actualProps, context) {
      state = component.setup(actualProps, context)
      await state.load()
      await nextTick()
      if (data) state.detail.value = data
      if (interact) await interact(state)
      await nextTick()
      return state
    } }
    const html = await renderToString(createSSRApp(wrapper, { channel, initialWindow: '24h', concurrentRequests: 0, onClose: changed => events.push(['close', changed]), onChanged: () => events.push(['changed']), ...props }))
    return { state, events, document: new JSDOM(html).window.document, html }
  }

  it('separates trends from the overview and keeps explanations collapsed', async () => {
    const { document } = await render()
    const overview = document.querySelector('.health-overview')
    assert.ok(overview.querySelector('.health-metric-grid'))
    assert.ok(overview.querySelector('.health-overview-footer'))
    assert.equal(overview.querySelector('.health-trend'), null)
    assert.ok(document.querySelector('.health-trend'))
    assert.equal(document.querySelectorAll('.health-pages button').length, 4)
    assert.equal(usageCalls.length, 0)
    assert.equal(document.querySelectorAll('.health-responsive-table').length, 1)
    assert.equal(document.querySelectorAll('details[open]').length, 0)
    assert.equal(document.querySelector('.health-throughput').textContent, '22.9ktok/s')
    assert.ok(overview.querySelector('.health-explanation').textContent.includes('22944.4 tok/s'))
    assert.ok(document.querySelector('.health-metric-warning'))
    assert.doesNotMatch(document.body.textContent, /绿色实色表示/)
    assert.equal(document.querySelectorAll('.health-responsive-table td[data-label]').length, 6)
  })

  it('matches the list recent verdict and shows the daily comparison', async () => {
    const data = fixture()
    const summary = data.report.channels[0]
    summary.state = 'HEALTHY'
    summary.reason = '成功率正常'
    summary.metrics = { ...metrics, attempts: 2981, successes: 2947, failures: 34, successRate: 2947 / 2981, p50FirstTokenMs: 6100, p95FirstTokenMs: 25700 }
    summary.recent = {
      from: timestamp - 3_600_000, to: timestamp, state: 'WARNING', reason: '上游失败率达到 5%',
      metrics: { ...metrics, attempts: 100, successes: 90, failures: 10, successRate: 0.9 },
    }
    const { document } = await render({ data })
    const listHtml = await renderToString(createSSRApp(summaryComponent, { channel, summary, loading: false, error: '' }))
    const list = new JSDOM(listHtml).window.document
    const overall = document.querySelector('[aria-label="24 小时整体状态"]')
    assert.equal(healthCalls.at(-1)[1], '24h')
    const recent = document.querySelector('[aria-label="近 1 小时状态"]')
    assert.equal(document.querySelectorAll('.health-verdict').length, 2)
    assert.equal(recent.getAttribute('data-state'), 'WARNING')
    assert.match(recent.textContent, /90.0%/)
    assert.equal(overall?.getAttribute('data-state'), 'HEALTHY')
    assert.equal(list.querySelector('.health-overview-state')?.getAttribute('data-state'), recent.getAttribute('data-state'))
    assert.equal(list.querySelector('.health-overview-state')?.getAttribute('title'), summary.recent.reason)
    assert.match(list.querySelector('.health-overview-rate').textContent, /98\.9%/)
    assert.match(overall.textContent, /24 小时整体/)
    assert.match(overall.textContent, /健康/)
    assert.match(overall.textContent, /成功率正常/)
    assert.doesNotMatch(overall.textContent, /最近有效尝试/)
    assert.match(document.querySelector('.health-metric-grid').textContent, /98\.9%/)
    assert.equal(document.querySelector('.health-metric-grid .health-metric-warning'), null)
    assert.doesNotMatch(overall.textContent, /上游失败率达到 5%|90\.0%/)
  })

  it('keeps a healthy day visible next to an idle hour and dates the last valid attempt', async () => {
    const data = fixture()
    const summary = data.report.channels[0]
    const lastObservedAt = timestamp - 7_200_000
    summary.state = 'HEALTHY'
    summary.reason = '成功率正常'
    summary.metrics = { ...metrics, attempts: 2059, successes: 2056, failures: 3, successRate: 2056 / 2059,
      firstTokenSamples: 2054, p50FirstTokenMs: 8300, p95FirstTokenMs: 17300,
      lastObservedAt, lastSuccessAt: lastObservedAt, lastFailureAt: lastObservedAt - 1000 }
    summary.recent = {
      from: timestamp - 3_600_000, to: timestamp, state: 'UNKNOWN', reason: '暂无有效样本',
      metrics: { attempts: 0, failures: 0, successRate: null, lastObservedAt: null },
    }
    const { document } = await render({ data })
    const recent = document.querySelector('[aria-label="近 1 小时状态"]')
    const overall = document.querySelector('[aria-label="24 小时整体状态"]')
    assert.equal(recent.getAttribute('data-state'), 'UNKNOWN')
    assert.match(recent.textContent, /未知.*0 次尝试 · 暂无有效样本/)
    assert.equal(overall.getAttribute('data-state'), 'HEALTHY')
    assert.match(overall.textContent, /健康.*99\.9% · 2059 次尝试 · 成功率正常/)
    assert.ok(overall.textContent.includes('最近有效尝试 ' + formatTime(lastObservedAt)))
    assert.match(document.querySelector('.health-overview-explanation').textContent, /近 1 小时和所选时段分别判定/)
  })

  it('shows small sample verdicts and reference hints without suppressing failure warnings', async () => {
    for (const [state, attempts, failures] of [['HEALTHY', 7, 0], ['WARNING', 19, 1], ['CRITICAL', 7, 7]]) {
      const data = fixture()
      const sampleMetrics = { ...metrics, attempts, successes: attempts - failures, failures, successRate: (attempts - failures) / attempts, firstTokenSamples: 0 }
      Object.assign(data.report.channels[0], { state, reason: failures ? '上游失败率达到阈值' : '成功率正常', metrics: sampleMetrics })
      data.byModel[0].metrics = sampleMetrics
      const { document } = await render({ data })
      assert.equal(document.querySelector('.health-verdict').getAttribute('data-state'), state)
      const metricGrid = document.querySelector('.health-metric-grid')
      assert.match(metricGrid.textContent, /小样本，仅供参考/)
      assert.doesNotMatch(document.querySelector('.health-verdict').textContent, /暂不判定|样本不足/)
      assert.equal(metricGrid.querySelectorAll('.health-metric-warning').length, failures ? 2 : 0)
      assert.match(document.querySelector('.health-breakdown tbody').textContent, /小样本/)
    }
  })

  it('does not label empty or sufficient observations as small samples', async () => {
    for (const attempts of [0, 20]) {
      const data = fixture()
      Object.assign(data.report.channels[0], { state: attempts ? 'HEALTHY' : 'UNKNOWN', metrics: { ...metrics, attempts, successes: attempts, failures: 0, successRate: attempts ? 1 : null } })
      const { document } = await render({ data })
      assert.doesNotMatch(document.querySelector('.health-metric-grid').textContent, /小样本|样本不足/)
    }
  })

  it('keeps a recent comparison except when the same hour is selected', async () => {
    for (const [window, label] of [['15m', '15 分钟'], ['1h', '1 小时'], ['6h', '6 小时'], ['24h', '24 小时'], ['7d', '7 天'], ['15d', '15 天'], ['30d', '30 天']]) {
      const data = fixture()
      data.report.window = window
      data.report.channels[0].recent = {
        from: timestamp - 3_600_000, to: timestamp, state: 'HEALTHY', reason: '成功率正常',
        metrics: { ...metrics, successes: 100, failures: 0, successRate: 1, p50FirstTokenMs: 6100, p95FirstTokenMs: 25700 },
      }
      const { document } = await render({ data, initialWindow: window })
      assert.equal(document.querySelectorAll('.health-verdict').length, window === '1h' ? 1 : 2)
      assert.equal(document.querySelector('[aria-label="近 1 小时状态"]')?.getAttribute('data-state'), window === '1h' ? undefined : 'HEALTHY')
      assert.equal(document.querySelector('[aria-label="' + label + '整体状态"]')?.getAttribute('data-state'), 'WARNING')
      assert.match(document.querySelector('.health-metric-grid').textContent, /95\.0%/)
      assert.ok(document.querySelector('.health-metric-grid .health-metric-warning'))
    }
  })

  it('does not fabricate a recent verdict when the snapshot is missing', async () => {
    for (const recent of [undefined, null]) {
      const data = fixture()
      data.report.channels[0].recent = recent
      const { document } = await render({ data })
      assert.equal(document.querySelector('[aria-label="近 1 小时状态"]'), null)
      assert.equal(document.querySelector('[aria-label="24 小时整体状态"]')?.getAttribute('data-state'), 'WARNING')
    }
  })

  it('preserves the performance dimension while switching cache views without refetching', async () => {
    const { document } = await render({ interact: async state => {
      assert.equal(usageCalls.length, 0)
      state.dimension.value = 'byProtocol'
      await state.setDetailView('cache')
      const requests = [healthCalls.length, usageCalls.length]
      assert.equal(usageCalls.length, 1)
      assert.equal(state.cacheHitText.value, '50.0%')
      // 默认先看账号维度：展示各账号承载的缓存用量。
      assert.equal(state.cacheDimension.value, 'byChannelKey')
      assert.deepEqual(state.cacheRows.value.map(row => row.id), ['key-1', 'key-2'])
      state.cacheDimension.value = 'byModel'
      assert.deepEqual(state.cacheRows.value.map(row => row.id), ['model'])
      await state.setDetailView('performance')
      await state.setDetailView('cache')
      await state.setDetailView('performance')
      await nextTick()
      assert.equal(state.dimension.value, 'byProtocol')
      assert.deepEqual([healthCalls.length, usageCalls.length], requests)
    } })
    assert.match(document.querySelector('.health-breakdown').textContent, /Responses/)
  })

  it('renders channel key ids so same-named historical rows stay distinguishable', async () => {
    const { document } = await render({ interact: state => state.setDetailView('cache') })
    const names = [...document.querySelectorAll('.health-cache-table tbody td[data-label="名称"]')]
    assert.equal(names.length, 2)
    assert.match(names[0].textContent, /#key-1/)
    assert.match(names[1].textContent, /#key-2/)
  })

  it('keeps cache usage separate and renders its loading, failure and empty states', async () => {
    for (const status of ['loading', 'failed', 'ready']) {
      const { document } = await render({ interact: state => {
        state.detailView.value = 'cache'
        state.usage.value = status === 'ready' ? { total: { requests: 0, inputTokens: 0, cachedTokens: 0, cachedWriteTokens: 0 }, byModel: [] } : null
        state.usageState.value = status
      } })
      assert.ok(document.querySelector('.health-overview'))
      assert.equal(document.querySelector('.health-breakdown'), null)
      assert.match(document.body.textContent, /不参与健康度判定/)
      assert.match(document.body.textContent, status === 'failed' ? /缓存用量读取失败/ : status === 'loading' ? /正在汇总缓存用量/ : /没有可统计的用量/)
    }
  })

  it('isolates actual usage request failures from the health verdict', async () => {
    api.getUsageReport = async () => { throw new Error('用量异常') }
    const { state, document } = await render({ interact: state => state.setDetailView('cache') })
    assert.equal(state.error.value, '')
    assert.match(document.querySelector('.health-verdict').textContent, /需关注/)
    assert.match(document.body.textContent, /缓存用量读取失败/)
  })

  it('uses three failure bands for populated trend buckets and leaves no-request buckets empty', async () => {
    const { document } = await render({ interact: state => { state.selectedBucket.value = 1 } })
    const bars = [...document.querySelectorAll('.health-history-bar')]
    assert.deepEqual(bars.map(bar => bar.getAttribute('data-state')), ['HEALTHY', 'CRITICAL', 'WARNING', 'UNKNOWN'])
    assert.equal(document.querySelectorAll('.health-history-bar.is-empty').length, 1)
    assert.equal(document.querySelector('.health-history-bar[data-state="UNKNOWN"]:not(.is-empty)'), null)
    const legend = document.querySelector('.health-history-legend')
    assert.deepEqual([...legend.querySelectorAll('span')].map(item => item.textContent.trim()), ['正常', '需关注 ≥ 5.0% 失败', '异常 ≥ 20.0% 失败', '无请求'])
    assert.equal(document.querySelector('.health-history-bar.selected').getAttribute('aria-pressed'), 'true')
    assert.match(document.querySelector('.health-bucket-detail').textContent, /1 次尝试/)
  })

  it('does not imply a healthy route without authorized candidates or fabricate observations', async () => {
    const data = fixture()
    data.availability = []; data.errors = []
    data.report.channels[0].metrics = { ...metrics, lastSuccessAt: null, lastFailureAt: null }
    const { document } = await render({ data })
    assert.equal(document.querySelector('.health-route-dot'), null)
    assert.match(document.body.textContent, /尚未配置带有授权模型/)
    assert.match(document.body.textContent, /没有上游故障记录/)
    assert.equal(document.querySelectorAll('.health-observed-times dd')[0].textContent, '—')
  })

  it('expands complex routing while preserving key and candidate cooldown actions', async () => {
    const data = fixture()
    data.availability = [{ ...active, state: 'COOLDOWN', cooldownScope: 'key' }, { ...active, keyId: 'key-2', keyName: '副密钥', state: 'COOLDOWN', cooldownScope: 'candidate' }]
    const { document } = await render({ data })
    assert.ok(document.querySelector('.health-diagnostics.has-unavailable'))
    assert.equal(document.querySelectorAll('.health-availability-group').length, 2)
    assert.match(document.body.textContent, /解除全部冷却/)
    assert.match(document.body.textContent, /解除该密钥冷却/)
    assert.equal(document.querySelectorAll('.health-availability-list button').length, 1)
  })

  it('retains all three cooldown payloads and blocks closing during a request', async () => {
    let finish
    api.clearChannelCooldown = async (...args) => { clearCalls.push(args); await new Promise(resolve => { finish = resolve }) }
    const { events } = await render({ interact: async state => {
      for (const [scope, keyId, model] of [['channel'], ['key', 'key-1'], ['candidate', 'key-1', 'model']]) {
        const pending = state.clearCooldown(scope, keyId, model)
        state.tryClose()
        assert.ok(state.clearing.value)
        finish()
        await pending
        assert.equal(state.clearing.value, null)
      }
      state.tryClose()
    } })
    assert.deepEqual(clearCalls.map(args => args[1]), [
      { scope: 'channel', keyId: undefined, upstreamModel: undefined },
      { scope: 'key', keyId: 'key-1', upstreamModel: undefined },
      { scope: 'candidate', keyId: 'key-1', upstreamModel: 'model' },
    ])
    assert.deepEqual(events, [['changed'], ['changed'], ['changed'], ['close', true]])
  })

  it('reports uncertain cooldown failures without losing the refresh-on-close signal', async () => {
    api.clearChannelCooldown = async () => { throw new Error('解除失败') }
    const { state, events } = await render({ interact: async state => { await state.clearCooldown('channel'); state.tryClose() } })
    assert.equal(state.error.value, '解除失败')
    assert.deepEqual(events, [['close', true]])
  })

  it('uses the selected time window on reload and resets the selected trend bucket', async () => {
    const { state } = await render({ interact: async state => {
      state.selectedBucket.value = 1
      state.changePage('breakdown')
      await state.setDetailView('cache')
      state.window.value = '7d'
      await state.load()
    } })
    assert.equal(healthCalls.at(-1)[1], '7d')
    assert.equal(state.selectedBucket.value, null)
    assert.equal(usageCalls.length, 2)
    assert.equal(usageCalls.at(-1)[0].channelId, channel.id)
  })

  it('opens errors, model-key pairs and individual failures with the exact report interval', async () => {
    const data = fixture()
    const row = { id: 'pair', name: '主密钥', model: 'gpt-5', keyId: 'key-1', metrics: { ...metrics, failureKinds: { timeout: 5 } } }
    data.byModelKey = [row]
    data.report.channels[0].metrics.outputLimited = 2
    data.report.channels[0].recentAttempts = [timestamp - 90_000_000, timestamp - 500].map((createdAt, logId) => ({ createdAt, logId, outcome: 'FAILURE' }))
    const logs = []
    const { document, state } = await render({ data, onLogs: query => logs.push(query), interact: state => {
      state.dimension.value = 'byModelKey'
      state.showLogs(state.rowCriteria(row))
      state.showLogs({ code: 'responses_failed' })
      state.showLogs({ logId: 1 })
    } })
    assert.equal(state.failedAttempts.value.length, 1)
    assert.match(document.querySelector('.health-breakdown').textContent, /gpt-5 · 主密钥/)
    assert.match(document.querySelector('.health-breakdown').textContent, /超时 5 次/)
    assert.match(document.body.textContent, /达到输出上限 2 次/)
    const base = { channelId: channel.id, channelName: channel.name, from: data.report.from, to: data.report.to }
    assert.deepEqual(logs, [{ ...base, model: row.model, keyId: row.keyId }, { ...base, code: 'responses_failed' }, { ...base, logId: 1 }])
  })

  it('preserves explicit refresh and close notifications', async () => {
    const { events, state } = await render({ interact: async state => { await state.handleManualRefresh(); state.tryClose() } })
    assert.equal(state.manualRefreshing.value, false)
    assert.deepEqual(events, [['close', true]])
  })
})
