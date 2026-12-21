import { after, afterEach, before, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost', pretendToBeVisual: true })
for (const key of ['window', 'document', 'navigator', 'HTMLElement', 'Element', 'Node', 'SVGElement', 'Event', 'CustomEvent', 'MutationObserver']) {
  Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true })
}
globalThis.getComputedStyle = dom.window.getComputedStyle.bind(dom.window)
globalThis.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window)
globalThis.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window)
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} }
dom.window.scrollTo = () => {}

const { compile, createApp, nextTick, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const headless = await import('@headlessui/vue')

const originalFetch = globalThis.fetch
const originalConfirm = window.confirm
const response = (body, status = 200) => new Response(JSON.stringify(body), { status })
const button = text => [...document.querySelectorAll('button')].find(element => element.textContent.trim() === text)
const field = text => [...document.querySelectorAll('label.field')].find(element => element.querySelector('span')?.textContent === text)?.querySelector('input,select,textarea')
async function settle() { await nextTick(); await delay(25); await nextTick() }
async function input(element, value) {
  assert.ok(element)
  element.value = value
  element.dispatchEvent(new Event('input', { bubbles: true }))
  await settle()
}

describe('出口代理池合并白名单后的交互', () => {
  let server, poolModal, systemView, app, proxies, calls, emitted, confirmCalls

  async function component(name, children = {}) {
    const loaded = (await server.ssrLoadModule('/src/components/' + name + '.vue')).default
    const { descriptor } = parse(readFileSync(new URL('../src/components/' + name + '.vue', import.meta.url), 'utf8'))
    return {
      ...loaded, ssrRender: undefined, render: compile(descriptor.template.content), components: { ...headless, ...children },
      setup(props, context) { return { ...loaded.setup(props, context), ...children } },
    }
  }

  before(async () => {
    server = await createServer({ root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    const icon = await component('Icon')
    const modalBase = await component('Modal', { Icon: icon })
    const secret = await component('SecretInput', { Icon: icon })
    poolModal = await component('EgressProxyPoolModal', { Modal: modalBase, SecretInput: secret })
    systemView = await component('SystemSettingsView', {
      Icon: icon,
      EgressProxyPoolModal: poolModal,
      ModelTestSettingsModal: { render: () => null },
      ModelSyncSettingsModal: { render: () => null },
      UpstreamRequestSettingsModal: { render: () => null },
      WebSearchSettingsModal: { render: () => null },
      KeyAutoDisableSettingsModal: { render: () => null },
      NotificationSettingsModal: { render: () => null },
      RetentionSettingsModal: { render: () => null },
    })
  })

  beforeEach(() => {
    proxies = [
      {
        id: 'proxy-12345678',
        name: '东京出口',
        url: 'http://egress.example.com:8080',
        username: null,
        passwordSet: false,
        revision: 1,
        bindings: [
          { channelId: 'channel-a', channelName: 'OpenAI', keyId: 'key-1', keyName: '主密钥', state: 'ACTIVE' },
        ],
      },
    ]
    calls = []
    emitted = []
    confirmCalls = 0
    window.confirm = () => { confirmCalls++; return true }
    globalThis.fetch = async (url, init = {}) => {
      const method = init.method || 'GET'
      const parsed = new URL(String(url), 'http://localhost')
      const path = parsed.pathname.replace('/admin/api', '')
      calls.push({ path, search: parsed.search, method, body: init.body ? JSON.parse(init.body) : null })
      if (path === '/channel-egress-settings') throw new Error('Unexpected allowlist request')
      if (path === '/egress-proxies' && method === 'GET') return response(proxies)
      if (path === '/egress-proxies' && method === 'POST') {
        const payload = JSON.parse(init.body)
        const created = { id: 'proxy-87654321', name: payload.name, url: payload.url, username: null, passwordSet: false, revision: 0, bindings: [] }
        proxies = [...proxies, created]
        return response(created, 201)
      }
      const fixtures = {
        '/model-test-settings': { defaultPrompt: 'test', updatedAt: 0 },
        '/upstream-model-sync-settings': { cronExpression: '*/5 * * * *', timeZone: 'Asia/Shanghai', updatedAt: 0 },
        '/upstream-request-settings': { overrides: { headers: {}, body: {}, protocols: {} }, profiles: [], updatedAt: 0, headerCatalog: {} },
        '/system-prompt-settings': { enabled: false, rules: [], updatedAt: 0 },
        '/web-search-settings': { enabled: false, provider: 'tavily', apiKeySource: 'none', source: 'settings', maxResults: 3, maxRounds: 2, updatedAt: 0 },
        '/key-auto-disable-settings': { enabled: false, rules: [], updatedAt: 0 },
        '/notification-settings': { enabled: false, consecutiveFailureThreshold: 5, updatedAt: 0 },
        '/request-log-retention': { cleanupEnabled: false, updatedAt: 0 },
      }
      if (path in fixtures) return response(fixtures[path])
      throw new Error('Unexpected request: ' + method + ' ' + url)
    }
  })

  afterEach(async () => {
    app?.unmount()
    app = null
    await settle()
    document.body.innerHTML = ''
    window.confirm = originalConfirm
    globalThis.fetch = originalFetch
  })
  after(async () => { await server.close(); dom.window.close() })

  async function mount(view) {
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp(view, { onChanged: () => emitted.push('changed'), onClose: () => emitted.push('close') })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(root)
    await settle()
  }

  it('直接保存非回环代理且不请求白名单或弹出确认框', async () => {
    await mount(poolModal)
    button('添加代理').click()
    await settle()
    assert.match(document.body.textContent, /支持任意 http:\/\/ 或 socks5:\/\/ 代理地址，保存后即可供渠道密钥绑定/)
    await input(field('代理名称'), '新加坡出口')
    await input(field('代理地址'), 'http://sg.example.com:8080')
    document.querySelector('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    await settle()

    assert.equal(confirmCalls, 0)
    assert.deepEqual(emitted, ['changed'])
    assert.deepEqual(
      calls.filter(call => call.path === '/egress-proxies' && call.method === 'POST').map(call => call.body.url),
      ['http://sg.example.com:8080'],
    )
    assert.equal(calls.some(call => call.path === '/channel-egress-settings'), false)
  })

  it('系统配置仅展示出口代理池卡片并在变更后刷新统计', async () => {
    await mount(systemView)
    assert.match(document.body.textContent, /1 个代理 · 1 个绑定密钥/)
    assert.match(document.body.textContent, /已关联 1 个提供商 · HTTP \/ SOCKS5/)
    assert.doesNotMatch(document.body.textContent, /渠道出口代理白名单/)
    assert.equal(calls.some(call => call.path === '/channel-egress-settings'), false)

    document.querySelector('[aria-label="编辑：出口代理池"]').click()
    await settle()
    button('添加代理').click()
    await settle()
    await input(field('代理名称'), '新加坡出口')
    await input(field('代理地址'), 'socks5://sg.example.com:1080')
    document.querySelector('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    await settle()

    assert.match(document.body.textContent, /2 个代理 · 1 个绑定密钥/)
    assert.equal(calls.some(call => call.path === '/channel-egress-settings'), false)
  })

  it('连续刷新重叠时仅由最新请求更新代理池卡片统计', async () => {
    const resolvers = []
    let getCount = 0
    globalThis.fetch = async (url, init = {}) => {
      const method = init.method || 'GET'
      const parsed = new URL(String(url), 'http://localhost')
      const path = parsed.pathname.replace('/admin/api', '')
      if (path === '/egress-proxies' && method === 'GET') {
        const index = ++getCount
        if (index === 1) return response(proxies)
        return await new Promise(resolve => {
          resolvers.push(resolve)
        })
      }
      if (path === '/egress-proxies' && method === 'POST') {
        const payload = JSON.parse(init.body)
        const created = { id: 'proxy-' + Math.random().toString(16).slice(2, 10), name: payload.name, url: payload.url, username: null, passwordSet: false, revision: 0, bindings: [] }
        proxies = [...proxies, created]
        return response(created, 201)
      }
      const fixtures = {
        '/model-test-settings': { defaultPrompt: 'test', updatedAt: 0 },
        '/upstream-model-sync-settings': { cronExpression: '*/5 * * * *', timeZone: 'Asia/Shanghai', updatedAt: 0 },
        '/upstream-request-settings': { overrides: { headers: {}, body: {}, protocols: {} }, profiles: [], updatedAt: 0, headerCatalog: {} },
        '/system-prompt-settings': { enabled: false, rules: [], updatedAt: 0 },
        '/web-search-settings': { enabled: false, provider: 'tavily', apiKeySource: 'none', source: 'settings', maxResults: 3, maxRounds: 2, updatedAt: 0 },
        '/key-auto-disable-settings': { enabled: false, rules: [], updatedAt: 0 },
        '/notification-settings': { enabled: false, consecutiveFailureThreshold: 5, updatedAt: 0 },
        '/request-log-retention': { cleanupEnabled: false, updatedAt: 0 },
      }
      if (path in fixtures) return response(fixtures[path])
      throw new Error('Unexpected request: ' + method + ' ' + url)
    }

    await mount(systemView)
    assert.match(document.body.textContent, /1 个代理 · 1 个绑定密钥/)

    document.querySelector('[aria-label="编辑：出口代理池"]').click()
    await settle()
    const stalePopupLoad = resolvers.shift()
    stalePopupLoad(response(proxies))
    await settle()

    button('添加代理').click()
    await settle()
    await input(field('代理名称'), '新加坡出口')
    await input(field('代理地址'), 'http://sg.example.com:8080')
    document.querySelector('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    await settle()
    const firstCardRefresh = resolvers.shift()
    const firstPopupRefresh = resolvers.shift()
    firstPopupRefresh(response(proxies))
    await settle()

    button('添加代理').click()
    await settle()
    await input(field('代理名称'), '美西出口')
    await input(field('代理地址'), 'socks5://us.example.com:1080')
    document.querySelector('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    await settle()
    const secondCardRefresh = resolvers.shift()
    const secondPopupRefresh = resolvers.shift()

    // 第二次刷新先返回（3 个代理），第一次刷新后返回（2 个代理），卡片不得回退。
    secondCardRefresh(response([
      ...proxies,
    ]))
    secondPopupRefresh(response(proxies))
    await settle()
    assert.match(document.body.textContent, /3 个代理 · 1 个绑定密钥/)

    firstCardRefresh(response(proxies.slice(0, 2)))
    await settle()
    assert.match(document.body.textContent, /3 个代理 · 1 个绑定密钥/)
  })
})
