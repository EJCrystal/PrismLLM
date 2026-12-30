import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'http://localhost/', pretendToBeVisual: true })
for (const name of ['window', 'document', 'Document', 'Node', 'Element', 'HTMLElement', 'HTMLInputElement', 'HTMLTextAreaElement', 'SVGElement', 'Event', 'MutationObserver']) {
  globalThis[name] = dom.window[name]
}
globalThis.getComputedStyle = dom.window.getComputedStyle.bind(dom.window)
const runtime = await import('vue')
const { createApp, h, nextTick, ssrContextKey } = runtime
const { parse } = await import('@vue/compiler-sfc')
const { compile } = await import('@vue/compiler-dom')
const { transform } = await import('esbuild')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const originalFetch = globalThis.fetch

const unrestricted = () => ({ channels: { mode: 'unrestricted', ids: [] }, channelKeys: { mode: 'unrestricted', keys: [] }, models: { mode: 'unrestricted', ids: [] } })
function fixture(ipPolicy = { allowlist: ['203.0.113.0/24', '2001:db8::/32'], denylist: ['203.0.113.9'] }) {
  return {
    id: 'key-1', name: 'scoped-client', keyPrefix: 'sk-gw-test', enabled: true, expiresAt: null,
    dailyTokenLimit: null, dailyUsdLimit: null, dailyRequestLimit: null,
    dailyResetTimezone: 'UTC', dailyResetTime: '00:00',
    maxConcurrentRequests: null, requestsPerMinute: null,
    quotaUsage: { dailyTokens: 0, dailyUsdCost: '0', dailyRequests: 0, concurrentRequests: 0, currentMinuteRequests: 0 },
    createdAt: 0, rotatedAt: null, revokedAt: null, accessPolicy: unrestricted(), ipPolicy,
  }
}

