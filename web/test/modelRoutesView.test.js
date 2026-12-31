import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'http://127.0.0.1/', pretendToBeVisual: true })
for (const name of ['window', 'document', 'Document', 'Node', 'Element', 'HTMLElement', 'HTMLButtonElement', 'HTMLInputElement', 'HTMLSelectElement', 'SVGElement', 'MutationObserver', 'Event', 'MouseEvent', 'KeyboardEvent', 'CustomEvent']) globalThis[name] = dom.window[name]
globalThis.getComputedStyle = dom.window.getComputedStyle.bind(dom.window)
globalThis.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window)
globalThis.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window)
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} }
dom.window.scrollTo = () => {}
const originalFetch = globalThis.fetch
const { createApp, h, nextTick, ref, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { compile: compileTemplate } = await import('@vue/compiler-dom')
const { transform } = await import('esbuild')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const runtime = await import('vue')

const modelA = 'vendor/model-a'
const modelB = 'vendor/model-b'
const credential = (channelId, credentialId, channelName, selectable = true, reason = null) => ({
  channelId, credentialType: 'static', credentialId, channelName, credentialName: credentialId,
  upstreamModels: ['upstream-' + credentialId], protocols: ['responses'], selectable, reason,
  routeWeight: 100, routeDisabled: false,
})
const first = credential('channel-a', 'key-a', '渠道 A')
const unavailable = credential('channel-b', 'key-b', '渠道 B', false, 'credential_disabled')
const second = credential('channel-c', 'key-c', '渠道 C')
const clone = value => structuredClone(value)
function deferred() {
  let resolve
  let reject
  const promise = new Promise((accept, fail) => { resolve = accept; reject = fail })
  return { promise, resolve, reject }
}
const makeFixture = () => ({
  list: [
    { modelId: modelA, pinnedChannelId: null, preferredChannelIds: [], availableCount: 2, totalCount: 3, revision: 0 },
    { modelId: modelB, pinnedChannelId: null, preferredChannelIds: [], availableCount: 0, totalCount: 0, revision: 0 },
  ],
  details: new Map([
    [modelA, { modelId: modelA, revision: 0, effectiveRevision: 23, pinnedChannelId: null, preferredChannelIds: [], availableCredentials: [clone(first), clone(unavailable), clone(second)] }],
    [modelB, { modelId: modelB, revision: 0, effectiveRevision: 29, pinnedChannelId: null, preferredChannelIds: [], availableCredentials: [] }],
  ]),
  requests: [],
  pinWrites: [],
  policyWrites: [],
  listOverride: null,
  detailOverrides: new Map(),
  afterPinWrite: null,
  afterConflict: null,
  policySaveWait: null,
  confirmResult: true,
  forceConflict: false,
})
function createFetch(fixture) {
  return async (input, init = {}) => {
    const url = new URL(String(input), window.location.origin)
    const method = init.method || 'GET'
    const request = { method, path: url.pathname + url.search, body: init.body ? JSON.parse(init.body) : null }
    fixture.requests.push(request)
    if (url.pathname === '/admin/api/model-routes' && method === 'GET') {
      const query = (url.searchParams.get('q') || '').toLowerCase()
      if (fixture.listOverride) {
        const response = await fixture.listOverride({ query, offset: Number(url.searchParams.get('offset') || 0), request })
        if (response) return response
      }
      const items = fixture.list.filter(item => item.modelId.toLowerCase().includes(query))
      const offset = Number(url.searchParams.get('offset') || 0)
      const limit = Number(url.searchParams.get('limit') || 100)
      return new Response(JSON.stringify({ items: items.slice(offset, offset + limit), total: items.length, offset, limit }))
    }
    if (url.pathname === '/admin/api/model-routes/detail' && method === 'GET') {
      const modelId = url.searchParams.get('modelId')
      if (fixture.detailOverrides.has(modelId)) {
        const response = await fixture.detailOverrides.get(modelId)()
        if (response) return response
      }
      const detail = fixture.details.get(modelId)
      return detail ? new Response(JSON.stringify(clone(detail))) : new Response('{}', { status: 404 })
    }
    if (url.pathname === '/admin/api/model-routes' && method === 'PUT') {
      fixture.pinWrites.push(request.body)
      if (fixture.pinSaveWait) await fixture.pinSaveWait
      if (fixture.invalidTarget) {
        fixture.invalidTarget = false
        return new Response(JSON.stringify({ error: { code: 'invalid_model_route_pin', message: '密钥不可用' } }), { status: 400 })
      }
      if (fixture.forceConflict) {
        fixture.forceConflict = false
        const current = fixture.details.get(request.body.modelId)
        fixture.details.set(request.body.modelId, { ...current, pinnedChannelId: 'channel-a', preferredChannelIds: ['channel-a'], revision: current.revision + 1 })
        fixture.afterConflict?.(request.body.modelId)
        return new Response(JSON.stringify({ error: { code: 'model_route_pin_revision_changed', message: '版本已变更' } }), { status: 409 })
      }
      const detail = fixture.details.get(request.body.modelId)
      const { preferredTargets } = request.body
      const preferredChannelIds = [...new Set(preferredTargets.map(target => target.channelId))]
      const pinnedChannelId = preferredChannelIds[0] ?? null
      const updated = { ...detail, pinnedChannelId, preferredChannelIds, preferredTargets, revision: detail.revision + 1 }
      fixture.details.set(request.body.modelId, updated)
      fixture.list = fixture.list.map(item => item.modelId === updated.modelId
        ? { ...item, pinnedChannelId: updated.pinnedChannelId, preferredChannelIds: updated.preferredChannelIds, revision: updated.revision }
        : item)
      fixture.afterPinWrite?.(request.body, updated)
      return new Response(JSON.stringify(clone(updated)))
    }
    if (url.pathname === '/admin/api/model-routes/credential-policy' && method === 'PUT') {
      fixture.policyWrites.push(request.body)
      if (fixture.policySaveWait) await fixture.policySaveWait
      const detail = fixture.details.get(request.body.modelId)
      const availableCredentials = detail.availableCredentials.map(item => {
        if (item.channelId !== request.body.channelId || item.credentialId !== request.body.credentialId) return item
        const routeDisabled = Boolean(request.body.disabled)
        return {
          ...item,
          routeWeight: request.body.weight,
          routeDisabled,
          selectable: routeDisabled ? false : true,
          reason: routeDisabled ? 'route_disabled' : null,
        }
      })
      const updated = { ...detail, availableCredentials, revision: detail.revision + 1 }
      fixture.details.set(request.body.modelId, updated)
      fixture.list = fixture.list.map(item => item.modelId === updated.modelId
        ? {
            ...item,
            availableCount: availableCredentials.filter(entry => entry.selectable && !entry.routeDisabled).length,
            totalCount: availableCredentials.length,
            revision: updated.revision,
          }
        : item)
      return new Response(JSON.stringify(clone(updated)))
    }
    throw new Error('Unexpected synthetic request ' + method + ' ' + url.pathname)
  }
}
async function loadClientComponent(server, name, components = {}) {
  const component = (await server.ssrLoadModule('/src/components/' + name + '.vue')).default
  const { descriptor } = parse(readFileSync(new URL('../src/components/' + name + '.vue', import.meta.url), 'utf8'))
  const compiled = compileTemplate(descriptor.template.content, { mode: 'function', prefixIdentifiers: true, expressionPlugins: ['typescript'] })
  const { code } = await transform(compiled.code, { loader: 'ts' })
  return { ...component, ssrRender: undefined, render: new Function('Vue', code)(runtime), components, setup(props, context) { return { ...component.setup(props, context), ...components } } }
}
async function settle() { await nextTick(); await delay(35); await nextTick() }
const text = node => node?.textContent.replace(/\s+/g, ' ').trim()

describe('ModelRoutesView automatically generated pools', () => {
  let server
  let component
  let app
  let viewRef
  let host
  let fixture
  const originalConfirm = window.confirm
  let confirmations
  const beforeUnloadPrevented = () => {
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    return event.defaultPrevented
  }
  const button = label => {
    const found = [...host.querySelectorAll('button')].find(node => text(node) === label)
    assert.ok(found, 'Expected button ' + label)
    return found
  }
  async function mount(initialFixture = makeFixture(), props = {}) {
    fixture = initialFixture
    confirmations = []
    window.confirm = message => {
      confirmations.push(message)
      return fixture.confirmResult
    }
    globalThis.fetch = window.fetch = createFetch(fixture)
    host = document.createElement('div')
    document.body.append(host)
    viewRef = ref(null)
    app = createApp({ render: () => h(component, { ref: viewRef, ...props }) })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(host)
    await settle()
  }
  before(async () => {
    server = await createServer({ root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false, cacheDir: join(tmpdir(), 'prism-model-routes-tests'), plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false, proxy: {} }, appType: 'custom' })
    const icon = await loadClientComponent(server, 'Icon')
    component = await loadClientComponent(server, 'ModelRoutesView', { Icon: icon })
  })
  afterEach(async () => {
    app?.unmount(); app = null
    await settle()
    host?.remove(); host = null
    globalThis.fetch = window.fetch = originalFetch
    window.confirm = originalConfirm
  })
  after(async () => { await server?.close(); dom.window.close() })

  it('shows the automatically built model pool and only offers usable channels for pinning', async () => {
    await mount()
    assert.equal(host.querySelectorAll('.route-model-item').length, 2)
    assert.match(text(host.querySelector('.route-model-detail')), /自动密钥池/)
    assert.equal(host.querySelectorAll('.route-credential').length, 3)
    assert.match(text(host.querySelector('.route-credential.unavailable')), /密钥已停用/)
    const options = [...host.querySelector('select[aria-label="第一顺位"]').options].map(option => [option.value, text(option)])
    assert.deepEqual(options.map(([, label]) => label), ['自动评分', 'key-a · 渠道 A', 'key-c · 渠道 C', '渠道 A · 整个渠道', '渠道 C · 整个渠道'])
    assert.equal(host.querySelector('.route-rules-trigger'), null)
    assert.equal(host.querySelector('main'), null)
    assert.ok(host.querySelector('section.route-model-detail[aria-label="模型路由详情"]'))
    assert.equal(fixture.requests.filter(request => request.path.startsWith('/admin/api/model-route-rules')).length, 0)
  })

  it('saves and clears the pinned channel without persisting a candidate list', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    button('保存顺序').click()
    await settle()
    assert.deepEqual(fixture.pinWrites[0], {
      modelId: modelA,
      preferredTargets: [{ channelId: 'channel-c' }],
      expectedRevision: 0,
    })
    assert.equal(fixture.details.get(modelA).revision, 1)
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
    assert.match(text(host.querySelector('[role="status"]')), /首选顺序已保存/)

    select.value = ''
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    button('保存顺序').click()
    await settle()
    assert.deepEqual(fixture.pinWrites[1].preferredTargets, [])
    assert.equal(fixture.pinWrites[1].expectedRevision, 1)
  })

  it('warns on browser unload only while a pin draft is unsaved', async () => {
    await mount()
    assert.equal(beforeUnloadPrevented(), false)
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    assert.equal(beforeUnloadPrevented(), true)
    select.value = ''
    select.dispatchEvent(new Event('change', { bubbles: true }))
    assert.equal(beforeUnloadPrevented(), false)
    select.value = 'channel-a'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    assert.equal(beforeUnloadPrevented(), true)
    app.unmount(); app = null
    assert.equal(beforeUnloadPrevented(), false)
  })

  it('explains that an empty pool is fixed through channel model grants', async () => {
    await mount()
    host.querySelectorAll('.route-model-item')[1].click()
    await settle()
    assert.equal(host.querySelectorAll('.route-credential').length, 0)
    assert.match(text(host.querySelector('.route-empty')), /启用模型映射并授权密钥/)
  })

  it('refreshes the selected model after a same-model search once discarding the pin draft is confirmed', async () => {
    await mount()
    const current = fixture.details.get(modelA)
    fixture.details.set(modelA, {
      ...current,
      availableCredentials: [...current.availableCredentials, credential('channel-new', 'key-new', '新增渠道')],
    })
    fixture.list[0] = { ...fixture.list[0], availableCount: 3, totalCount: 4 }
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    const search = host.querySelector('input[aria-label="搜索模型 ID"]')
    search.value = modelA
    search.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()

    fixture.confirmResult = false
    button('搜索').click()
    await settle()
    assert.equal(select.value, 'channel-c')
    assert.equal(host.querySelector('.route-list-footer span').textContent, '2 个模型')
    assert.equal(viewRef.value.hasUnsavedChanges(), true)

    fixture.confirmResult = true
    button('搜索').click()
    await settle()
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelA)
    assert.equal(text(host.querySelector('.route-detail-head p')), '3 / 4 个密钥当前可参与路由')
    assert.equal(host.querySelectorAll('.route-credential').length, 4)
    const refreshedSelect = host.querySelector('select[aria-label="第一顺位"]')
    assert.equal(refreshedSelect.value, '')
    assert.ok(refreshedSelect.querySelector('option[value="channel-new"]:not(:disabled)'))
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
  })

  it('keeps the newly selected model visible while another model finishes saving its pin', async () => {
    await mount()
    let finishSave
    fixture.pinSaveWait = new Promise(resolve => { finishSave = resolve })
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-a'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    button('保存顺序').click()
    try {
      await settle()
      assert.equal(viewRef.value.canLeave(), false)
      host.querySelectorAll('.route-model-item')[1].click()
      await settle()
      assert.equal(text(host.querySelector('.route-model-detail h2')), modelB)
      assert.equal(viewRef.value.hasUnsavedChanges(), false)
      assert.equal(beforeUnloadPrevented(), true)
    } finally {
      finishSave()
    }
    await settle()
    assert.equal(beforeUnloadPrevented(), false)
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelB)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, '')
    assert.match(text(host.querySelector('.route-model-item')), /已设首选/)
  })

  it('ignores an older list success after a newer search has loaded its detail', async () => {
    await mount()
    const oldPage = deferred()
    fixture.listOverride = ({ query }) => query === 'old' ? oldPage.promise : null
    const search = host.querySelector('input[aria-label="搜索模型 ID"]')
    search.value = 'old'
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    await nextTick()
    search.value = 'model-b'
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    await settle()
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelB)

    oldPage.resolve(new Response(JSON.stringify({
      items: [{ modelId: modelA, pinnedChannelId: 'stale-channel', availableCount: 1, totalCount: 1, revision: 1 }],
      total: 1, offset: 0, limit: 100,
    })))
    await settle()
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelB)
    assert.match(text(host.querySelector('.route-model-item')), new RegExp(modelB))
    assert.equal(host.querySelector('[role="alert"]'), null)
    assert.equal(viewRef.value.canLeave(), true)
  })

  it('ignores stale list failures without replacing the latest error or loading state', async () => {
    await mount()
    const oldPage = deferred()
    const currentPage = deferred()
    fixture.listOverride = ({ query }) => query === 'old' ? oldPage.promise : query === 'model-b' ? currentPage.promise : null
    const search = host.querySelector('input[aria-label="搜索模型 ID"]')
    search.value = 'old'
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    await nextTick()
    search.value = 'model-b'
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    await nextTick()
    oldPage.reject(new Error('stale list failure'))
    await settle()
    assert.equal(host.querySelector('.route-model-item:disabled') !== null, true)
    assert.equal(host.querySelector('[role="alert"]'), null)

    currentPage.resolve(new Response(JSON.stringify({ error: { message: 'latest list failure' } }), { status: 500 }))
    await settle()
    assert.match(text(host.querySelector('[role="alert"]')), /latest list failure/)
    assert.equal(host.querySelector('.route-model-item:disabled'), null)
  })

  it('invalidates detail requests started by an older list selection', async () => {
    await mount()
    const oldDetail = deferred()
    const currentPage = deferred()
    fixture.detailOverrides.set(modelB, () => oldDetail.promise)
    fixture.listOverride = ({ query }) => query === 'model-a' ? currentPage.promise : null
    const search = host.querySelector('input[aria-label="搜索模型 ID"]')
    search.value = 'model-b'
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    await settle()
    assert.match(text(host.querySelector('.route-model-detail')), /正在载入路由池/)

    search.value = 'model-a'
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    oldDetail.resolve(new Response(JSON.stringify({
      ...clone(fixture.details.get(modelB)), pinnedChannelId: 'stale-channel', revision: 99,
    })))
    await settle()
    assert.equal(host.querySelector('.route-model-detail h2'), null)

    currentPage.resolve(new Response(JSON.stringify({ items: [fixture.list[0]], total: 1, offset: 0, limit: 100 })))
    await settle()
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelA)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, '')
    assert.equal(host.querySelector('[role="alert"]'), null)
  })

  it('ignores stale detail errors without clearing the current detail loading state', async () => {
    await mount()
    const oldDetail = deferred()
    const currentDetail = deferred()
    fixture.detailOverrides.set(modelB, () => oldDetail.promise)
    fixture.detailOverrides.set(modelA, () => currentDetail.promise)

    host.querySelectorAll('.route-model-item')[1].click()
    await nextTick()
    host.querySelectorAll('.route-model-item')[0].click()
    await nextTick()
    oldDetail.reject(new Error('stale detail failure'))
    await settle()
    assert.match(text(host.querySelector('.route-model-detail')), /正在载入路由池/)
    assert.equal(host.querySelector('[role="alert"]'), null)

    currentDetail.resolve(new Response(JSON.stringify(clone(fixture.details.get(modelA)))))
    await settle()
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelA)
    assert.equal(host.querySelector('[role="alert"]'), null)
  })

  it('guards same-model, model, search, and page actions against unsaved pin drafts', async () => {
    const guarded = makeFixture()
    guarded.confirmResult = false
    guarded.listOverride = ({ query, offset }) => new Response(JSON.stringify({
      items: guarded.list.filter(item => item.modelId.toLowerCase().includes(query)), total: 200, offset, limit: 100,
    }))
    await mount(guarded)
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    const detailRequests = () => fixture.requests.filter(request => request.path.startsWith('/admin/api/model-routes/detail')).length
    const listRequests = () => fixture.requests.filter(request => request.path.startsWith('/admin/api/model-routes?')).length
    const initialDetailRequests = detailRequests()
    host.querySelector('.route-model-item').click()
    await settle()
    assert.equal(detailRequests(), initialDetailRequests)
    assert.equal(select.value, 'channel-c')

    host.querySelectorAll('.route-model-item')[1].click()
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    assert.match(host.querySelector('.route-model-item[aria-pressed="true"]').textContent, new RegExp(modelA))
    const initialListRequests = listRequests()
    const search = host.querySelector('input[aria-label="搜索模型 ID"]')
    search.value = 'model-b'
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    host.querySelectorAll('.route-list-footer button')[1].click()
    await settle()
    assert.equal(listRequests(), initialListRequests)
    assert.equal(confirmations.length, 3)
    assert.equal(select.value, 'channel-c')

    fixture.confirmResult = true
    host.querySelectorAll('.route-model-item')[1].click()
    await settle()
    assert.match(text(host.querySelector('.route-model-detail h2')), new RegExp(modelB))
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
  })

  it('refreshes the list after clearing a pin from a model that has no mappings', async () => {
    const orphanFixture = makeFixture()
    const orphan = 'vendor/pinned-only'
    orphanFixture.list.push({ modelId: orphan, pinnedChannelId: 'channel-a', availableCount: 0, totalCount: 0, revision: 1 })
    orphanFixture.details.set(orphan, { modelId: orphan, revision: 1, effectiveRevision: null, pinnedChannelId: 'channel-a', availableCredentials: [] })
    orphanFixture.afterPinWrite = (_, { modelId, pinnedChannelId }) => {
      if (modelId === orphan && pinnedChannelId === null) orphanFixture.list = orphanFixture.list.filter(item => item.modelId !== orphan)
    }
    await mount(orphanFixture)
    host.querySelectorAll('.route-model-item')[2].click()
    await settle()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = ''
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    button('保存顺序').click()
    await settle()
    assert.equal(orphanFixture.requests.filter(request => request.path.startsWith('/admin/api/model-routes?')).length, 2)
    assert.deepEqual([...host.querySelectorAll('.route-model-name')].map(text), [modelA, modelB])
    assert.deepEqual(orphanFixture.pinWrites[0].preferredTargets, [])
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelA)
    assert.equal(host.querySelector('.route-model-item[aria-pressed="true"] .route-model-name').textContent, modelA)
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
  })

  it('clamps a page invalidated by directory changes', async () => {
    const changing = makeFixture()
    let invalidPage = true
    changing.listOverride = ({ offset }) => {
      if (offset === 0 && invalidPage) {
        return new Response(JSON.stringify({ items: changing.list, total: 200, offset: 0, limit: 100 }))
      }
      if (offset === 100 && invalidPage) {
        invalidPage = false
        return new Response(JSON.stringify({ items: [], total: 5, offset: 100, limit: 100 }))
      }
      if (offset === 0 && !invalidPage) {
        return new Response(JSON.stringify({ items: changing.list.slice(0, 1), total: 5, offset: 0, limit: 100 }))
      }
      return null
    }
    await mount(changing)
    const page = host.querySelectorAll('.route-list-footer button')[1]
    assert.equal(page.disabled, false)
    page.click()
    await settle()
    const pages = changing.requests.filter(request => request.path.startsWith('/admin/api/model-routes?'))
    assert.deepEqual(pages.map(request => new URLSearchParams(request.path.split('?')[1]).get('offset')), ['0', '100', '0'])
    assert.equal(host.querySelectorAll('.route-model-item').length, 1)
    assert.equal(button('上一页').disabled, true)
    assert.equal(button('下一页').disabled, true)
  })

  it('leaves the rendered page in place on failure and lets both controls retry the missing page', async () => {
    const paging = makeFixture()
    const attemptedOffsets = []
    paging.listOverride = ({ offset }) => {
      attemptedOffsets.push(offset)
      if (offset === 100 && attemptedOffsets.length < 4) {
        return new Response(JSON.stringify({ error: { message: '第二页加载失败' } }), { status: 500 })
      }
      const items = offset === 0 ? [paging.list[0]] : [paging.list[1]]
      return new Response(JSON.stringify({ items, total: 205, offset, limit: 100 }))
    }
    await mount(paging)

    button('下一页').click()
    await settle()
    assert.match(text(host.querySelector('[role="alert"]')), /第二页加载失败/)
    assert.equal(text(host.querySelector('.route-model-name')), modelA)
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelA)
    assert.equal(button('上一页').disabled, true)
    assert.equal(button('下一页').disabled, false)

    button('下一页').click()
    await settle()
    button('重试').click()
    await settle()
    assert.deepEqual(attemptedOffsets, [0, 100, 100, 100])
    assert.equal(text(host.querySelector('.route-model-name')), modelB)
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelB)
    assert.equal(button('上一页').disabled, false)
    assert.equal(host.querySelector('[role="alert"]'), null)
  })

  it('resets pagination when a later page returns an empty catalog', async () => {
    const changing = makeFixture()
    changing.listOverride = ({ offset }) => new Response(JSON.stringify({
      items: offset === 0 ? changing.list : [], total: offset === 0 ? 101 : 0, offset, limit: 100,
    }))
    await mount(changing)
    assert.equal(button('下一页').disabled, false)
    button('下一页').click()
    await settle()
    assert.equal(button('上一页').disabled, true)
    assert.equal(button('下一页').disabled, true)
    assert.equal(host.querySelector('.route-model-item'), null)
    assert.equal(host.querySelector('.route-model-detail h2'), null)
  })

  it('recovers pin revision conflicts without replacing the draft or silently resubmitting', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    fixture.details.set(modelA, { ...fixture.details.get(modelA), pinnedChannelId: 'channel-a', revision: 4 })
    fixture.forceConflict = true

    button('保存顺序').click()
    await settle()
    assert.equal(fixture.pinWrites.length, 1)
    assert.equal(fixture.pinWrites[0].expectedRevision, 0)
    assert.equal(select.value, 'channel-c')
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    assert.match(text(host.querySelector('[role="alert"]')), /当前保存值：渠道 A/)
    assert.equal(button('保存顺序').disabled, false)

    fixture.confirmResult = false
    button('保存顺序').click()
    await settle()
    assert.equal(fixture.pinWrites.length, 1)
    assert.equal(select.value, 'channel-c')

    fixture.confirmResult = true
    button('保存顺序').click()
    await settle()
    assert.equal(fixture.pinWrites.length, 2)
    assert.equal(fixture.pinWrites[1].expectedRevision, 5)
    assert.deepEqual(fixture.pinWrites[1].preferredTargets, [{ channelId: 'channel-c' }])
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
  })

  it('blocks saving a conflict draft whose channel is no longer available', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    fixture.afterConflict = modelId => {
      if (modelId === modelA) {
        const current = fixture.details.get(modelId)
        fixture.details.set(modelId, { ...current, availableCredentials: [clone(first)] })
      }
    }
    fixture.forceConflict = true

    button('保存顺序').click()
    await settle()
    assert.equal(select.value, 'channel-c')
    assert.match(text(host.querySelector('.route-pin-conflict')), /草稿有不可用的渠道或密钥/)
    assert.equal(button('保存顺序').disabled, true)
    assert.equal(fixture.pinWrites.length, 1)
  })

  it('does not hide a disabled key reason when its channel is pinned', async () => {
    const pinned = makeFixture()
    pinned.details.get(modelA).pinnedChannelId = 'channel-a'
    pinned.details.get(modelA).availableCredentials[1] = credential('channel-a', 'disabled', '渠道 A', false, 'credential_disabled')
    pinned.list[0].pinnedChannelId = 'channel-a'
    await mount(pinned)
    const key = host.querySelector('.route-credential.pinned.unavailable')
    assert.match(text(key), /首选渠道/)
    assert.match(text(key), /密钥已停用/)
    assert.equal(host.querySelector('.route-issue'), null)
  })

  it('explains the first unavailable saved preference, preserves its order and links to its only authorized key', async () => {
    const pinned = makeFixture()
    const detail = pinned.details.get(modelA)
    detail.preferredChannelIds = ['channel-b', 'channel-c', 'channel-a']
    detail.preferredChannels = [{ channelId: 'channel-b', channelName: '渠道 B', enabled: true, totalKeys: 4 }]
    detail.availableCredentials[1].credentialState = 'MANUAL_DISABLED'
    let target
    await mount(pinned, { onEditChannel: value => { target = value } })
    const issue = host.querySelector('.route-issue')
    assert.match(text(issue), /渠道 B · 密钥已手动停用/)
    assert.match(text(issue), /渠道已启用，共 4 把密钥，1 把已授权此模型/)
    assert.match(text(issue.querySelector('details')), /key-b/)
    assert.match(text(host.querySelector('.route-pin-copy')), /已保存.*首个配置可用的目标是「渠道 C」/)
    assert.deepEqual([...host.querySelectorAll('.route-priority select')].map(item => item.value), detail.preferredChannelIds)
    assert.equal(host.querySelector('.route-pin-conflict'), null)
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
    button('管理密钥').click()
    assert.deepEqual(target, { modelId: modelA, channelId: 'channel-b', keyId: 'key-b', section: 'keys' })
    assert.deepEqual(fixture.pinWrites, [])
    assert.deepEqual(fixture.policyWrites, [])
  })

  it('keeps saved channel names and separates missing mappings, grants and disabled channels with no candidates', async () => {
    const pinned = makeFixture()
    const detail = pinned.details.get(modelA)
    detail.preferredChannelIds = ['x', 'y', 'z']
    detail.preferredChannels = [
      { channelId: 'x', channelName: '旧映射', enabled: true, totalKeys: 1, reason: 'model_unmapped' },
      { channelId: 'y', channelName: '未授权', enabled: true, totalKeys: 2, reason: 'model_unsupported' },
      { channelId: 'z', channelName: '备用', enabled: false, totalKeys: 0, reason: 'channel_disabled' },
    ]
    const edits = []
    await mount(pinned, { onEditChannel: value => edits.push(value) })
    assert.match(text(host.querySelector('.route-detail-badges')), /旧映射 → 未授权 → 备用/)
    assert.match(text(host.querySelector('.route-pin-copy')), /其他密钥按评分排序/)
    assert.deepEqual([...host.querySelectorAll('.route-issue strong')].map(text), [
      '旧映射 · 无有效模型映射', '未授权 · 密钥未授权此模型', '备用 · 渠道已停用',
    ])
    for (const action of host.querySelectorAll('.route-issue-action')) action.click()
    assert.deepEqual(edits.map(({ channelId, section }) => [channelId, section]), [['x', 'models'], ['y', 'keys'], ['z', 'routing']])
    assert.equal(host.querySelector('.route-pin-conflict'), null)
  })

  it('shows each disabled key state, only warns about a draft after editing and restores the saved order', async () => {
    const pinned = makeFixture()
    const detail = pinned.details.get(modelA)
    detail.preferredChannelIds = ['channel-b']
    detail.availableCredentials[1].credentialState = 'AUTO_TEMPORARY'
    detail.availableCredentials.push({ ...unavailable, credentialId: 'permanent', credentialState: 'AUTO_PERMANENT' })
    await mount(pinned)
    const summary = text(host.querySelector('.route-issue'))
    assert.match(summary, /密钥已临时停用/)
    assert.match(summary, /密钥已自动永久停用/)
    const second = host.querySelector('[aria-label="第二顺位"]')
    second.value = 'channel-c'
    second.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.match(text(host.querySelector('.route-pin-conflict')), /草稿有不可用的渠道或密钥/)
    assert.equal(button('保存顺序').disabled, true)
    button('还原').click()
    await nextTick()
    assert.equal(host.querySelector('.route-pin-conflict'), null)
    assert.equal(second.value, '')
  })

  it('locates a model-only override in the pool and clears the warning when restored', async () => {
    const pinned = makeFixture()
    const detail = pinned.details.get(modelA)
    detail.preferredChannelIds = ['channel-b']
    detail.availableCredentials = [{ ...unavailable, reason: 'route_disabled', routeDisabled: true }]
    await mount(pinned)
    assert.match(text(host.querySelector('.route-pin-copy')), /暂无可用密钥/)
    button('查看模型策略').click()
    await settle()
    assert.equal(document.activeElement.dataset.channelId, 'channel-b')
    button('恢复此模型使用').click()
    await settle()
    assert.equal(host.querySelector('.route-issue'), null)
    assert.equal(fixture.pinWrites.length, 0)
  })

  it('restores the affected model beyond page one after returning from the key editor', async () => {
    const data = makeFixture()
    data.list.unshift(...Array.from({ length: 101 }, (_, i) => ({ ...data.list[0], modelId: 'a' + i + '/' + modelB })))
    await mount(data, { initialModelId: modelB })
    assert.equal(data.requests.length, 3)
    assert.match(data.requests[1].path, /offset=100/)
    assert.equal(text(host.querySelector('.route-detail-title-row h2')), modelB)
    assert.ok(host.querySelector('.route-workspace.is-mobile-detail'))
  })

  it('does not select a substring match if the original model disappears during editing', async () => {
    const data = makeFixture()
    data.list = [{ ...data.list[0], modelId: 'other/' + modelB }]
    await mount(data, { initialModelId: modelB })
    assert.match(text(host.querySelector('[role="alert"]')), /原模型已不在路由目录/)
    assert.equal(host.querySelector('.route-model-item.selected'), null)
    assert.equal(data.requests.length, 1)
    data.list.push({ ...data.list[0], modelId: modelB })
    button('重试').click()
    await settle()
    assert.equal(text(host.querySelector('.route-detail-title-row h2')), modelB)
  })

  it('focuses the requested key when two unavailable keys share a channel', async () => {
    const data = makeFixture()
    const detail = data.details.get(modelA)
    detail.preferredChannelIds = ['channel-b']
    detail.availableCredentials.push({ ...unavailable, credentialId: 'key-z', credentialName: 'key-z', reason: 'route_disabled', routeDisabled: true })
    await mount(data)
    button('查看模型策略').click()
    await settle()
    assert.equal(document.activeElement.dataset.credentialId, 'key-z')
  })

  it('binds copy feedback to the copied model and clears it when detail reloads', async () => {
    const secureDescriptor = Object.getOwnPropertyDescriptor(window, 'isSecureContext')
    const clipboardDescriptor = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
    const pendingCopy = deferred()
    let copyCount = 0
    Object.defineProperty(window, 'isSecureContext', { configurable: true, value: true })
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {
        writeText: async () => {
          copyCount++
          if (copyCount === 1) return pendingCopy.promise
        },
      },
    })
    try {
      await mount()
      host.querySelector('button[aria-label="复制模型 ID"]').click()
      await nextTick()
      host.querySelectorAll('.route-model-item')[1].click()
      await settle()
      pendingCopy.resolve()
      await settle()
      assert.equal(host.querySelector('button[aria-label="复制模型 ID"]').getAttribute('title'), '复制模型 ID')

      host.querySelector('button[aria-label="复制模型 ID"]').click()
      await settle()
      assert.equal(host.querySelector('button[aria-label="复制模型 ID"]').getAttribute('title'), '已复制模型 ID')

      const search = host.querySelector('input[aria-label="搜索模型 ID"]')
      search.value = modelA
      search.dispatchEvent(new Event('input', { bubbles: true }))
      button('搜索').click()
      await settle()
      assert.equal(host.querySelector('button[aria-label="复制模型 ID"]').getAttribute('title'), '复制模型 ID')
    } finally {
      if (secureDescriptor) Object.defineProperty(window, 'isSecureContext', secureDescriptor)
      else delete window.isSecureContext
      if (clipboardDescriptor) Object.defineProperty(navigator, 'clipboard', clipboardDescriptor)
      else delete navigator.clipboard
    }
  })

  it('invalidates a stale conflict fetch and reloads saved state when returning to the list', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()

    const staleRefresh = deferred()
    let detailCalls = 0
    fixture.detailOverrides.set(modelA, async () => {
      detailCalls++
      if (detailCalls === 1) return staleRefresh.promise
      return null
    })
    fixture.forceConflict = true
    button('保存顺序').click()
    await settle()
    assert.equal(detailCalls, 1)

    fixture.confirmResult = true
    button('返回模型列表').click()
    await settle()
    assert.equal(host.querySelector('.route-workspace').classList.contains('is-mobile-detail'), false)
    assert.equal(detailCalls, 2)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, 'channel-a')
    assert.equal(viewRef.value.hasUnsavedChanges(), false)

    staleRefresh.resolve(new Response(JSON.stringify({ ...clone(fixture.details.get(modelA)), pinnedChannelId: 'channel-c', revision: 99 })))
    await settle()
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, 'channel-a')
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
    assert.equal(host.querySelector('.route-pin-conflict'), null)
  })

  it('reloads detail when re-selecting the current model after its detail failed to load', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()

    let detailCalls = 0
    fixture.detailOverrides.set(modelA, async () => {
      detailCalls++
      if (detailCalls <= 2) return new Response(JSON.stringify({ error: { message: 'boom' } }), { status: 500 })
      return null
    })
    fixture.forceConflict = true
    button('保存顺序').click()
    await settle()
    assert.equal(detailCalls, 1)

    fixture.confirmResult = true
    button('返回模型列表').click()
    await settle()
    assert.equal(detailCalls, 2)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]'), null)

    host.querySelectorAll('.route-model-item')[0].click()
    await settle()
    assert.equal(detailCalls, 3)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, 'channel-a')
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
  })

  it('sorts available credentials before unavailable ones by channel name and supports availability filtering', async () => {
    const pooled = makeFixture()
    pooled.details.set(modelA, {
      modelId: modelA,
      revision: 0,
      effectiveRevision: 23,
      pinnedChannelId: null,
      availableCredentials: [
        credential('ch-zeta', 'key-z', 'Zeta', true, null),
        credential('ch-gamma', 'key-g', 'Gamma', false, 'credential_disabled'),
        credential('ch-alpha', 'key-a', 'Alpha', true, null),
        credential('ch-beta', 'key-b', 'Beta', false, 'credential_disabled'),
      ],
    })
    pooled.details.set(modelB, {
      modelId: modelB,
      revision: 0,
      effectiveRevision: 29,
      pinnedChannelId: null,
      availableCredentials: [
        credential('ch-delta', 'key-d', 'Delta', true, null),
      ],
    })
    await mount(pooled)

    const renderedChannels = () => [...host.querySelectorAll('.route-credential-title strong')].map(text)
    const filterButton = label => {
      const found = [...host.querySelectorAll('.route-pool-filter')].find(node => text(node).startsWith(label))
      assert.ok(found, 'Expected filter button ' + label)
      return found
    }

    assert.deepEqual(renderedChannels(), ['Alpha', 'Zeta', 'Beta', 'Gamma'])
    assert.equal(filterButton('全部').getAttribute('aria-pressed'), 'true')

    filterButton('可用').click()
    await nextTick()
    assert.deepEqual(renderedChannels(), ['Alpha', 'Zeta'])
    assert.equal(filterButton('可用').getAttribute('aria-pressed'), 'true')

    filterButton('不可用').click()
    await nextTick()
    assert.deepEqual(renderedChannels(), ['Beta', 'Gamma'])
    assert.equal(filterButton('不可用').getAttribute('aria-pressed'), 'true')

    filterButton('全部').click()
    await nextTick()
    assert.deepEqual(renderedChannels(), ['Alpha', 'Zeta', 'Beta', 'Gamma'])

    filterButton('不可用').click()
    await nextTick()
    assert.deepEqual(renderedChannels(), ['Beta', 'Gamma'])

    host.querySelectorAll('.route-model-item')[1].click()
    await settle()
    assert.equal(filterButton('全部').getAttribute('aria-pressed'), 'true')
    assert.deepEqual(renderedChannels(), ['Delta'])
    assert.equal(filterButton('不可用').disabled, true)
  })

  it('preserves the active pool filter when retrying the same model after a failed refresh', async () => {
    const pooled = makeFixture()
    pooled.details.set(modelA, {
      modelId: modelA,
      revision: 0,
      effectiveRevision: 23,
      pinnedChannelId: null,
      availableCredentials: [
        credential('ch-zeta', 'key-z', 'Zeta', true, null),
        credential('ch-gamma', 'key-g', 'Gamma', false, 'credential_disabled'),
        credential('ch-alpha', 'key-a', 'Alpha', true, null),
        credential('ch-beta', 'key-b', 'Beta', false, 'credential_disabled'),
      ],
    })
    let detailCalls = 0
    pooled.detailOverrides.set(modelA, async () => {
      detailCalls++
      if (detailCalls === 2) {
        return new Response(JSON.stringify({ error: { message: 'boom' } }), { status: 500 })
      }
      return null
    })
    await mount(pooled)

    const renderedChannels = () => [...host.querySelectorAll('.route-credential-title strong')].map(text)
    const filterButton = label => {
      const found = [...host.querySelectorAll('.route-pool-filter')].find(node => text(node).startsWith(label))
      assert.ok(found, 'Expected filter button ' + label)
      return found
    }

    filterButton('不可用').click()
    await nextTick()
    assert.deepEqual(renderedChannels(), ['Beta', 'Gamma'])

    const search = host.querySelector('input[aria-label="搜索模型 ID"]')
    search.value = modelA
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    await settle()
    assert.equal(detailCalls, 2)
    assert.equal(host.querySelector('.route-pool-filter'), null)

    button('重试').click()
    await settle()
    assert.equal(detailCalls, 3)
    assert.equal(filterButton('不可用').getAttribute('aria-pressed'), 'true')
    assert.deepEqual(renderedChannels(), ['Beta', 'Gamma'])
  })

  it('places the saved preferred channel first within available and unavailable groups', async () => {
    const pooled = makeFixture()
    pooled.list[0] = { ...pooled.list[0], pinnedChannelId: 'ch-zeta' }
    pooled.details.set(modelA, {
      modelId: modelA,
      revision: 0,
      effectiveRevision: 23,
      pinnedChannelId: 'ch-zeta',
      availableCredentials: [
        credential('ch-beta', 'key-b', 'Beta', false, 'credential_disabled'),
        credential('ch-alpha', 'key-a', 'Alpha', true, null),
        credential('ch-zeta', 'key-z-disabled', 'Zeta', false, 'credential_disabled'),
        credential('ch-zeta', 'key-z-enabled', 'Zeta', true, null),
      ],
    })
    await mount(pooled)

    const renderedRows = () => [...host.querySelectorAll('.route-credential')].map(card => [
      text(card.querySelector('.route-credential-title strong')),
      card.classList.contains('unavailable') ? 'unavailable' : 'available',
    ])
    const filterButton = label => {
      const found = [...host.querySelectorAll('.route-pool-filter')].find(node => text(node).startsWith(label))
      assert.ok(found, 'Expected filter button ' + label)
      return found
    }

    assert.deepEqual(renderedRows(), [
      ['Zeta', 'available'],
      ['Alpha', 'available'],
      ['Zeta', 'unavailable'],
      ['Beta', 'unavailable'],
    ])

    filterButton('可用').click()
    await nextTick()
    assert.deepEqual(renderedRows(), [
      ['Zeta', 'available'],
      ['Alpha', 'available'],
    ])

    filterButton('不可用').click()
    await nextTick()
    assert.deepEqual(renderedRows(), [
      ['Zeta', 'unavailable'],
      ['Beta', 'unavailable'],
    ])

    filterButton('全部').click()
    await nextTick()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'ch-alpha'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.deepEqual(renderedRows(), [
      ['Zeta', 'available'],
      ['Alpha', 'available'],
      ['Zeta', 'unavailable'],
      ['Beta', 'unavailable'],
    ])

    button('保存顺序').click()
    await settle()
    assert.deepEqual(renderedRows(), [
      ['Alpha', 'available'],
      ['Zeta', 'available'],
      ['Beta', 'unavailable'],
      ['Zeta', 'unavailable'],
    ])
  })

  it('can pin two keys in the same channel and use its remaining pool in the last slot', async () => {
    const data = makeFixture()
    const detail = data.details.get(modelA)
    const gift = credential('channel-a', 'gift', '渠道 A')
    detail.availableCredentials.push(gift)
    detail.preferredChannelIds = ['channel-a']
    await mount(data)
    const [top, next, last] = host.querySelectorAll('.route-priority select')
    const byName = (select, name) => [...select.options].find(option => text(option).startsWith(name))
    assert.equal(byName(next, 'gift').disabled, true)
    host.querySelector('[data-credential-id="gift"] .route-prefer-key').click()
    await settle()
    assert.equal(top.selectedOptions[0].textContent.trim(), 'gift · 渠道 A')
    assert.equal(next.value, 'channel-a')
    assert.match(text(next.selectedOptions[0]), /其余密钥/)
    assert.equal(byName(next, 'gift').disabled, true)
    assert.equal(byName(next, 'key-a').disabled, false)
    assert.equal(data.pinWrites.length, 0)
    next.value = byName(next, 'key-a').value
    next.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(byName(top, '渠道 A').disabled, true)
    last.value = 'channel-a'
    last.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    button('保存顺序').click()
    await settle()
    assert.deepEqual(data.pinWrites[0], {
      modelId: modelA, expectedRevision: 0,
      preferredTargets: [
        { channelId: 'channel-a', credentialId: 'gift' },
        { channelId: 'channel-a', credentialId: 'key-a' },
        { channelId: 'channel-a' },
      ],
    })
    assert.equal(host.querySelector('.route-credential').dataset.credentialId, 'gift')
    assert.match(text(host.querySelector('.route-detail-badges')), /渠道 A · 其余密钥/)
    assert.match(text(host.querySelector('.route-empty-fallback')), /第 3 位.*暂无其他可用密钥/)
    assert.match(text(host.querySelector('[data-credential-id="gift"]')), /首选密钥/)
    assert.match(text(host.querySelector('[data-credential-id="key-a"]')), /优先 2/)
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
    data.confirmResult = false
    host.querySelector('[data-credential-id="key-c"] .route-prefer-key').click()
    await settle()
    assert.match(confirmations[0], /移除第三位/)
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
  })

  it('explains a disabled preferred key even with a healthy sibling and links only to that key', async () => {
    const data = makeFixture()
    const detail = data.details.get(modelA)
    const disabled = { ...first, credentialId: 'gift', credentialName: '福利', selectable: false, reason: 'credential_disabled', credentialState: 'AUTO_TEMPORARY' }
    detail.availableCredentials.push(disabled)
    detail.preferredTargets = [{ channelId: 'channel-a', credentialId: 'gift' }, { channelId: 'channel-c' }]
    let edit
    await mount(data, { onEditChannel: target => { edit = target } })
    const issue = host.querySelector('.route-issue')
    assert.match(text(issue), /渠道 A \/ 福利 · 密钥已临时停用/)
    assert.match(text(host.querySelector('.route-pin-copy')), /渠道 C/)
    assert.equal(host.querySelector('[data-credential-id="key-a"]').classList.contains('pinned'), false)
    assert.equal(host.querySelector('.route-pin-conflict'), null)
    assert.equal(issue.querySelectorAll('li').length, 1)
    button('管理密钥').click()
    assert.deepEqual(edit, { modelId: modelA, channelId: 'channel-a', keyId: 'gift', section: 'keys' })
    const select = host.querySelector('.route-priority select')
    select.value = ''
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(select.value, 'channel-c')
    assert.equal(button('保存顺序').disabled, false)
  })

  it('opens the saved key after it loses its model grant while another key is still available', async () => {
    const data = makeFixture()
    const detail = data.details.get(modelA)
    detail.preferredTargets = [{ channelId: 'channel-a', credentialId: 'gift' }]
    detail.preferredChannels = [{ channelId: 'channel-a', channelName: '渠道 A', enabled: true, totalKeys: 2 }]
    let edit
    await mount(data, { onEditChannel: target => { edit = target } })
    assert.match(text(host.querySelector('.route-issue')), /密钥已删除或不再授权此模型/)
    button('管理密钥').click()
    assert.deepEqual(edit, { modelId: modelA, channelId: 'channel-a', keyId: 'gift', section: 'keys' })
  })

  it('refreshes eligibility after a rejected key save and keeps the draft without a false revision conflict', async () => {
    await mount()
    host.querySelector('[data-credential-id="key-a"] .route-prefer-key').click()
    await nextTick()
    const key = fixture.details.get(modelA).availableCredentials[0]
    Object.assign(key, { selectable: false, reason: 'credential_disabled', credentialState: 'AUTO_TEMPORARY' })
    fixture.invalidTarget = true
    button('保存顺序').click()
    await settle()
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    assert.match(text(host.querySelector('.route-issue')), /密钥已临时停用/)
    assert.doesNotMatch(text(host.querySelector('.route-pin-conflict')), /当前保存值/)
    assert.equal(button('保存顺序').disabled, true)
    button('还原').click()
    await nextTick()
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
  })

  it('saves up to three preferred channels in order', async () => {
    const multi = makeFixture()
    multi.details.get(modelA).availableCredentials.push(
      credential('channel-d', 'key-d', '渠道 D'),
      credential('channel-e', 'key-e', '渠道 E'),
    )
    multi.list[0] = { ...multi.list[0], availableCount: 4, totalCount: 5 }
    await mount(multi)

    const firstSelect = host.querySelector('select[aria-label="第一顺位"]')
    const secondSelect = host.querySelector('select[aria-label="第二顺位"]')
    const thirdSelect = host.querySelector('select[aria-label="第三顺位"]')
    assert.equal(secondSelect.disabled, true)
    assert.equal(thirdSelect.disabled, true)

    firstSelect.value = 'channel-c'
    firstSelect.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(secondSelect.disabled, false)
    assert.equal(thirdSelect.disabled, true)
    assert.equal(secondSelect.querySelector('option[value="channel-c"]').disabled, true)

    secondSelect.value = 'channel-a'
    secondSelect.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(thirdSelect.disabled, false)
    thirdSelect.value = 'channel-d'
    thirdSelect.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()

    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    button('保存顺序').click()
    await settle()
    assert.deepEqual(multi.pinWrites[0], {
      modelId: modelA,
      preferredTargets: [{ channelId: 'channel-c' }, { channelId: 'channel-a' }, { channelId: 'channel-d' }],
      expectedRevision: 0,
    })
    assert.match(text(host.querySelector('.route-detail-badges')), /已保存顺序：渠道 C → 渠道 A → 渠道 D/)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, 'channel-c')
    assert.equal(host.querySelector('select[aria-label="第二顺位"]').value, 'channel-a')
    assert.equal(host.querySelector('select[aria-label="第三顺位"]').value, 'channel-d')

    const second = host.querySelector('select[aria-label="第二顺位"]')
    second.value = ''
    second.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(second.value, 'channel-d')
    assert.equal(host.querySelector('select[aria-label="第三顺位"]').value, '')
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    button('保存顺序').click()
    await settle()
    assert.deepEqual(multi.pinWrites[1].preferredTargets, [{ channelId: 'channel-c' }, { channelId: 'channel-d' }])
  })

  it('disables a key only for the current model and edits its weight', async () => {
    await mount()
    const card = () => [...host.querySelectorAll('.route-credential')].find(node => text(node).includes('渠道 C'))
    assert.ok(card())

    const disableButton = [...card().querySelectorAll('button')].find(node => text(node) === '仅在此模型禁用')
    disableButton.click()
    await settle()
    assert.deepEqual(fixture.policyWrites[0], {
      modelId: modelA,
      channelId: 'channel-c',
      credentialType: 'static',
      credentialId: 'key-c',
      weight: 100,
      disabled: true,
      expectedRevision: 0,
    })
    assert.match(text(host.querySelector('[role="status"]')), /已仅在当前模型禁用该密钥/)
    assert.match(text(card()), /仅此模型已禁用/)
    assert.ok(card().classList.contains('unavailable'))
    assert.equal(text(host.querySelector('.route-detail-head p')), '1 / 3 个密钥当前可参与路由')

    const restoreButton = [...card().querySelectorAll('button')].find(node => text(node) === '恢复此模型使用')
    assert.ok(restoreButton)
    restoreButton.click()
    await settle()
    assert.equal(fixture.policyWrites[1].disabled, false)
    assert.equal(fixture.policyWrites[1].expectedRevision, 1)
    assert.match(text(host.querySelector('[role="status"]')), /已恢复该密钥在当前模型的使用/)

    const weightInput = card().querySelector('input[type="number"]')
    assert.equal(weightInput.value, '100')
    weightInput.value = '25'
    weightInput.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(fixture.policyWrites[2].weight, 25)
    assert.equal(fixture.policyWrites[2].expectedRevision, 2)
    assert.match(text(host.querySelector('[role="status"]')), /当前模型权重已设为 25/)

    const latestInput = card().querySelector('input[type="number"]')
    latestInput.value = '0'
    latestInput.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.match(text(host.querySelector('[role="alert"]')), /权重须为 1–100 的整数/)
    assert.equal(latestInput.value, '25')
    assert.equal(fixture.policyWrites.length, 3)
  })

  it('preserves an unsaved preferred draft while saving a credential policy', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()

    const card = [...host.querySelectorAll('.route-credential')].find(node => text(node).includes('渠道 A'))
    const disable = [...card.querySelectorAll('button')].find(node => text(node) === '仅在此模型禁用')
    disable.click()
    await settle()
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, 'channel-c')
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    assert.equal(fixture.details.get(modelA).revision, 1)

    button('保存顺序').click()
    await settle()
    assert.equal(fixture.pinWrites[0].expectedRevision, 1)
    assert.deepEqual(fixture.pinWrites[0].preferredTargets, [{ channelId: 'channel-c' }])
  })

  it('ignores a stale detail response that resolves after a credential policy save', async () => {
    await mount()
    const staleSnapshot = clone(fixture.details.get(modelA))
    let finishPolicy
    fixture.policySaveWait = new Promise(resolve => { finishPolicy = resolve })
    const staleDetail = deferred()
    fixture.detailOverrides.set(modelA, () => staleDetail.promise)

    const card = () => [...host.querySelectorAll('.route-credential')].find(node => text(node).includes('渠道 C'))
    const disable = [...card().querySelectorAll('button')].find(node => text(node) === '仅在此模型禁用')
    disable.click()
    await nextTick()

    const search = host.querySelector('input[aria-label="搜索模型 ID"]')
    search.value = modelA
    search.dispatchEvent(new Event('input', { bubbles: true }))
    button('搜索').click()
    await settle()
    assert.equal(fixture.policyWrites.length, 1)

    finishPolicy()
    await settle()
    staleDetail.resolve(new Response(JSON.stringify(staleSnapshot)))
    await settle()

    assert.match(text(host.querySelector('[role="status"]')), /已仅在当前模型禁用该密钥/)
    assert.match(text(card()), /仅此模型已禁用/)
    assert.equal(text(host.querySelector('.route-detail-head p')), '1 / 3 个密钥当前可参与路由')
    assert.equal(fixture.details.get(modelA).revision, 1)
  })

  it('keeps an unresolved preferred-channel conflict while saving a credential policy', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    fixture.details.set(modelA, {
      ...fixture.details.get(modelA),
      pinnedChannelId: 'channel-a',
      preferredChannelIds: ['channel-a'],
      revision: 4,
    })
    fixture.forceConflict = true

    button('保存顺序').click()
    await settle()
    assert.match(text(host.querySelector('.route-pin-conflict')), /当前保存值：渠道 A/)
    assert.equal(select.value, 'channel-c')
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    assert.equal(confirmations.length, 0)

    const card = [...host.querySelectorAll('.route-credential')].find(node => text(node).includes('渠道 A'))
    const disable = [...card.querySelectorAll('button')].find(node => text(node) === '仅在此模型禁用')
    disable.click()
    await settle()
    assert.match(text(host.querySelector('.route-pin-conflict')), /当前保存值：渠道 A/)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').value, 'channel-c')
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    assert.equal(confirmations.length, 0)

    fixture.confirmResult = false
    button('保存顺序').click()
    await settle()
    assert.equal(confirmations.length, 1)
    assert.equal(fixture.pinWrites.length, 1)

    fixture.confirmResult = true
    button('保存顺序').click()
    await settle()
    assert.equal(fixture.pinWrites.length, 2)
    assert.equal(fixture.pinWrites[1].expectedRevision, 6)
    assert.deepEqual(fixture.pinWrites[1].preferredTargets, [{ channelId: 'channel-c' }])
  })

  it('shows an unavailable saved preferred channel and lets it be removed', async () => {
    const stale = makeFixture()
    stale.list[0] = { ...stale.list[0], pinnedChannelId: 'channel-a', preferredChannelIds: ['channel-a', 'channel-gone'] }
    stale.details.set(modelA, {
      ...stale.details.get(modelA),
      pinnedChannelId: 'channel-a',
      preferredChannelIds: ['channel-a', 'channel-gone'],
    })
    await mount(stale)

    const first = host.querySelector('select[aria-label="第一顺位"]')
    const second = host.querySelector('select[aria-label="第二顺位"]')
    assert.equal(first.value, 'channel-a')
    assert.equal(second.value, 'channel-gone')
    assert.match(text(second.querySelector('option[value="channel-gone"]')), /channel-gone（当前不可用）/)
    assert.equal(button('保存顺序').disabled, true)

    second.value = ''
    second.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(button('保存顺序').disabled, false)
    button('保存顺序').click()
    await settle()
    assert.deepEqual(stale.pinWrites[0].preferredTargets, [{ channelId: 'channel-a' }])
  })
})
