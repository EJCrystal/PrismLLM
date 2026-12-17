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

describe('RedactionView request pagination and ordering', () => {
  let server, view, app, state, releaseFirst, lastListUrl, listUrls, handleRequests
  const stub = { render: () => null }

  async function loadComponent(path, children) {
    const loaded = (await server.ssrLoadModule('/src/components/' + path)).default
    const { descriptor } = parse(readFileSync(new URL('../src/components/' + path, import.meta.url), 'utf8'))
    return {
      ...loaded, ssrRender: undefined, render: compile(descriptor.template.content), components: children,
      setup(props, context) { return { ...loaded.setup(props, context), ...children } },
    }
  }

  async function mount() {
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp({
      ...view,
      setup(props, context) { state = view.setup(props, context); return state },
    })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(root)
    await settle(); await settle()
    return root
  }

  before(async () => {
    server = await createServer({
      root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, plugins: [vue()],
      optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom',
    })
    const CursorLoadMore = await loadComponent('CursorLoadMore.vue', { Icon: stub })
    view = await loadComponent('RedactionView.vue', { Icon: stub, RedactionSettingsModal: stub, CursorLoadMore })
  })

  beforeEach(() => {
    releaseFirst = null
    lastListUrl = null
    listUrls = []
    handleRequests = target => {
      const query = target.searchParams.get('q')
      if (query === 'first') return new Promise(resolve => { releaseFirst = () => resolve(response([row(1)])) })
      if (query === 'second') return response([row(2)])
      return response([row(0)])
    }
    globalThis.fetch = async (url) => {
      const target = new URL(String(url), 'http://localhost')
      if (target.pathname === '/admin/api/redaction/settings') return response(settings)
      if (target.pathname === '/admin/api/redaction/stats') return response(stats)
      if (target.pathname === '/admin/api/redaction/preview') return response({ maskedText: '', restoredText: '', hits: [], blocked: false })
      if (target.pathname === '/admin/api/redaction/requests') {
        lastListUrl = target
        listUrls.push(target)
        return handleRequests(target)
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

  it('shows 25 requests and fetches each older page only after a click', async () => {
    const records = Array.from({ length: 60 }, (_, index) => row(100 - index))
    let releaseMore
    handleRequests = target => {
      const beforeId = target.searchParams.get('beforeId')
      const page = records.filter(item => beforeId == null || item.id < Number(beforeId))
        .slice(0, Number(target.searchParams.get('limit')))
      if (beforeId === '76') return new Promise(resolve => { releaseMore = () => resolve(response(page)) })
      return response(page)
    }
    const root = await mount()
    assert.equal(listUrls.length, 1)
    assert.equal(lastListUrl.searchParams.get('limit'), '26')
    assert.equal(lastListUrl.searchParams.has('beforeId'), false)
    assert.equal(root.querySelectorAll('.request-item').length, 25)
    assert.match(root.querySelector('.cursor-pager-status').textContent, /已加载 25 条/)
    await settle()
    assert.equal(listUrls.length, 1, 'there should be no automatic page fetch')

    state.expandedRequestId.value = 100
    const button = root.querySelector('.cursor-pager button')
    button.click()
    button.click()
    await settle()
    assert.equal(listUrls.length, 2, 'repeated clicks should not start duplicate requests')
    assert.equal(lastListUrl.searchParams.get('beforeId'), '76')
    assert.equal(button.disabled, true)
    assert.equal(root.querySelectorAll('.request-item').length, 25, 'the first page should stay visible')

    releaseMore()
    await settle()
    assert.equal(root.querySelectorAll('.request-item').length, 50)
    assert.equal(state.expandedRequestId.value, 100)
    assert.equal(new Set(state.requests.value.map(item => item.id)).size, 50)
    assert.equal(listUrls.length, 2)

    root.querySelector('.cursor-pager button').click()
    await settle()
    assert.equal(lastListUrl.searchParams.get('beforeId'), '51')
    assert.equal(root.querySelectorAll('.request-item').length, 60)
    assert.equal(root.querySelector('.cursor-pager button'), null)
    assert.match(root.querySelector('.cursor-pager-status').textContent, /已到末尾/)
    assert.equal(listUrls.length, 3)
  })

  it('does not offer another page when the first page is short', async () => {
    const root = await mount()
    assert.equal(root.querySelectorAll('.request-item').length, 1)
    assert.equal(root.querySelector('.cursor-pager button'), null)
    assert.equal(listUrls.length, 1)
  })

  it('keeps loaded requests after a page error and allows retrying the same cursor', async () => {
    let attempts = 0
    handleRequests = target => {
      if (!target.searchParams.has('beforeId')) {
        return response(Array.from({ length: 26 }, (_, index) => row(100 - index)))
      }
      attempts += 1
      return attempts === 1
        ? response({ error: { code: 'page_failed', message: '本页加载失败' } }, 400)
        : response([row(50)])
    }
    const root = await mount()
    root.querySelector('.cursor-pager button').click()
    await settle()
    assert.equal(root.querySelectorAll('.request-item').length, 25)
    assert.equal(state.loadingMore.value, false)
    assert.equal(root.querySelector('.cursor-pager button').disabled, false)
    root.querySelector('.cursor-pager button').click()
    await settle()
    assert.deepEqual(listUrls.slice(1).map(target => target.searchParams.get('beforeId')), ['76', '76'])
    assert.equal(root.querySelectorAll('.request-item').length, 26)
    assert.equal(root.querySelector('.cursor-pager button'), null)
  })

  for (const change of ['search', 'model', 'client key', 'days', 'refresh', 'page size']) {
    it('resets the cursor and discards an in-flight older page after changing ' + change, async () => {
      let firstPage = true
      let releaseMore
      handleRequests = target => {
        if (target.searchParams.has('beforeId')) {
          return new Promise(resolve => { releaseMore = () => resolve(response([row(1)])) })
        }
        if (firstPage) {
          firstPage = false
          return response(Array.from({ length: 26 }, (_, index) => row(100 - index)))
        }
        return response([row(1000)])
      }
      const root = await mount()
      root.querySelector('.cursor-pager button').click()
      await settle()
      assert.equal(typeof releaseMore, 'function')
      if (change === 'search') state.searchQuery.value = 'second'
      if (change === 'model') state.modelFilter.value = 'another-model'
      if (change === 'client key') state.clientKeyFilter.value = '__unassigned_key__'
      if (change === 'days') state.days.value = 30
      if (change === 'refresh') root.querySelector('.list-filters button').click()
      if (change === 'page size') {
        const select = root.querySelector('.cursor-page-size select')
        select.value = '50'
        select.dispatchEvent(new Event('change', { bubbles: true }))
      }
      await delay(300); await settle()
      assert.equal(listUrls.length, 3)
      assert.equal(lastListUrl.searchParams.has('beforeId'), false)
      assert.equal(lastListUrl.searchParams.get('limit'), change === 'page size' ? '51' : '26')
      if (change === 'search') assert.equal(lastListUrl.searchParams.get('q'), 'second')
      if (change === 'model') assert.equal(lastListUrl.searchParams.get('model'), 'another-model')
      if (change === 'client key') assert.equal(lastListUrl.searchParams.get('clientKeyId'), '__unassigned_key__')
      if (change === 'days') assert.equal(lastListUrl.searchParams.get('days'), '30')
      assert.deepEqual(state.requests.value.map(item => item.id), [1000])
      releaseMore()
      await settle()
      assert.deepEqual(state.requests.value.map(item => item.id), [1000])
      assert.equal(state.listLoading.value, false)
      assert.equal(state.loadingMore.value, false)
    })
  }

  it('cancels an older page when switching tabs and starts fresh when returning', async () => {
    let releaseMore
    handleRequests = target => target.searchParams.has('beforeId')
      ? new Promise(resolve => { releaseMore = () => resolve(response([row(1)])) })
      : response(Array.from({ length: 26 }, (_, index) => row(100 - index)))
    const root = await mount()
    root.querySelector('.cursor-pager button').click()
    await settle()
    state.tab.value = 'values'
    await settle()
    releaseMore()
    await settle()
    assert.deepEqual(state.requests.value, [])
    assert.equal(root.querySelector('.cursor-pager'), null)
    state.tab.value = 'requests'
    await settle()
    assert.equal(lastListUrl.searchParams.has('beforeId'), false)
    assert.equal(root.querySelectorAll('.request-item').length, 25)
  })

  it('does not repeat a pending filter reload after a manual refresh', async () => {
    const root = await mount()
    state.searchQuery.value = 'second'
    await nextTick()
    root.querySelector('.list-filters button').click()
    await delay(300); await settle()
    assert.equal(listUrls.length, 2)
    assert.equal(lastListUrl.searchParams.get('q'), 'second')
    assert.deepEqual(state.requests.value.map(item => item.id), [2])
  })

  it('ignores a slower earlier list response after filters change again', async () => {
    await mount()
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
      const root = await mount()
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
