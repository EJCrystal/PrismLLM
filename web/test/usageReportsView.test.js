import { after, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate as flush } from 'node:timers/promises'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createRenderer, createSSRApp, h, reactive, ssrContextKey } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'

describe('usage reports layout and contracts', () => {
  let server
  let component
  const firstBucket = new Date(2026, 10, 6).getTime()
  const baseTotal = {
    requests: 100, errors: 10, totalTokens: 5000, inputTokens: 4000, outputTokens: 1000,
    cachedTokens: 2000, cachedWriteTokens: 100, reasoningTokens: 40, activeClientKeys: 1,
    failovers: 2, avgTotalMs: 1000, avgFirstTokenMs: 100, costUsd: '387.92887372',
    successfulLatencySamples: 90, p50TotalMs: 500, p90TotalMs: 1500, p99TotalMs: 1900,
  }
  const group = { ...baseTotal, id: '11c555b7-5555-4444-aaaa-aaaab515b275', name: '测试密钥' }
  const report = (total = {}) => ({
    from: firstBucket, to: firstBucket + 3 * 86_400_000 - 1, granularity: 'day',
    total: { ...baseTotal, ...total },
    trend: [{ ...baseTotal, bucketStart: firstBucket }],
    byClientKey: [group], byChannel: [], byModel: [], byChannelKey: [], byProtocol: [],
    byErrorCode: [6, 4].map((requests, index) => ({ ...group, id: 'error-' + index, requests })),
  })
  before(async () => {
    server = await createServer({ configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/UsageReportsView.vue')).default
  })
  after(async () => { await server?.close() })

  async function render(data = report(), configure = () => {}, appProps = {}) {
    const wrapper = { ...component, setup(props, context) {
      const state = component.setup(props, context)
      state.report.value = data
      state.loadedScope.value = state.reportScope.value
      state.loading.value = false
      configure(state)
      return state
    } }
    const context = {}
    const html = await renderToString(createSSRApp(wrapper, appProps), context)
    return new JSDOM(html + (context.teleports?.body || '')).window.document
  }

  it('only compares full samples of a single model and hides stale estimates', async () => {
    const row = { ...group, id: 'a', name: '渠道甲', costCoverageComplete: true, totalTokens: 500000, costUsd: '2' }
    const data = { ...report(), byChannel: [row, { ...row, id: 'b', name: '渠道乙', totalTokens: 1000000 }, { ...row, id: 'c', costCoverageComplete: false }] }
    const configure = state => { state.dimension.value = 'channel' }
    const all = await render(data, configure)
    assert.match(all.querySelector('.usage-rate-note').textContent, /筛选单个模型/)
    const filter = state => {
      configure(state)
      state.filters.value.model = 'model-a'
      state.loadedScope.value = state.reportScope.value
    }
    const single = await render(data, filter)
    assert.match(single.querySelector('.usage-rate-note').textContent, /2 个可比渠道.*渠道乙.*差额约 \$1.00/)
    assert.deepEqual([...single.querySelectorAll('.usage-unit-price')].map(el => el.textContent), ['每百万 Token $4.00', '每百万 Token $2.00', '每百万 Token —'])
    for (const flag of ['loading', 'refreshing', 'error', 'rangeError']) {
      const stale = await render(data, state => { filter(state); state[flag].value = true })
      assert.equal(stale.querySelector('.usage-rate-note'), null)
    }
  })

  it('缺失金额时显示覆盖率并隐藏不完整的费用环比', async () => {
    const data = report({ pricedRequests: 75, unpricedRequests: 20, unknownUsageRequests: 5 })
    const page = await render(data, state => { state.previousReport.value = report({ costUsd: '300' }) })
    assert.match(page.querySelector('.usage-coverage').textContent, /75.0%.*有用量未计费 20.*用量未知且未计费 5/)
    assert.equal(page.querySelector('.report-cost').parentElement.querySelector('.usage-kpi-delta b').textContent, '—')
  })

  it('加载中、失败及筛选范围变更时卸载核对表单并阻止导出旧报表', async t => {
    const data = report({ pricedRequests: 10, unpricedRequests: 0, unknownUsageRequests: 0 })
    const current = await render(data)
    assert.doesNotMatch(current.querySelector('.report-head-note').textContent, /上次查询结果/)
    const exportButton = '.report-head-actions .button.subtle'
    assert.equal(current.querySelector(exportButton).disabled, false)
    const download = t.mock.method(URL, 'createObjectURL', () => 'blob:report')
    for (const change of [
      ...['loading', 'refreshing', 'error', 'rangeError'].map(flag => state => { state[flag].value = true }),
      state => { state.filters.value.channelId = 'other' },
      state => { state.exactRange.value.from += 60000 },
    ]) {
      const stale = await render(data, state => {
        change(state)
        state.exportCsv()
        state.chartIndex.value = 0
        const before = state.reportScope.value
        state.chartKey({ key: 'Enter', preventDefault() {} })
        assert.equal(state.reportScope.value, before)
      })
      assert.equal(stale.querySelector('.usage-coverage'), null)
      assert.equal(stale.querySelector(exportButton).disabled, true)
      assert.equal(stale.querySelector('.usage-chart-filter').disabled, true)
      assert.doesNotMatch(stale.querySelector('.usage-chart').getAttribute('aria-label'), /进入对应时间段/)
      assert.match(stale.querySelector('.report-head-note').textContent, /上次查询结果.*未设筛选/)
    }
    assert.equal(download.mock.callCount(), 0)
  })

  it('新筛选失败时保留上次成功的时间范围和筛选名称，旧图表不能发起钻取', async t => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    const data = report()
    const query = t.mock.method(api, 'getUsageReport', async options => {
      if (options.channelId === 'b') throw new Error('渠道乙查询失败')
      return data
    })
    const wrapper = { ...component, async setup(props, context) {
      const state = component.setup(props, context)
      state.channels.value = [{ id: 'a', name: '渠道甲' }, { id: 'b', name: '渠道乙' }]
      state.clientKeys.value = [{ id: 'one', name: '密钥甲' }]
      state.filters.value = { clientKeyId: 'one', channelId: 'a', model: 'model-a', protocol: 'responses' }
      state.applyRange({ from: data.from, to: data.to }, '')
      await state.load()
      state.filters.value = { clientKeyId: '', channelId: 'b', model: 'new-model', protocol: '' }
      state.applyRange({ from: data.from, to: data.to - 60_000 }, '')
      await state.load()
      state.dimension.value = 'channel'
      state.clickChart({ currentTarget: { getBoundingClientRect: () => ({ left: 0, width: 640 }) }, clientX: 200 })
      assert.equal(query.mock.callCount(), 3)
      assert.equal(state.exactRange.value.to, data.to - 60_000)
      assert.equal(state.showRates.value, false)
      return state
    } }
    const html = await renderToString(createSSRApp(wrapper))
    const status = new JSDOM(html).window.document.querySelector('.report-head-note[role="status"]').textContent
    assert.match(status, /上次查询结果.*密钥：密钥甲.*渠道：渠道甲.*模型：model-a.*协议：Responses/)
    assert.equal(status.split(' — ').length, 2)
    assert.doesNotMatch(status, /渠道乙|new-model/)
  })

  it('费用曲线只在有效区间填充，缺失峰值和真实零值分别展示', async () => {
    const data = report()
    const cost = state => { state.trendMetric.value = 'cost' }
    const day = 86_400_000
    data.to = firstBucket + 6 * day - 1
    data.trend = [null, '2', '1', null, '0', '3'].map((costUsd, index) => ({
      ...baseTotal, bucketStart: firstBucket + index * day, costUsd,
    }))
    const page = await render(data, cost)
    const polygons = [...page.querySelectorAll('.usage-chart-area')]
    assert.equal(polygons.length, 2)
    for (const polygon of polygons) {
      const xs = polygon.getAttribute('points').split(' ').map(point => Number(point.split(',')[0]))
      assert.equal(xs[0], xs[1])
      assert.equal(xs[2], xs[3])
      assert.ok(xs[0] > 8)
    }
    data.trend = [{ ...data.trend[1], missingCosts: 1 }]
    const missing = await render(data, cost)
    assert.match(missing.querySelector('.usage-chart-legend').textContent, /费用 最高 —/)
    data.trend = [{ ...data.trend[0], missingCosts: 0, costUsd: '0' }]
    const zero = await render(data, cost)
    assert.ok(zero.querySelector('.usage-chart-legend').textContent.includes('费用 最高 $0.00'))
  })

  it('requests a non-overlapping summary for the previous period with identical filters', async () => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    const original = api.getUsageReport
    const queries = []
    api.getUsageReport = async query => { queries.push(query); return report() }
    try {
      let state
      await render(report(), value => { state = value })
      state.filters.value.model = 'one'
      state.applyRange({ from: 1000000, to: 1001000 }, '')
      await state.load()
      assert.equal(queries.length, 2)
      assert.equal(queries[0].model, 'one')
      assert.deepEqual(queries[1], { ...queries[0], from: 998999, to: 999999, summaryOnly: true })
    } finally {
      api.getUsageReport = original
    }
  })

  it('相同筛选再次提交时，已完成但尚未写入的旧响应也不能发布或触发环比', async t => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    const published = []
    let state
    await render(report(), value => { state = value }, { onStateChange: value => published.push(value) })
    const latest = Promise.withResolvers()
    const query = t.mock.method(api, 'getUsageReport', async () => report({ requests: 10 }))
    query.mock.mockImplementationOnce(async () => report({ requests: 20 }))
    query.mock.mockImplementationOnce(() => latest.promise, 1)
    // 在守卫完成读取、load 恢复执行之前触发相同条件的第二轮刷新。
    const run = state.requests.run
    let next
    t.mock.method(state.requests, 'run').mock.mockImplementationOnce(async loader => {
      const result = await run(loader)
      next = state.load()
      return result
    })
    await state.load()
    assert.equal(query.mock.callCount(), 2)
    assert.equal(published.length, 0)
    assert.equal(state.loading.value, true)
    latest.resolve(report({ requests: 30 }))
    await next
    await flush()
    assert.equal(published.length, 1)
    assert.equal(state.report.value.total.requests, 30)
    assert.equal(state.previousReport.value.total.requests, 10)
    assert.equal(state.loading.value, false)
  })

  it('A → B → A 时，仅最后主查询及其环比可提交，过期错误无法覆盖新报表', async t => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    const pending = []
    t.mock.method(api, 'getUsageReport', options => {
      const request = Promise.withResolvers()
      pending.push({ ...request, options })
      return request.promise
    })
    const published = []
    let state
    await render(report(), value => { state = value }, { onStateChange: value => published.push(value) })
    state.filters.value.channelId = 'A'
    const initial = state.load()
    pending[0].resolve(report({ requests: 1 }))
    await initial
    assert.equal(pending[1].options.summaryOnly, true)
    const oldA = state.load()
    state.filters.value.channelId = 'B'
    const oldB = state.load()
    state.filters.value.channelId = 'A'
    const current = state.load()
    pending[4].resolve(report({ requests: 5 }))
    await current
    assert.equal(pending[5].options.channelId, 'A')
    assert.equal(pending[5].options.summaryOnly, true)
    pending[5].resolve(report({ requests: 6 }))
    await flush()
    pending[1].resolve(report({ requests: 2 }))
    pending[2].resolve(report({ requests: 3 }))
    pending[3].reject(new Error('过期错误'))
    await Promise.all([oldA, oldB])
    await flush()
    assert.equal(pending.length, 6)
    assert.equal(state.error.value, '')
    assert.equal(state.report.value.total.requests, 5)
    assert.equal(state.previousReport.value.total.requests, 6)
    assert.deepEqual(published.map(value => value.channelId), ['A', 'A'])
  })

  it('merges filters and embeds comparison in KPI cards without runtime summary', async () => {
    const document = await render(report(), state => { state.previousReport.value = report({ requests: 80, costUsd: '300' }) })
    assert.equal(document.querySelectorAll('.usage-filter-control').length, 1)
    assert.equal(document.querySelectorAll('.usage-kpi-delta').length, 4)
    assert.equal(document.querySelectorAll('.usage-period-comparison').length, 0)
    assert.ok(!document.body.textContent.includes('运行摘要'))
    assert.ok(document.querySelector('.usage-kpi-delta').textContent.includes('25.0%'))
    assert.ok([...document.querySelectorAll('input[type="datetime-local"]')].every(input => input.step === '60'))
  })

  it('keeps original cost and full IDs while shortening their visible values', async () => {
    const document = await render()
    const amount = document.querySelector('.report-cost')
    assert.equal(amount.textContent, '$387.93')
    assert.equal(amount.dataset.exact, '387.92887372 USD')
    assert.equal(amount.tabIndex, 0)
    const identifier = document.querySelector('.usage-dimension-id code')
    assert.equal(identifier.title, group.id)
    assert.ok(identifier.textContent.includes('…'))
    assert.ok(document.querySelector('button[aria-label="复制调用方密钥 ID"]'))
  })

  for (const boundary of ['from', 'to']) {
    it('preserves the other exact boundary when editing ' + boundary + ' after drilldown', async () => {
      const exact = {
        from: new Date(2026, 10, 6, 9, 5, 31, 123).getTime(),
        to: new Date(2026, 10, 6, 10, 15, 42, 456).getTime(),
      }
      const input = boundary === 'from' ? '2026-11-06T09:10' : '2026-11-06T11:15'
      await render(report(), state => {
        state.preset.value = ''
        state.exactRange.value = { ...exact }
        state.rangeDraft.value = { from: '2026-11-06T09:05', to: '2026-11-06T10:15', [boundary]: input }
        state.onRangeInput(boundary)
        assert.deepEqual(state.exactRange.value, { ...exact, [boundary]: new Date(input).getTime() })
      })
    })
  }

  for (const [offset, granularity] of [[345, 'hour'], [-210, 'day']]) {
    for (const boundary of ['from', 'to']) {
      it('以偏移 ' + offset + ' 分钟钻取 ' + granularity + ' 桶，编辑 ' + boundary + ' 保留另一端毫秒', async t => {
        const { api } = await server.ssrLoadModule('/src/api.ts')
        const midnight = Date.UTC(2026, 0, 5) - offset * 60_000
        const width = granularity === 'hour' ? 3_600_000 : 86_400_000
        const from = midnight + 31_123
        const to = midnight + 3 * width - 1
        const query = t.mock.method(api, 'getUsageReport', async options => ({ ...report(), granularity, from: options.from, to: options.to }))
        const published = []
        const initialState = { from: String(from), to: String(to), timezoneOffsetMinutes: String(offset) }
        let state
        await render(report(), value => { state = value }, { initialState, onStateChange: value => published.push(value) })
        await state.load()
        state.chartIndex.value = 0
        state.selectChartBucket()
        await flush()
        const end = midnight + width - 1
        assert.deepEqual(state.exactRange.value, { from, to: end })
        assert.deepEqual(state.rangeDraft.value, {
          from: '2026-01-05T00:00:31.123',
          to: granularity === 'hour' ? '2026-01-05T00:59:59.999' : '2026-01-05T23:59:59.999',
        })
        const restored = await render(state.report.value, () => {}, { initialState: published.at(-1) })
        const inputs = [...restored.querySelectorAll('input[type="datetime-local"]')]
        assert.deepEqual(inputs.map(input => input.value), [state.rangeDraft.value.from, state.rangeDraft.value.to])
        assert.ok(inputs.every(input => input.step === '0.001' && !input.validity.stepMismatch))
        state.rangeDraft.value[boundary] = '2026-01-05T00:15:42.789'
        state.onRangeInput(boundary)
        await state.load()
        const expected = { from, to: end, [boundary]: midnight + 15 * 60_000 + 42_789 }
        assert.deepEqual(state.exactRange.value, expected)
        const main = query.mock.calls.filter(call => !call.arguments[0].summaryOnly).at(-1).arguments[0]
        assert.deepEqual({ from: main.from, to: main.to }, expected)
        assert.equal(published.at(-1).from, String(expected.from))
        assert.equal(published.at(-1).to, String(expected.to))
      })
    }
  }

  it('切换预设后共享链接、筛选、日志和下钻均沿用本次查询的毫秒区间', async t => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    const events = []
    const logs = []
    let state
    await render(report(), value => { state = value }, {
      initialState: { timezoneOffsetMinutes: '0' },
      onStateChange: value => events.push(value), onOpenLogs: value => logs.push(value),
    })
    let now = Date.UTC(2026, 0, 5, 10, 15, 42, 456)
    t.mock.method(Date, 'now', () => now)
    const query = t.mock.method(api, 'getUsageReport', async ({ from, to }) => ({ ...report(), from, to, granularity: 'hour' }))
    state.rangeDraft.value.to = ''
    state.onRangeInput('to')
    await state.load()
    assert.ok(state.rangeError.value)
    assert.equal(query.mock.callCount(), 0)

    const range = { from: now - 86_400_000, to: now }
    const pending = state.selectPreset('last24h')
    assert.equal(state.reportState.value.from, String(range.from))
    assert.equal(state.reportState.value.to, String(range.to))
    assert.equal(state.reportState.value.preset, 'last24h')
    assert.deepEqual(state.exactRange.value, range)
    assert.deepEqual(state.rangeDraft.value, { from: '2026-01-04T10:15', to: '2026-01-05T10:15' })
    assert.equal(state.rangeError.value, '')
    await pending
    assert.equal(events[0].to, String(range.to))
    now += 120_000
    state.filters.value.protocol = 'gemini'
    await state.load()
    assert.deepEqual(query.mock.calls[2].arguments[0], { ...query.mock.calls[0].arguments[0], protocol: 'gemini' })
    assert.deepEqual(events.at(-1), { ...events[0], protocol: 'gemini' })
    state.openLogs('chat_failed')
    assert.equal(logs[0].from, range.from)
    assert.equal(logs[0].to, range.to + 1)

    state.chartIndex.value = 0
    state.selectChartBucket()
    await flush()
    assert.equal(events.at(-1).preset, '')
    assert.equal(events.at(-1).from, String(range.from))
    assert.equal(events.at(-1).to, String(Date.UTC(2026, 0, 4, 11) - 1))
    assert.equal(state.rangeDraft.value.to, '2026-01-04T10:59:59.999')
  })

  it('预设并发与失败保持已发布链接，重试复用失败区间，主动刷新才滚动', async t => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    t.mock.method(api, 'listChannels', async () => [])
    t.mock.method(api, 'listClientKeys', async () => [])
    const events = []
    let state
    await render(report(), value => { state = value }, {
      initialState: { from: '1000', to: '2000', preset: 'last7d', timezoneOffsetMinutes: '0' },
      onStateChange: value => events.push(value),
    })
    let now = Date.UTC(2026, 0, 5, 10, 15, 42, 456)
    t.mock.method(Date, 'now', () => now)
    const query = t.mock.method(api, 'getUsageReport', async ({ from, to }) => ({ ...report(), from, to }))
    await state.load()
    assert.equal(events[0].to, '2000')
    const slow = Promise.withResolvers()
    query.mock.mockImplementationOnce(() => slow.promise)
    const oldRequest = state.selectPreset('today')
    query.mock.mockImplementationOnce(async () => { throw new Error('查询失败') })
    await state.selectPreset('last30d')
    slow.resolve(report())
    await oldRequest
    assert.equal(state.report.value.to, 2000)
    assert.equal(state.reportIsCurrent.value, false)
    assert.equal(state.error.value, '查询失败')
    assert.equal(events.length, 1)
    const failedRange = { from: now - 30 * 86_400_000, to: now }
    assert.deepEqual(state.exactRange.value, failedRange)
    now += 30_000
    await state.load()
    assert.equal(events[1].to, String(failedRange.to))
    assert.deepEqual(state.exactRange.value, failedRange)
    assert.equal(state.reportIsCurrent.value, true)
    await state.refresh()
    assert.equal(events[2].to, String(now))
    assert.equal(state.rangeDraft.value.to, '2026-01-05T10:16')
  })

  it('preserves the unedited preset boundary and only invalidates a cleared input', async () => {
    await render(report(), state => {
      const exact = { ...state.exactRange.value }
      state.rangeDraft.value.to = '2026-11-12T12:00'
      state.onRangeInput('to')
      assert.equal(state.preset.value, '')
      assert.deepEqual(state.exactRange.value, { ...exact, to: new Date('2026-11-12T12:00').getTime() })
      state.rangeDraft.value.to = ''
      state.onRangeInput('to')
      assert.equal(state.exactRange.value.from, exact.from)
      assert.ok(Number.isNaN(state.exactRange.value.to))
      state.rangeDraft.value.to = '2026-11-12T13:00'
      state.onRangeInput('to')
      assert.deepEqual(state.exactRange.value, { ...exact, to: new Date('2026-11-12T13:00').getTime() })
    })
  })

  it('does not invent latency for old servers or empty samples, but preserves zero', async () => {
    const old = await render(report({ successfulLatencySamples: undefined, p50TotalMs: undefined, p90TotalMs: undefined, p99TotalMs: undefined }))
    assert.ok(old.querySelector('.usage-latency-note').textContent.includes('请更新后端'))
    const empty = await render(report({ successfulLatencySamples: 0, p50TotalMs: null, p90TotalMs: null, p99TotalMs: null }))
    assert.ok(empty.querySelector('.usage-latency-note').textContent.includes('暂无有效样本'))
    assert.deepEqual([...empty.querySelectorAll('.usage-percentiles strong')].map(node => node.textContent), ['—', '—', '—'])
    const zero = await render(report({ successfulLatencySamples: 1, p50TotalMs: 0, p90TotalMs: 0, p99TotalMs: 0 }))
    assert.deepEqual([...zero.querySelectorAll('.usage-percentiles strong')].map(node => node.textContent), ['0 ms', '0 ms', '0 ms'])
  })

  it('keeps readout slots and drilldown action present before and after selection', async () => {
    const unselected = await render()
    const selected = await render(report(), state => { state.chartIndex.value = 0 })
    assert.equal(unselected.querySelectorAll('.usage-chart-values > span').length, selected.querySelectorAll('.usage-chart-values > span').length)
    assert.equal(unselected.querySelector('.usage-chart-filter').disabled, true)
    assert.equal(selected.querySelector('.usage-chart-filter').disabled, false)
  })

  it('renders error rate overlaid in requests trend and leaves empty buckets disconnected', async () => {
    const document = await render(report())
    assert.equal(document.querySelectorAll('.usage-segmented[aria-label="趋势指标"] button').length, 4)
    assert.ok(document.querySelector('.usage-error-row').textContent.includes('60.0%'))
    assert.equal(document.querySelectorAll('.usage-chart-line.rate').length, 1)
    assert.ok(document.querySelector('.usage-chart-point.rate'))
    assert.ok(document.querySelector('.usage-chart-legend').textContent.includes('无请求不连线'))
    assert.ok(document.querySelector('.usage-chart-y-axis.is-right').textContent.includes('%'))
    assert.ok(document.querySelector('.usage-chart').getAttribute('aria-label').includes('百分比'))

    const splitData = report()
    splitData.trend = [
      { ...baseTotal, bucketStart: firstBucket, requests: 100, errors: 10 },
      { ...baseTotal, bucketStart: firstBucket + 86_400_000, requests: 0, errors: 0 },
      { ...baseTotal, bucketStart: firstBucket + 2 * 86_400_000, requests: 100, errors: 20 },
    ]
    const split = await render(splitData, state => { state.chartIndex.value = 0 })
    assert.equal(split.querySelectorAll('.usage-chart-line.rate').length, 2)
    assert.equal(split.querySelectorAll('.usage-chart-markers .usage-chart-point.rate:not(.is-ring)').length, 2)
    assert.ok(split.querySelector('.usage-chart-markers .usage-chart-point.rate.is-ring'))
    assert.equal(split.querySelectorAll('.usage-chart circle').length, 0)
    const axisSpans = [...split.querySelectorAll('.usage-chart-axis > span')]
    assert.equal(axisSpans[0].classList.contains('is-first'), true)
    assert.equal(axisSpans[1].style.left, '50%')
    assert.equal(axisSpans[2].classList.contains('is-last'), true)

    const fourteenData = {
      ...report(),
      from: firstBucket,
      to: firstBucket + 14 * 86_400_000 - 1,
      trend: Array.from({ length: 14 }, (_, index) => ({ ...baseTotal, bucketStart: firstBucket + index * 86_400_000 })),
    }
    const fourteen = await render(fourteenData)
    const ticks14 = [...fourteen.querySelectorAll('.usage-chart-axis > span')]
    assert.equal(ticks14.length, 14)
    assert.equal(ticks14[0].classList.contains('is-hidden'), false)
    assert.equal(ticks14[13].classList.contains('is-hidden'), false)
    assert.equal(ticks14[12].classList.contains('is-hidden'), true)

    const narrowData = {
      ...report(),
      from: firstBucket,
      to: firstBucket + 8 * 86_400_000 - 1,
      trend: Array.from({ length: 8 }, (_, index) => ({ ...baseTotal, bucketStart: firstBucket + index * 86_400_000 })),
    }
    const narrow = await render(narrowData, state => { state.chartAxisWidth.value = 320 })
    const narrowVisible = [...narrow.querySelectorAll('.usage-chart-axis > span')].filter(node => !node.classList.contains('is-hidden'))
    assert.ok(narrowVisible.length <= 4)
    assert.equal(narrow.querySelectorAll('.usage-chart-axis > span')[0].classList.contains('is-hidden'), false)
    assert.equal(narrow.querySelectorAll('.usage-chart-axis > span')[7].classList.contains('is-hidden'), false)
  })

  it('恢复 Gemini 筛选，展示失败用量并按右开区间跳转日志', async () => {
    const data = report({ costUsd: '0.00011' })
    data.total.errors = 2
    data.byErrorCode = [
      { ...group, id: 'chat_failed', name: 'chat_failed', requests: 1, errors: 1, totalTokens: 9, inputTokens: 7, outputTokens: 2, costUsd: '0.00011', costCoverageComplete: true },
      { ...group, id: 'unknown_error', name: 'unknown_error', requests: 1, errors: 1, totalTokens: 0, costUsd: null, costCoverageComplete: false },
    ]
    data.to = data.from + 10
    const filters = { clientKeyId: 'caller', channelId: 'channel', model: 'demo-model', protocol: 'gemini' }
    const initialState = { from: String(data.from), to: String(data.to), ...filters, timezoneOffsetMinutes: '345', dimension: 'error', trendMetric: 'cost', preset: '' }
    const opened = []
    const page = await render(data, state => {
      assert.deepEqual(state.reportState.value, initialState)
      state.openLogs('chat_failed')
      state.openLogs()
      state.loading.value = true
      state.openLogs('chat_failed')
      state.loading.value = false
    }, { initialState, onOpenLogs: query => opened.push(query) })
    assert.ok(page.querySelector('button[aria-label="按协议筛选：Gemini"]'))
    const expected = { ...filters, from: data.from, to: data.to + 1 }
    assert.deepEqual(opened, [{ ...expected, errorCode: 'chat_failed' }, expected])
    const table = page.querySelector('.usage-errors-table')
    assert.equal(table.querySelector('td[data-label="Token"]').textContent, '9')
    assert.equal(table.querySelector('.usage-exact-cost').dataset.exact, '0.00011 USD')
    assert.match(page.querySelector('.usage-error-list').textContent, /chat_failed/)
    assert.equal(page.querySelector('.usage-dimension-table th:last-child').textContent, '费用')
  })

  it('从筛选报表返回空查询链接时应用默认条件，每次切换只加载一次', async t => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    t.mock.method(api, 'listChannels', async () => [])
    t.mock.method(api, 'listClientKeys', async () => [])
    const query = t.mock.method(api, 'getUsageReport', async ({ from, to }) => ({ ...report(), from, to }))
    const renderer = createRenderer({
      createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null,
    })
    const events = []
    const route = reactive({ active: true, initialState: {} })
    const view = { ...component, render: () => null }
    const app = renderer.createApp(() => h(view, { ...route, onStateChange: state => events.push(state) }))
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount({})
    t.after(() => app.unmount())
    await flush()
    assert.equal(query.mock.callCount(), 2)
    assert.equal(events[0].preset, 'last7d')

    route.initialState = {
      from: '1000', to: '2000', channelId: 'provider', model: 'model', clientKeyId: 'caller',
      protocol: 'gemini', timezoneOffsetMinutes: '345', trendMetric: 'cost', dimension: 'error',
    }
    await flush()
    assert.equal(events.at(-1).channelId, 'provider')
    route.active = false
    await flush()
    route.initialState = {}
    route.active = true
    await flush()
    const current = events.at(-1)
    assert.deepEqual(current, { ...events[0], from: current.from, to: current.to })
    assert.equal(Number(current.to) - Number(current.from), 7 * 86_400_000)
    assert.equal(events.length, 3)
    assert.deepEqual(query.mock.calls.map(call => [call.arguments[0].channelId, !!call.arguments[0].summaryOnly]), [
      ['', false], ['', true], ['provider', false], ['provider', true], ['', false], ['', true],
    ])
  })

  it('混合单价曲线只连接完整计费和有总 Token 的时间桶', async () => {
    const data = report()
    data.trend = [
      { ...baseTotal, bucketStart: firstBucket, totalTokens: 1000, costUsd: '0.02', costCoverageComplete: true },
      { ...baseTotal, bucketStart: firstBucket + 86_400_000, totalTokens: 2000, costUsd: '0.08', costCoverageComplete: true },
      { ...baseTotal, bucketStart: firstBucket + 2 * 86_400_000, costCoverageComplete: false },
    ]
    const page = await render(data, state => { state.trendMetric.value = 'rate' })
    assert.ok(page.querySelector('.usage-chart-legend').textContent.includes('每百万 Token 最高 $40.00'))
    assert.equal(page.querySelector('.usage-chart-line').getAttribute('points').split(' ').length, 2)
  })

  it('渠道费用趋势沿用原报表的区间与筛选，时区切换失败时保留原时区读数', async t => {
    const { api } = await server.ssrLoadModule('/src/api.ts')
    const from = Date.UTC(2026, 0, 6) - 345 * 60_000
    const to = from + 3 * 86_400_000 - 1
    const data = { ...report(), from, to, byChannel: [group] }
    const query = t.mock.method(api, 'getUsageReport', async options => {
      if (options.timezoneOffsetMinutes !== 345) throw new Error('时区切换失败')
      return data
    })
    const events = []
    const initialState = { from: String(from), to: String(to), dimension: 'channel', timezoneOffsetMinutes: '345', protocol: 'gemini', model: 'gemini-3' }
    const wrapper = { ...component, async setup(props, ctx) {
      const state = component.setup(props, ctx)
      await state.load()
      await state.showCostTrend(group)
      assert.equal(state.trendMetric.value, 'cost')
      assert.equal(state.trendRows.value[0].bucketStart, from)
      assert.deepEqual(query.mock.calls[2].arguments[0], {
        from, to, channelId: group.id, clientKeyId: '', protocol: 'gemini', model: 'gemini-3', timezoneOffsetMinutes: 345,
      })
      await state.changeTimezone('0')
      assert.equal(state.reportIsCurrent.value, false)
      assert.equal(state.trendRows.value[0].bucketStart, from)
      return state
    } }
    const html = await renderToString(createSSRApp(wrapper, { initialState, onStateChange: value => events.push(value) }))
    const document = new JSDOM(html).window.document
    assert.ok(document.querySelector('.report-head-note').textContent.includes('UTC+05:45'))
    assert.equal(events.length, 2)
    assert.equal(events.at(-1).channelId, group.id)
    assert.equal(events.at(-1).trendMetric, 'cost')
    assert.equal(events.at(-1).timezoneOffsetMinutes, '345')
  })

  it('scales small error rates and fees to their actual range', async () => {
    const data = report()
    data.trend = [{ ...data.trend[0], requests: 1000, errors: 1, costUsd: '0.00042' }]
    const rates = await render(data)
    const rateTicks = [...rates.querySelectorAll('.usage-chart-y-axis.is-right > span')].map(node => Number(node.textContent.replace('%', '')))
    assert.ok(rateTicks[0] >= 0.1 && rateTicks[0] < 1)
    assert.equal(rateTicks.at(-1), 0)
    assert.ok(rates.querySelector('.usage-chart-legend').textContent.includes('0.1%'))
    const fees = await render(data, state => { state.trendMetric.value = 'cost' })
    const feeTicks = [...fees.querySelectorAll('.usage-chart-y-axis > span')].map(node => Number(node.textContent))
    assert.ok(feeTicks[0] >= 0.00042 && feeTicks[0] < 0.001)
    assert.equal(feeTicks.at(-1), 0)
    assert.ok(new Set(feeTicks).size > 1)
  })

  it('distinguishes missing error rate samples from zero errors and shows token cache hit rate', async () => {
    const data = report()
    data.trend = [{ ...data.trend[0], requests: 0, errors: 0 }]
    const missing = await render(data, state => { state.chartIndex.value = 0 })
    assert.equal(missing.querySelectorAll('.usage-chart-line.rate').length, 0)
    assert.equal(missing.querySelectorAll('.usage-chart-point.rate').length, 0)
    assert.equal([...missing.querySelectorAll('.usage-chart-values b')].at(-1).textContent, '—')
    data.trend[0].requests = 10
    const zero = await render(data, state => { state.chartIndex.value = 0 })
    assert.equal(zero.querySelectorAll('.usage-chart-line.rate').length, 1)
    assert.equal([...zero.querySelectorAll('.usage-chart-values b')].at(-1).textContent, '0.0%')
    assert.ok(zero.querySelector('.usage-chart-point.rate'))

    const tokens = await render(report(), state => { state.trendMetric.value = 'tokens'; state.chartIndex.value = 0 })
    const labels = [...tokens.querySelectorAll('.usage-chart-values .usage-chart-series-label')].map(node => node.textContent)
    assert.ok(labels.includes('缓存命中率'))
    assert.equal([...tokens.querySelectorAll('.usage-chart-values b')].at(-1).textContent, '50.0%')
    assert.ok(tokens.querySelector('.usage-dimension-table').textContent.includes('缓存 50.0%'))
  })

  it('preserves copy access when the original name is missing', async () => {
    const data = report()
    data.byClientKey[0] = { ...group, name: null }
    const document = await render(data)
    assert.ok(document.querySelector('.usage-dimension-title strong').textContent.includes('…'))
    assert.ok(document.querySelector('button[aria-label="复制调用方密钥 ID"]'))
  })

  it('drills down into clicked chart bucket on desktop click', async () => {
    const data = report()
    data.trend = [
      { ...baseTotal, bucketStart: firstBucket },
      { ...baseTotal, bucketStart: firstBucket + 86_400_000 },
    ]
    await render(data, state => {
      const svg = { getBoundingClientRect: () => ({ left: 0, width: 640 }) }
      state.clickChart({ currentTarget: svg, clientX: 320 })
      assert.equal(state.preset.value, '')
      assert.equal(state.exactRange.value.from, firstBucket + 86_400_000)
      assert.equal(state.exactRange.value.to, firstBucket + 2 * 86_400_000 - 1)
    })
  })
})
