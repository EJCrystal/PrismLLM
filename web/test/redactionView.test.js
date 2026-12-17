import { after, afterEach, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost', pretendToBeVisual: true })
for (const key of ['window', 'document', 'Document', 'navigator', 'HTMLElement', 'HTMLButtonElement', 'HTMLInputElement', 'HTMLSelectElement', 'HTMLTextAreaElement', 'HTMLOptionElement', 'Element', 'Node', 'SVGElement', 'Event', 'CustomEvent', 'MutationObserver', 'AbortController']) {
  Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true })
}
globalThis.getComputedStyle = dom.window.getComputedStyle.bind(dom.window)
globalThis.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window)
globalThis.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window)
const { compile, createApp, nextTick, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const originalFetch = globalThis.fetch
const response = (body, status = 200) => new Response(JSON.stringify(body), { status })
const settings = {
  enabled: false, secretsEnabled: true, personalEnabled: false, categories: {}, action: 'mask', actions: {},
  customWords: [], customWordsCaseInsensitive: true, customWordsWhole: false, allowlist: [], rules: [], updatedAt: 0,
  kinds: [], categoryOptions: [],
}
const stats = {
  from: Date.now() - 7 * 86_400_000, to: Date.now(), days: 7, requests: 0, maskedCount: 0, warnedCount: 0,
  distinctValues: 0, restoredCount: 0, unrecoveredCount: 0, blockedRequests: 0,
  byKind: [], byModel: [], byClientKey: [], daily: [], topValues: [],
}
const row = id => ({
  id, requestId: 'req-' + id, createdAt: Date.now(), clientKeyId: null, clientKeyName: 'key', modelAlias: 'm',
  protocol: 'chat_completions', hitCount: 1, maskedCount: 1, warnedCount: 0, restoredCount: 0, unrecoveredCount: 0,
  blocked: false, kinds: { API_KEY: 1 }, hits: [],
})
async function settle() { await nextTick(); await delay(30); await nextTick() }

describe('RedactionView list request ordering', () => {
  let server, view, app, state, releaseFirst, lastListUrl
  const stub = { render: () => null }

  before(async () => {
    server = await createServer({
      root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, plugins: [vue()],
      optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom',
    })
    const loaded = (await server.ssrLoadModule('/src/components/RedactionView.vue')).default
    const { descriptor } = parse(readFileSync(new URL('../src/components/RedactionView.vue', import.meta.url), 'utf8'))
    const children = { Icon: stub, RedactionSettingsModal: stub }
    view = {
      ...loaded, ssrRender: undefined, render: compile(descriptor.template.content), components: children,
      setup(props, context) { return { ...loaded.setup(props, context), ...children } },
    }
  })

  beforeEach(() => {
    releaseFirst = null
    lastListUrl = null
    globalThis.fetch = async (url) => {
      const target = new URL(String(url), 'http://localhost')
      if (target.pathname === '/admin/api/redaction/settings') return response(settings)
      if (target.pathname === '/admin/api/redaction/stats') return response(stats)
      if (target.pathname === '/admin/api/redaction/preview') return response({ maskedText: '', restoredText: '', hits: [], blocked: false })
      if (target.pathname === '/admin/api/redaction/requests') {
        lastListUrl = target
        const q = target.searchParams.get('q')
        if (q === 'first') return new Promise(resolve => { releaseFirst = () => resolve(response([row(1)])) })
        if (q === 'second') return response([row(2)])
        return response([row(0)])
      }
      if (target.pathname === '/admin/api/redaction/values') return response([])
      assert.fail('Unexpected API request: ' + target.pathname)
    }
  })

  afterEach(async () => {
    app?.unmount(); app = null; state = null
    await settle()
    document.body.innerHTML = ''
  })

  after(async () => {
    globalThis.fetch = originalFetch
    await server.close()
    dom.window.close()
  })

  it('ignores a slower earlier list response after filters change again', async () => {
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp({
      ...view,
      setup(props, context) { state = view.setup(props, context); return state },
    })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(root)
    await settle(); await settle()
    assert.deepEqual(state.requests.value.map(item => item.id), [0])

    state.searchQuery.value = 'first'
    await delay(300); await nextTick()
    assert.equal(typeof releaseFirst, 'function', 'first filtered request should be in flight')

    state.searchQuery.value = 'second'
    await delay(300); await nextTick()
    assert.deepEqual(state.requests.value.map(item => item.id), [2])

    releaseFirst()
    await settle(); await settle()
    assert.deepEqual(state.requests.value.map(item => item.id), [2])
    assert.equal(state.listLoading.value, false)
  })

  it('maps an unlinked client key group to an explicit filter value', async () => {
    stats.byClientKey = [{ id: null, name: '未知密钥', requests: 1, maskedCount: 1 }]
    try {
      const root = document.createElement('div')
      document.body.appendChild(root)
      app = createApp({
        ...view,
        setup(props, context) { state = view.setup(props, context); return state },
      })
      app.provide(ssrContextKey, { modules: new Set() })
      app.mount(root)
      await settle(); await settle()
      assert.equal(state.clientKeyOptions.value[0].id, '__unassigned_key__')
      const select = root.querySelector('select[aria-label="按调用方密钥筛选"]')
      assert.ok(Array.from(select.options).some(option => option.value === '__unassigned_key__'))
      state.clientKeyFilter.value = '__unassigned_key__'
      await delay(300); await nextTick()
      assert.equal(lastListUrl.searchParams.get('clientKeyId'), '__unassigned_key__')
    } finally {
      stats.byClientKey = []
    }
  })
})
