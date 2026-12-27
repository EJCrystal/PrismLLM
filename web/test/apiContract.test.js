import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { api } from '../src/api'
import { ApiError } from '../src/types/api'
import { normalizeChannelKeyRateLimit } from '../src/utils/channelKeyRateLimit'
import { priceFormState, buildPricePayload } from '../src/utils/priceForm'
import { normalizeKeyAutoDisableSettings } from '../src/utils/keyAutoDisable'
import { fillTrendBuckets } from '../src/utils/usageReport'

describe('API 契约的运行时形状', () => {
  it('API 错误保留 HTTP 状态码和错误码', () => {
    const error = new ApiError('请求失败', 409, 'conflict')
    assert.equal(error.name, 'ApiError')
    assert.equal(error.status, 409)
    assert.equal(error.code, 'conflict')
    assert.equal(error instanceof Error, true)
  })

  it('列表端点的成功响应必须提供 JSON 数组；空响应归一为空数组', async (t) => {
    const originalFetch = globalThis.fetch
    const responses = [
      new Response(JSON.stringify([{ id: 'channel-1' }]), { status: 200 }),
      new Response('', { status: 200 }),
    ]
    t.after(() => { globalThis.fetch = originalFetch })
    globalThis.fetch = async () => responses.shift()
    assert.deepEqual(await api.listChannels(), [{ id: 'channel-1' }])
    assert.deepEqual(await api.listChannels(), [])
  })

  it('列表端点拒绝非数组 JSON，不把对象误交给页面', async (t) => {
    const originalFetch = globalThis.fetch
    t.after(() => { globalThis.fetch = originalFetch })
    globalThis.fetch = async () => new Response(JSON.stringify({ data: [] }), { status: 200 })
    await assert.rejects(api.listChannels(), (error) => {
      assert.equal(error instanceof ApiError, true)
      assert.equal(error.code, 'invalid_response')
      return true
    })
  })

  it('提供商和两份价格分别传回快照版本，兼容缺少版本头的响应', async t => {
    const versions = []
    const onProviderVersion = version => versions.push(version)
    const headers = {
      '/admin/api/channels': { 'X-Prism-Provider-Version': 'app:1' },
      '/admin/api/model-prices': { 'X-Prism-Provider-Version': 'app:2' },
      '/admin/api/model-default-prices': {},
    }
    t.mock.method(globalThis, 'fetch', async (url, options) => {
      assert.equal('onProviderVersion' in options, false)
      return new Response('[]', { headers: headers[url] })
    })
    for (const read of [api.listChannels, api.listModelPrices, api.listModelDefaultPrices]) {
      assert.deepEqual(await read({ onProviderVersion }), [])
    }
    assert.deepEqual(versions, ['app:1', 'app:2', null])
  })

  it('审计查询把所有筛选项和游标一并传给服务端', async (t) => {
    const originalFetch = globalThis.fetch
    let requestedUrl = ''
    t.after(() => { globalThis.fetch = originalFetch })
    globalThis.fetch = async (input) => {
      requestedUrl = String(input)
      return new Response('[]', { status: 200 })
    }
    await api.listAuditLogs({
      limit: 25, beforeId: 90, from: 1_700_000_000_000, to: 1_700_000_060_000,
      actor: 'admin-user', action: 'channel.update', result: 'success',
    })
    const params = new URL(requestedUrl, 'http://localhost').searchParams
    assert.equal(params.get('limit'), '25')
    assert.equal(params.get('beforeId'), '90')
    assert.equal(params.get('from'), '1700000000000')
    assert.equal(params.get('to'), '1700000060000')
    assert.equal(params.get('actor'), 'admin-user')
    assert.equal(params.get('action'), 'channel.update')
    assert.equal(params.get('result'), 'success')
  })

  it('运行快照和用量报表使用管理接口，仅环比请求携带精简参数', async t => {
    const requests = []
    t.mock.method(globalThis, 'fetch', async (url, options) => {
      assert.equal(options.method ?? 'GET', 'GET')
      requests.push(new URL(url, 'http://localhost'))
      return Response.json({ sampledAt: 42 })
    })
    assert.equal((await api.getRuntimeStatus()).sampledAt, 42)
    const filters = { from: 0, to: 999, model: 'vendor/model+a', clientKeyId: 'client', channelId: 'ch', protocol: 'CHAT', timezoneOffsetMinutes: -480 }
    await api.getUsageReport(filters)
    await api.getUsageReport({ ...filters, summaryOnly: true })
    const [status, full, summary] = requests
    assert.equal(status.pathname + status.search, '/admin/api/runtime-status')
    assert.equal(full.pathname, '/admin/api/usage-report')
    assert.equal(summary.pathname, full.pathname)
    const params = Object.fromEntries(new URLSearchParams(filters))
    assert.deepEqual(Object.fromEntries(full.searchParams), params)
    assert.deepEqual(Object.fromEntries(summary.searchParams), { ...params, summaryOnly: 'true' })
  })

  it('在途快照请求向 fetch 透传取消信号', async context => {
    const originalFetch = globalThis.fetch
    context.after(() => { globalThis.fetch = originalFetch })
    const controller = new AbortController()
    globalThis.fetch = async (input, options) => {
      assert.equal(String(input), '/admin/api/occupancy')
      assert.equal(options.signal, controller.signal)
      return new Response(JSON.stringify({ sampledAt: 1, channels: [], clientKeys: [] }), { status: 200 })
    }
    assert.deepEqual(await api.getOccupancy({ signal: controller.signal }), { sampledAt: 1, channels: [], clientKeys: [] })
    controller.abort()
    await assert.rejects(api.getOccupancy({ signal: controller.signal }), { name: 'AbortError' })
  })

  it('检测记录列表按保留上限读取全部记录', async (t) => {
    const originalFetch = globalThis.fetch
    const urls = []
    t.after(() => { globalThis.fetch = originalFetch })
    globalThis.fetch = async (input) => {
      urls.push(String(input))
      return new Response('[]', { status: 200 })
    }
    await api.listIqRuns(200)
    await api.listFingerprintRuns(100)
    assert.deepEqual(
      urls.map((url) => {
        const parsed = new URL(url, 'http://localhost')
        return parsed.pathname + parsed.search
      }),
      ['/admin/api/iq-tests?limit=200', '/admin/api/model-tests/fingerprint?limit=100'],
    )
  })

  it('自动路由列表分页搜索、详情安全编码模型 ID，保存只发送首选渠道', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    const calls = []
    t.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
    globalThis.document = { cookie: 'gw_csrf=synthetic-csrf' }
    const modelId = 'vendor/model + 中文?#'
    const page = { items: [{ modelId, pinnedChannelId: null, availableCount: 2, totalCount: 3, revision: 7 }], total: 101, offset: 100, limit: 100 }
    const detail = { modelId, revision: 7, effectiveRevision: 17, pinnedChannelId: 'channel/a', availableCredentials: [] }
    globalThis.fetch = async (input, init = {}) => {
      calls.push({ url: String(input), ...init })
      return new Response(JSON.stringify(String(input).includes('/detail?') || init.method === 'PUT' ? detail : page))
    }
    assert.deepEqual(await api.listModelRoutes(), page)
    assert.deepEqual(await api.listModelRoutes({ q: ' vendor/model + 中文 ', offset: 100, limit: 25 }), page)
    assert.deepEqual(await api.getModelRoute(modelId), detail)
    const payload = { modelId, pinnedChannelId: 'channel/a', expectedRevision: 7 }
    assert.deepEqual(await api.updateModelRoutePin(payload), detail)
    assert.equal(calls[0].url, '/admin/api/model-routes?offset=0&limit=100')
    const listUrl = new URL(calls[1].url, 'http://localhost')
    assert.equal(listUrl.pathname, '/admin/api/model-routes')
    assert.equal(listUrl.searchParams.get('q'), 'vendor/model + 中文')
    assert.equal(listUrl.searchParams.get('offset'), '100')
    assert.equal(listUrl.searchParams.get('limit'), '25')
    const detailUrl = new URL(calls[2].url, 'http://localhost')
    assert.equal(detailUrl.pathname, '/admin/api/model-routes/detail')
    assert.equal(detailUrl.searchParams.get('modelId'), modelId)
    assert.equal(calls[3].url, '/admin/api/model-routes')
    assert.equal(calls[3].method, 'PUT')
    assert.deepEqual(JSON.parse(calls[3].body), payload)
    assert.equal(calls[3].headers.get('X-CSRF-Token'), 'synthetic-csrf')
    assert.equal(calls[3].credentials, 'include')
  })

  it('首选渠道保存保留 revision conflict 状态与错误码', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    t.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
    globalThis.document = { cookie: '' }
    globalThis.fetch = async () => new Response(JSON.stringify({ error: { code: 'model_route_pin_revision_changed', message: '渠道 pin 已变化，请刷新后再保存' } }), { status: 409 })
    await assert.rejects(api.updateModelRoutePin({ modelId: 'model', pinnedChannelId: 'channel', expectedRevision: 1 }), error => {
      assert.equal(error instanceof ApiError, true)
      assert.equal(error.status, 409)
      assert.equal(error.code, 'model_route_pin_revision_changed')
      return true
    })
  })

  it('Web 搜索设置接口使用约定路径与方法', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    const calls = []
    t.after(() => {
      globalThis.fetch = originalFetch
      globalThis.document = originalDocument
    })
    globalThis.document = { cookie: '' }
    globalThis.fetch = async (input, init = {}) => {
      calls.push({ url: String(input), method: init.method || 'GET', body: init.body })
      return new Response(JSON.stringify({
        enabled: true,
        provider: 'tavily',
        apiKeySet: true,
        apiKeySource: 'settings',
        baseUrl: null,
        maxResults: 6,
        timeoutMs: 15000,
        maxRounds: 6,
        maxPageChars: 1500,
        source: 'settings',
        updatedAt: 1,
      }), { status: 200 })
    }

    await api.getWebSearchSettings()
    assert.equal(calls[0].url, '/admin/api/web-search-settings')
    assert.equal(calls[0].method, 'GET')

    const payload = {
      enabled: true,
      provider: 'tavily',
      apiKey: 'tvly-key',
      clearApiKey: false,
      baseUrl: null,
      maxResults: 6,
      timeoutMs: 15000,
      maxRounds: 6,
      maxPageChars: 1500,
    }
    await api.updateWebSearchSettings(payload)
    assert.equal(calls[1].url, '/admin/api/web-search-settings')
    assert.equal(calls[1].method, 'PUT')
    assert.deepEqual(JSON.parse(calls[1].body), payload)
  })

  it('渠道健康度请求透传取消信号', async (t) => {
    const originalFetch = globalThis.fetch
    let requestedSignal = null
    t.after(() => { globalThis.fetch = originalFetch })
    globalThis.fetch = async (_input, init = {}) => {
      requestedSignal = init.signal
      return new Response(JSON.stringify({ window: '24h', channels: [] }), { status: 200 })
    }
    const controller = new AbortController()
    await api.getChannelHealth('24h', { signal: controller.signal })
    assert.equal(requestedSignal, controller.signal)
  })

  it('非空成功响应无法解析时抛出明确错误', async (t) => {
    const originalFetch = globalThis.fetch
    t.after(() => { globalThis.fetch = originalFetch })
    globalThis.fetch = async () => new Response('<html>upstream error</html>', { status: 200 })
    await assert.rejects(api.listChannels(), (error) => {
      assert.equal(error instanceof ApiError, true)
      assert.equal(error.status, 200)
      assert.equal(error.code, 'invalid_response')
      return true
    })
  })

  it('HTTP 错误响应保留结构化错误信息', async (t) => {
    const originalFetch = globalThis.fetch
    t.after(() => { globalThis.fetch = originalFetch })
    globalThis.fetch = async () => new Response(JSON.stringify({
      error: { code: 'conflict', message: '渠道正在使用' },
    }), { status: 409 })
    await assert.rejects(api.listChannels(), (error) => {
      assert.equal(error instanceof ApiError, true)
      assert.equal(error.status, 409)
      assert.equal(error.code, 'conflict')
      assert.equal(error.message, '渠道正在使用')
      return true
    })
  })

  it('渠道密钥限流结果保留后端扩展字段', () => {
    assert.deepEqual(
      normalizeChannelKeyRateLimit({ enabled: true, requestsPerMinute: '60', futureWindowSeconds: 30 }),
      {
        enabled: true,
        requestsPerMinute: 60,
        maxConcurrentRequests: null,
        dailyRequestLimit: null,
        dailyTokenLimit: null,
        dailyUsdLimit: null,
        dailyResetTimezone: 'UTC',
        dailyResetTime: '00:00',
        futureWindowSeconds: 30,
      },
    )
  })

  it('价格表单与请求体使用后端约定字段', () => {
    assert.deepEqual(priceFormState({
      currency: 'USD',
      inputPricePerMillion: '1.5',
      outputPricePerMillion: '2',
      pricingMode: 'token',
      priceTiers: [],
    }), {
      currency: 'USD',
      inputPricePerMillion: '1.5',
      outputPricePerMillion: '2',
      cachedInputPricePerMillion: '',
      cachedInputWritePricePerMillion: '',
      pricingMode: 'token',
      perRequestPrice: '',
      priceTiers: [],
    })
    assert.deepEqual(buildPricePayload({
      currency: 'USD',
      inputPricePerMillion: '1',
      outputPricePerMillion: '2',
      cachedInputPricePerMillion: '',
      cachedInputWritePricePerMillion: '',
      pricingMode: 'token',
      perRequestPrice: '',
      priceTiers: [],
    }, 'channel-1', 'gpt-4.1'), {
      channelId: 'channel-1',
      upstreamModel: 'gpt-4.1',
      currency: 'USD',
      pricingMode: 'token',
      inputPricePerMillion: '1',
      outputPricePerMillion: '2',
      cachedInputPricePerMillion: null,
      cachedInputWritePricePerMillion: null,
      perRequestPrice: null,
      priceTiers: [],
    })
  })

  it('自动禁用规则接受后端返回的完整结构', () => {
    const settings = normalizeKeyAutoDisableSettings({
      enabled: true,
      rules: [{
        id: 'rule_one',
        name: '规则一',
        statusCodes: [401],
        statusCodeAtLeast: null,
        bodyPatterns: [],
        threshold: 2,
        windowMinutes: 5,
        streak: true,
        action: 'PERMANENT',
        disableMinutes: null,
        includeTransportFailures: false,
      }],
    })
    assert.equal(settings.enabled, true)
    assert.equal(settings.rules[0].action, 'PERMANENT')
    assert.deepEqual(settings.rules[0].statusCodes, [401])
  })

  it('报表补齐的桶保留 USD 成本键和零值字段', () => {
    const rows = fillTrendBuckets([], 0, 3_600_000, 'hour', 0)
    assert.equal(rows.length, 2)
    assert.equal(rows[0].requests, 0)
    assert.deepEqual(rows[0].costUsd, null)
    assert.equal(rows[0].cachedWriteTokens, 0)
  })
})
