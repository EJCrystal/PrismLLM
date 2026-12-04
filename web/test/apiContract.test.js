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

  it('订阅账号接口使用约定路径、方法并编码 id', async (t) => {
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
      return new Response(null, { status: 204 })
    }
    await api.startOAuthLogin({ provider: 'chatgpt', channelIds: ['channel/1'] })
    await api.updateOAuthAccountPolicy('key 2', { windowLimit: 5 })
    await api.refreshOAuthAccount('key 2')
    await api.clearOAuthAccountCooldown('key 2')

    assert.deepEqual(calls.map((call) => [call.method, call.url]), [
      ['POST', '/admin/api/oauth-login/start'],
      ['PUT', '/admin/api/oauth-accounts/key%202/policy'],
      ['POST', '/admin/api/oauth-accounts/key%202/refresh'],
      ['POST', '/admin/api/oauth-accounts/key%202/cooldown/clear'],
    ])
    assert.deepEqual(JSON.parse(calls[0].body), {
      provider: 'chatgpt',
      channelIds: ['channel/1'],
    })
    assert.deepEqual(JSON.parse(calls[1].body), { windowLimit: 5 })
  })

  it('agy 孤儿档案清理使用 DELETE 并编码 profile id', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    const calls = []
    t.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
    globalThis.document = { cookie: '' }
    globalThis.fetch = async (input, init = {}) => {
      calls.push({ url: String(input), method: init.method })
      return new Response(null, { status: 204 })
    }

    await api.deleteAntigravityAgyAccount('profile/a')

    assert.deepEqual(calls, [{ url: '/admin/api/antigravity/agy/accounts/profile%2Fa', method: 'DELETE' }])
  })

  it('共享OAuth映射GET编码provider，settings原子携带增量而保留旧账号响应', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    const calls = []
    t.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
    globalThis.document = { cookie: '' }
    const shared = { provider: 'provider/a', scope: 'provider', revision: 7, affectedAccountCount: 2, mappings: [{ upstreamModel: 'upstream', canonicalModelId: null, publicModelId: 'upstream', automaticCanonicalModelId: 'vendor/auto', mode: 'upstream', mappingSource: 'manual', catalogActive: true }] }
    const account = { id: 'account/a', models: ['upstream'], modelCatalog: ['upstream'] }
    globalThis.fetch = async (input, init = {}) => {
      calls.push({ url: String(input), method: init.method, body: init.body })
      return new Response(JSON.stringify(init.method === 'GET' ? shared : account), { status: 200 })
    }
    assert.deepEqual(await api.getOAuthProviderModelMappings('provider/a'), shared)
    const payload = { name: 'A', models: ['upstream'], modelMappingChanges: [{ upstreamModel: 'upstream', mode: 'manual', canonicalModelId: 'custom/id' }], expectedModelMappingRevision: 7 }
    assert.deepEqual(await api.updateOAuthAccountSettings('account/a', payload), account)
    assert.deepEqual(calls.map(call => [call.method, call.url]), [
      ['GET', '/admin/api/oauth-providers/provider%2Fa/model-mappings'],
      ['PUT', '/admin/api/oauth-accounts/account%2Fa/settings'],
    ])
    assert.deepEqual(JSON.parse(calls[1].body), payload)
    assert.deepEqual(account.modelCatalog, ['upstream'], 'Old modelCatalog stays string[]')
  })

  it('订阅提供商启停与独立共享模型映射写接口编码 provider 并发送 JSON', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    const calls = []
    t.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
    globalThis.document = { cookie: '' }
    globalThis.fetch = async (input, init = {}) => {
      calls.push({ url: String(input), method: init.method, body: init.body })
      return new Response(JSON.stringify({ ok: true }), { status: 200 })
    }
    await api.updateOAuthProviderEnabled('chat/gpt', false)
    await api.updateOAuthProviderModelMappings('chat/gpt', {
      expectedRevision: 3,
      changes: [{ upstreamModel: 'm', mode: 'manual', canonicalModelId: 'alias' }],
    })
    assert.deepEqual(calls.map((call) => [call.method, call.url]), [
      ['PUT', '/admin/api/oauth-providers/chat%2Fgpt/enabled'],
      ['PUT', '/admin/api/oauth-providers/chat%2Fgpt/model-mappings'],
    ])
    assert.deepEqual(JSON.parse(calls[0].body), { enabled: false })
    assert.deepEqual(JSON.parse(calls[1].body), {
      expectedRevision: 3,
      changes: [{ upstreamModel: 'm', mode: 'manual', canonicalModelId: 'alias' }],
    })
  })

  it('模型路由列表分页搜索、详情查询安全编码对外模型 ID，保存仅发送凭据身份', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    const calls = []
    t.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
    globalThis.document = { cookie: 'gw_csrf=synthetic-csrf' }
    const modelId = 'vendor/model + 中文?#'
    const page = { items: [{ modelId, configured: true, entryCount: 1, availableCount: 2, revision: 7 }], total: 101, offset: 100, limit: 100 }
    const detail = { modelId, revision: 7, entries: [], availableCredentials: [] }
    globalThis.fetch = async (input, init = {}) => {
      calls.push({ url: String(input), ...init })
      return new Response(JSON.stringify(String(input).includes('/detail?') || init.method === 'PUT' ? detail : page))
    }
    assert.deepEqual(await api.listModelRoutes(), page)
    assert.deepEqual(await api.listModelRoutes({ q: ' vendor/model + 中文 ', offset: 100, limit: 25 }), page)
    assert.deepEqual(await api.getModelRoute(modelId), detail)
    const payload = { modelId, expectedRevision: 7, entries: [{ channelId: 'channel/a', credentialType: 'static', credentialId: 'key/a' }, { channelId: 'channel/b', credentialType: 'oauth', credentialId: 'account/b' }] }
    assert.deepEqual(await api.updateModelRoute(payload), detail)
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

  it('模型路由保存保留 revision conflict 状态与错误码', async (t) => {
    const originalFetch = globalThis.fetch
    const originalDocument = globalThis.document
    t.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
    globalThis.document = { cookie: '' }
    globalThis.fetch = async () => new Response(JSON.stringify({ error: { code: 'model_route_revision_conflict', message: '路由版本已更新' } }), { status: 409 })
    await assert.rejects(api.updateModelRoute({ modelId: 'model', expectedRevision: 1, entries: [] }), error => {
      assert.equal(error instanceof ApiError, true)
      assert.equal(error.status, 409)
      assert.equal(error.code, 'model_route_revision_conflict')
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
