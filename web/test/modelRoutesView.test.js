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
})
const first = credential('channel-a', 'key-a', '渠道 A')
const unavailable = credential('channel-b', 'key-b', '渠道 B', false, 'credential_disabled')
const second = credential('channel-c', 'key-c', '渠道 C')
const clone = value => structuredClone(value)
const makeFixture = () => ({
  list: [
    { modelId: modelA, pinnedChannelId: null, availableCount: 2, totalCount: 3, revision: 0 },
    { modelId: modelB, pinnedChannelId: null, availableCount: 0, totalCount: 0, revision: 0 },
  ],
  details: new Map([
    [modelA, { modelId: modelA, revision: 0, effectiveRevision: 23, pinnedChannelId: null, availableCredentials: [clone(first), clone(unavailable), clone(second)] }],
    [modelB, { modelId: modelB, revision: 0, effectiveRevision: 29, pinnedChannelId: null, availableCredentials: [] }],
  ]),
  requests: [],
  pinWrites: [],
})
function createFetch(fixture) {
  return async (input, init = {}) => {
    const url = new URL(String(input), window.location.origin)
    const method = init.method || 'GET'
    const request = { method, path: url.pathname + url.search, body: init.body ? JSON.parse(init.body) : null }
    fixture.requests.push(request)
    if (url.pathname === '/admin/api/model-routes' && method === 'GET') {
      const query = (url.searchParams.get('q') || '').toLowerCase()
      const items = fixture.list.filter(item => item.modelId.toLowerCase().includes(query))
      const offset = Number(url.searchParams.get('offset') || 0)
      const limit = Number(url.searchParams.get('limit') || 100)
      return new Response(JSON.stringify({ items: items.slice(offset, offset + limit), total: items.length, offset, limit }))
    }
    if (url.pathname === '/admin/api/model-routes/detail' && method === 'GET') {
      const detail = fixture.details.get(url.searchParams.get('modelId'))
      return detail ? new Response(JSON.stringify(clone(detail))) : new Response('{}', { status: 404 })
    }
    if (url.pathname === '/admin/api/model-routes' && method === 'PUT') {
      fixture.pinWrites.push(request.body)
      if (fixture.pinSaveWait) await fixture.pinSaveWait
      const detail = fixture.details.get(request.body.modelId)
      const updated = { ...detail, pinnedChannelId: request.body.pinnedChannelId, revision: detail.revision + 1 }
      fixture.details.set(request.body.modelId, updated)
      fixture.list = fixture.list.map(item => item.modelId === updated.modelId
        ? { ...item, pinnedChannelId: updated.pinnedChannelId, revision: updated.revision }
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
  const button = label => {
    const found = [...host.querySelectorAll('button')].find(node => text(node) === label)
    assert.ok(found, 'Expected button ' + label)
    return found
  }
  async function mount(initialFixture = makeFixture()) {
    fixture = initialFixture
    globalThis.fetch = window.fetch = createFetch(fixture)
    host = document.createElement('div')
    document.body.append(host)
    viewRef = ref(null)
    app = createApp({ render: () => h(component, { ref: viewRef }) })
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
  })
  after(async () => { await server?.close(); dom.window.close() })

  it('shows the automatically built model pool and only offers usable channels for pinning', async () => {
    await mount()
    assert.equal(host.querySelectorAll('.route-model-item').length, 2)
    assert.match(text(host.querySelector('.route-model-detail')), /自动密钥池/)
    assert.equal(host.querySelectorAll('.route-credential').length, 3)
    assert.match(text(host.querySelector('.route-credential.unavailable')), /密钥已停用/)
    const options = [...host.querySelector('select[aria-label="首选渠道"]').options].map(option => [option.value, text(option)])
    assert.deepEqual(options, [['', '不固定渠道，全部候选按评分排序'], ['channel-a', '渠道 A'], ['channel-c', '渠道 C']])
    assert.equal(host.querySelector('.route-rules-trigger'), null)
    assert.equal(fixture.requests.filter(request => request.path.startsWith('/admin/api/model-route-rules')).length, 0)
  })

  it('saves and clears the pinned channel without persisting a candidate list', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="首选渠道"]')
    select.value = 'channel-c'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(viewRef.value.hasUnsavedChanges(), true)
    button('保存首选渠道').click()
    await settle()
    assert.deepEqual(fixture.pinWrites[0], { modelId: modelA, pinnedChannelId: 'channel-c', expectedRevision: 0 })
    assert.equal(fixture.details.get(modelA).revision, 1)
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(viewRef.value.hasUnsavedChanges(), false)
    assert.match(text(host.querySelector('[role="status"]')), /首选渠道已保存/)

    select.value = ''
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    button('保存首选渠道').click()
    await settle()
    assert.equal(fixture.pinWrites[1].pinnedChannelId, null)
    assert.equal(fixture.pinWrites[1].expectedRevision, 1)
  })

  it('explains that an empty pool is fixed through channel model grants', async () => {
    await mount()
    host.querySelectorAll('.route-model-item')[1].click()
    await settle()
    assert.equal(host.querySelectorAll('.route-credential').length, 0)
    assert.match(text(host.querySelector('.route-empty')), /启用模型映射并授权密钥/)
  })

  it('keeps the newly selected model visible while another model finishes saving its pin', async () => {
    await mount()
    let finishSave
    fixture.pinSaveWait = new Promise(resolve => { finishSave = resolve })
    const select = host.querySelector('select[aria-label="首选渠道"]')
    select.value = 'channel-a'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    button('保存首选渠道').click()
    try {
      await settle()
      assert.equal(viewRef.value.canLeave(), false)
      host.querySelectorAll('.route-model-item')[1].click()
      await settle()
      assert.equal(text(host.querySelector('.route-model-detail h2')), modelB)
    } finally {
      finishSave()
    }
    await settle()
    assert.equal(text(host.querySelector('.route-model-detail h2')), modelB)
    assert.equal(host.querySelector('select[aria-label="首选渠道"]').value, '')
    assert.match(text(host.querySelector('.route-model-item')), /已设首选渠道/)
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
  })
})
