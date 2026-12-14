import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp, nextTick } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'

describe('创建供应商流程内的额度设置', () => {
  let server, component, api, originalApi, state, buildChannelPayload
  const originals = Object.fromEntries(['window', 'document', 'HTMLElement'].map(name => [name, globalThis[name]]))
  const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })

  before(async () => {
    server = await createServer({ root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    buildChannelPayload = (await server.ssrLoadModule('/src/utils/channelForm.ts')).buildChannelPayload
    originalApi = { ...api }
    Object.assign(globalThis, { window: dom.window, document: dom.window.document, HTMLElement: dom.window.HTMLElement })
  })

  afterEach(() => { Object.assign(api, originalApi) })
  after(async () => { Object.assign(globalThis, originals); await server?.close(); dom.window.close() })

  async function setup() {
    api.listQuotaProviders = async () => [{ id: 'new-api', displayName: 'New API' }, { id: 'sub2api', displayName: 'Sub2API' }]
    await renderToString(createSSRApp({ ...component, setup(props, context) { state = component.setup(props, context); return state } }))
    state.openCreate()
    await nextTick()
    return state
  }

  function fillKey(key, name = '默认密钥') {
    Object.assign(key, { name, credential: 'model-secret', models: ['model'] })
    Object.assign(state.form, { name: '测试供应商', baseUrl: 'https://upstream.example/v1' })
  }

  it('渠道标签输入保留原始草稿，逐字输入多个标签不会丢分隔符', async () => {
    await setup()
    state.setTagsFromEvent({ target: { value: 'production,' } })
    assert.equal(state.tagsDraft.value, 'production,')
    assert.deepEqual(state.form.tags, ['production'])
    state.setTagsFromEvent({ target: { value: 'production, high-performance' } })
    assert.deepEqual(state.form.tags, ['production', 'high-performance'])
    state.setTagsFromEvent({ target: { value: 'production, , staging ' } })
    assert.deepEqual(state.form.tags, ['production', 'staging'])
    assert.equal(state.tagsDraft.value, 'production, , staging ')
  })

  it('打开已有渠道时标签草稿与已保存标签同步', async () => {
    await setup()
    state.openEdit({
      id: 'tagged', name: '带标签供应商', baseUrl: 'https://upstream.example/v1', protocols: ['chat_completions'],
      enabled: true, tags: ['production', 'high-performance'], keys: [],
    })
    await nextTick()
    assert.equal(state.tagsDraft.value, 'production, high-performance')
  })

  it('新供应商默认不启用额度查询，切换密钥保留各自草稿并纳入未保存提示', async () => {
    await setup()
    assert.equal(state.isFormDirty.value, false)
    const first = state.channelKeys.value[0]
    assert.equal(first.quota.providerId, '')
    Object.assign(first.quota, { providerId: 'new-api', userId: '123', credential: 'first-system-token' })
    assert.equal(state.isFormDirty.value, true)
    state.addKey()
    const second = state.channelKeys.value[1]
    assert.equal(second.quota.providerId, '')
    second.quota.providerId = 'sub2api'
    state.selectedChannelKeyId.value = first.localId
    assert.equal(state.selectedChannelKey.value.quota.userId, '123')
    assert.equal(state.selectedChannelKey.value.quota.credential, 'first-system-token')
    assert.equal(second.quota.credential, '')
    assert.equal(first.quota.providerId, 'new-api')
  })

  it('已有供应商按密钥回填额度配置，不回填明文令牌、不继承旧渠道额度', async () => {
    await setup()
    state.openEdit({
      id: 'saved', name: '已有供应商', baseUrl: 'https://upstream.example/v1', protocols: ['chat_completions'], enabled: true,
      quota: { providerId: 'new-api', config: { authMode: 'system', userId: '999' }, credentialSet: true },
      keys: [
        { id: 'one', name: '账户一', state: 'ACTIVE', models: ['model'], quota: { providerId: 'new-api', config: { authMode: 'system', userId: '123' }, credentialSource: 'DEDICATED', credentialSet: true } },
        { id: 'two', name: '账户二', state: 'ACTIVE', models: ['model'], quota: null },
      ],
    })
    await nextTick()
    const [first, second] = state.channelKeys.value
    assert.equal(first.quota.userId, '123')
    assert.equal(first.quota.credential, '')
    assert.equal(first.quota.savedCredentialSet, true)
    assert.equal(second.quota.providerId, '')
    const payload = buildChannelPayload(state.form, ['model'], {}, {}, state.channelKeys.value)
    assert.equal(payload.keys.some(key => 'quota' in key), false)
  })

  it('第二个密钥额度无效时不发送创建请求，并跳转到对应密钥', async () => {
    await setup()
    fillKey(state.channelKeys.value[0])
    state.addKey()
    const second = state.channelKeys.value[1]
    fillKey(second, '账户二')
    Object.assign(second.quota, { providerId: 'new-api', userId: 'invalid', credential: 'system-token' })
    let calls = 0
    api.createChannel = async () => { calls++; throw new Error('不应调用创建') }
    await state.save()
    await nextTick()
    assert.equal(calls, 0)
    assert.equal(state.activeFormSection.value, 'keys')
    assert.equal(state.selectedChannelKeyId.value, second.localId)
    assert.equal(state.expandedChannelKeyId.value, second.localId)
    assert.equal(state.showForm.value, true)
  })

  it('供应商及所有额度设置只提交一次创建，不串行调用独立保存或查询接口', async () => {
    await setup()
    const key = state.channelKeys.value[0]
    fillKey(key)
    Object.assign(key.quota, { providerId: 'new-api', userId: '123', credential: 'system-token' })
    state.overrideEditor.value = { getValue: () => state.form.requestOverrides, getSnapshot: () => '' }
    const requests = []
    const saved = { id: 'created', name: '测试供应商', models: [], keys: [], protocols: ['chat_completions'], enabled: true, baseUrl: state.form.baseUrl }
    api.createChannel = async body => { requests.push(body); return saved }
    api.listChannels = async () => [saved]
    api.listModelPrices = api.listModelDefaultPrices = async () => []
    api.getChannelHealth = async () => ({ channels: [] })
    api.updateChannelKeyQuota = api.queryChannelKeyQuota = async () => { assert.fail('创建流程不应逐个保存或查询额度') }
    await state.save()
    assert.equal(requests.length, 1)
    assert.equal(requests[0].keys[0].quota.credential, 'system-token')
    assert.equal(requests[0].keys[0].quota.config.userId, '123')
    assert.equal(state.showForm.value, false)
  })

  it('插件列表读取失败不阻止普通供应商创建，也不丢失已输入配置', async () => {
    await setup()
    const key = state.channelKeys.value[0]
    fillKey(key)
    api.listQuotaProviders = async () => { throw new Error('暂时无法读取') }
    await state.loadQuotaProviders()
    assert.match(state.quotaProvidersError.value, /暂时无法读取/)
    assert.equal('quota' in buildChannelPayload(state.form, ['model'], {}, {}, state.channelKeys.value).keys[0], false)
    key.quota.providerId = 'sub2api'
    await state.loadQuotaProviders()
    assert.equal(key.quota.providerId, 'sub2api')
    assert.equal(key.credential, 'model-secret')
  })
})
