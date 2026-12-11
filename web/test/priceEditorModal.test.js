import { after, afterEach, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })
for (const key of ['window', 'document', 'navigator', 'Document', 'HTMLElement', 'Element', 'Node', 'SVGElement', 'Event']) {
  Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true })
}
const { compile, createApp, h, nextTick, ref, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const originalFetch = globalThis.fetch
async function settle() { await nextTick(); await delay(25); await nextTick() }
const modelIds = () => [...document.querySelectorAll('.model-option-copy code')].map(element => element.textContent)

describe('计费弹窗的 API 渠道模型范围', () => {
  let server, modal, app, currentChannel, calls

  before(async () => {
    server = await createServer({ root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    const loaded = (await server.ssrLoadModule('/src/components/PriceEditorModal.vue')).default
    const { descriptor } = parse(readFileSync(new URL('../src/components/PriceEditorModal.vue', import.meta.url), 'utf8'))
    const children = {
      Modal: { props: ['title'], setup(_, { slots }) { return () => h('section', [slots.default?.(), h('footer', slots.footer?.())]) } },
      PriceFields: { props: ['form'], render: () => null },
      Icon: { props: ['name', 'size'], render: () => null },
    }
    modal = {
      ...loaded, ssrRender: undefined, render: compile(descriptor.template.content), components: children,
      setup(props, context) { return { ...loaded.setup(props, context), ...children } },
    }
  })

  beforeEach(() => {
    calls = []
    globalThis.fetch = async (url, options = {}) => {
      calls.push({ url, method: options.method || 'GET' })
      return new Response(JSON.stringify({ data: [{ id: 'allowed-a', authorized: true }] }), { status: 200 })
    }
  })
  afterEach(() => { app?.unmount(); app = null; document.body.innerHTML = ''; globalThis.fetch = originalFetch })
  after(async () => { await server?.close(); dom.window.close() })

  async function mount(channel, prices = []) {
    currentChannel = ref(channel)
    const host = document.createElement('div')
    document.body.appendChild(host)
    app = createApp({ render: () => h(modal, { channels: [currentChannel.value], prices }) })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(host)
    await settle()
  }

  it('自定义 API 仍执行原有的上游发现并保留配置中缺失于发现结果的模型', async () => {
    await mount({ id: 'custom', name: '自定义 API', models: ['allowed-a', 'configured-only'], modelMappings: [] })
    assert.deepEqual(modelIds(), ['allowed-a', 'configured-only'])
    assert.deepEqual(calls, [{ url: '/admin/api/channels/custom/models', method: 'GET' }])
  })
})
