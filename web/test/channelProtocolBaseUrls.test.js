import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp, nextTick } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'

describe('渠道编辑：按协议覆盖基础地址', () => {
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

  async function setup(initialProps = {}) {
    api.listQuotaProviders = async () => []
    api.listEgressProxies = async () => []
    await renderToString(createSSRApp({
      ...component,
      setup(props, context) {
        state = component.setup(props, context)
        return state
      },
    }, initialProps))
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
      protocols: ['chat_completions', 'gemini'],
      enabled: true,
      credentialSet: true,
      models: ['gemini-4-neon'],
      modelMappings: [{ upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null }],
      keys: [{ id: 'key-1', name: '默认密钥', state: 'ACTIVE', credentialSet: true, models: ['gemini-4-neon'] }],
      requestOverrides: {},
      ...overrides,
    }
  }

  function fillNewChannel() {
    const key = state.channelKeys.value[0]
    Object.assign(key, { name: '默认密钥', credential: 'test-credential', models: ['gemini-4-neon'] })
    Object.assign(state.form, {
      name: 'AnyRouter',
      baseUrl: 'https://anyrouter.top/v1',
      protocols: ['chat_completions', 'gemini'],
    })
  }

  function mockSaveApis(saved) {
    api.listChannels = async () => [saved]
    api.listModelPrices = api.listModelDefaultPrices = async () => []
    api.getChannelHealth = async () => ({ channels: [] })
  }

  function editProtocolBaseUrl(protocol, value) {
    const input = dom.window.document.createElement('input')
    input.value = value
    state.setProtocolBaseUrlFromEvent(protocol, { target: input })
  }

  it('请求透传默认为关闭，回显后可以单独切换并保存，重新新建时复位', async () => {
    await setup()
    const saved = savedChannel({ protocols: ['responses'], modelMappingRevision: 5, requestPassthrough: true, responsesWebSocket: true, requestPassthroughHeaders: ['x-feature', 'x-other'] })
    state.channels.value = [saved]
    state.openEdit(saved)
    await nextTick()
    assert.equal(state.form.requestPassthrough, true)
    assert.equal(state.form.requestPassthroughHeadersText, 'x-feature\nx-other')
    assert.equal(state.form.responsesWebSocket, true)
    assert.equal(state.isFormDirty.value, false)
    state.form.responsesWebSocket = false
    assert.equal(state.isFormDirty.value, true)
    state.form.responsesWebSocket = true
    state.form.requestPassthroughHeadersText = 'X-Feature, X-Added'
    assert.equal(state.isFormDirty.value, true)
    state.form.requestPassthroughHeadersText = 'x-feature\nx-other'
    assert.equal(state.isFormDirty.value, false)
    state.form.requestPassthrough = false
    assert.equal(state.isFormDirty.value, true)
    const requests = []
    api.updateChannel = async (id, body) => { requests.push(body); return saved }
    mockSaveApis(saved)
    state.overrideEditor.value = { getValue: () => state.form.requestOverrides, getSnapshot: () => '' }
    await state.save()
    assert.equal(requests[0].requestPassthrough, false)
    assert.equal(requests[0].responsesWebSocket, true)
    assert.deepEqual(requests[0].requestPassthroughHeaders, ['x-feature', 'x-other'])
    assert.equal(requests[0].expectedModelMappingRevision, 5)
    state.openEdit(saved)
    await nextTick()
    state.form.requestPassthroughHeadersText = ''
    state.form.requestPassthrough = false
    await state.save()
    assert.equal(requests[1].requestPassthrough, false)
    assert.deepEqual(requests[1].requestPassthroughHeaders, [])
    state.openEdit(saved)
    assert.equal(state.form.requestPassthrough, true)
    state.openCreate()
    assert.equal(state.form.requestPassthrough, false)
    assert.equal(state.form.requestPassthroughHeadersText, '')
    assert.equal(state.form.responsesWebSocket, false)
  })

  it('新建渠道时保存本渠道额外请求头白名单', async () => {
    await setup()
    state.openCreate()
    await nextTick()
    fillNewChannel()
    state.form.requestPassthrough = true
    state.form.requestPassthroughHeadersText = 'X-App-Version, X-Feature\nx-feature'
    const requests = []
    const saved = savedChannel({ requestPassthrough: true, requestPassthroughHeaders: ['x-app-version', 'x-feature'] })
    api.createChannel = async body => { requests.push(body); return saved }
    mockSaveApis(saved)
    state.overrideEditor.value = { getValue: () => state.form.requestOverrides, getSnapshot: () => '' }
    await state.save()
    assert.equal(requests[0].requestPassthrough, true)
    assert.deepEqual(requests[0].requestPassthroughHeaders, ['x-app-version', 'x-feature'])
  })

  it('创建渠道时编辑并保存各协议基础地址，留空协议不发送覆盖', async () => {
    await setup()
    state.openCreate()
    await nextTick()
    fillNewChannel()
    editProtocolBaseUrl('gemini', ' https://anyrouter.top/v1beta ')
    editProtocolBaseUrl('chat_completions', '   ')

    assert.deepEqual(state.form.protocolBaseUrls, { gemini: 'https://anyrouter.top/v1beta' })
    assert.equal(state.isFormDirty.value, true)

    const requests = []
    const saved = savedChannel({ id: 'created', name: 'AnyRouter' })
    api.createChannel = async body => { requests.push(body); return saved }
    mockSaveApis(saved)
    state.overrideEditor.value = { getValue: () => state.form.requestOverrides, getSnapshot: () => '' }
    await state.save()

    assert.equal(requests.length, 1)
    assert.deepEqual(requests[0].protocolBaseUrls, { gemini: 'https://anyrouter.top/v1beta' })
    assert.equal(state.showForm.value, false)
  })

  it('编辑已有渠道时回显、修改、清空各协议基础地址并提交正确请求', async () => {
    await setup()
    const saved = savedChannel({
      protocolBaseUrls: { gemini: 'https://anyrouter.top/v1beta', messages: 'https://anyrouter.top/anthropic' },
      protocols: ['chat_completions', 'messages', 'gemini'],
    })
    state.channels.value = [saved]
    state.openEdit(saved)
    await nextTick()

    assert.deepEqual(state.form.protocolBaseUrls, saved.protocolBaseUrls)
    assert.equal(state.isFormDirty.value, false)
    assert.equal(state.canProbeProtocols.value, true)

    editProtocolBaseUrl('gemini', 'https://anyrouter.top/v2beta')
    editProtocolBaseUrl('messages', '')

    assert.deepEqual(state.form.protocolBaseUrls, { gemini: 'https://anyrouter.top/v2beta' })
    assert.equal(state.isFormDirty.value, true)
    assert.equal(state.canProbeProtocols.value, false, '协议基础地址未保存前不能探测')
    assert.deepEqual(state.channelKeys.value[0].models, ['gemini-4-neon'], '修改协议基础地址不应清空已有模型')

    const requests = []
    const updated = savedChannel({
      protocols: ['chat_completions', 'messages', 'gemini'],
      protocolBaseUrls: { gemini: 'https://anyrouter.top/v2beta' },
    })
    api.updateChannel = async (id, body) => { requests.push({ id, body }); return updated }
    mockSaveApis(updated)
    state.overrideEditor.value = { getValue: () => state.form.requestOverrides, getSnapshot: () => '' }
    await state.save()

    assert.equal(requests.length, 1)
    assert.equal(requests[0].id, 'anyrouter')
    assert.deepEqual(requests[0].body.protocolBaseUrls, { gemini: 'https://anyrouter.top/v2beta' })
    assert.deepEqual(requests[0].body.keys[0].models, ['gemini-4-neon'])
    assert.ok(requests[0].body.modelMappings.some((mapping) => mapping.upstreamModel === 'gemini-4-neon'))
    assert.equal(state.showForm.value, false)
  })

  it('清空全部协议基础地址时提交空对象以清除已有覆盖', async () => {
    await setup()
    state.openEdit(savedChannel())
    await nextTick()
    editProtocolBaseUrl('gemini', '')
    assert.deepEqual(state.form.protocolBaseUrls, {})

    const requests = []
    api.updateChannel = async (id, body) => { requests.push({ id, body }); return savedChannel({ protocolBaseUrls: {} }) }
    mockSaveApis(savedChannel({ protocolBaseUrls: {} }))
    state.overrideEditor.value = { getValue: () => state.form.requestOverrides, getSnapshot: () => '' }
    await state.save()

    assert.equal(requests.length, 1)
    assert.deepEqual(requests[0].body.protocolBaseUrls, {})
  })

  it('模型发现请求携带当前编辑中的各协议基础地址', async () => {
    await setup()
    const saved = savedChannel()
    state.channels.value = [saved]
    state.openEdit(saved)
    await nextTick()
    editProtocolBaseUrl('gemini', 'https://anyrouter.top/v2beta')

    let request = null
    api.discoverChannelModels = async body => { request = body; return { data: [] } }
    await state.loadKeyModels(state.channelKeys.value[0])

    assert.ok(request)
    assert.deepEqual(request.protocolBaseUrls, { gemini: 'https://anyrouter.top/v2beta' })
  })

  it('编辑探测自动加入协议的基础地址后仍保留该协议', async () => {
    await setup()
    const saved = savedChannel({ protocols: ['chat_completions'], protocolBaseUrls: {} })
    state.channels.value = [saved]
    state.openEdit(saved)
    await nextTick()
    api.probeChannelProtocols = async () => ({
      model: 'gemini-4-neon',
      keyId: 'key-1',
      keyName: '默认密钥',
      results: [
        { protocol: 'chat_completions', supported: true, statusCode: 200, message: '端点可用' },
        { protocol: 'gemini', supported: true, statusCode: 200, message: '端点可用' },
      ],
    })
    await state.probeProtocols()
    assert.deepEqual(state.form.protocols, ['chat_completions', 'gemini'])

    editProtocolBaseUrl('gemini', 'https://anyrouter.top/v1beta')

    assert.ok(state.form.protocols.includes('gemini'))
    assert.equal(state.form.protocolBaseUrls.gemini, 'https://anyrouter.top/v1beta')
  })

  it('从日志进入时只打开一次目标提供商健康详情', async () => {
    const saved = savedChannel()
    await setup({ initialHealthId: saved.id })
    mockSaveApis(saved)
    await state.load('initial')
    assert.equal(state.healthTarget.value.id, saved.id)
    state.onCloseHealthModal()
    await state.load('poll')
    assert.equal(state.healthTarget.value, null)
  })

  it('最后一把密钥无法删除，空草稿无法提交并定位到密钥分区', async () => {
    await setup()
    const saved = savedChannel()
    state.openEdit(saved)
    state.removeSelectedKey()
    state.removeKey(0)
    assert.equal(state.channelKeys.value[0].id, 'key-1')
    state.addKey()
    state.removeKey(1)
    assert.equal(state.channelKeys.value.length, 1)
    state.channelKeys.value = []
    let called = false
    api.updateChannel = async () => { called = true; return saved }
    state.overrideEditor.value = { getValue: () => ({}), getSnapshot: () => '' }
    await state.save()
    assert.equal(called, false)
    assert.equal(state.activeFormSection.value, 'keys')
    assert.equal(state.showForm.value, true)
  })

  it('未保存时切换页面须确认，保存中不能关闭表单', async () => {
    await setup()
    state.openEdit(savedChannel())
    const originalConfirm = window.confirm
    try {
      assert.equal(state.canLeave(), true)
      state.form.name = 'modified'
      window.confirm = () => false
      assert.equal(state.canLeave(), false)
      window.confirm = () => true
      assert.equal(state.canLeave(), true)
      state.saving.value = true
      assert.equal(state.canLeave(), false)
      state.closeChannelForm()
      assert.equal(state.showForm.value, true)
    } finally {
      window.confirm = originalConfirm
    }
  })

  it('行内启停不回传旧列表的地址、协议和鉴权字段', async () => {
    await setup()
    const saved = savedChannel({ enabled: true, modelMappingRevision: 9 })
    state.channels.value = [saved]
    state.openEdit(saved)
    await nextTick()
    let request = null
    api.updateChannelEnabled = async (id, body) => {
      request = { id, body }
      return { ...saved, enabled: false }
    }
    api.getChannelHealth = async () => ({ channels: [] })

    await state.toggleChannelEnabled(saved)

    assert.ok(request)
    assert.equal(request.id, 'anyrouter')
    assert.deepEqual(request.body, { enabled: false, expectedModelMappingRevision: 9 })
  })
})
