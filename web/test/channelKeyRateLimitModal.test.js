import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })
for (const key of ['window', 'document', 'navigator', 'Document', 'HTMLElement', 'HTMLInputElement', 'HTMLButtonElement', 'Element', 'Node', 'SVGElement', 'Event']) {
  Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true })
}
const { compile, createApp, h, nextTick, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default

async function settle() { await nextTick(); await delay(25); await nextTick() }
const button = text => [...document.querySelectorAll('button')].find(element => element.textContent.trim() === text)
const field = text => [...document.querySelectorAll('label.field')]
  .find(element => element.querySelector('span')?.textContent === text)?.querySelector('input,select,textarea')
async function input(element, value) {
  assert.ok(element)
  element.value = value
  element.dispatchEvent(new Event('input', { bubbles: true }))
  await settle()
}

describe('渠道密钥限流弹窗每日额度', () => {
  let server, modal, app, saved

  before(async () => {
    server = await createServer({
      root: fileURLToPath(new URL('../', import.meta.url)),
      configFile: false,
      plugins: [vue()],
      optimizeDeps: { noDiscovery: true, include: [] },
      server: { middlewareMode: true, hmr: false },
      appType: 'custom',
    })
    const loaded = (await server.ssrLoadModule('/src/components/ChannelKeyRateLimitModal.vue')).default
    const { descriptor } = parse(readFileSync(new URL('../src/components/ChannelKeyRateLimitModal.vue', import.meta.url), 'utf8'))
    const modalBase = { props: ['title'], setup: (_, { slots }) => () => h('section', { role: 'dialog' }, [slots.default?.(), h('footer', slots.footer?.())]) }
    modal = {
      ...loaded,
      ssrRender: undefined,
      render: compile(descriptor.template.content),
      components: { Modal: modalBase },
      setup(props, context) { return { ...loaded.setup(props, context), Modal: modalBase } },
    }
  })

  afterEach(() => {
    app?.unmount()
    app = null
    document.body.innerHTML = ''
  })

  after(async () => {
    await server?.close()
    dom.window.close()
  })

  async function mount(rule, usage) {
    saved = []
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp({
      render: () => h(modal, { keyName: 'primary', rule, usage, onSave: value => saved.push(value) }),
    })
    app.provide(ssrContextKey, {})
    app.mount(root)
    await settle()
  }

  it('回显每日上限、重置规则与当前用量并提交完整规则', async () => {
    await mount({
      enabled: true,
      requestsPerMinute: 60,
      dailyRequestLimit: 100,
      dailyTokenLimit: 2_000_000,
      dailyUsdLimit: '5.5',
      dailyResetTimezone: 'Asia/Shanghai',
      dailyResetTime: '08:30',
    }, { requests: 3, tokens: 120, usdCost: '0.25' })

    assert.equal(field('每日请求上限').value, '100')
    assert.equal(field('每日 token 上限').value, '2000000')
    assert.equal(field('每日费用上限 ($)').value, '5.5')
    assert.equal(field('每日重置时区').value, 'Asia/Shanghai')
    assert.equal(field('每日重置时间').value, '08:30')
    assert.match(document.body.textContent, /本周期已用：请求 3 \/ 100 次 · token 120 \/ 2\.00M · \$0\.25 \/ 5\.5/)

    await input(field('每日请求上限'), '200')
    await input(field('每日 token 上限'), '3000')
    await input(field('每日费用上限 ($)'), '2.25')
    await input(field('每日重置时区'), 'UTC')
    await input(field('每日重置时间'), '12:15')
    button('应用规则').click()
    await settle()

    assert.deepEqual(saved[0], {
      enabled: true,
      requestsPerMinute: 60,
      maxConcurrentRequests: null,
      dailyRequestLimit: 200,
      dailyTokenLimit: 3000,
      dailyUsdLimit: '2.25',
      dailyResetTimezone: 'UTC',
      dailyResetTime: '12:15',
    })
  })

  it('非法重置时区在弹窗内提示且不提交', async () => {
    await mount({ enabled: true, dailyRequestLimit: 10 }, null)
    await input(field('每日重置时区'), 'Mars/Olympus')
    button('应用规则').click()
    await settle()

    assert.equal(saved.length, 0)
    assert.match(document.body.textContent, /每日重置时区无效/)
  })

  it('提交八位小数的每日费用上限', async () => {
    await mount({ enabled: true }, null)
    await input(field('每日费用上限 ($)'), '0.00000001')
    button('应用规则').click()
    await settle()

    assert.equal(saved.length, 1)
    assert.equal(saved[0].dailyUsdLimit, '0.00000001')
  })

  it('提交接近存储上界的八位小数费用上限且不丢精度', async () => {
    await mount({ enabled: true }, null)
    await input(field('每日费用上限 ($)'), '9999999999.99999999')
    assert.equal(field('每日费用上限 ($)').value, '9999999999.99999999')
    button('应用规则').click()
    await settle()

    assert.equal(saved.length, 1)
    assert.equal(saved[0].dailyUsdLimit, '9999999999.99999999')
  })
})