describe('调用方密钥页面 IP 规则交互', () => {
  let server, component, app, requests, records, toasts, view
  const settle = async () => { await nextTick(); await delay(35); await nextTick() }
  const button = label => [...document.querySelectorAll('button')].find(node => node.textContent.trim() === label || node.getAttribute('aria-label') === label || node.getAttribute('title') === label)
  async function click(label) {
    assert.ok(button(label), 'missing button: ' + label)
    button(label).click()
    await settle()
  }
  async function input(selector, value) {
    const element = document.querySelector(selector)
    assert.ok(element, selector)
    element.value = value
    element.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()
  }
  before(async () => {
    server = await createServer({ root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    const loaded = (await server.ssrLoadModule('/src/components/ClientKeysView.vue')).default
    toasts = (await server.ssrLoadModule('/src/toast.ts')).toasts
    const { descriptor } = parse(readFileSync(new URL('../src/components/ClientKeysView.vue', import.meta.url), 'utf8'))
    const compiled = compile(descriptor.template.content, { mode: 'function', prefixIdentifiers: true, expressionPlugins: ['typescript'] })
    const { code } = await transform(compiled.code, { loader: 'ts' })
    const empty = { render: () => null }
    const components = {
      Icon: empty, CopyButton: empty, ClientKeyAccessFields: empty, ErrorState: empty, TablePlaceholder: empty,
      ResponsesConnections: empty, RoutePreview: empty,
      ActionMenu: { emits: ['select'], setup: (_, { emit }) => () => h('button', { onClick: () => emit('select', 'rotate') }, '轮换密钥') },
      Modal: {
        props: ['title'], emits: ['close'],
        setup: (props, { slots, emit }) => () => h('section', { role: 'dialog', 'aria-label': props.title }, [
          h('button', { onClick: () => emit('close') }, '关闭弹窗'), slots.default?.(), slots.footer?.(),
        ]),
      },
    }
    component = { ...loaded, ssrRender: undefined, render: new Function('Vue', code)(runtime), components, setup(props, context) { return { ...loaded.setup(props, context), ...components } } }
  })
  afterEach(() => {
    app?.unmount()
    app = null
    document.body.innerHTML = ''
    globalThis.fetch = originalFetch
    if (toasts) toasts.splice(0)
  })
  after(async () => { await server?.close(); dom.window.close() })

  async function mount(keys = [fixture()]) {
    records = keys
    requests = []
    globalThis.fetch = async (url, options = {}) => {
      const method = options.method ?? 'GET'
      const body = options.body ? JSON.parse(options.body) : null
      requests.push({ url, method, body })
      let result = {}
      if (url === '/admin/api/client-keys' && method === 'GET') result = records
      else if (method === 'PUT') result = { ...records[0], ...body }
      else if (method === 'POST') result = { ...fixture(), ...body, key: 'sk-gw-once' }
      return new Response(JSON.stringify(result), { status: method === 'POST' ? 201 : 200, headers: { 'Content-Type': 'application/json' } })
    }
    const container = document.createElement('div')
    document.body.append(container)
    app = createApp({ render: () => h(component, { ref: value => { view = value } }) })
    app.directive('scroll-hint', {})
    app.provide(ssrContextKey, {})
    app.mount(container)
    await settle()
  }

  it('保护生成中的密钥，直到用户明确确认保存', async t => {
    await mount()
    await click('新建密钥')
    await input('input[placeholder="例如 search-service"]', 'service')
    const reply = Promise.withResolvers()
    const refresh = Promise.withResolvers()
    const previous = globalThis.fetch
    globalThis.fetch = (url, options) => {
      if (options?.method === 'POST') return reply.promise
      if (url === '/admin/api/client-keys') return refresh.promise
      return previous(url, options)
    }
    await click('创建密钥')
    await click('关闭弹窗')
    assert.equal(button('取消').disabled, true)
    assert.equal(view.canLeave(), false)
    assert.equal(window.dispatchEvent(new Event('beforeunload', { cancelable: true })), false)
    reply.resolve(new Response(JSON.stringify({ ...fixture(), key: 'sk-gw-once' }), { status: 201 }))
    await settle()
    assert.equal(view.canLeave(), false)
    assert.equal(document.querySelector('.secret-value code').textContent, 'sk-gw-once')
    const confirm = t.mock.method(window, 'confirm', () => false)
    await click('关闭弹窗')
    assert.equal(confirm.mock.callCount(), 1)
    assert.equal(view.canLeave(), false)
    assert.equal(document.querySelector('.secret-value code').textContent, 'sk-gw-once')
    await click('我已保存')
    assert.equal(confirm.mock.callCount(), 1)
    assert.equal(view.canLeave(), true)
    const leaving = new Event('beforeunload', { cancelable: true })
    assert.equal(window.dispatchEvent(leaving), true)
    assert.equal(leaving.defaultPrevented, false)
    refresh.resolve(new Response(JSON.stringify([fixture()])))
    await settle()
  })

  for (const rotation of [false, true]) {
    it((rotation ? '轮换成功但 JSON 无效' : '创建成功但缺少明文') + '时保留离开保护直到用户确认轮换提示', async t => {
      await mount()
      const baseFetch = globalThis.fetch
      globalThis.fetch = async (url, options) => options?.method === 'POST'
        ? new Response(rotation ? '{' : JSON.stringify(fixture()), { status: rotation ? 200 : 201 })
        : baseFetch(url, options)
      if (rotation) {
        t.mock.method(window, 'confirm', () => true)
        await click('轮换密钥')
      } else {
        await click('新建密钥')
        await input('input[placeholder="例如 search-service"]', 'scoped-client')
        await click('创建密钥')
      }
      assert.equal(document.querySelector('.secret-value'), null)
      assert.match(document.querySelector('[role="dialog"] [role="alert"]').textContent, /scoped-client.*轮换密钥/)
      assert.equal(view.canLeave(), false)
      assert.equal(window.dispatchEvent(new Event('beforeunload', { cancelable: true })), false)
      assert.equal(button('新建密钥').disabled, true)
      await click('我已知晓，返回列表')
      assert.equal(view.canLeave(), true)
      assert.equal(window.dispatchEvent(new Event('beforeunload', { cancelable: true })), true)
      assert.equal(document.querySelector('input[type="search"]').value, rotation ? 'key-1' : 'scoped-client')
    })
  }

  it('编辑时逐行回显并完整提交两份名单', async () => {
    await mount()
    assert.match(document.body.textContent, /IP 白名单 2 · IP 黑名单 1/)
    await click('编辑')
    assert.equal(document.querySelector('#client-key-ip-allowlist').value, '203.0.113.0/24\n2001:db8::/32')
    assert.equal(document.querySelector('#client-key-ip-denylist').value, '203.0.113.9')
    await input('#client-key-ip-allowlist', '198.51.100.0/24\n::1')
    await input('#client-key-ip-denylist', '198.51.100.9，198.51.100.10')
    await click('保存修改')
    assert.deepEqual(requests.find(request => request.method === 'PUT').body.ipPolicy, {
      allowlist: ['198.51.100.0/24', '::1'], denylist: ['198.51.100.9', '198.51.100.10'],
    })
  })

  it('启停省略 IP 策略，避免覆盖已有规则', async () => {
    await mount()
    await click('停用')
    const update = requests.find(request => request.method === 'PUT').body
    assert.equal(update.enabled, false)
    assert.equal(Object.hasOwn(update, 'ipPolicy'), false)
  })

  it('新建时清空上次编辑草稿，空输入显式清除限制', async () => {
    await mount()
    await click('编辑')
    await click('取消')
    await click('新建密钥')
    assert.equal(document.querySelector('#client-key-ip-allowlist').value, '')
    assert.equal(document.querySelector('#client-key-ip-denylist').value, '')
    await input('input[placeholder="例如 search-service"]', 'new-client')
    await click('创建密钥')
    assert.deepEqual(requests.find(request => request.method === 'POST').body.ipPolicy, { allowlist: [], denylist: [] })
  })

  it('旧响应没有 IP 策略时仍能打开编辑表单', async () => {
    const old = fixture()
    delete old.ipPolicy
    await mount([old])
    await click('编辑')
    assert.equal(document.querySelector('#client-key-ip-allowlist').value, '')
    assert.equal(document.querySelector('#client-key-ip-denylist').value, '')
  })

  it('编辑时回显并提交每日请求上限与重置规则', async () => {
    await mount([{
      ...fixture(),
      dailyRequestLimit: 120,
      dailyResetTimezone: 'Asia/Shanghai',
      dailyResetTime: '08:30',
    }])
    await click('编辑')
    assert.equal(document.querySelector('#client-key-daily-request-limit').value, '120')
    assert.equal(document.querySelector('#client-key-daily-reset-timezone').value, 'Asia/Shanghai')
    assert.equal(document.querySelector('#client-key-daily-reset-time').value, '08:30')
    await input('#client-key-daily-request-limit', '300')
    await input('#client-key-daily-reset-timezone', 'America/New_York')
    await input('#client-key-daily-reset-time', '12:15')
    await click('保存修改')
    const update = requests.find(request => request.method === 'PUT').body
    assert.equal(update.dailyRequestLimit, 300)
    assert.equal(update.dailyResetTimezone, 'America/New_York')
    assert.equal(update.dailyResetTime, '12:15')
  })

  it('编辑时保留并提交大额每日费用上限的小数精度', async () => {
    await mount([{ ...fixture(), dailyUsdLimit: '9999999999.99999999' }])
    await click('编辑')
    assert.equal(document.querySelector('#client-key-daily-usd-limit').value, '9999999999.99999999')
    await click('保存修改')
    const update = requests.find(request => request.method === 'PUT').body
    assert.equal(update.dailyUsdLimit, '9999999999.99999999')
  })

  it('启停不提交额度与重置快照，避免覆盖其他管理员修改', async () => {
    await mount([{
      ...fixture(),
      dailyRequestLimit: 50,
      dailyResetTimezone: 'Asia/Tokyo',
      dailyResetTime: '09:00',
    }])
    await click('停用')
    const update = requests.find(request => request.method === 'PUT').body
    assert.equal(update.enabled, false)
    assert.equal(Object.hasOwn(update, 'dailyRequestLimit'), false)
    assert.equal(Object.hasOwn(update, 'dailyResetTimezone'), false)
    assert.equal(Object.hasOwn(update, 'dailyResetTime'), false)
  })

  it('新建密钥重置为 UTC 00:00 并清空上次编辑的每日配置', async () => {
    await mount([{
      ...fixture(),
      dailyRequestLimit: 50,
      dailyResetTimezone: 'Asia/Tokyo',
      dailyResetTime: '09:00',
    }])
    await click('编辑')
    await click('取消')
    await click('新建密钥')
    assert.equal(document.querySelector('#client-key-daily-request-limit').value, '')
    assert.equal(document.querySelector('#client-key-daily-reset-timezone').value, 'UTC')
    assert.equal(document.querySelector('#client-key-daily-reset-time').value, '00:00')
  })

  it('启停遇到配置版本冲突时刷新列表并提示重新操作', async () => {
    await mount()
    const baseFetch = globalThis.fetch
    let getCount = 0
    globalThis.fetch = async (url, options = {}) => {
      const method = options.method ?? 'GET'
      if (method === 'GET') getCount++
      if (method === 'PUT') {
        return new Response(
          JSON.stringify({ error: { code: 'client_key_update_conflict', message: '配置已变化' } }),
          { status: 409, headers: { 'Content-Type': 'application/json' } },
        )
      }
      return baseFetch(url, options)
    }
    await click('停用')
    assert.equal(getCount, 1)
    assert.ok(toasts.some((item) => item.message.includes('密钥配置已变化，已刷新列表，请重新操作')))
  })

  it('保存遇到配置版本冲突时刷新列表并提示重新打开编辑', async () => {
    await mount()
    await click('编辑')
    const baseFetch = globalThis.fetch
    let getCount = 0
    globalThis.fetch = async (url, options = {}) => {
      const method = options.method ?? 'GET'
      if (method === 'GET') getCount++
      if (method === 'PUT') {
        return new Response(
          JSON.stringify({ error: { code: 'client_key_update_conflict', message: '配置已变化' } }),
          { status: 409, headers: { 'Content-Type': 'application/json' } },
        )
      }
      return baseFetch(url, options)
    }
    await click('保存修改')
    assert.equal(getCount, 1)
    assert.ok(toasts.some((item) => item.message.includes('密钥配置已变化，已刷新列表，请重新打开编辑后再保存')))
  })
})
