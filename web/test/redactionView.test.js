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
const { compile, createApp, h, nextTick, ssrContextKey } = await import('vue')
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
const row = (id, changes = {}) => ({
  id, requestId: 'req-' + id, createdAt: Date.now(), clientKeyId: null, clientKeyName: 'key', modelAlias: 'm',
  protocol: 'chat_completions', hitCount: 1, maskedCount: 1, warnedCount: 0, restoredCount: 0, unrecoveredCount: 0,
  blocked: false, kinds: { API_KEY: 1 }, hits: [], redactionComparisonAvailable: true, ...changes,
})
async function settle() { await nextTick(); await delay(30); await nextTick() }

describe('RedactionView request pagination and ordering', () => {
  let server, view, app, state, releaseFirst, lastListUrl, listUrls, handleRequests, previewPayload, valuesPayload
  let releaseComparison, holdComparison, comparisonPath, comparisonPayload
const stub = { render: () => null }
const FilterSelectStub = {
  props: ['label', 'modelValue', 'options'],
  emits: ['update:modelValue'],
  render() {
    return h(
      'select',
      {
        'aria-label': '按' + this.label + '筛选',
        value: this.modelValue,
        onChange: event => this.$emit('update:modelValue', event.target.value),
      },
      (this.options || []).map(option => h('option', { value: option.value }, option.label)),
    )
  },
}
  const comparisonStub = {
    props: ['comparison'],
    render() { return h('div', { class: 'comparison-stub' }, this.comparison.before + '|' + this.comparison.after) },
  }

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
    view = await loadComponent('RedactionView.vue', {
      Icon: stub,
      CopyButton: stub,
      ErrorState: stub,
      FilterSelect: FilterSelectStub,
      ProtocolIcon: stub,
      RedactionSettingsModal: stub,
      CursorLoadMore,
      RedactionBodyComparisonPanel: comparisonStub,
    })
  })

  beforeEach(() => {
    releaseFirst = null
    releaseComparison = null
    lastListUrl = null
    listUrls = []
    handleRequests = target => {
      const query = target.searchParams.get('q')
      if (query === 'first') return new Promise(resolve => { releaseFirst = () => resolve(response([row(1)])) })
      if (query === 'second') return response([row(2)])
      return response([row(0)])
    }
    holdComparison = false
    comparisonPath = null
    comparisonPayload = { before: 'key=secret', after: 'key={{API_KEY_x}}', expiresAt: Date.now() + 60_000 }
    previewPayload = { maskedText: '', restoredText: '', hits: [], blocked: false }
    valuesPayload = []
    settings.allowlist = []
    globalThis.fetch = async (url, init = {}) => {
      const target = new URL(String(url), 'http://localhost')
      const method = init.method || 'GET'
      if (target.pathname === '/admin/api/redaction/settings') {
        if (method === 'PUT') {
          const payload = JSON.parse(init.body)
          const updated = { ...settings, ...payload, updatedAt: Date.now() }
          settings.allowlist = [...updated.allowlist]
          return response(updated)
        }
        return response(settings)
      }
      if (target.pathname === '/admin/api/redaction/stats') return response(stats)
      if (target.pathname === '/admin/api/redaction/preview') return response(previewPayload)
      if (target.pathname === '/admin/api/redaction/requests') {
        lastListUrl = target
        listUrls.push(target)
        return handleRequests(target)
      }
      if (target.pathname === '/admin/api/redaction/values') return response(valuesPayload)
      if (target.pathname.startsWith('/admin/api/redaction/requests/') && target.pathname.endsWith('/comparison')) {
        comparisonPath = target.pathname
        if (holdComparison) return new Promise(resolve => { releaseComparison = () => resolve(response(comparisonPayload)) })
        return response(comparisonPayload)
      }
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

  it('keeps the expanded body comparison while appending older requests', async () => {
    const records = Array.from({ length: 30 }, (_, index) => row(100 - index))
    handleRequests = target => response(records
      .filter(item => !target.searchParams.has('beforeId') || item.id < Number(target.searchParams.get('beforeId')))
      .slice(0, Number(target.searchParams.get('limit'))))
    const root = await mount()
    state.toggleRequest(100)
    await nextTick()
    root.querySelector('.redaction-comparison button').click()
    await settle()
    assert.deepEqual(state.redactionComparison.value, comparisonPayload)

    root.querySelector('.cursor-pager button').click()
    await settle()

    assert.equal(state.requests.value.length, 30)
    assert.equal(state.expandedRequestId.value, 100)
    assert.deepEqual(state.redactionComparison.value, comparisonPayload)
    assert.ok(root.querySelector('.comparison-stub'))
  })

  it('keeps an in-flight body comparison valid while appending older requests', async () => {
    const records = Array.from({ length: 30 }, (_, index) => row(100 - index))
    handleRequests = target => response(records
      .filter(item => !target.searchParams.has('beforeId') || item.id < Number(target.searchParams.get('beforeId')))
      .slice(0, Number(target.searchParams.get('limit'))))
    holdComparison = true
    const root = await mount()
    state.toggleRequest(100)
    await nextTick()
    root.querySelector('.redaction-comparison button').click()
    await settle()
    assert.equal(typeof releaseComparison, 'function')

    root.querySelector('.cursor-pager button').click()
    await settle()
    releaseComparison()
    await settle()

    assert.equal(state.requests.value.length, 30)
    assert.equal(state.expandedRequestId.value, 100)
    assert.deepEqual(state.redactionComparison.value, comparisonPayload)
  })

  it('discards an in-flight body comparison after resetting pagination', async () => {
    holdComparison = true
    const root = await mount()
    state.toggleRequest(0)
    await nextTick()
    root.querySelector('.redaction-comparison button').click()
    await settle()
    assert.equal(typeof releaseComparison, 'function')

    state.setRequestPageSize(50)
    await settle()
    releaseComparison()
    await settle()

    assert.equal(lastListUrl.searchParams.get('limit'), '51')
    assert.equal(lastListUrl.searchParams.has('beforeId'), false)
    assert.equal(state.expandedRequestId.value, null)
    assert.equal(state.redactionComparison.value, null)
    assert.equal(root.querySelector('.comparison-stub'), null)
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
      if (change === 'refresh') root.querySelector('.list-refresh-btn').click()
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
    root.querySelector('.list-refresh-btn').click()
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
      assert.ok(state.clientKeySelectOptions.value.some(option => option.value === '__unassigned_key__'))
      const select = root.querySelector('select[aria-label="按调用方密钥筛选"]')
      assert.ok(Array.from(select.options).some(option => option.value === '__unassigned_key__'))
      state.clientKeyFilter.value = '__unassigned_key__'
      await delay(300); await nextTick()
      assert.equal(lastListUrl.searchParams.get('clientKeyId'), '__unassigned_key__')
    } finally {
      stats.byClientKey = []
    }
  })

  it('loads the before and after comparison from an expanded redaction request', async () => {
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp({
      ...view,
      setup(props, context) { state = view.setup(props, context); return state },
    })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(root)
    await settle(); await settle()

    state.requests.value = [row(1)]
    state.expandedRequestId.value = 1
    await nextTick()
    const button = root.querySelector('.redaction-comparison button')
    assert.ok(button)
    assert.match(button.textContent, /查看脱敏前后比对/)
    button.click()
    await settle()
    assert.equal(comparisonPath, '/admin/api/redaction/requests/1/comparison')
    assert.deepEqual(state.redactionComparison.value, comparisonPayload)
    assert.match(root.querySelector('.comparison-stub').textContent, /key=secret\|key=\{\{API_KEY_x\}\}/)
  })

  it('explains when the comparison is no longer available', async () => {
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp({
      ...view,
      setup(props, context) { state = view.setup(props, context); return state },
    })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(root)
    await settle(); await settle()

    state.requests.value = [row(2, { redactionComparisonAvailable: false })]
    state.expandedRequestId.value = 2
    await nextTick()
    assert.equal(root.querySelector('.redaction-comparison'), null)
    assert.match(root.querySelector('.request-detail').textContent, /脱敏前后比对已过期或不可用/)
  })

  it('ignores an in-flight comparison after switching requests', async () => {
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp({
      ...view,
      setup(props, context) { state = view.setup(props, context); return state },
    })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(root)
    await settle(); await settle()

    holdComparison = true
    state.requests.value = [row(1), row(2)]
    state.expandedRequestId.value = 1
    await nextTick()
    root.querySelector('.redaction-comparison button').click()
    await settle()
    assert.equal(typeof releaseComparison, 'function')
    state.toggleRequest(2)
    await nextTick()
    releaseComparison()
    await settle()
    assert.equal(state.expandedRequestId.value, 2)
    assert.equal(state.redactionComparison.value, null)
    assert.equal(root.querySelector('.comparison-stub'), null)
  })

  it('one-click whitelists matched preview values and historical placeholders', async () => {
    previewPayload = {
      maskedText: 'mail={{EMAIL_abcd2345}}',
      restoredText: 'mail=alice@acme-corp.cn',
      hits: [{ kind: 'EMAIL', placeholder: '{{EMAIL_abcd2345}}', action: 'mask', count: 1, values: ['alice@acme-corp.cn'] }],
      blocked: false,
    }
    valuesPayload = [{ placeholder: '{{SECRET_qrst2345}}', kind: 'SECRET', count: 3, restoredCount: 2, lastSeenAt: Date.now() }]

    const root = await mount()
    const previewAllowBtn = root.querySelector('.preview-hits .allowlist-chip')
    assert.ok(previewAllowBtn)
    previewAllowBtn.click()
    await settle(); await settle()
    assert.deepEqual(settings.allowlist, ['alice@acme-corp.cn'])
    assert.match(previewAllowBtn.textContent, /已加白/)

    state.requests.value = [row(1, { hits: [{ placeholder: '{{API_KEY_abcd2345}}', kind: 'API_KEY', action: 'mask', requestCount: 1, restoredCount: 1 }] })]
    state.expandedRequestId.value = 1
    await nextTick()
    const detailBtn = root.querySelector('.detail-hit .allowlist-chip')
    assert.ok(detailBtn)
    detailBtn.click()
    await settle()
    assert.deepEqual(settings.allowlist, ['alice@acme-corp.cn', '{{API_KEY_abcd2345}}'])
    assert.match(detailBtn.textContent, /已加白/)

    const valuesTab = [...root.querySelectorAll('.list-tabs button')].find(btn => btn.textContent.trim() === '按值')
    valuesTab.click()
    await settle(); await settle()
    const valueBtn = root.querySelector('.value-row .allowlist-chip')
    assert.ok(valueBtn)
    valueBtn.click()
    await settle()
    assert.deepEqual(settings.allowlist, ['alice@acme-corp.cn', '{{API_KEY_abcd2345}}', '{{SECRET_qrst2345}}'])
  })

  it('supports hourly chart view for 1 day, json preview mode, and value pagination/sorting', async () => {
    stats.hourly = [{ bucketStart: new Date(new Date().getFullYear(), new Date().getMonth(), new Date().getDate(), new Date().getHours()).getTime(), requests: 2, maskedCount: 3, warnedCount: 1, blockedRequests: 0 }]
    stats.availableModels = ['model-a', 'model-b']
    stats.availableClientKeys = [{ id: 'ck-1', name: 'Key One', requests: 2, maskedCount: 3 }]
    let lastPreviewBody = null
    let lastValuesUrl = null
    const origFetch = globalThis.fetch
    globalThis.fetch = async (url, init = {}) => {
      const target = new URL(String(url), 'http://localhost')
      if (target.pathname === '/admin/api/redaction/preview') {
        lastPreviewBody = JSON.parse(init.body)
        return response({ maskedText: '{"ok":true}', restoredText: '{"ok":true}', hits: [], blocked: false, unrecoveredPlaceholders: [] })
      }
      if (target.pathname === '/admin/api/redaction/values') {
        lastValuesUrl = target
        return response(Array.from({ length: 26 }, (_, i) => ({
          placeholder: `{{API_KEY_val${String(i).padStart(5, 'a')}}}`,
          kind: 'API_KEY',
          count: 30 - i,
          restoredCount: 1,
          lastSeenAt: Date.now(),
          requestCount: 2,
          unrecoveredRequests: 0,
        })))
      }
      return origFetch(url, init)
    }
    try {
      const root = await mount()
      state.days.value = 1
      await settle()
      assert.equal(root.querySelectorAll('.daily-bar').length, 24)
      assert.equal(state.modelSelectOptions.value.length, 3)

      state.previewMode.value = 'json'
      await settle()
      assert.equal(lastPreviewBody.mode, 'json')

      state.tab.value = 'values'
      await settle()
      assert.equal(root.querySelectorAll('.value-row').length, 25)
      assert.equal(lastValuesUrl.searchParams.get('limit'), '26')
      assert.ok(root.querySelector('.cursor-pager button'))
    } finally {
      stats.hourly = []
      stats.availableModels = []
      stats.availableClientKeys = []
      globalThis.fetch = origFetch
    }
  })

  it('advances value pagination offset by raw page size, cancels stale preview on mode switch, reloads on bucket clear, and keeps undo non-destructive', async () => {
    let valuePage = 0
    const valueOffsets = []
    let releaseTextPreview = null
    const previewModes = []
    const origFetch = globalThis.fetch
    globalThis.fetch = async (url, init = {}) => {
      const target = new URL(String(url), 'http://localhost')
      if (target.pathname === '/admin/api/redaction/values') {
        valueOffsets.push(Number(target.searchParams.get('offset') || '0'))
        valuePage += 1
        if (valuePage === 1) {
          return response(Array.from({ length: 26 }, (_, i) => ({
            placeholder: `{{API_KEY_dup${String(i).padStart(5, 'a')}}}`,
            kind: 'API_KEY', count: 100 - i, restoredCount: 0, lastSeenAt: Date.now(), requestCount: 1, unrecoveredRequests: 1,
          })))
        }
        return response(Array.from({ length: 25 }, (_, i) => ({
          placeholder: `{{API_KEY_dup${String(i).padStart(5, 'a')}}}`,
          kind: 'API_KEY', count: 100 - i, restoredCount: 0, lastSeenAt: Date.now(), requestCount: 1, unrecoveredRequests: 1,
        })))
      }
      if (target.pathname === '/admin/api/redaction/preview') {
        const body = JSON.parse(init.body)
        previewModes.push(body.mode)
        if (body.mode === 'text' && !releaseTextPreview) {
          return new Promise(resolve => {
            releaseTextPreview = () => resolve(response({ maskedText: 'STALE_TEXT', restoredText: 'STALE_TEXT', hits: [], blocked: false }))
          })
        }
        if (body.mode === 'json') {
          return response({ maskedText: '{"fresh":true}', restoredText: '{"fresh":true}', hits: [], blocked: false })
        }
      }
      return origFetch(url, init)
    }
    try {
      const root = await mount()
      // Mode switch aborts stale in-flight preview and runs json preview.
      state.previewMode.value = 'json'
      await settle()
      releaseTextPreview?.()
      await settle()
      assert.equal(state.previewResult.value?.maskedText, '{"fresh":true}')
      assert.ok(previewModes.includes('json'))

      // Value offset advances by raw 25 rows even when all rows are duplicates.
      state.tab.value = 'values'
      await settle()
      root.querySelector('.cursor-pager button').click()
      await settle()
      assert.deepEqual(valueOffsets, [0, 25])
      assert.equal(state.valuesOffset.value, 50)

      // Clear filters reloads requests when only activeTimeBucket was set.
      state.tab.value = 'requests'
      await settle()
      const beforeCount = listUrls.length
      state.activeTimeBucket.value = { label: '1/1', from: 1, to: 2 }
      await delay(300); await settle()
      const afterSetCount = listUrls.length
      assert.ok(afterSetCount > beforeCount)
      state.clearFilters()
      await delay(300); await settle()
      assert.ok(listUrls.length > afterSetCount)

      // Undo does not re-add an entry already removed externally.
      settings.allowlist = []
      state.lastAllowlistedSample.value = 'alice@acme-corp.cn'
      await state.undoAllowlistSample('alice@acme-corp.cn')
      assert.deepEqual(settings.allowlist, [])
      assert.equal(state.lastAllowlistedSample.value, null)
    } finally {
      globalThis.fetch = origFetch
    }
  })

  it('loads and toggles compact per-hit before/after comparison even when full body comparison is unavailable', async () => {
    const requestedUrls = []
    const origFetch = globalThis.fetch
    globalThis.fetch = async (url, init = {}) => {
      const target = new URL(String(url), 'http://localhost')
      if (target.pathname === '/admin/api/redaction/requests/7/hit-comparison') {
        requestedUrls.push(target)
        return response({
          placeholder: target.searchParams.get('placeholder'),
          kind: 'EMAIL',
          values: [{ before: 'alice@acme-corp.cn', truncated: false }],
          expiresAt: Date.now() + 60_000,
        })
      }
      return origFetch(url, init)
    }
    try {
      const root = await mount()
      state.requests.value = [row(7, {
        redactionComparisonAvailable: false,
        hits: [{
          placeholder: '{{EMAIL_ilwxlwzi}}',
          kind: 'EMAIL',
          action: 'mask',
          requestCount: 3,
          restoredCount: 0,
          comparisonAvailable: true,
        }],
      })]
      state.expandedRequestId.value = 7
      await nextTick()

      assert.match(root.querySelector('.request-detail').textContent, /完整正文比对不可用.*查看对比/)
      const btn = root.querySelector('.hit-compare-chip')
      assert.ok(btn)
      assert.match(btn.textContent, /查看对比/)
      btn.click()
      await settle()

      assert.equal(requestedUrls.length, 1)
      assert.equal(requestedUrls[0].searchParams.get('placeholder'), '{{EMAIL_ilwxlwzi}}')
      assert.ok(root.querySelector('.hit-compare-panel').textContent.includes('alice@acme-corp.cn'))
      assert.match(root.querySelector('.hit-compare-panel').textContent, /\{\{EMAIL_ilwxlwzi\}\}/)
      assert.match(btn.textContent, /收起对比/)

      btn.click()
      await nextTick()
      assert.equal(root.querySelector('.hit-compare-panel'), null)
      assert.match(btn.textContent, /查看对比/)
    } finally {
      globalThis.fetch = origFetch
    }
  })

  it('keeps hit comparison collapsed when closed while loading, guards monotonic generations across row reopen, and updates TTL reactively', async () => {
    let callIndex = 0
    let resolveFirst = null
    let rejectFirst = null
    let resolveSecond = null
    const now = Date.now()
    const origFetch = globalThis.fetch
    globalThis.fetch = async (url, init = {}) => {
      const target = new URL(String(url), 'http://localhost')
      if (target.pathname === '/admin/api/redaction/requests/8/hit-comparison') {
        callIndex += 1
        const idx = callIndex
        return new Promise((resolve, reject) => {
          if (idx === 1) {
            resolveFirst = () => resolve(response({
              placeholder: '{{EMAIL_seq12345}}',
              kind: 'EMAIL',
              values: [{ before: 'first@acme-corp.cn', truncated: false }],
              expiresAt: now + 120_000,
            }))
          } else if (idx === 2) {
            rejectFirst = () => reject(new Error('stale failure'))
          } else if (idx === 3) {
            resolveSecond = () => resolve(response({
              placeholder: '{{EMAIL_seq12345}}',
              kind: 'EMAIL',
              values: [{ before: 'fresh@acme-corp.cn', truncated: false }],
              expiresAt: now + 120_000,
            }))
          }
        })
      }
      return origFetch(url, init)
    }
    try {
      const root = await mount()
      state.requests.value = [row(8, {
        redactionComparisonAvailable: false,
        hits: [{
          placeholder: '{{EMAIL_seq12345}}',
          kind: 'EMAIL',
          action: 'mask',
          requestCount: 1,
          restoredCount: 0,
          comparisonAvailable: true,
        }],
      })]
      state.expandedRequestId.value = 8
      await nextTick()

      // Closing while loading must not re-open the panel when the response arrives.
      const btn = root.querySelector('.hit-compare-chip')
      btn.click()
      await nextTick()
      btn.click()
      await nextTick()
      assert.equal(root.querySelector('.hit-compare-panel'), null)
      resolveFirst()
      await settle()
      assert.equal(root.querySelector('.hit-compare-panel'), null)
      assert.match(btn.textContent, /查看对比/)

      // Opening again shows the cached value and updates TTL when the reactive clock ticks.
      btn.click()
      await nextTick()
      assert.ok(root.querySelector('.hit-compare-panel').textContent.includes('first@acme-corp.cn'))
      state.hitComparisonNowTick.value = now + 90_000
      await nextTick()
      assert.match(root.querySelector('.hit-compare-ttl').textContent, /剩余 30 秒/)

      // Collapsing and re-expanding the same row must not reuse generation 1.
      state.toggleRequest(8)
      await nextTick()
      state.toggleRequest(8)
      await nextTick()
      root.querySelector('.hit-compare-chip').click()
      await nextTick()
      state.toggleRequest(8)
      await nextTick()
      state.toggleRequest(8)
      await nextTick()
      root.querySelector('.hit-compare-chip').click()
      await nextTick()
      resolveSecond()
      await settle()
      rejectFirst()
      await settle()
      assert.ok(root.querySelector('.hit-compare-panel').textContent.includes('fresh@acme-corp.cn'))
      assert.doesNotMatch(root.querySelector('.hit-compare-panel').textContent, /stale failure/)
    } finally {
      globalThis.fetch = origFetch
    }
  })
})

describe('redactionHelpers RE2 validation', () => {
  it('accepts named capture groups, character classes, and escaped digits while rejecting lookarounds and backreferences', async () => {
    const { hasUnsupportedRe2Syntax } = await import('../src/utils/redactionHelpers')
    assert.equal(hasUnsupportedRe2Syntax('token-(?<value>abc)'), false)
    assert.equal(hasUnsupportedRe2Syntax('token-(?P<value>abc)'), false)
    assert.equal(hasUnsupportedRe2Syntax('token-[(?=]'), false)
    assert.equal(hasUnsupportedRe2Syntax('token-\\\\1'), false)
    assert.equal(hasUnsupportedRe2Syntax('token-\\Q(?=abc)\\E'), false)
    assert.equal(hasUnsupportedRe2Syntax('token-\\141'), false)
    assert.equal(hasUnsupportedRe2Syntax('token-(?=abc)'), true)
    assert.equal(hasUnsupportedRe2Syntax('token-(?!abc)'), true)
    assert.equal(hasUnsupportedRe2Syntax('token-(?<=abc)'), true)
    assert.equal(hasUnsupportedRe2Syntax('token-(?<!abc)'), true)
    assert.equal(hasUnsupportedRe2Syntax('(abc)\\1'), true)
  })
})
