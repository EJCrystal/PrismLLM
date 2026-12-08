import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { JSDOM } from 'jsdom'

describe('立即同步渠道密钥模型', () => {
  let server, component, api, originalApi, state
  const originals = Object.fromEntries(['window', 'document', 'HTMLElement'].map(name => [name, globalThis[name]]))
  const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })
  const channel = {
    id: 'channel', name: '上游渠道', baseUrl: 'https://upstream.example/v1',
    protocols: ['chat_completions'], enabled: true, modelMappingRevision: 1,
    keys: [
      { id: 'unrelated', name: '手动密钥', state: 'ACTIVE', models: ['manual-model'] },
      { id: 'follow', name: '同步密钥', state: 'ACTIVE', autoSyncModels: true, models: ['old-model'] },
    ],
  }
  const updated = {
    ...channel, modelMappingRevision: 2,
    keys: [channel.keys[0], { ...channel.keys[1], models: ['new-model'], modelsSyncedAt: 1000 }],
  }

  before(async () => {
    server = await createServer({ root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false, plugins: [vue()], server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    originalApi = { ...api }
    Object.assign(globalThis, { window: dom.window, document: dom.window.document, HTMLElement: dom.window.HTMLElement })
  })

  afterEach(() => { Object.assign(api, originalApi) })
  after(async () => { Object.assign(globalThis, originals); await server?.close(); dom.window.close() })

  async function openChannel() {
    api.listQuotaProviders = async () => []
    await renderToString(createSSRApp({ ...component, setup(props, context) { state = component.setup(props, context); return state } }))
    state.channels.value = [channel]
    state.openEdit(channel, 'follow')
    state.activeFormSection.value = 'keys'
    return state.selectedChannelKey.value
  }

  it('只同步选中的密钥，刷新目录和版本并留在密钥页', async () => {
    const key = await openChannel()
    const calls = []
    api.refreshChannelKeyModels = async (...ids) => { calls.push(ids); return updated }
    await state.syncKeyModelsNow(key)
    assert.deepEqual(calls, [['channel', 'follow']])
    assert.equal(state.activeFormSection.value, 'keys')
    assert.equal(state.selectedChannelKey.value.id, 'follow')
    assert.deepEqual(state.selectedChannelKey.value.models, ['new-model'])
    assert.equal(state.selectedChannelKey.value.modelsSyncedAt, 1000)
    assert.equal(state.editingModelMappingRevision.value, 2)
    assert.equal(state.isFormDirty.value, false)
  })

  it('不提交草稿或重复请求，同步期间新输入的修改不会被覆盖', async () => {
    const key = await openChannel()
    let calls = 0
    let finish
    const pending = new Promise(resolve => { finish = resolve })
    api.refreshChannelKeyModels = () => { calls++; return pending }
    state.form.name = '尚未保存'
    await state.syncKeyModelsNow(key)
    assert.equal(calls, 0)
    state.form.name = channel.name
    const syncing = state.syncKeyModelsNow(key)
    await state.syncKeyModelsNow(key)
    assert.equal(calls, 1)
    state.form.name = '同步期间编辑'
    finish(updated)
    await syncing
    assert.equal(state.form.name, '同步期间编辑')
    assert.equal(state.isFormDirty.value, true)
    assert.equal(state.editingModelMappingRevision.value, 1)
    assert.equal(state.channels.value[0].modelMappingRevision, 2)
  })

  it('同步完成重建草稿后，限流弹窗保存仍落到当前密钥', async () => {
    const key = await openChannel()
    state.openRateLimitEditor(key)
    let finish
    api.refreshChannelKeyModels = () => new Promise(resolve => { finish = resolve })
    const syncing = state.syncKeyModelsNow(key)
    finish(updated)
    await syncing

    const current = state.selectedChannelKey.value
    assert.equal(current.id, 'follow')
    assert.notEqual(current, key, '同步完成应重建密钥草稿')
    state.applyRateLimit({ requestsPerMinute: 30 })
    assert.equal(current.rateLimit.requestsPerMinute, 30)
  })
})
