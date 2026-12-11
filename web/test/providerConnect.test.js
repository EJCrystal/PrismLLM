import { after, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { readFileSync } from 'node:fs'

describe('接入 API 提供商', () => {
  let server, component
  before(async () => {
    server = await createServer({ configFile: false, envFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
  })
  after(async () => { await server?.close() })

  it('直接打开 API 渠道新建表单，不再选择订阅平台', async () => {
    let state
    await renderToString(createSSRApp({ ...component, setup(props, context) { state = component.setup(props, context); return state } }))
    assert.equal(state.showForm.value, false)
    state.openCreate()
    assert.equal(state.showForm.value, true)
    assert.equal(state.canLeave(), true)
    const source = readFileSync(new URL('../src/components/ChannelsView.vue', import.meta.url), 'utf8')
    assert.ok(source.includes('@click='+String.fromCharCode(34)+'openCreate'+String.fromCharCode(34)))
    assert.equal(source.includes('OAuth'), false)
    assert.equal(source.includes('官方订阅'), false)
  })
})
