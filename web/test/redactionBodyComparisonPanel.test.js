import { after, afterEach, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost', pretendToBeVisual: true })
for (const key of ['window', 'document', 'Document', 'navigator', 'HTMLElement', 'HTMLButtonElement', 'Element', 'Node', 'SVGElement', 'Event', 'CustomEvent', 'MutationObserver']) {
  Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true })
}
globalThis.getComputedStyle = dom.window.getComputedStyle.bind(dom.window)
const { compile, createApp, nextTick, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default

async function settle() {
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 10))
  await nextTick()
}

describe('RedactionBodyComparisonPanel', () => {
  let server, view, app

  before(async () => {
    server = await createServer({
      root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, plugins: [vue()],
      optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom',
    })
    const loaded = (await server.ssrLoadModule('/src/components/RedactionBodyComparisonPanel.vue')).default
    const { descriptor } = parse(readFileSync(new URL('../src/components/RedactionBodyComparisonPanel.vue', import.meta.url), 'utf8'))
    const stub = { render: () => null }
    view = {
      ...loaded,
      props: ['comparison'],
      ssrRender: undefined,
      render: compile(descriptor.template.content),
      components: { Icon: stub, CopyButton: stub },
      setup(props, context) { return { ...loaded.setup(props, context), Icon: stub, CopyButton: stub } },
    }
  })

  afterEach(() => {
    app?.unmount()
    app = null
    document.body.innerHTML = ''
  })

  after(async () => {
    await server.close()
    dom.window.close()
  })

  function mount(comparison) {
    const root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp(view, { comparison })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(root)
    return root
  }

  it('shows only changed lines by default and expands full context on click', async () => {
    const comparison = {
      before: JSON.stringify({ model: 'm', stream: false, messages: [{ role: 'user', content: 'secret-value' }] }),
      after: JSON.stringify({ model: 'm', stream: false, messages: [{ role: 'user', content: '[MASKED]' }] }),
      expiresAt: Date.now() + 60_000,
    }
    const root = mount(comparison)
    await settle()

    assert.equal(root.querySelectorAll('.is-before .redaction-diff-line').length, 1)
    assert.equal(root.querySelectorAll('.is-after .redaction-diff-line').length, 1)
    assert.match(root.querySelector('.is-before .redaction-diff-line').textContent, /secret-value/)
    assert.equal(root.querySelector('.is-before .redaction-diff-line').classList.contains('is-changed'), true)
    assert.doesNotMatch(root.querySelector('.redaction-diff-columns').textContent, /"model"/)

    const button = root.querySelector('.redaction-diff-toolbar button')
    assert.ok(button)
    assert.match(button.textContent, /展开完整上下文/)
    button.click()
    await settle()
    assert.ok(root.querySelectorAll('.is-before .redaction-diff-line').length > 1)
    assert.match(root.querySelector('.redaction-diff-columns').textContent, /"model"/)
    assert.match(button.textContent, /收起完整上下文/)

    button.click()
    await settle()
    assert.equal(root.querySelectorAll('.is-before .redaction-diff-line').length, 1)
    assert.match(button.textContent, /展开完整上下文/)
  })

  it('explains when the preview contains no changed lines', async () => {
    const body = JSON.stringify({ text: 'same' })
    const root = mount({ before: body, after: body, expiresAt: Date.now() + 60_000 })
    await settle()

    assert.match(root.querySelector('.redaction-diff').textContent, /当前预览范围内没有发现脱敏差异/)
    assert.equal(root.querySelectorAll('.redaction-diff-line').length, 0)
  })
})
