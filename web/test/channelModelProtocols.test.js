import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp, nextTick } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'

describe('渠道编辑：模型映射弹窗单个与批量协议覆盖', () => {
  let server, component, api, originalApi, state
  const originals = Object.fromEntries(['window', 'document', 'HTMLElement', 'HTMLInputElement'].map(name => [name, globalThis[name]]))
  const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })

  before(async () => {
    server = await createServer({
      root: fileURLToPath(new URL('../', import.meta.url)),
      configFile: false,
      envFile: false,
      plugins: [vue()],
      optimizeDeps: { noDiscovery: true, include: [] },
      server: { middlewareMode: true, hmr: false },
      appType: 'custom',
    })
    component = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    originalApi = { ...api }
    Object.assign(globalThis, {
      window: dom.window,
      document: dom.window.document,
      HTMLElement: dom.window.HTMLElement,
      HTMLInputElement: dom.window.HTMLInputElement,
    })
  })

  afterEach(() => { Object.assign(api, originalApi) })
  after(async () => { Object.assign(globalThis, originals); await server?.close(); dom.window.close() })

  async function setup() {
    api.listQuotaProviders = async () => []
    api.listEgressProxies = async () => []
    await renderToString(createSSRApp({
      ...component,
      setup(props, context) {
        state = component.setup(props, context)
        return state
      },
    }))
    return state
  }

  function savedChannel(overrides = {}) {
    return {
      id: 'anyrouter',
      name: 'AnyRouter',
      baseUrl: 'https://anyrouter.top/v1',
      authType: 'bearer',
      protocolAuthTypes: {},
      protocolBaseUrls: { gemini: 'https://anyrouter.top/v1beta' },
      protocols: ['chat_completions', 'responses', 'gemini'],
      enabled: true,
      credentialSet: true,
      models: ['gemini-2.5-pro', 'gemini-4-neon', 'gpt-5'],
      modelMappings: [
        { upstreamModel: 'gemini-2.5-pro', canonicalModelId: null, mappingSource: null, protocols: null },
        { upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null, protocols: ['gemini'] },
        { upstreamModel: 'gpt-5', canonicalModelId: null, mappingSource: null, protocols: null },
      ],
      keys: [{
        id: 'key-1',
        name: '默认密钥',
        state: 'ACTIVE',
        credentialSet: true,
        models: ['gemini-2.5-pro', 'gemini-4-neon', 'gpt-5'],
      }],
      requestOverrides: {},
      ...overrides,
    }
  }

  function mockSaveApis(saved) {
    api.listChannels = async () => [saved]
    api.listModelPrices = api.listModelDefaultPrices = async () => []
    api.getChannelHealth = async () => ({ channels: [] })
  }

  it('编辑渠道回显模型级协议覆盖，单模型切换会标记未保存并提交正确载荷', async () => {
    await setup()
    const channel = savedChannel()
    state.openEdit(channel)
    await nextTick()

    assert.deepEqual(state.modelProtocols['gemini-4-neon'], ['gemini'])
    assert.equal(state.modelProtocols['gpt-5'], undefined)
    assert.equal(state.protocolOverrideCount.value, 1)
    assert.equal(state.mappingCount.value, 1)
    assert.deepEqual(state.visibleMappingModels.value, ['gemini-4-neon'])
    assert.equal(state.isFormDirty.value, false)

    state.toggleModelProtocol('gpt-5', 'responses')
    await nextTick()
    assert.deepEqual(state.modelProtocols['gpt-5'], ['responses'])
    assert.equal(state.isFormDirty.value, true)

    state.resetModelProtocols('gemini-4-neon')
    await nextTick()
    assert.equal(state.modelProtocols['gemini-4-neon'], undefined)

    let submitted = null
    api.updateChannel = async (_id, payload) => {
      submitted = payload
      return savedChannel({ modelMappings: payload.modelMappings })
    }
    mockSaveApis(channel)
    state.overrideEditor.value = { getValue: () => ({ inheritGlobal: true, protocols: {} }), getSnapshot: () => '{}' }

    await state.save()
    assert.ok(submitted)
    assert.deepEqual(submitted.modelMappings, [
      { upstreamModel: 'gemini-2.5-pro', canonicalModelId: null, mappingSource: null, protocols: [] },
      { upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null, protocols: [] },
      { upstreamModel: 'gpt-5', canonicalModelId: null, mappingSource: null, protocols: ['responses'] },
    ])
  })

  it('打开并保存渠道时保留自定义模型协议优先级', async () => {
    await setup()
    const channel = savedChannel({
      modelMappings: [
        { upstreamModel: 'gemini-2.5-pro', canonicalModelId: null, mappingSource: null, protocols: null },
        { upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null, protocols: ['gemini', 'responses'] },
        { upstreamModel: 'gpt-5', canonicalModelId: null, mappingSource: null, protocols: null },
      ],
    })
    state.openEdit(channel)
    await nextTick()

    assert.deepEqual(state.modelProtocols['gemini-4-neon'], ['gemini', 'responses'])
    assert.equal(state.modelProtocolPriorityLabel('gemini-4-neon'), 'Gemini → Responses')
    assert.equal(state.isFormDirty.value, false)

    state.form.name = 'AnyRouter Renamed'
    let submitted = null
    api.updateChannel = async (_id, payload) => {
      submitted = payload
      return savedChannel({ ...channel, name: payload.name, modelMappings: payload.modelMappings })
    }
    mockSaveApis(channel)
    state.overrideEditor.value = { getValue: () => ({ inheritGlobal: true, protocols: {} }), getSnapshot: () => '{}' }

    await state.save()
    assert.ok(submitted)
    assert.deepEqual(
      submitted.modelMappings.find((mapping) => mapping.upstreamModel === 'gemini-4-neon').protocols,
      ['gemini', 'responses'],
    )
  })

  it('支持按搜索筛选全选当前模型并批量设置协议与批量恢复继承', async () => {
    await setup()
    state.openEdit(savedChannel({
      modelMappings: [
        { upstreamModel: 'gemini-2.5-pro', canonicalModelId: null, mappingSource: null, protocols: null },
        { upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null, protocols: null },
        { upstreamModel: 'gpt-5', canonicalModelId: null, mappingSource: null, protocols: null },
      ],
    }))
    await nextTick()

    state.mappingSearch.value = 'gemini'
    await nextTick()
    assert.deepEqual(state.visibleMappingModels.value, ['gemini-2.5-pro', 'gemini-4-neon'])

    state.toggleSelectAllVisibleMappings()
    await nextTick()
    assert.deepEqual(state.selectedMappingModels.value, ['gemini-2.5-pro', 'gemini-4-neon'])

    state.toggleBatchProtocol('gemini')
    state.applyBatchProtocols()
    await nextTick()
    assert.deepEqual(state.modelProtocols['gemini-2.5-pro'], ['gemini'])
    assert.deepEqual(state.modelProtocols['gemini-4-neon'], ['gemini'])
    assert.equal(state.modelProtocols['gpt-5'], undefined)

    state.resetBatchProtocols()
    await nextTick()
    assert.equal(state.modelProtocols['gemini-2.5-pro'], undefined)
    assert.equal(state.modelProtocols['gemini-4-neon'], undefined)
  })

  it('取消渠道级协议时自动同步裁剪或恢复受影响模型的协议覆盖', async () => {
    await setup()
    state.openEdit(savedChannel({
      modelMappings: [
        { upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null, protocols: ['gemini'] },
        { upstreamModel: 'hybrid', canonicalModelId: null, mappingSource: null, protocols: ['chat_completions', 'gemini'] },
      ],
      keys: [{
        id: 'key-1',
        name: '默认密钥',
        state: 'ACTIVE',
        credentialSet: true,
        models: ['gemini-4-neon', 'hybrid'],
      }],
    }))
    await nextTick()

    state.toggleBatchProtocol('gemini')
    state.toggleChannelProtocol('responses')
    state.toggleChannelProtocol('gemini')
    await nextTick()

    assert.deepEqual(state.form.protocols, ['chat_completions'])
    assert.equal(state.modelProtocols['gemini-4-neon'], undefined)
    assert.deepEqual(state.modelProtocols['hybrid'], ['chat_completions'])
    assert.deepEqual(state.batchProtocols.value, [])
  })

  it('探测结果会裁剪模型级协议覆盖时不自动修改渠道草稿', async () => {
    await setup()
    const channel = savedChannel({
      protocols: ['chat_completions', 'gemini'],
      protocolBaseUrls: {},
      models: ['gemini-4-neon', 'gpt-5'],
      modelMappings: [
        { upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null, protocols: ['gemini'] },
        { upstreamModel: 'gpt-5', canonicalModelId: null, mappingSource: null, protocols: null },
      ],
      keys: [{
        id: 'key-1',
        name: '默认密钥',
        state: 'ACTIVE',
        credentialSet: true,
        models: ['gemini-4-neon', 'gpt-5'],
      }],
    })
    state.channels.value = [channel]
    state.openEdit(channel)
    await nextTick()
    api.probeChannelProtocols = async () => ({
      model: 'gemini-4-neon',
      keyId: 'key-1',
      keyName: '默认密钥',
      results: [
        { protocol: 'chat_completions', supported: true, statusCode: 200, message: '端点可用' },
        { protocol: 'gemini', supported: false, statusCode: 404, message: '端点不存在' },
      ],
    })

    await state.probeProtocols()
    await nextTick()

    assert.deepEqual(state.form.protocols, ['chat_completions', 'gemini'])
    assert.deepEqual(state.modelProtocols['gemini-4-neon'], ['gemini'])
  })
})
