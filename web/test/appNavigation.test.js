import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'http://127.0.0.1/', pretendToBeVisual: true })
for (const name of ['window', 'document', 'Document', 'Node', 'NodeFilter', 'Element', 'HTMLElement', 'HTMLButtonElement', 'HTMLInputElement', 'HTMLSelectElement', 'HTMLIFrameElement', 'SVGElement', 'MutationObserver', 'Event', 'MouseEvent', 'KeyboardEvent', 'CustomEvent']) globalThis[name] = dom.window[name]
globalThis.getComputedStyle = dom.window.getComputedStyle.bind(dom.window)
globalThis.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window)
globalThis.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window)
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} }
dom.window.scrollTo = () => {}
dom.window.HTMLElement.prototype.scrollIntoView = () => {}
const originalFetch = globalThis.fetch
const originalConfirm = window.confirm
const { createApp, h, nextTick, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { compile: compileTemplate } = await import('@vue/compiler-dom')
const { transform } = await import('esbuild')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const runtime = await import('vue')

const modelId = 'vendor/model'
const entryA = { channelId: 'channel-a', credentialType: 'static', credentialId: 'key-a', channelName: '渠道 A', credentialName: '主密钥', upstreamModels: ['upstream-a'], protocols: ['chat_completions'], selectable: true, reason: null }
const entryB = { channelId: 'channel-b', credentialType: 'static', credentialId: 'key-b', channelName: '渠道 B', credentialName: '备用密钥 B', upstreamModels: ['upstream-b'], protocols: ['responses'], selectable: true, reason: null }
const clone = value => structuredClone(value)
const makeFixture = () => ({
  list: [{ modelId, pinnedChannelId: null, availableCount: 2, totalCount: 2, revision: 0 }],
  detail: { modelId, revision: 0, effectiveRevision: 17, pinnedChannelId: null, availableCredentials: [clone(entryA), clone(entryB)] },
  logoutCalls: 0,
  pendingLogout: null,
  pendingPut: null,
  puts: [],
})
function routingFixture() {
  const fixture = makeFixture()
  fixture.detail.preferredChannelIds = [entryB.channelId]
  fixture.detail.preferredChannels = [{ channelId: entryB.channelId, channelName: entryB.channelName, enabled: true, totalKeys: 2 }]
  fixture.detail.availableCredentials[1] = {
    ...entryB, selectable: false, reason: 'credential_disabled', credentialState: 'MANUAL_DISABLED', routeDisabled: false,
  }
  fixture.channels = [{
    id: entryB.channelId, name: entryB.channelName, enabled: true, baseUrl: 'https://provider.example/v1', protocols: ['responses'],
    keys: [
      { id: 'another-key', name: '无关密钥', state: 'ACTIVE', models: ['unrelated-model'] },
      { id: entryB.credentialId, name: entryB.credentialName, state: 'MANUAL_DISABLED', models: entryB.upstreamModels },
    ],
  }]
  return fixture
}
function createFetch(fixture) {
  return async (input, init = {}) => {
    const url = new URL(String(input), window.location.origin)
    const method = init.method || 'GET'
    if (url.pathname === '/admin/api/me' && fixture.signedOut) return new Response('{}', { status: 401 })
    if (url.pathname === '/admin/api/request-log-retention') return new Response('{"requestBodyLoggingEnabled":false}')
    if (url.pathname === '/admin/api/me' && method === 'GET') return new Response(JSON.stringify({ username: 'admin', avatarDataUrl: null }))
    if (url.pathname === '/admin/api/logout' && method === 'POST') {
      fixture.logoutCalls++
      if (fixture.pendingLogout) return new Promise(resolve => { fixture.pendingLogout.resolve = () => resolve(new Response('null')) })
      return new Response('null')
    }
    if (method !== 'GET' && url.pathname.startsWith('/admin/api/channels')) fixture.puts.push(url.pathname)
    if (url.pathname === '/admin/api/channels' && method === 'GET') return Response.json(fixture.channels)
    if (url.pathname === '/admin/api/channel-health') return Response.json({ channels: [] })
    if (url.pathname === '/admin/api/occupancy') return Response.json({ channels: [], clientKeys: [] })
    if (['/admin/api/quota-providers', '/admin/api/egress-proxies', '/admin/api/model-prices', '/admin/api/model-default-prices'].includes(url.pathname)) return Response.json([])
    if (url.pathname === '/admin/api/model-routes' && method === 'GET') return new Response(JSON.stringify({ items: clone(fixture.list), total: fixture.list.length, offset: 0, limit: 100 }))
    if (url.pathname === '/admin/api/model-routes/detail' && method === 'GET') return new Response(JSON.stringify(clone(fixture.detail)))
    if (url.pathname === '/admin/api/model-routes' && method === 'PUT') {
      const body = JSON.parse(init.body)
      fixture.puts.push(body)
      const complete = () => {
        fixture.detail = { ...fixture.detail, preferredTargets: body.preferredTargets, pinnedChannelId: body.preferredTargets[0]?.channelId ?? null, revision: fixture.detail.revision + 1 }
        fixture.list[0] = { ...fixture.list[0], preferredTargets: body.preferredTargets, pinnedChannelId: body.preferredTargets[0]?.channelId ?? null, revision: fixture.detail.revision }
        return new Response(JSON.stringify(clone(fixture.detail)))
      }
      if (fixture.pendingPut) return new Promise(resolve => { fixture.pendingPut.resolve = () => resolve(complete()) })
      return complete()
    }
    if (url.pathname === '/admin/api/client-keys' && method === 'GET') return new Response(JSON.stringify([]))
    throw new Error('Unexpected synthetic request ' + method + ' ' + url.pathname)
  }
}
async function loadClientComponent(server, name, components = {}) {
  const component = (await server.ssrLoadModule('/src/' + (name === 'App' ? 'App.vue' : 'components/' + name + '.vue'))).default
  const path = name === 'App' ? '../src/App.vue' : '../src/components/' + name + '.vue'
  const { descriptor } = parse(readFileSync(new URL(path, import.meta.url), 'utf8'))
  const compiled = compileTemplate(descriptor.template.content, { mode: 'function', prefixIdentifiers: true, expressionPlugins: ['typescript'] })
  const { code } = await transform(compiled.code, { loader: 'ts' })
  return { ...component, ssrRender: undefined, render: new Function('Vue', code)(runtime), components, setup(props, context) { return { ...component.setup(props, context), ...components } } }
}
async function settle() { await nextTick(); await delay(35); await nextTick() }
const text = node => node?.textContent.replace(/\s+/g, ' ').trim()

describe('App navigation protects model route pin drafts', () => {
  let server
  let appComponent
  let routeComponent
  let app
  let host
  let fixture
  let confirmResult
  let confirmCalls
  let channelsCanLeave = true
  let editor
  const button = (scope, label) => {
    const found = [...scope.querySelectorAll('button')].find(node => text(node) === label)
    assert.ok(found, 'Expected button ' + label)
    return found
  }
  async function mount(url = '/', signedOut = false, data = makeFixture()) {
    window.history.replaceState(null, '', url)
    fixture = data
    editor = null
    fixture.signedOut = signedOut
    confirmResult = false
    confirmCalls = []
    channelsCanLeave = true
    window.confirm = message => { confirmCalls.push(message); return confirmResult }
    globalThis.fetch = window.fetch = createFetch(fixture)
    host = document.createElement('div')
    document.body.append(host)
    app = createApp(appComponent)
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(host)
    await settle()
    if (url !== '/') return
    assert.equal(text(host.querySelector('h1')), '提供商')
    button(host.querySelector('nav'), '模型路由').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '模型路由')
    assert.ok(host.querySelector('.route-pin-section'))
  }

  it('keeps a shared report while the first session check asks for login', async () => {
    await mount('/#usage-reports?protocol=gemini', true)
    assert.equal(host.querySelector('h1'), null)
    button(host, '登录').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '用量报表')
    assert.equal(window.location.hash, '#usage-reports?protocol=gemini')
    window.dispatchEvent(new CustomEvent('gateway:unauthorized'))
    await settle()
    assert.equal(window.location.hash, '')
  })

  it('keeps search text and key identifiers in memory across back and forward navigation', async () => {
    await mount('/#logs?q=private&clientKeyId=caller&requestId=secret&protocol=gemini&traceId=traced&errorCode=bad%0Atext&model=' + 'a'.repeat(201))
    assert.equal(window.location.hash, '#logs?protocol=gemini')
    button(host, '筛选日志').click()
    await settle()
    assert.equal(window.location.hash, '#logs?protocol=gemini')
    assert.doesNotMatch(JSON.stringify(window.history.state), /private|caller|secret/)
    button(host.querySelector('nav'), '提供商').click()
    await settle()
    const returned = new Promise(resolve => window.addEventListener('popstate', resolve, { once: true }))
    window.history.back()
    await returned
    await settle()
    assert.equal(button(host, '筛选日志').title, 'private')
  })

  it('round-trips structured log links and drops filters without their parent channel', async () => {
    await mount('/#logs?attemptKeyId=k&attemptError=bad&model=vendor%2Fmodel&upstreamModel=provider%3A1&outcome=failed')
    const shared = new URLSearchParams(window.location.hash.split('?')[1])
    assert.deepEqual(Object.fromEntries(shared), { model: 'vendor/model', upstreamModel: 'provider:1', outcome: 'failed' })
  })

  it('restores shared navigation and page filters from the query hash', async () => {
    await mount('/#usage-reports?from=1799990000000&to=1800000000000&protocol=gemini')
    assert.equal(text(host.querySelector('h1')), '用量报表')
    button(host.querySelector('nav'), '请求日志').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '请求日志')
    const returned = new Promise(resolve => window.addEventListener('popstate', resolve, { once: true }))
    window.history.back()
    await returned
    await nextTick()
    assert.equal(text(host.querySelector('h1')), '用量报表')
    assert.match(window.location.hash, /protocol=gemini/)
  })

  it('does not discard forward history when a dirty form cancels a back action', async () => {
    const popped = () => new Promise(resolve => window.addEventListener('popstate', resolve, { once: true }))
    await mount()
    button(host.querySelector('nav'), '请求日志').click()
    await settle()
    window.history.back()
    await popped()
    await settle()
    makeDraft()
    window.history.back()
    await popped()
    await popped()
    assert.equal(confirmCalls.length, 1)
    assert.equal(window.location.hash, '#model-routes')
    confirmResult = true
    window.history.forward()
    await popped()
    await settle()
    assert.equal(text(host.querySelector('h1')), '请求日志')
  })
  function makeDraft() {
    const select = host.querySelector('select[aria-label="第一顺位"]')
    select.value = 'channel-a'
    select.dispatchEvent(new Event('change', { bubbles: true }))
  }

  it('路由诊断打开指定密钥，离开保护生效，返回时只恢复一次原模型', async () => {
    await mount('/#model-routes', false, routingFixture())
    button(host, '管理密钥').click()
    await settle()
    assert.equal(window.location.hash, '#channels')
    assert.doesNotMatch(JSON.stringify(window.history.state), /channel-b|key-b|vendor/)
    assert.equal(editor.editingId.value, entryB.channelId)
    assert.equal(editor.activeFormSection.value, 'keys')
    assert.equal(editor.selectedChannelKey.value.id, entryB.credentialId)
    assert.equal(editor.expandedChannelKeyId.value, editor.selectedChannelKey.value.localId)
    assert.equal(editor.selectedChannelKey.value.state, 'MANUAL_DISABLED')
    assert.equal(editor.isFormDirty.value, false)
    editor.form.name = '尚未保存'
    button(host.querySelector('nav'), '模型路由').click()
    await settle()
    assert.equal(window.location.hash, '#channels')
    assert.match(confirmCalls[0], /渠道配置尚未保存/)

    confirmResult = true
    fixture.list.unshift({ ...fixture.list[0], modelId: 'new-first-model' })
    const returned = new Promise(resolve => window.addEventListener('popstate', resolve, { once: true }))
    window.history.back()
    await returned
    await settle()
    assert.equal(window.location.hash, '#model-routes')
    assert.equal(text(host.querySelector('.route-model-item.selected .route-model-name')), modelId)
    button(host.querySelector('nav'), '提供商').click()
    await settle()
    assert.equal(editor.showForm.value, false)
    button(host.querySelector('nav'), '模型路由').click()
    await settle()
    assert.equal(text(host.querySelector('.route-model-item.selected .route-model-name')), 'new-first-model')
    assert.deepEqual(fixture.puts, [])
  })

  it('取消放弃首选渠道草稿后，普通导航不会误开密钥', async () => {
    await mount('/#model-routes', false, routingFixture())
    const select = host.querySelector('select[aria-label="第二顺位"]')
    select.value = entryA.channelId
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await nextTick()
    button(host, '管理密钥').click()
    await settle()
    assert.equal(window.location.hash, '#model-routes')
    assert.equal(select.value, entryA.channelId)
    assert.match(confirmCalls[0], /首选顺序尚未保存/)
    confirmResult = true
    button(host.querySelector('nav'), '提供商').click()
    await settle()
    assert.equal(editor.showForm.value, false)
  })

  it('诊断关联的密钥已移除时避免打开同渠道首把密钥', async () => {
    const data = routingFixture()
    data.channels[0].keys.pop()
    await mount('/#model-routes', false, data)
    button(host, '管理密钥').click()
    await settle()
    assert.equal(editor.showForm.value, false)
    assert.equal(editor.editingId.value, null)
    assert.equal(editor.props.pendingBinding, null)
  })

  it('退出登录后不再恢复上次诊断的模型', async () => {
    await mount('/#model-routes', false, routingFixture())
    button(host, '管理密钥').click()
    await settle()
    button(host, '退出登录').click()
    await settle()
    fixture.list.unshift({ ...fixture.list[0], modelId: 'first-after-login' })
    button(host, '登录').click()
    await settle()
    button(host.querySelector('nav'), '模型路由').click()
    await settle()
    assert.equal(text(host.querySelector('.route-model-item.selected .route-model-name')), 'first-after-login')
  })

  it('路由的渠道停用操作进入路由分区，代理池入口仍定位密钥', async () => {
    const data = routingFixture()
    data.detail.preferredChannels[0].reason = 'channel_disabled'
    data.detail.preferredChannels[0].enabled = false
    data.channels[0].enabled = false
    await mount('/#model-routes', false, data)
    button(host, '管理渠道').click()
    await settle()
    assert.equal(editor.activeFormSection.value, 'routing')
    assert.equal(editor.form.enabled, false)
    button(host.querySelector('nav'), '系统配置').click()
    await settle()
    button(host, '编辑代理绑定').click()
    await settle()
    assert.equal(editor.activeFormSection.value, 'keys')
    assert.equal(editor.selectedChannelKey.value.id, entryB.credentialId)
  })
  before(async () => {
    server = await createServer({ root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false, cacheDir: join(tmpdir(), 'prism-app-navigation-tests'), plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false, proxy: {} }, appType: 'custom' })
    const icon = await loadClientComponent(server, 'Icon')
    const inert = { render: () => h('div') }
    routeComponent = await loadClientComponent(server, 'ModelRoutesView', { Icon: icon })
    const channels = (await server.ssrLoadModule('/src/components/ChannelsView.vue')).default
    const channelsStub = {
      ...channels,
      render: () => h('div'),
      setup(props, context) {
        if (!fixture.channels) {
          context.expose({ canLeave: () => channelsCanLeave })
          return
        }
        editor = channels.setup(props, context)
        return editor
      },
    }
    const liveRoutingStub = { render: () => h('div', { class: 'test-live-routing' }) }
    const components = {
      Icon: icon,
      ToastStack: inert,
      GatewayStatus: inert,
      CopyButton: inert,
      LoginView: { setup: (_, { emit }) => () => h('button', { onClick: () => emit('authenticated', { username: 'admin' }) }, '登录') },
      ChannelsView: channelsStub,
      ModelRoutesView: routeComponent,
      ModelRouteLiveView: liveRoutingStub,
      ClientKeysView: inert,
      LogsView: {
        props: ['initialState'],
        setup: (props, { emit }) => () => h('button', {
          title: props.initialState.q,
          onClick: () => emit('state-change', { protocol: 'gemini', q: 'private', clientKeyId: 'caller', requestId: 'secret' }),
        }, '筛选日志'),
      },
      UsageReportsView: inert,
      AdminAuditLogsView: inert,
      SystemSettingsView: { setup: (_, { emit }) => () => h('button', {
        onClick: () => emit('edit-binding', { channelId: entryB.channelId, keyId: entryB.credentialId }),
      }, '编辑代理绑定') },
      AccountSettingsModal: inert,
      ThemeToggle: inert,
      InfoPopover: inert,
    }
    appComponent = await loadClientComponent(server, 'App', components)
  })
  afterEach(async () => {
    app?.unmount(); app = null
    await settle()
    host?.remove(); host = null
    globalThis.fetch = window.fetch = originalFetch
    window.confirm = originalConfirm
  })
  after(async () => { await server?.close(); dom.window.close() })

  it('keeps a dirty pin draft when navigation is canceled and leaves after confirmation', async () => {
    await mount()
    makeDraft()
    button(host.querySelector('nav'), '提供商').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '模型路由')
    assert.equal(confirmCalls.length, 1)
    assert.match(confirmCalls[0], /未保存.*离开页面将丢弃修改/)

    confirmResult = true
    button(host.querySelector('nav'), '提供商').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '提供商')
    assert.equal(confirmCalls.length, 2)
  })

  it('keeps the providers view while its model drafts refuse to leave', async () => {
    await mount()
    button(host.querySelector('nav'), '提供商').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '提供商')

    channelsCanLeave = false
    button(host.querySelector('nav'), '模型路由').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '提供商', 'dirty provider drafts block sidebar navigation')
    button(host, '退出登录').click()
    await settle()
    assert.ok(host.querySelector('.app-shell'), 'dirty provider drafts block logout')

    channelsCanLeave = true
    button(host.querySelector('nav'), '模型路由').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '模型路由')
  })

  it('opens the live routing view from navigation', async () => {
    await mount()
    button(host.querySelector('nav'), '实时路由').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '实时路由')
    assert.ok(host.querySelector('.test-live-routing'))
  })

  it('protects dirty pin drafts on explicit logout', async () => {
    await mount()
    makeDraft()
    button(host, '退出登录').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '模型路由')
    assert.equal(fixture.logoutCalls, 0)
    assert.equal(confirmCalls.length, 1)

    confirmResult = true
    button(host, '退出登录').click()
    await settle()
    assert.equal(host.querySelector('.app-shell'), null)
    assert.equal(fixture.logoutCalls, 1)
    assert.equal(confirmCalls.length, 2)
  })

  it('blocks navigation while a pin is saving', async () => {
    await mount()
    makeDraft()
    await settle()
    fixture.pendingPut = {}
    button(host, '保存顺序').click()
    await nextTick()
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').disabled, true)

    button(host.querySelector('nav'), '提供商').click()
    button(host, '退出登录').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '模型路由')
    assert.equal(fixture.logoutCalls, 0)
    assert.equal(confirmCalls.length, 0)

    fixture.pendingPut.resolve()
    fixture.pendingPut = null
    await settle()
    assert.match(text(host.querySelector('[role="status"]')), /首选顺序已保存/)
    button(host.querySelector('nav'), '提供商').click()
    await settle()
    assert.equal(text(host.querySelector('h1')), '提供商')
  })

  it('locks pin editing while logout is waiting for the server', async () => {
    await mount()
    fixture.pendingLogout = {}
    button(host, '退出登录').click()
    await settle()
    assert.equal(fixture.logoutCalls, 1)
    assert.equal(host.querySelector('.app-shell').hasAttribute('inert'), true)
    assert.equal(confirmCalls.length, 0)
    assert.equal(host.querySelector('select[aria-label="第一顺位"]').disabled, true)
    assert.equal(button(host, '保存顺序').disabled, true)
    fixture.pendingLogout.resolve()
    await settle()
    assert.equal(host.querySelector('.app-shell'), null)
  })

  it('restores focus to the drawer trigger on Escape only when focus is inside the sidebar', async () => {
    await mount()
    const openButton = host.querySelector('button[aria-label="打开导航"]')
    const sidebar = host.querySelector('aside.sidebar')
    const navButton = button(sidebar.querySelector('nav'), '提供商')
    const outsideButton = host.querySelector('button[aria-label="打开账户设置"]')

    openButton.click()
    await nextTick()
    assert.ok(sidebar.classList.contains('is-open'))
    navButton.focus()
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await nextTick()
    assert.equal(sidebar.classList.contains('is-open'), false)
    assert.equal(document.activeElement, openButton)

    openButton.click()
    await nextTick()
    assert.ok(sidebar.classList.contains('is-open'))
    outsideButton.focus()
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await nextTick()
    assert.equal(sidebar.classList.contains('is-open'), false)
    assert.equal(document.activeElement, outsideButton)
  })
})
