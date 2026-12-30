import { after, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer, nextTick, reactive, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

describe('模型默认价批量保存', () => {
  let server, component, api, ApiError
  const originalWindow = globalThis.window
  before(async () => {
    globalThis.window = { confirm: () => true, setTimeout() {} }
    server = await createServer({ configFile: false, plugins: [vue()], server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/DefaultPriceModal.vue')).default
    api = (await server.ssrLoadModule('/src/api.ts')).api
    ApiError = (await server.ssrLoadModule('/src/types/api.ts')).ApiError
  })
  after(async () => { globalThis.window = originalWindow; await server?.close() })

  it('保留失败项，按当前价格和重试前的最新列表移除其他管理员已完成的项目', async t => {
    const models = ['created', 'conflict', 'in-props', 'in-api', 'retry']
    const props = reactive({ prices: [], channels: [{ id: 'a', name: 'A', models }], unpriced: new Map([['a', { unpriced: models }]]) })
    const events = []
    let state
    const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null })
    const app = renderer.createApp({
      ...component,
      setup(_, context) {
        state = component.setup(props, context)
        return state
      },
      render: () => null,
    }, { onSaved: () => events.push('saved'), onClose: () => events.push('close') })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount({})
    t.after(() => app.unmount())
    const writes = []
    t.mock.method(api, 'createModelDefaultPrice', async ({ modelId }) => {
      writes.push(modelId)
      if (modelId === 'conflict') throw new ApiError('已存在', 409, 'model_default_price_exists')
      if (modelId !== 'created' && writes.length <= models.length) throw new Error('offline')
    })
    t.mock.method(api, 'listModelDefaultPrices', async () => [...props.prices, { modelId: 'in-api' }])
    state.selectedModels.value = [...models]
    Object.assign(state.form, { inputPricePerMillion: '1', outputPricePerMillion: '2' })
    await state.save()
    assert.deepEqual(writes, models)
    assert.deepEqual(state.selectedModels.value, ['in-props', 'in-api', 'retry'])
    assert.deepEqual(events, ['saved'])

    props.prices = ['created', 'conflict', 'in-props', 'RETRY'].map(modelId => ({ modelId }))
    await nextTick()
    assert.deepEqual(state.selectedModels.value, ['in-api', 'retry'])
    assert.deepEqual(state.batchErrors.value.map(error => error.id), ['in-api', 'retry'])
    await state.save()
    assert.deepEqual(writes, [...models, 'retry'])
    assert.deepEqual(state.batchErrors.value, [])
    assert.deepEqual(events, ['saved', 'saved', 'close'])
  })
})
