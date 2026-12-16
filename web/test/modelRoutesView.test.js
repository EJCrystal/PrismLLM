import { after, afterEach, before, beforeEach, describe, it } from 'node:test'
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
const { createApp, nextTick, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { compile: compileTemplate } = await import('@vue/compiler-dom')
const { transform } = await import('esbuild')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const runtime = await import('vue')

const staticA = { channelId: 'channel-a', credentialType: 'static', credentialId: 'key-a', channelName: '渠道 A', credentialName: '主密钥', upstreamModels: ['upstream-a', 'alias-a'], protocols: ['chat_completions'], selectable: true, reason: null }
const staticB = { channelId: 'channel-b', credentialType: 'static', credentialId: 'key-b', channelName: '渠道 B', credentialName: '备用密钥 B', upstreamModels: ['upstream-b'], protocols: ['responses'], selectable: false, reason: '密钥已停用' }
const staticC = { channelId: 'channel-c', credentialType: 'static', credentialId: 'key-c', channelName: '渠道 C', credentialName: '备用密钥', upstreamModels: ['upstream-c'], protocols: ['messages'], selectable: true, reason: null }
const staticD = { channelId: 'channel-d', credentialType: 'static', credentialId: 'key-d', channelName: '渠道 D', credentialName: '不可选密钥', upstreamModels: ['upstream-d'], protocols: ['responses'], selectable: false, reason: '模型未授权' }
const clone = value => structuredClone(value)
const modelA = 'a/vendor model'
const modelB = 'b/model'
function createFixture() {
  return {
    list: [
      { modelId: modelB, configured: false, mode: 'manual', status: 'pending', entryCount: 0, availableCount: 1, revision: 0 },
      { modelId: modelA, configured: true, mode: 'manual', status: 'active', entryCount: 2, availableCount: 4, revision: 5 },
    ],
    details: new Map([
      [modelA, {
        modelId: modelA, revision: 5, configured: true, mode: 'manual',
        manualEntries: [clone(staticA), clone(staticB)], entries: [clone(staticA), clone(staticB)],
        availableCredentials: [clone(staticA), clone(staticB), clone(staticC), clone(staticD)],
        policy: { modelId: modelA, strategy: 'ordered', priorityMode: 'hard', topK: 0, revision: 1 },
        decision: {
          modelId: modelA, mode: 'manual', source: 'manual', configured: true, explicitMode: true,
          modeSource: 'explicit', routeRevision: 5, effectiveRevision: 17, autoRouteEnabled: true,
          manualApplied: true, rulesApplied: false, autoApplied: false,
          manualEntryCount: 2, ruleEntryCount: 0, autoEntryCount: 0, finalEntryCount: 2, deduplicatedCount: 0,
          matchedRules: [{
            id: 'rule-a', name: '通用规则', priority: 0, matchType: 'glob', modelPattern: '*',
            stop: false, stopped: false, profileId: 'profile-a', profileName: '通用模板', expandedEntries: 2,
            selectors: [
              { type: 'channel', channelId: 'channel-a', expandedEntries: 1 },
              { type: 'channel_key', channelId: 'channel-b', keyId: 'key-b', expandedEntries: 1 },
            ],
          }],
          entries: [
            { channelId: 'channel-a', credentialType: 'static', credentialId: 'key-a', origin: 'manual' },
            { channelId: 'channel-b', credentialType: 'static', credentialId: 'key-b', origin: 'manual' },
          ],
        },
      }],
      [modelB, { modelId: modelB, revision: 0, configured: false, mode: 'manual', manualEntries: [], entries: [], availableCredentials: [clone(staticC)], policy: { modelId: modelB, strategy: 'least_busy', priorityMode: 'soft', topK: 4, revision: 3 } }],
    ]),
    clientKeys: [
      {
        id: 'caller-a', name: '调用方 A', keyPrefix: 'prism_a', enabled: true, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'denylist', ids: ['channel-b'] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-b', name: '调用方 B', keyPrefix: 'prism_b', enabled: true, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'denylist', ids: [modelA] },
        },
      },
      {
        id: 'caller-c', name: '调用方 C', keyPrefix: 'prism_c', enabled: true, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'denylist', keys: [{ channelId: 'channel-b', keyId: 'key-b', credentialType: 'static' }] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-d', name: '调用方 D', keyPrefix: 'prism_d', enabled: true, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'denylist', keys: [{ channelId: 'channel-a', keyId: 'key-a', credentialType: 'static' }] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-e', name: '调用方 E', keyPrefix: 'prism_e', enabled: true, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'allowlist', keys: [] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-f', name: '调用方 F', keyPrefix: 'prism_f', enabled: true, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'allowlist', ids: [modelB] },
        },
      },
      {
        id: 'caller-g', name: '调用方 G', keyPrefix: 'prism_g', enabled: true, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'allowlist', ids: ['channel-a'] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-disabled', name: '调用方 停用', keyPrefix: 'prism_disabled', enabled: false, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-expired', name: '调用方 过期', keyPrefix: 'prism_expired', enabled: true, expiresAt: 1, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-expiring', name: '调用方 即将过期', keyPrefix: 'prism_expiring', enabled: true, expiresAt: Date.now() + 300, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
      {
        id: 'caller-expiring-selected', name: '调用方 已选即将过期', keyPrefix: 'prism_expiring_selected', enabled: true, expiresAt: Date.now() + 1200, revokedAt: null,
        accessPolicy: {
          channels: { mode: 'unrestricted', ids: [] },
          channelKeys: { mode: 'unrestricted', keys: [] },
          models: { mode: 'unrestricted', ids: [] },
        },
      },
    ],
    routingSettings: { autoRouteEnabled: true, schedulerEnabled: true, defaultStrategy: 'adaptive', defaultPriorityMode: 'hard', updatedAt: 1 },
    profiles: [{ id: 'profile-a', name: '通用模板', revision: 1, selectors: [{ type: 'channel', channelId: staticC.channelId }] }],
    rules: [{ id: 'rule-a', name: '通用规则', revision: 1, enabled: true, priority: 0, matchType: 'glob', modelPattern: '*', profileId: 'profile-a', stop: false }],
    channels: [staticA, staticB, staticC, staticD].map(entry => ({ id: entry.channelId, name: entry.channelName, keys: [{ id: entry.credentialId, name: entry.credentialName }] })),
    ruleEntries: [clone(staticC)],
    autoEntries: [clone(staticC), clone(staticA)],
    writes: [],
    requests: [],
    simulateFail: false,
    conflictNextWrite: false,
    failNextWrite: false,
    failNextPolicyWrite: false,
    policyWrites: [],
    deferNextPolicyWrite: false,
    resolvePolicyWrite: null,
    deferNextPreview: false,
    resolvePreview: null,
    deferNextRuleDelete: false,
    resolveRuleDelete: null,
    deferNextRuleUpdate: false,
    resolveRuleUpdate: null,
  }
}
function createFetch(fixture) {
  return async (input, init = {}) => {
    const url = new URL(String(input), window.location.origin)
    const method = init.method || 'GET'
    const request = { method, path: url.pathname + url.search, body: init.body ? JSON.parse(init.body) : null }
    fixture.requests.push(request)
    if (url.pathname === '/admin/api/model-routes' && method === 'GET') {
      const q = (url.searchParams.get('q') || '').toLowerCase()
      const offset = Number(url.searchParams.get('offset') || 0)
      const limit = Number(url.searchParams.get('limit') || 100)
      const status = url.searchParams.get('status') || 'all'
      const all = fixture.list.filter(item => item.modelId.toLowerCase().includes(q) && (status === 'all' || item.status === status))
      return new Response(JSON.stringify({ items: all.slice(offset, offset + limit), total: all.length, offset, limit }))
    }
    if (url.pathname === '/admin/api/model-routing-settings' && method === 'GET') return new Response(JSON.stringify(fixture.routingSettings))
    if (url.pathname === '/admin/api/model-routing-settings' && method === 'PUT') {
      Object.assign(fixture.routingSettings, request.body)
      return new Response(JSON.stringify(fixture.routingSettings))
    }
    if (url.pathname.startsWith('/admin/api/model-route-rules/') && method === 'PUT') {
      const id = decodeURIComponent(url.pathname.slice('/admin/api/model-route-rules/'.length))
      const apply = () => {
        const index = fixture.rules.findIndex(item => item.id === id)
        const updated = { ...fixture.rules[index], ...request.body, id, revision: fixture.rules[index].revision + 1 }
        fixture.rules[index] = updated
        return new Response(JSON.stringify(clone(updated)))
      }
      if (fixture.deferNextRuleUpdate) {
        fixture.deferNextRuleUpdate = false
        return new Promise(resolve => { fixture.resolveRuleUpdate = (response = apply()) => resolve(response) })
      }
      return apply()
    }
    if (url.pathname === '/admin/api/model-route-rules/rule-a' && method === 'DELETE') {
      if (fixture.deferNextRuleDelete) {
        fixture.deferNextRuleDelete = false
        return new Promise(resolve => {
          fixture.resolveRuleDelete = () => { fixture.rules = []; resolve(new Response(null, { status: 204 })) }
        })
      }
      fixture.rules = []
      return new Response(null, { status: 204 })
    }
    if (url.pathname === '/admin/api/model-route-rules/preview' && method === 'POST') {
      const matchedRules = fixture.rules.filter(rule => rule.enabled)
      const entries = matchedRules.length ? fixture.ruleEntries.map(item => ({ ...clone(item), origin: 'rule' })) : []
      const body = { modelId: request.body.modelId, matchedRules: clone(matchedRules), entries }
      if (fixture.deferNextPreview) {
        fixture.deferNextPreview = false
        return new Promise(resolve => { fixture.resolvePreview = () => resolve(new Response(JSON.stringify(clone(body)))) })
      }
      return new Response(JSON.stringify(body))
    }
    if (url.pathname === '/admin/api/model-route-profiles' && method === 'GET') return new Response(JSON.stringify({ items: fixture.profiles }))
    if (url.pathname === '/admin/api/model-route-rules' && method === 'GET') return new Response(JSON.stringify({ items: fixture.rules }))
    if (url.pathname === '/admin/api/channels' && method === 'GET') return new Response(JSON.stringify(fixture.channels))
    if (url.pathname === '/admin/api/client-keys' && method === 'GET') {
      return new Response(JSON.stringify(clone(fixture.clientKeys)))
    }
    if (url.pathname === '/admin/api/model-routes/detail' && method === 'GET') {
      const detail = fixture.details.get(url.searchParams.get('modelId'))
      if (!detail) return new Response(JSON.stringify({ error: { message: 'model not found' } }), { status: 404 })
      return new Response(JSON.stringify(clone(detail)))
    }
    if (url.pathname === '/admin/api/model-routes/simulate' && method === 'POST') {
      if (fixture.simulateFail) {
        fixture.simulateFail = false
        return new Response(JSON.stringify({ error: { message: '调度模拟暂不可用' } }), { status: 500 })
      }
      const detail = fixture.details.get(request.body.modelId)
      if (!detail) return new Response(JSON.stringify({ error: { message: 'model not found' } }), { status: 404 })
      const decision = clone(detail.decision ?? null)
      const metadata = new Map([...detail.entries, ...(detail.manualEntries ?? []), ...detail.availableCredentials].map(entry => [keyFor(entry), entry]))
      const entries = (decision?.entries ?? []).map((entry, index) => {
        const meta = metadata.get(keyFor(entry))
        return {
          channelId: entry.channelId,
          channelName: meta?.channelName ?? entry.channelId,
          credentialId: entry.credentialId,
          credentialName: meta?.credentialName ?? entry.credentialId,
          upstreamModel: meta?.upstreamModels?.[0] ?? 'upstream',
          position: index,
          historicalSamples: index === 0 ? 25 : 4,
          liveSamples: index === 0 ? 8 : 2,
        }
      })
      return new Response(JSON.stringify({
        modelId: request.body.modelId,
        strategy: detail.policy?.strategy ?? 'ordered',
        priorityMode: detail.policy?.priorityMode ?? 'hard',
        topK: detail.policy?.topK ?? 0,
        schedulerEnabled: fixture.routingSettings.schedulerEnabled,
        respectPriority: !['manual', 'augment'].includes(detail.mode),
        entries,
        decision,
      }))
    }
    if (url.pathname.startsWith('/admin/api/model-routing-policies/') && method === 'GET') {
      const modelId = decodeURIComponent(url.pathname.slice('/admin/api/model-routing-policies/'.length))
      const policy = fixture.details.get(modelId)?.policy
      if (!policy) return new Response(JSON.stringify({ error: { message: 'policy not found' } }), { status: 404 })
      return new Response(JSON.stringify(clone(policy)))
    }
    if (url.pathname.startsWith('/admin/api/model-routing-policies/') && method === 'PUT') {
      const modelId = decodeURIComponent(url.pathname.slice('/admin/api/model-routing-policies/'.length))
      const payload = JSON.parse(init.body)
      fixture.policyWrites.push({ modelId, payload })
      if (fixture.failNextPolicyWrite) {
        fixture.failNextPolicyWrite = false
        return new Response(JSON.stringify({ error: { code: 'policy_save_failed', message: '策略保存失败' } }), { status: 500 })
      }
      const current = fixture.details.get(modelId)
      if (current && current.policy && payload.expectedRevision !== current.policy.revision) {
        return new Response(JSON.stringify({ error: { code: 'model_routing_policy_revision_changed', message: '调度策略已变化' } }), { status: 409 })
      }
      const policy = { ...payload, modelId, revision: payload.expectedRevision + 1 }
      if (current) current.policy = policy
      if (fixture.deferNextPolicyWrite) {
        fixture.deferNextPolicyWrite = false
        return new Promise(resolve => { fixture.resolvePolicyWrite = () => resolve(new Response(JSON.stringify(policy))) })
      }
      return new Response(JSON.stringify(policy))
    }
    if (url.pathname === '/admin/api/model-routes' && method === 'PUT') {
      const payload = JSON.parse(init.body)
      fixture.writes.push(payload)
      if (fixture.failNextWrite) {
        fixture.failNextWrite = false
        return new Response(JSON.stringify({ error: { code: 'synthetic_save_failed', message: '合成保存失败' } }), { status: 500 })
      }
      if (fixture.conflictNextWrite) {
        fixture.conflictNextWrite = false
        return new Response(JSON.stringify({ error: { code: 'model_route_revision_conflict', message: '路由版本冲突' } }), { status: 409 })
      }
      const current = fixture.details.get(payload.modelId)
      if (payload.expectedRevision !== current.revision) return new Response(JSON.stringify({ error: { code: 'model_route_revision_conflict', message: '路由版本冲突' } }), { status: 409 })
      const metadata = new Map([...current.entries, ...current.manualEntries, ...current.availableCredentials].map(entry => [keyFor(entry), entry]))
      const manualEntries = payload.entries.map(identity => clone(metadata.get(keyFor(identity))))
      const mode = payload.mode || current.mode
      const candidates = mode === 'manual' ? manualEntries : mode === 'augment' ? [...manualEntries, ...fixture.ruleEntries] : mode === 'rules' ? fixture.ruleEntries : mode === 'auto' ? fixture.autoEntries : []
      const entries = [...new Map(candidates.map(entry => [keyFor(entry), entry])).values()].map(clone)
      const updated = { ...current, configured: true, revision: current.revision + 1, mode, manualEntries, entries }
      fixture.details.set(payload.modelId, updated)
      fixture.list = fixture.list.map(item => item.modelId === payload.modelId ? { ...item, configured: true, entryCount: entries.length, revision: updated.revision } : item)
      return new Response(JSON.stringify(clone(updated)))
    }
    throw new Error(`Unexpected API request ${method} ${url.pathname}`)
  }
}

async function loadClientComponent(server, name, components = {}) {
  const component = (await server.ssrLoadModule('/src/components/' + name + '.vue')).default
  const { descriptor } = parse(readFileSync(new URL('../src/components/' + name + '.vue', import.meta.url), 'utf8'))
  const compiled = compileTemplate(descriptor.template.content, { mode: 'function', prefixIdentifiers: true, expressionPlugins: ['typescript'] })
  const { code } = await transform(compiled.code, { loader: 'ts' })
  return {
    ...component,
    ssrRender: undefined,
    render: new Function('Vue', code)(runtime),
    components,
    setup(props, context) { return { ...component.setup(props, context), ...components } },
  }
}
async function settle() { await nextTick(); await delay(35); await nextTick() }
const text = node => node?.textContent.replace(/\s+/g, ' ').trim()
const keyFor = item => JSON.stringify([item.channelId, item.credentialType, item.credentialId])
function dragEvent(node, type, dataTransfer) {
  const event = new Event(type, { bubbles: true, cancelable: true })
  Object.defineProperty(event, 'dataTransfer', { value: dataTransfer })
  node.dispatchEvent(event)
  return event
}
function dragData() {
  const data = new Map()
  return { effectAllowed: 'none', dropEffect: 'none', setData: (type, value) => data.set(type, value), getData: type => data.get(type) || '' }
}

describe('ModelRoutesView mounted credential-order editor', () => {
  const viewRef = runtime.ref(null)
  const canUnload = () => window.dispatchEvent(new Event('beforeunload', { cancelable: true }))
  let server
  let view
  let app
  let host
  let fixture
  let fetchMock
  const entries = () => [...host.querySelectorAll('[data-route-entry]')]
  const entryIds = () => entries().map(node => node.dataset.routeEntry)
  const button = name => {
    const found = [...host.querySelectorAll('button')].find(node => text(node) === name)
    assert.ok(found, `Expected button ${name}`)
    return found
  }
  const entryRow = key => entries().find(node => node.dataset.routeEntry === key)
  const availableRow = key => [...host.querySelectorAll('[data-available-credential]')].find(node => node.dataset.availableCredential === key)
  const entryButton = (name, key) => entryRow(key)?.querySelector(`button[data-action="${name}"]`)
  const search = async (label, value) => {
    const input = host.querySelector(`[aria-label="${label}"]`)
    input.value = value
    input.dispatchEvent(new Event('input', { bubbles: true }))
    if (label === '搜索对外模型') await delay(300)
    await settle()
  }
  const selectPerspective = async value => {
    await delay(250)
    await settle()
    const select = host.querySelector('select[aria-label="调用方视角"]')
    assert.ok(select, '缺少调用方视角选择器')
    assert.equal(select.disabled, false, '调用方视角选择器仍禁用')
    if (value) assert.ok(select.querySelector(`option[value="${value}"]`), '缺少视角选项：' + value)
    select.selectedIndex = [...select.querySelectorAll('option')].findIndex(option => option.value === value)
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
  }
  const selectMode = async value => {
    const select = host.querySelector('.route-mode-select select')
    select.value = value
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
  }
  async function mount(configure = () => {}) {
    fixture = createFixture()
    configure(fixture)
    fetchMock = createFetch(fixture)
    globalThis.fetch = window.fetch = fetchMock
    host = document.createElement('div')
    document.body.append(host)
    app = createApp({ render: () => runtime.h(view, { ref: viewRef }) })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(host)
    await settle()
    assert.ok(host.querySelector('.route-mode-select select'), '路由详情应成功挂载')
    assert.deepEqual(fixture.requests.slice(0, 2).map(request => request.method), ['GET', 'GET'])
  }
  before(async () => {
    server = await createServer({
      root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false,
      cacheDir: join(tmpdir(), 'prism-model-routes-view-tests'), plugins: [vue()],
      optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false, proxy: {} }, appType: 'custom',
    })
    const icon = await loadClientComponent(server, 'Icon')
    const errorState = await loadClientComponent(server, 'ErrorState', { Icon: icon })
    const infoPopover = {
      props: ['label'],
      setup(_, { slots }) {
        return () => runtime.h('span', { class: 'test-info-popover' }, [slots.trigger?.()])
      },
    }
    const modalStub = {
      props: ['title', 'eyebrow', 'roomy', 'mobileFullscreen'],
      emits: ['close'],
      setup(props, { slots }) {
        return () => runtime.h('section', { class: 'test-rules-modal', 'data-modal-title': props.title }, [
          slots.subhead?.(),
          slots.default?.(),
          slots.footer?.(),
        ])
      },
    }
    const rulesPanel = await loadClientComponent(server, 'ModelRouteRulesPanel', { Icon: icon, ErrorState: errorState })
    const rulesModal = await loadClientComponent(server, 'ModelRouteRulesModal', {
      Icon: icon,
      Modal: modalStub,
      ModelRouteRulesPanel: rulesPanel,
    })
    const decisionModal = await loadClientComponent(server, 'ModelRouteDecisionModal', {
      Icon: icon,
      Modal: modalStub,
      ErrorState: errorState,
    })
    view = await loadClientComponent(server, 'ModelRoutesView', {
      Icon: icon,
      ErrorState: errorState,
      InfoPopover: infoPopover,
      ModelRouteRulesModal: rulesModal,
      ModelRouteDecisionModal: decisionModal,
    })
  })
  beforeEach(() => { window.confirm = () => { throw new Error('Unexpected confirmation in route view test') } })
  afterEach(async () => {
    app?.unmount(); app = null
    await settle()
    host?.remove(); host = null
    globalThis.fetch = window.fetch = originalFetch
    window.confirm = originalConfirm
  })
  after(async () => { await server?.close(); dom.window.close() })

  it('regression: opens the real rules modal from top bar without obstructing selected credentials', async () => {
    await mount()
    assert.equal(host.querySelector('.route-editor details'), null, '编辑区内不再嵌入挤压空间的折叠规则面板')
    const trigger = host.querySelector('.route-rules-trigger')
    assert.ok(trigger)
    assert.match(text(trigger), /路由模板与规则/)
    assert.match(text(trigger), /1\/1/)

    trigger.click()
    await settle()
    const panel = host.querySelector('.route-rules-panel')
    assert.ok(panel, '必须注入并挂载真实规则子组件，而不是忽略未解析警告')
    assert.match(text(panel), /通用规则/)
    assert.equal(panel.querySelector('[role="alert"]'), null)
    // Selected credentials remain visible underneath while modal is open
    assert.equal(entries().length, 2)

    const profilesTab = [...panel.querySelectorAll('.route-rules-tab')].find(node => text(node).startsWith('路由模板'))
    profilesTab.click()
    await settle()
    assert.match(text(panel), /通用模板/)

    const previewTab = [...panel.querySelectorAll('.route-rules-tab')].find(node => text(node) === '匹配预览')
    previewTab.click()
    await settle()
    assert.match(text(panel), /命中规则（1 条）/)
    assert.match(text(panel), /展开凭据顺序（1 条）/)
    assert.match(text(panel), /备用密钥/)

    for (const path of ['model-route-profiles', 'model-route-rules', 'channels', 'model-routing-settings']) {
      assert.ok(fixture.requests.some(request => request.path === '/admin/api/' + path), '缺少 ' + path + ' fixture 请求')
    }
  })

  it('regression: orders same-priority rules like backend execution and invalidates previews after mutations', async () => {
    await mount(value => {
      value.rules = [
        { id: 'rule-b', name: '规则 A', revision: 1, enabled: true, priority: 10, matchType: 'glob', modelPattern: '*', profileId: 'profile-a', stop: false },
        { id: 'rule-a', name: '规则 Z', revision: 1, enabled: true, priority: 10, matchType: 'glob', modelPattern: '*', profileId: 'profile-a', stop: false },
      ]
    })
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const names = [...host.querySelectorAll('.route-rule-item-title strong')].map(node => text(node))
    assert.deepEqual(names, ['规则 Z', '规则 A'])
    const previewTab = () => [...host.querySelectorAll('.route-rules-tab')].find(node => text(node) === '匹配预览')
    const rulesTab = () => [...host.querySelectorAll('.route-rules-tab')].find(node => text(node).startsWith('路由规则'))
    previewTab().click()
    await settle()
    assert.equal(fixture.requests.filter(request => request.path === '/admin/api/model-route-rules/preview').length, 1)
    assert.match(text(host.querySelector('.route-rules-panel')), /命中规则（2 条）/)

    rulesTab().click()
    await settle()
    const deleteBtn = [...host.querySelectorAll('.route-rule-item button')].find(node => text(node) === '删除')
    deleteBtn.click()
    await settle()
    const confirmDeleteBtn = [...host.querySelectorAll('.route-rule-item button')].find(node => text(node) === '确认删除')
    confirmDeleteBtn.click()
    await settle()
    fixture.rules = []

    previewTab().click()
    await settle()
    assert.equal(fixture.requests.filter(request => request.path === '/admin/api/model-route-rules/preview').length, 2)
    assert.match(text(host.querySelector('.route-rules-panel')), /命中规则（0 条）/)
  })

  it('regression: ignores a stale preview response after the preview target changes', async () => {
    await mount()
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const panel = host.querySelector('.route-rules-panel')
    fixture.deferNextPreview = true
    const previewTab = [...panel.querySelectorAll('.route-rules-tab')].find(node => text(node) === '匹配预览')
    previewTab.click()
    await delay(10)
    const input = panel.querySelector('input[aria-label="测试对外模型 ID"]')
    input.value = 'b/model'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await settle()
    fixture.resolvePreview()
    await settle()
    assert.doesNotMatch(text(panel), /命中规则（/)
    const previewButton = [...panel.querySelectorAll('button')].find(node => text(node) === '预览匹配结果')
    previewButton.click()
    await settle()
    assert.match(text(panel), /目标模型：b\/model/)
  })

  it('regression: guards modal close, page navigation and unload until a rule write completes', async () => {
    await mount()
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const deleteBtn = [...host.querySelectorAll('.route-rule-item button')].find(node => text(node) === '删除')
    deleteBtn.click()
    await settle()
    fixture.deferNextRuleDelete = true
    const confirmDeleteBtn = [...host.querySelectorAll('.route-rule-item button')].find(node => text(node) === '确认删除')
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(canUnload(), true)
    confirmDeleteBtn.click()
    assert.equal(viewRef.value.canLeave(), false)
    assert.equal(canUnload(), false)
    await delay(10)
    button('关闭').click()
    await settle()
    assert.ok(host.querySelector('.route-rules-panel'), '写入完成前不应卸载弹窗面板')
    fixture.resolveRuleDelete()
    await settle()
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(canUnload(), true)
    button('关闭').click()
    await settle()
    assert.equal(host.querySelector('.route-rules-panel'), null)
  })

  it('regression: locks the rule editor while saving so switching edits cannot discard a draft', async () => {
    await mount(value => {
      value.rules = [
        { id: 'rule-a', name: '规则 A', revision: 1, enabled: true, priority: 0, matchType: 'glob', modelPattern: '*', profileId: 'profile-a', stop: false },
        { id: 'rule-b', name: '规则 B', revision: 1, enabled: true, priority: 1, matchType: 'glob', modelPattern: 'gpt-*', profileId: 'profile-a', stop: false },
      ]
    })
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const ruleItem = index => [...host.querySelectorAll('.route-rule-item')][index]
    const editButton = index => [...ruleItem(index).querySelectorAll('button')].find(node => text(node) === '编辑')
    editButton(0).click()
    await settle()
    const nameInput = host.querySelector('.route-rule-form input[placeholder^="例如"]')
    nameInput.value = '规则 A 修改'
    nameInput.dispatchEvent(new Event('input', { bubbles: true }))
    await settle()
    fixture.deferNextRuleUpdate = true
    button('保存规则').click()
    await delay(10)
    assert.equal(editButton(1).disabled, true, '保存期间不得切换到另一条规则')
    const cancelEdit = [...host.querySelectorAll('.route-rule-form button')].find(node => text(node) === '取消编辑')
    assert.equal(cancelEdit.disabled, true)
    assert.equal(nameInput.disabled, true)
    fixture.resolveRuleUpdate()
    await settle()
    assert.equal(editButton(1).disabled, false)
    editButton(1).click()
    await settle()
    assert.equal(host.querySelector('.route-rule-form input[placeholder^="例如"]').value, '规则 B')
  })

  it('regression: focusRuleId only positions the editor on the initial load so refresh preserves drafts', async () => {
    await mount(value => {
      const detail = value.details.get(modelA)
      detail.matchingRules = [clone(value.rules[0])]
      value.rules.push({ id: 'rule-b', name: '规则 B', revision: 1, enabled: true, priority: 1, matchType: 'glob', modelPattern: 'gpt-*', profileId: 'profile-a', stop: false })
    })
    const chip = host.querySelector('.route-rule-chip')
    assert.ok(chip, '缺少命中规则入口')
    chip.click()
    await settle()
    const nameInput = () => host.querySelector('.route-rule-form input[placeholder^="例如"]')
    assert.equal(nameInput().value, '通用规则')
    nameInput().value = '草稿规则 A'
    nameInput().dispatchEvent(new Event('input', { bubbles: true }))
    await settle()
    button('刷新').click()
    await settle()
    assert.equal(nameInput().value, '草稿规则 A', '刷新不应覆盖当前规则草稿')

    const secondRuleButtons = [...host.querySelectorAll('.route-rule-item')][1].querySelectorAll('button')
    const editB = [...secondRuleButtons].find(node => text(node) === '编辑')
    assert.ok(editB)
    editB.click()
    await settle()
    assert.equal(nameInput().value, '规则 B')
    nameInput().value = '草稿规则 B'
    nameInput().dispatchEvent(new Event('input', { bubbles: true }))
    await settle()
    button('刷新').click()
    await settle()
    assert.equal(nameInput().value, '草稿规则 B', '刷新不应切回 focusRuleId 对应规则')
  })

  it('regression: disables toggling the rule being edited so its draft revision stays current', async () => {
    await mount()
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const ruleItem = () => host.querySelector('.route-rule-item')
    const actionButton = name => [...ruleItem().querySelectorAll('button')].find(node => text(node) === name)
    actionButton('编辑').click()
    await settle()
    const nameInput = host.querySelector('.route-rule-form input[placeholder^="例如"]')
    nameInput.value = '通用规则草稿'
    nameInput.dispatchEvent(new Event('input', { bubbles: true }))
    await settle()
    const toggle = actionButton('停用')
    assert.ok(toggle)
    assert.equal(toggle.disabled, true, '编辑该规则时独立启停入口应禁用')
    toggle.click()
    await settle()
    assert.equal(fixture.rules[0].revision, 1)
    assert.equal(fixture.rules[0].enabled, true)
    button('保存规则').click()
    await settle()
    assert.equal(fixture.rules[0].name, '通用规则草稿')
    assert.equal(fixture.rules[0].revision, 2)
    assert.equal(host.querySelector('[role="alert"]'), null)
  })

  it('regression: defers editing a toggling rule until its new revision and enabled state are loaded', async () => {
    await mount(value => {
      value.rules.push({ ...value.rules[0], id: 'rule-b', name: '规则 B', priority: 1 })
    })
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const action = (index, name) => [...host.querySelectorAll('.route-rule-item')[index].querySelectorAll('button')]
      .find(node => text(node) === name)
    fixture.deferNextRuleUpdate = true
    action(0, '停用').click()
    action(0, '编辑').click()
    await nextTick()
    assert.equal(host.querySelector('.route-rule-item.is-editing'), null)
    assert.equal(action(0, '编辑').disabled, true)
    assert.equal(action(0, '删除').disabled, true)
    assert.equal(action(1, '停用').disabled, true)
    assert.equal(button('刷新').disabled, true)
    action(1, '编辑').click()
    await nextTick()
    assert.equal(host.querySelector('.route-rule-form input').value, '规则 B')
    fixture.resolveRuleUpdate()
    await settle()
    assert.equal(host.querySelector('.route-rule-form input').value, '规则 B')
    action(0, '编辑').click()
    await nextTick()
    button('保存规则').click()
    await settle()
    const writes = fixture.requests.filter(request => request.method === 'PUT' && request.path.endsWith('/rule-a'))
    assert.deepEqual(writes.map(({ body }) => [body.expectedRevision, body.enabled]), [[1, false], [2, false]])
  })

  it('regression: releases the rule editor on a failed toggle without changing the saved state', async () => {
    await mount()
    host.querySelector('.route-rules-trigger').click()
    await settle()
    fixture.deferNextRuleUpdate = true
    button('停用').click()
    await nextTick()
    assert.equal(button('编辑').disabled, true)
    assert.equal(viewRef.value.canLeave(), false)
    fixture.resolveRuleUpdate(new Response(JSON.stringify({ error: { message: '更新失败' } }), { status: 500 }))
    await settle()
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(canUnload(), true)
    assert.equal(button('刷新').disabled, false)
    button('编辑').click()
    await nextTick()
    button('保存规则').click()
    await settle()
    assert.equal(fixture.rules[0].enabled, true)
    assert.equal(fixture.rules[0].revision, 2)
  })

  it('prevents global routing writes in the read-only caller view', async () => {
    await mount()
    await selectPerspective('caller-a')
    assert.equal(host.querySelector('.route-auto-toggle input').disabled, true)
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const panel = host.querySelector('.route-rules-panel')
    assert.ok(panel)
    assert.equal(panel.querySelectorAll('.route-rule-form, .route-rule-list button:not(:disabled)').length, 0)
    const previewTab = [...panel.querySelectorAll('.route-rules-tab')].find(node => text(node) === '匹配预览')
    previewTab.click()
    await settle()
    assert.equal(button('预览匹配结果').disabled, false)

    await selectPerspective('')
    const rulesTab = [...panel.querySelectorAll('.route-rules-tab')].find(node => text(node).startsWith('路由规则'))
    rulesTab.click()
    await settle()
    assert.equal(panel.querySelectorAll('.route-rule-form').length, 1)
    assert.equal(host.querySelector('.route-auto-toggle input').disabled, false)
  })

  it('refreshes the effective route after rule and auto routing changes without discarding edits', async () => {
    await mount(value => { value.details.get(modelA).mode = 'rules' })
    fixture.details.get(modelA).entries = [clone(staticC)]
    host.querySelector('.route-rules-trigger').click()
    await settle()
    const deleteBtn = [...host.querySelectorAll('.route-rule-item button')].find(node => text(node) === '删除')
    deleteBtn.click()
    await settle()
    const confirmDeleteBtn = [...host.querySelectorAll('.route-rule-item button')].find(node => text(node) === '确认删除')
    confirmDeleteBtn.click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticC)])

    button('关闭').click()
    await settle()
    await selectMode('manual')
    entryButton('down', keyFor(staticA)).click()
    await settle()
    fixture.details.get(modelA).entries = []
    host.querySelector('.route-auto-toggle input').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    await selectPerspective('caller-a')
    assert.deepEqual(entryIds(), [])
    await selectPerspective('')
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
  })

  it('unifies scheduling policy into bottom save with dirty guard, soft-priority coercion, and partial-failure retry', async () => {
    await mount()
    assert.equal([...host.querySelectorAll('button')].find(node => text(node) === '保存调度'), undefined)
    const strategySelect = () => host.querySelector('select[aria-label="调度策略"]')
    const prioritySelect = () => host.querySelector('select[aria-label="优先级模式"]')
    assert.equal(strategySelect().value, 'ordered')
    assert.equal(button('保存路由').disabled, true)
    assert.equal(prioritySelect().querySelector('option[value="soft"]').disabled, true)
    assert.equal(host.querySelector('input[aria-label="自适应 Top-K"]'), null)

    // Switch to adaptive -> unlocks soft priority and displays Top-K
    strategySelect().value = 'adaptive'
    strategySelect().dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(prioritySelect().querySelector('option[value="soft"]').disabled, false)
    assert.ok(host.querySelector('input[aria-label="自适应 Top-K"]'))
    prioritySelect().value = 'soft'
    prioritySelect().dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(button('保存路由').disabled, false)
    assert.match(text(host.querySelector('.route-save-bar')), /有未保存修改（调度策略）/)

    // Switching back to round_robin automatically coerces soft -> hard
    strategySelect().value = 'round_robin'
    strategySelect().dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(prioritySelect().value, 'hard')
    assert.equal(host.querySelector('input[aria-label="自适应 Top-K"]'), null)

    // Switching models while policy is dirty prompts confirmation
    let confirmCalls = 0
    window.confirm = () => { confirmCalls++; return false }
    host.querySelector('[data-model-id="' + modelB + '"]').click()
    await settle()
    assert.equal(confirmCalls, 1)

    // Policy-only save calls ONLY policy endpoint and blocks model switching while in-flight
    fixture.deferNextPolicyWrite = true
    button('保存路由').click()
    await delay(10)
    assert.equal(viewRef.value.canLeave(), false)
    assert.equal(canUnload(), false)
    assert.equal(confirmCalls, 1)
    assert.equal(fixture.writes.length, 0)
    assert.equal(fixture.policyWrites.length, 1)
    assert.equal(fixture.policyWrites[0].modelId, modelA)
    assert.equal(fixture.policyWrites[0].payload.strategy, 'round_robin')
    assert.equal(fixture.policyWrites[0].payload.priorityMode, 'hard')
    host.querySelector('[data-model-id="' + modelB + '"]').click()
    await settle()
    assert.equal(strategySelect().value, 'round_robin', '保存进行中不应切换模型')
    fixture.resolvePolicyWrite()
    await settle()
    assert.equal(viewRef.value.canLeave(), true)
    assert.equal(canUnload(), true)
    assert.equal(button('保存路由').disabled, true)
    assert.match(text(host.querySelector('.route-save-bar')), /调度策略已保存/)

    // Combined route + policy save retains policy draft when policy save fails, and retries cleanly
    entryButton('down', keyFor(staticA)).click()
    strategySelect().value = 'adaptive'
    strategySelect().dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    fixture.failNextPolicyWrite = true
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes.length, 1)
    assert.equal(fixture.policyWrites.length, 2)
    assert.match(text(host.querySelector('[role="alert"]')), /路由配置已保存，但调度策略保存失败/)
    assert.equal(button('保存路由').disabled, false)

    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes.length, 1)
    assert.equal(fixture.policyWrites.length, 3)
    assert.equal(button('保存路由').disabled, true)
  })

  it('regression: preserves dirty policy revision across refresh and route responses, then resolves policy conflict explicitly', async () => {
    await mount()
    const strategySelect = () => host.querySelector('select[aria-label="调度策略"]')
    strategySelect().value = 'adaptive'
    strategySelect().dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    // Another administrator saves topK=9, advancing the policy to revision 2.
    fixture.details.get(modelA).policy = { modelId: modelA, strategy: 'ordered', priorityMode: 'hard', topK: 9, revision: 2 }
    host.querySelector('.route-auto-toggle input').click()
    await settle()
    assert.equal(strategySelect().value, 'adaptive', '刷新有效路由不应丢弃策略草稿')

    button('保存路由').click()
    await settle()
    assert.equal(fixture.policyWrites.length, 1)
    assert.equal(fixture.policyWrites[0].payload.expectedRevision, 1, '必须提交草稿原始 revision')
    assert.equal(fixture.policyWrites[0].payload.topK, 0)
    assert.match(text(host.querySelector('.route-policy-conflict')), /调度策略已被其他管理员更新/)
    assert.match(text(host.querySelector('.route-policy-conflict')), /服务器策略版本 2/)
    assert.equal(fixture.details.get(modelA).policy.topK, 9, '未经确认不得覆盖远端策略')

    button('已核对，保留策略草稿并采用版本 2').click()
    await settle()
    assert.equal(host.querySelector('.route-policy-conflict'), null)
    button('保存路由').click()
    await settle()
    assert.equal(fixture.policyWrites.length, 2)
    assert.equal(fixture.policyWrites[1].payload.expectedRevision, 2)
    assert.equal(fixture.details.get(modelA).policy.revision, 3)
  })

  it('regression: combined route and policy save keeps the policy draft revision from being advanced by the route response', async () => {
    await mount()
    entryButton('down', keyFor(staticA)).click()
    const strategySelect = host.querySelector('select[aria-label="调度策略"]')
    strategySelect.value = 'adaptive'
    strategySelect.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    fixture.details.get(modelA).policy = { modelId: modelA, strategy: 'ordered', priorityMode: 'hard', topK: 9, revision: 2 }
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes.length, 1)
    assert.equal(fixture.policyWrites.length, 1)
    assert.equal(fixture.policyWrites[0].payload.expectedRevision, 1)
    assert.match(text(host.querySelector('.route-policy-conflict')), /服务器策略版本 2/)
    assert.equal(fixture.details.get(modelA).policy.topK, 9)
  })

  it('regression: augment edits and saves only its manual entries, never expanded rules', async () => {
    await mount(value => {
      const detail = value.details.get(modelA)
      detail.mode = 'augment'
      detail.entries.push(clone(staticC))
      detail.availableCredentials.find(entry => entry.credentialId === staticD.credentialId).selectable = true
    })
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)])
    assert.equal(button('保存路由').disabled, true, '读取手动基线不应产生脏草稿')
    assert.equal(entryButton('down', keyFor(staticA)).disabled, false)
    entryButton('down', keyFor(staticA)).click()
    await settle()
    availableRow(keyFor(staticD)).querySelector('button').click()
    await settle()
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes[0].mode, 'augment')
    assert.equal(fixture.writes[0].expectedRevision, 5)
    assert.deepEqual(fixture.writes[0].entries, [staticB, staticA, staticD].map(({ channelId, credentialType, credentialId }) => ({ channelId, credentialType, credentialId })))
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA), keyFor(staticD)])
    assert.equal(button('保存路由').disabled, true)
    await selectPerspective('caller-a')
    assert.deepEqual(entryIds(), [staticB, staticA, staticD, staticC].map(keyFor), '调用方视角仍应展示已保存的有效顺序')
  })

  it('regression: augment reset restores the manual baseline without importing rule entries', async () => {
    await mount(value => {
      value.details.get(modelA).mode = 'augment'
      value.details.get(modelA).entries.push(clone(staticC))
    })
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)])
    entryButton('remove', keyFor(staticB)).click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticA)])
    window.confirm = () => true
    button('撤销修改').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)])
    assert.equal(button('保存路由').disabled, true)
    assert.equal(fixture.writes.length, 0)
  })

  it('regression: an empty augment manual list still uses rules without a stop-routing warning', async () => {
    await mount(value => {
      value.details.get(modelA).mode = 'augment'
      value.details.get(modelA).entries.push(clone(staticC))
    })
    for (const entry of [staticA, staticB]) entryButton('remove', keyFor(entry)).click()
    await settle()
    assert.deepEqual(entryIds(), [])
    assert.doesNotMatch(text(host.querySelector('.route-empty-order')), /无法接收请求/)
    assert.doesNotMatch(text(host.querySelector('.route-editor')), /保存空列表后，该模型将停止接收请求/)
    button('保存路由').click()
    await settle()
    assert.deepEqual(fixture.writes[0].entries, [])
    assert.deepEqual(fixture.details.get(modelA).entries.map(keyFor), [keyFor(staticC)])
    assert.equal(button('保存路由').disabled, true)
  })

  it('regression: generated routes never expose double-click manual position editing or half-pane blanks', async () => {
    await mount(value => {
      value.details.get(modelA).mode = 'rules'
      value.details.get(modelA).entries = [{ ...clone(staticC), origin: 'rule' }, clone(staticA)]
      value.details.get(modelA).matchingRules = [clone(value.rules[0])]
      value.list[0].status = 'no_credentials'
      value.list[0].entryCount = 2
    })
    const noCredBadge = host.querySelector(`[data-model-id="${modelB}"] .badge`)
    assert.equal(text(noCredBadge), '无可用凭据')
    assert.equal(noCredBadge.classList.contains('warning'), true)
    assert.match(text(host.querySelector('.route-matched-rules')), /通用规则/)
    assert.match(text(entryRow(keyFor(staticC))), /规则/)

    window.confirm = () => true
    for (const mode of ['rules', 'auto', 'disabled']) {
      await selectMode(mode)
      assert.equal(host.querySelector('.route-workspace').classList.contains('is-readonly'), true)
      assert.equal(host.querySelector('.route-mobile-tabs'), null)
      const position = entryRow(keyFor(staticC)).querySelector('.route-position')
      assert.equal(position.classList.contains('is-editable'), false)
      position.dispatchEvent(new MouseEvent('dblclick', { bubbles: true }))
      await settle()
      assert.equal(host.querySelector('input[data-action="position-input"]'), null)
      assert.equal(entryButton('remove', keyFor(staticC)), null)
    }
  })

  it('regression: switching to rules keeps the manual baseline and never freezes rule output', async () => {
    await mount()
    window.confirm = () => true
    await selectMode('rules')
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes[0].mode, 'rules')
    assert.deepEqual(fixture.writes[0].entries.map(keyFor), [keyFor(staticA), keyFor(staticB)])
    assert.deepEqual(entryIds(), [keyFor(staticC)], '规则有效顺序仍可只读查看')
    assert.equal(button('保存路由').disabled, true)
    await selectMode('manual')
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)], '切回手动应恢复未启用的手动基线')
    button('保存路由').click()
    await settle()
    assert.deepEqual(fixture.writes[1].entries.map(keyFor), [keyFor(staticA), keyFor(staticB)])
  })

  it('regression: rules keeps its inactive manual entries for an explicit return to augment', async () => {
    window.confirm = () => true
    await mount(value => {
      const detail = value.details.get(modelA)
      detail.mode = 'rules'
      detail.entries = [clone(staticC)]
      detail.manualEntries = [clone(staticA)]
    })
    assert.equal(button('保存路由').disabled, true)
    await selectMode('augment')
    assert.deepEqual(entryIds(), [keyFor(staticA)])
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes[0].mode, 'augment')
    assert.deepEqual(fixture.writes[0].entries.map(keyFor), [keyFor(staticA)])
  })

  it('regression: auto copies the effective order to manual only on the explicit copy action', async () => {
    window.confirm = () => true
    await mount(value => {
      const detail = value.details.get(modelA)
      detail.mode = 'auto'
      detail.manualEntries = []
      detail.entries = clone(value.autoEntries)
    })
    assert.deepEqual(entryIds(), [keyFor(staticC), keyFor(staticA)])
    assert.equal(button('保存路由').disabled, true)
    await selectMode('manual')
    assert.deepEqual(entryIds(), [], '普通切换应恢复手动基线，而非固化自动顺序')
    window.confirm = () => true
    await selectMode('auto')
    assert.equal(button('保存路由').disabled, true)
    const copyButton = host.querySelector('button[data-action="copy-manual"]')
    assert.match(text(copyButton), /手动/)
    copyButton.click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticC), keyFor(staticA)])
    assert.equal(fixture.writes.length, 0, '复制仅生成草稿')
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes[0].mode, 'manual')
    assert.deepEqual(fixture.writes[0].entries.map(keyFor), [keyFor(staticC), keyFor(staticA)])
    assert.equal(button('保存路由').disabled, true)
  })

  it('regression: rejected mode changes restore the selector and accepted changes discard the draft', async () => {
    await mount()
    entryButton('down', keyFor(staticA)).click()
    await settle()
    window.confirm = () => false
    await selectMode('augment')
    assert.equal(host.querySelector('.route-mode-select select').value, 'manual')
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    window.confirm = () => true
    await selectMode('augment')
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)], '确认丢弃必须真的恢复保存基线')
    button('撤销修改').click()
    await settle()
    assert.equal(host.querySelector('.route-mode-select select').value, 'manual')
    assert.equal(button('保存路由').disabled, true)
    await selectMode('auto')
    await selectMode('manual')
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)], '途经自动模式不应丢失保存的手动顺序')
    assert.equal(button('保存路由').disabled, true)
  })

  it('regression: augment conflict merge uses the latest manual metadata and dirty baseline', async () => {
    await mount(value => {
      value.details.get(modelA).mode = 'augment'
      value.details.get(modelA).entries.push(clone(staticC))
    })
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)])
    entryButton('down', keyFor(staticA)).click()
    await settle()
    const latest = fixture.details.get(modelA)
    latest.revision = 6
    latest.manualEntries = [{ ...clone(staticB), credentialName: '服务器保留的停用密钥', reason: 'credential_disabled' }, clone(staticA)]
    latest.entries = [clone(staticA), clone(staticC)]
    latest.availableCredentials = [clone(staticA), clone(staticC), clone(staticD)]
    fixture.conflictNextWrite = true
    button('保存路由').click()
    await settle()
    button('已核对，保留草稿并采用版本 6').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    assert.match(text(entryRow(keyFor(staticB))), /服务器保留的停用密钥/)
    assert.match(text(entryRow(keyFor(staticB))), /凭据已停用或需要重新授权/)
    assert.equal(button('保存路由').disabled, true, '草稿已等于最新版手动顺序，不应被规则输出误判为脏')
    assert.equal(fixture.writes.length, 1, '冲突恢复不能隐式重试')
  })

  it('regression: status filtering is sent before pagination and resets the page on every change', async () => {
    await mount(value => {
      value.list.push(
        ...Array.from({ length: 102 }, (_, index) => ({ modelId: 'z-active-' + String(index).padStart(3, '0'), status: 'active', mode: 'auto', configured: true, entryCount: 1, availableCount: 1, revision: 0 })),
        ...Array.from({ length: 103 }, (_, index) => ({ modelId: 'z-pending-' + String(index).padStart(3, '0'), status: 'pending', mode: 'manual', configured: false, entryCount: 0, availableCount: 1, revision: 0 })),
      )
    })
    const listRequests = () => fixture.requests.filter(request => request.method === 'GET' && request.path.startsWith('/admin/api/model-routes?'))
    const params = () => new URL(listRequests().at(-1).path, window.location.origin).searchParams
    host.querySelector('[aria-label="下一页模型"]').click()
    await settle()
    assert.equal(params().get('offset'), '100')
    const before = listRequests().length
    const filter = host.querySelector('[aria-label="筛选路由状态"]')
    filter.value = 'pending'
    filter.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(listRequests().length, before + 1, '状态变化必须向服务端重新请求')
    assert.equal(params().get('status'), 'pending')
    assert.equal(params().get('offset'), '0')
    assert.equal(host.querySelectorAll('[data-model-id]').length, 100)
    assert.match(text(host.querySelector('.route-pagination')), /共 104 个.*1–100/)
    host.querySelector('[aria-label="下一页模型"]').click()
    await settle()
    assert.equal(params().get('status'), 'pending')
    assert.equal(params().get('offset'), '100')
    assert.equal(host.querySelectorAll('[data-model-id]').length, 4)
    assert.match(text(host.querySelector('.route-pagination')), /共 104 个.*101–104/)
    filter.value = 'all'
    filter.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(params().get('offset'), '0')
    assert.ok([null, 'all'].includes(params().get('status')))
    assert.equal(host.querySelectorAll('[data-model-id]').length, 100)
    assert.match(text(host.querySelector('.route-pagination')), /共 207 个.*1–100/)
  })

  it('previews global model routes through a caller key scope without editing', async () => {
    await mount()
    const options = [...host.querySelectorAll('select[aria-label="调用方视角"] option')].map(option => option.value)
    assert.ok(!options.includes('caller-disabled'), '停用密钥不应进入视角选择')
    assert.ok(!options.includes('caller-expired'), '过期密钥不应进入视角选择')

    host.querySelector(`[data-model-id="${modelB}"]`).click()
    await settle()
    assert.equal(button('保存路由').disabled, false)
    await selectPerspective('caller-a')
    assert.equal(button('保存路由').disabled, true, '视角模式必须阻止本可保存的空路由')
    assert.equal(fixture.writes.length, 0)

    host.querySelector(`[data-model-id="${modelA}"]`).click()
    await settle()
    const perspective = text(host.querySelector('.route-perspective'))
    assert.match(perspective, /只读视角/)
    assert.match(text(host.querySelector('.route-perspective-note')), /只读预览/)
    assert.ok(perspective.includes(`${modelA}：全局 2 条，当前视角可用 1 条`), perspective)
    const denied = entryRow(keyFor(staticB))
    assert.match(text(denied), /调用方排除/)
    assert.match(text(denied), /调用方渠道黑名单/)
    assert.equal(entryButton('remove', keyFor(staticB)), null)
    assert.equal(host.querySelector('.route-add-section'), null)

    await selectPerspective('caller-b')
    const deniedModel = [...host.querySelectorAll('.route-model')].find(node => node.dataset.modelId === modelA)
    assert.match(text(deniedModel), /调用方拒绝/)
    assert.match(text(entryRow(keyFor(staticA))), /调用方模型黑名单/)

    await selectPerspective('caller-c')
    assert.match(text(entryRow(keyFor(staticB))), /调用方静态密钥黑名单/)

    await selectPerspective('caller-d')
    assert.match(text(entryRow(keyFor(staticA))), /调用方静态密钥黑名单/)

    await selectPerspective('caller-e')
    assert.match(text(entryRow(keyFor(staticA))), /调用方未允许该静态密钥/)
    assert.match(text(entryRow(keyFor(staticB))), /调用方未允许该静态密钥/)

    await selectPerspective('caller-f')
    assert.match(text(entryRow(keyFor(staticA))), /调用方未允许该模型/)

    await selectPerspective('caller-g')
    assert.match(text(entryRow(keyFor(staticB))), /调用方未允许该渠道/)

    await selectPerspective('')
    assert.ok(entryButton('remove', keyFor(staticB)))
    assert.ok(host.querySelector('.route-add-section'))
  })

  it('perspective preview uses the saved route while preserving a dirty draft', async () => {
    await mount()
    entryButton('down', keyFor(staticA)).click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])

    await selectPerspective('caller-a')
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)])
    assert.match(text(host.querySelector('.route-perspective')), /全局 2 条，当前视角可用 1 条/)

    await selectPerspective('')
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
  })

  it('removes a caller key from the perspective selector when it expires after loading', async () => {
    await mount()
    assert.ok(host.querySelector('select[aria-label="调用方视角"] option[value="caller-expiring"]'))
    await delay(450)
    await settle()
    assert.equal(host.querySelector('select[aria-label="调用方视角"] option[value="caller-expiring"]'), null)
  })

  it('clears the active perspective when the selected caller key expires', async () => {
    await mount()
    await selectPerspective('caller-expiring-selected')
    assert.match(text(host.querySelector('.route-perspective')), /只读视角/)
    await delay(1100)
    await settle()
    assert.doesNotMatch(text(host.querySelector('.route-perspective')), /只读视角/)
    assert.match(text(host.querySelector('.route-perspective')), /全局模式/)
    assert.equal(host.querySelector('select[aria-label="调用方视角"] option[value="caller-expiring-selected"]'), null)
  })

  it('searches and sorts public model IDs, and renders unavailable stored entries with reasons', async () => {
    await mount()
    assert.deepEqual([...host.querySelectorAll('.route-model')].map(node => node.dataset.modelId), [modelA, modelB])
    assert.equal(text(host.querySelector(`[data-model-id="${modelB}"] .badge`)), '待配置')
    assert.match(text(host.querySelector('.route-entry-list')), /上游模型：upstream-a、alias-a/)
    assert.match(text(entryRow(keyFor(staticB))), /不可用.*密钥已停用/)
    const unavailable = availableRow(keyFor(staticD))
    assert.ok(unavailable)
    assert.equal(unavailable.querySelector('button').disabled, true)
    await search('搜索对外模型', 'b/model')
    assert.deepEqual([...host.querySelectorAll('.route-model')].map(node => node.dataset.modelId), [modelB])
    assert.ok(fixture.requests.some(request => request.path.includes('q=b%2Fmodel') || new URL(request.path, 'http://localhost').searchParams.get('q') === modelB))
  })

  it('does not offer a removed-model status filter', async () => {
    await mount()
    const select = host.querySelector('.route-status-filter')
    assert.ok(select)
    assert.equal(select.querySelector('option[value="model_removed"]'), null)
    assert.doesNotMatch(text(select), /模型已移除/)
  })

  it('reorders with accessible controls and saves only identity fields with expected revision', async () => {
    await mount()
    const first = entryButton('down', keyFor(staticA))
    first.focus()
    first.click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    assert.equal(document.activeElement?.getAttribute('aria-label'), '上移 渠道 A / 主密钥')
    button('保存路由').click()
    await settle()
    assert.deepEqual(fixture.writes[0], {
      modelId: modelA,
      expectedRevision: 5,
      entries: [
        { channelId: 'channel-b', credentialType: 'static', credentialId: 'key-b' },
        { channelId: 'channel-a', credentialType: 'static', credentialId: 'key-a' },
      ],
    })
    assert.equal('upstreamModel' in fixture.writes[0].entries[0], false)
    assert.equal(text(host.querySelector('.route-save-bar')), '模型路由已保存撤销修改保存路由')
  })

  it('reorders native drag gestures in either direction using current credential identities', async () => {
    await mount()
    availableRow(keyFor(staticC)).querySelector('button').click()
    await settle()
    const data = dragData()
    assert.equal(entryRow(keyFor(staticB)).draggable, true, 'Stored unavailable entries can still move')
    dragEvent(entryRow(keyFor(staticA)), 'dragstart', data)
    assert.equal(data.effectAllowed, 'move')
    assert.equal(data.getData('text/plain'), keyFor(staticA))
    assert.equal(dragEvent(entryRow(keyFor(staticC)), 'dragover', data).defaultPrevented, true)
    dragEvent(entryRow(keyFor(staticC)), 'drop', data)
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticC), keyFor(staticA)])
    assert.match(text(host.querySelector('.sr-only[aria-live="polite"]')), /主密钥 已移至第 3 位/)
    assert.equal(host.querySelector('.is-dragging, .is-drag-over'), null)

    dragEvent(entryRow(keyFor(staticA)), 'dragstart', data)
    // Change the intervening order before dropping: no captured row index may be used.
    entryButton('down', keyFor(staticB)).click()
    dragEvent(entryRow(keyFor(staticB)), 'drop', data)
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticC), keyFor(staticA), keyFor(staticB)])
    button('保存路由').click()
    await settle()
    assert.deepEqual(fixture.writes[0].entries.map(keyFor), entryIds())
  })

  it('disables native dragging and ignores drag events while a save is pending', async () => {
    await mount()
    entryButton('down', keyFor(staticA)).click()
    await settle()
    let finishSave
    globalThis.fetch = window.fetch = (input, init = {}) => {
      if (init.method === 'PUT') return new Promise(resolve => { finishSave = () => resolve(fetchMock(input, init)) })
      return fetchMock(input, init)
    }
    button('保存路由').click()
    await nextTick()
    try {
      assert.ok(finishSave)
      assert.ok(entries().every(node => node.draggable === false))
      const data = dragData()
      const start = dragEvent(entryRow(keyFor(staticA)), 'dragstart', data)
      assert.equal(start.defaultPrevented, true)
      dragEvent(entryRow(keyFor(staticB)), 'dragover', data)
      dragEvent(entryRow(keyFor(staticB)), 'drop', data)
      await nextTick()
      assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    } finally {
      finishSave?.()
      await settle()
    }
    assert.ok(entries().every(node => node.draggable === true))
    assert.deepEqual(fixture.writes[0].entries.map(keyFor), [keyFor(staticB), keyFor(staticA)])
  })

  it('adds selectable credentials, removes entries, and explicitly saves an empty order', async () => {
    await mount()
    availableRow(keyFor(staticC)).querySelector('button').click()
    await settle()
    assert.equal(entryIds().length, 3)
    entryButton('remove', keyFor(staticC)).click()
    await settle()
    assert.equal(entryIds().length, 2)
    for (const item of [...entries()]) item.querySelector('button[data-action="remove"]').click()
    await settle()
    assert.match(text(host.querySelector('.route-empty-order')), /模型将无法接收请求/)
    assert.match(text(host.querySelector('.callout.warning')), /模型将停止接收请求/)
    button('保存路由').click()
    await settle()
    assert.deepEqual(fixture.writes[0], { modelId: modelA, expectedRevision: 5, entries: [] })
    assert.equal(fixture.details.get(modelA).entries.length, 0)
  })

  it('preserves a draft on revision conflict and requires an explicit latest-revision choice', async () => {
    await mount()
    entryButton('down', keyFor(staticA)).click()
    await settle()
    const latest = fixture.details.get(modelA)
    latest.revision = 6
    latest.entries = [clone(staticC), clone(staticA), clone(staticB)]
    latest.manualEntries = clone(latest.entries)
    fixture.conflictNextWrite = true
    button('保存路由').click()
    await settle()
    assert.match(text(host.querySelector('.route-conflict')), /本次未保存/)
    assert.match(text(host.querySelector('.route-conflict')), /服务器版本 6/)
    assert.match(text(host.querySelector('.route-conflict-order')), /备用密钥/)
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    assert.equal(button('保存路由').disabled, true)
    assert.equal(fixture.writes.length, 1)
    button('已核对，保留草稿并采用版本 6').click()
    await settle()
    assert.equal(host.querySelector('.route-conflict'), null)
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    assert.equal(button('保存路由').disabled, false)
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes.length, 2)
    assert.equal(fixture.writes[1].expectedRevision, 6)
    assert.deepEqual(fixture.writes[1].entries, fixture.writes[0].entries)
    assert.equal(fixture.details.get(modelA).revision, 7)
  })

  it('keeps unconfigured routes empty and requires explicit credential selection', async () => {
    await mount()
    host.querySelector(`[data-model-id="${modelB}"]`).click()
    await settle()
    assert.deepEqual(entryIds(), [])
    assert.match(text(host.querySelector('.route-empty-order')), /待配置，请添加凭据/)
    assert.equal(fixture.writes.length, 0)
    availableRow(keyFor(staticC)).querySelector('button').click()
    await settle()
    button('保存路由').click()
    await settle()
    assert.deepEqual(fixture.writes[0], { modelId: modelB, expectedRevision: 0, entries: [{ channelId: staticC.channelId, credentialType: staticC.credentialType, credentialId: staticC.credentialId }] })
    assert.equal(fixture.details.get(modelB).configured, true)
  })

  it('explicitly saves an empty route for an unconfigured model without selecting default credentials', async () => {
    await mount()
    host.querySelector(`[data-model-id="${modelB}"]`).click()
    await settle()
    assert.deepEqual(entryIds(), [])
    assert.equal(fixture.writes.length, 0)
    assert.equal(button('保存路由').disabled, false)
    assert.match(text(host.querySelector('.callout.warning')), /模型将停止接收请求/)
    button('保存路由').click()
    await settle()
    assert.deepEqual(fixture.writes[0], { modelId: modelB, expectedRevision: 0, entries: [] })
    assert.equal(fixture.details.get(modelB).configured, true)
    assert.deepEqual(entryIds(), [])
    assert.equal(button('保存路由').disabled, true)
    assert.match(text(host.querySelector('.route-empty-order')), /尚未选择路由凭据/)
  })

  it('regression: skips route creation when an unconfigured model only changes scheduling policy', async () => {
    await mount()
    host.querySelector(`[data-model-id="${modelB}"]`).click()
    await settle()
    const strategySelect = host.querySelector('select[aria-label="调度策略"]')
    strategySelect.value = 'ordered'
    strategySelect.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes.length, 0)
    assert.equal(fixture.policyWrites.length, 1)
    assert.equal(fixture.policyWrites[0].payload.expectedRevision, 3)
    assert.equal(fixture.policyWrites[0].payload.strategy, 'ordered')
    assert.equal(fixture.details.get(modelB).configured, false)
    assert.match(text(host.querySelector('.route-save-bar')), /调度策略已保存/)
  })

  it('loads the latest saved order only when the administrator explicitly discards the draft', async () => {
    await mount()
    entryButton('down', keyFor(staticA)).click()
    await settle()
    const latest = fixture.details.get(modelA)
    latest.revision = 6
    latest.entries = [clone(staticC), clone(staticA)]
    latest.manualEntries = clone(latest.entries)
    fixture.conflictNextWrite = true
    button('保存路由').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    button('载入最新顺序，丢弃草稿').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticC), keyFor(staticA)])
    assert.equal(host.querySelector('.route-conflict'), null)
    assert.equal(button('保存路由').disabled, true)
    assert.equal(fixture.writes.length, 1, 'Conflict recovery never silently resubmits')
  })

  it('retains the draft after a save failure and retries against the same known revision', async () => {
    await mount()
    entryButton('down', keyFor(staticA)).click()
    await settle()
    fixture.failNextWrite = true
    button('保存路由').click()
    await settle()
    assert.match(text(host.querySelector('[role="alert"]')), /合成保存失败.*草稿已保留/)
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticA)])
    assert.equal(button('保存路由').disabled, false)
    button('保存路由').click()
    await settle()
    assert.equal(fixture.writes.length, 2)
    assert.deepEqual(fixture.writes[1], fixture.writes[0])
  })

  it('supports double-click position editing with auto-shift, top button, and selectable-only filter', async () => {
    await mount()
    availableRow(keyFor(staticC)).querySelector('button').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB), keyFor(staticC)])

    // Double-click position 3 -> input 1 -> Enter moves staticC to #1 and shifts others down
    const posBadge = entryRow(keyFor(staticC)).querySelector('.route-position')
    posBadge.dispatchEvent(new MouseEvent('dblclick', { bubbles: true }))
    await settle()
    const posInput = entryRow(keyFor(staticC)).querySelector('input[data-action="position-input"]')
    assert.ok(posInput, '双击序号后应显示位次输入框')
    posInput.value = '1'
    posInput.dispatchEvent(new Event('input', { bubbles: true }))
    posInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticC), keyFor(staticA), keyFor(staticB)])
    assert.equal(text(entryRow(keyFor(staticC)).querySelector('.route-position')), '1')
    assert.equal(text(entryRow(keyFor(staticA)).querySelector('.route-position')), '2')
    assert.equal(text(entryRow(keyFor(staticB)).querySelector('.route-position')), '3')

    // Escape cancels editing without changing order
    entryRow(keyFor(staticB)).querySelector('.route-position').dispatchEvent(new MouseEvent('dblclick', { bubbles: true }))
    await settle()
    const cancelInput = entryRow(keyFor(staticB)).querySelector('input[data-action="position-input"]')
    cancelInput.value = '1'
    cancelInput.dispatchEvent(new Event('input', { bubbles: true }))
    cancelInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticC), keyFor(staticA), keyFor(staticB)])

    // Top button moves staticB to #1
    entryButton('top', keyFor(staticB)).click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB), keyFor(staticC), keyFor(staticA)])

    // Selectable-only checkbox hides unavailable staticD from available list
    assert.ok(availableRow(keyFor(staticD)))
    const filterCheckbox = host.querySelector('.route-available-filter input[type="checkbox"]')
    assert.ok(filterCheckbox)
    filterCheckbox.checked = true
    filterCheckbox.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(availableRow(keyFor(staticD)), undefined)

    // Narrow/mobile tabs toggle between selected pane and add pane
    const tabs = [...host.querySelectorAll('.route-mobile-tab')]
    assert.equal(tabs.length, 2)
    assert.equal(host.querySelector('.route-selected-pane').classList.contains('is-mobile-hidden'), false)
    assert.equal(host.querySelector('.route-add-section').classList.contains('is-mobile-hidden'), true)
    tabs[1].click()
    await settle()
    assert.equal(host.querySelector('.route-selected-pane').classList.contains('is-mobile-hidden'), true)
    assert.equal(host.querySelector('.route-add-section').classList.contains('is-mobile-hidden'), false)
  })

  it('keeps keyboard focus on visible controls in compact tab layout when adding or clearing entries', async () => {
    const originalMatchMedia = window.matchMedia
    window.matchMedia = query => ({ matches: query.includes('1180px'), media: query, onchange: null, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent() { return false } })
    try {
      await mount()
      const tabs = [...host.querySelectorAll('.route-mobile-tab')]
      tabs[1].click()
      await settle()
      availableRow(keyFor(staticC)).querySelector('button').click()
      await settle()
      assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索可添加凭据')
      assert.equal(host.querySelector('.route-add-section').classList.contains('is-mobile-hidden'), false)

      tabs[0].click()
      await settle()
      for (const item of [...entries()]) item.querySelector('button[data-action="remove"]').click()
      await settle()
      assert.equal(document.activeElement, tabs[1])
    } finally {
      window.matchMedia = originalMatchMedia
    }
  })

  it('filters selected credentials while preserving global positions, editing, focus, and reset on model switch', async () => {
    await mount()
    const selectedStatus = () => host.querySelector('.route-selected-pane .route-section-head [role="status"]')
    // Start with [staticA, staticB], verify always-mounted status live region updates while input keeps focus
    const selectedInput = host.querySelector('[aria-label="搜索已选凭据"]')
    const initialStatusNode = selectedStatus()
    assert.ok(initialStatusNode)
    assert.equal(text(initialStatusNode), '2 个')
    selectedInput.focus()
    await search('搜索已选凭据', 'upstream-b')
    assert.equal(document.activeElement, selectedInput)
    assert.equal(selectedStatus(), initialStatusNode)
    assert.equal(text(initialStatusNode), '匹配 1 / 2 个')
    assert.deepEqual(entryIds(), [keyFor(staticB)])
    assert.equal(text(entryRow(keyFor(staticB)).querySelector('.route-position')), '2')

    // Adding a credential that does not match the active selected filter keeps focus in the add pane
    availableRow(keyFor(staticC)).querySelector('button').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticB)])
    assert.equal(selectedStatus(), initialStatusNode)
    assert.equal(text(initialStatusNode), '匹配 1 / 3 个')
    assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索可添加凭据')

    // Filter to staticC by protocol and double-click its real global position (3 -> 1)
    await search('搜索已选凭据', 'messages')
    assert.deepEqual(entryIds(), [keyFor(staticC)])
    assert.equal(text(entryRow(keyFor(staticC)).querySelector('.route-position')), '3')
    entryRow(keyFor(staticC)).querySelector('.route-position').dispatchEvent(new MouseEvent('dblclick', { bubbles: true }))
    await settle()
    const posInput = entryRow(keyFor(staticC)).querySelector('input[data-action="position-input"]')
    assert.ok(posInput)
    assert.equal(posInput.value, '3')
    posInput.value = '1'
    posInput.dispatchEvent(new Event('input', { bubbles: true }))
    posInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
    await settle()
    assert.equal(text(entryRow(keyFor(staticC)).querySelector('.route-position')), '1')

    // Removing the only matching entry moves focus to the selected search input and offers clear action
    entryButton('remove', keyFor(staticC)).click()
    await settle()
    assert.deepEqual(entryIds(), [])
    assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索已选凭据')
    assert.match(text(host.querySelector('.route-filter-empty')), /没有匹配的已选凭据/)

    // Clicking clear restores remaining entries and keeps focus on the selected search input
    button('清除搜索').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticA), keyFor(staticB)])
    assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索已选凭据')
    assert.equal(text(selectedStatus()), '2 个')

    // Works in readonly caller perspective mode too, preserving global positions
    await selectPerspective('caller-a')
    await search('搜索已选凭据', '渠道 B')
    assert.deepEqual(entryIds(), [keyFor(staticB)])
    assert.equal(text(entryRow(keyFor(staticB)).querySelector('.route-position')), '2')
    assert.equal(text(selectedStatus()), '匹配 1 / 2 个')

    // Switching models clears selectedQuery
    host.querySelector(`[data-model-id="${modelB}"]`).click()
    await settle()
    assert.equal(host.querySelector('[aria-label="搜索已选凭据"]').value, '')

    // Back in global mode on an empty model, filtering shows 0 / 0 with clear action and reveals added non-matching entries after clearing
    await selectPerspective('')
    await search('搜索已选凭据', '不存在的渠道')
    assert.equal(text(selectedStatus()), '匹配 0 / 0 个')
    assert.match(text(host.querySelector('.route-empty-order')), /当前搜索条件已生效/)
    button('清除搜索').click()
    await settle()
    assert.equal(host.querySelector('[aria-label="搜索已选凭据"]').value, '')
    assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索已选凭据')
    assert.equal(text(selectedStatus()), '0 个')

    await search('搜索已选凭据', '不存在的渠道')
    availableRow(keyFor(staticC)).querySelector('button').click()
    await settle()
    assert.deepEqual(entryIds(), [])
    assert.equal(text(selectedStatus()), '匹配 0 / 1 个')
    assert.match(text(host.querySelector('.route-filter-empty')), /没有匹配的已选凭据/)
    assert.match(text(host.querySelector('.sr-only')), /未匹配当前已选搜索条件/)
    assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索可添加凭据')

    button('清除搜索').click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticC)])
    assert.equal(text(entryRow(keyFor(staticC)).querySelector('.route-position')), '1')
    assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索已选凭据')
    assert.equal(text(selectedStatus()), '1 个')

    // Removing the last selected entry while filtered preserves the keyword, focuses the selected search box, and keeps filtering newly added entries
    window.confirm = () => true
    host.querySelector(`[data-model-id="${modelA}"]`).click()
    await settle()
    entryButton('remove', keyFor(staticB)).click()
    await settle()
    assert.deepEqual(entryIds(), [keyFor(staticA)])
    await search('搜索已选凭据', '渠道 A')
    entryButton('remove', keyFor(staticA)).click()
    await settle()
    assert.deepEqual(entryIds(), [])
    assert.equal(host.querySelector('[aria-label="搜索已选凭据"]').value, '渠道 A')
    assert.equal(document.activeElement?.getAttribute('aria-label'), '搜索已选凭据')
    assert.equal(text(selectedStatus()), '匹配 0 / 0 个')
    assert.match(text(host.querySelector('.route-empty-order')), /当前搜索条件已生效/)

    availableRow(keyFor(staticC)).querySelector('button').click()
    await settle()
    assert.deepEqual(entryIds(), [])
    assert.equal(text(selectedStatus()), '匹配 0 / 1 个')
    assert.match(text(host.querySelector('.route-filter-empty')), /没有匹配的已选凭据/)
    assert.equal(document.activeElement?.getAttribute('aria-label'), '添加 渠道 A / 主密钥')
  })

  it('opens the route decision modal with rules, selectors, base order, and scheduler simulation', async () => {
    await mount()
    const trigger = host.querySelector('.route-decision-trigger')
    assert.ok(trigger)
    assert.match(text(trigger), /路由决策/)

    trigger.click()
    await settle()
    const modal = host.querySelector('.test-rules-modal')
    assert.ok(modal)
    assert.equal(modal.dataset.modalTitle, '路由决策')
    const content = text(modal)
    assert.match(content, /a\/vendor model/)
    assert.match(content, /模式来源：显式保存/)
    assert.match(content, /生效来源：手动/)
    assert.match(content, /通用规则/)
    assert.match(content, /通用模板/)
    assert.match(content, /渠道 A/)
    assert.match(content, /渠道密钥渠道 B \/ 备用密钥 B/)
    assert.match(content, /基础候选顺序/)
    assert.match(content, /渠道 A \/ 主密钥/)
    assert.match(content, /渠道 B \/ 备用密钥 B/)
    assert.match(content, /当前模式「手动顺序」不使用路由规则/)
    assert.match(content, /策略 按序/)
    assert.match(content, /忽略优先级分桶/)
    assert.match(content, /历史样本 25 · 实时样本 8/)
    assert.match(content, /历史样本 4 · 实时样本 2/)
    assert.ok(fixture.requests.some(request => request.path === '/admin/api/model-routes/simulate'))
    assert.equal(fixture.writes.length, 0)

    const refresh = [...modal.querySelectorAll('button')].find(node => text(node) === '重新模拟')
    refresh.click()
    await settle()
    assert.equal(fixture.requests.filter(request => request.path === '/admin/api/model-routes/simulate').length, 2)

    const close = [...modal.querySelectorAll('button')].find(node => text(node) === '关闭')
    close.click()
    await settle()
    assert.equal(host.querySelector('.test-rules-modal'), null)
  })

  it('does not label matched rules as applied in manual mode and keeps decision content read-only', async () => {
    await mount(value => {
      value.details.get(modelA).decision.autoRouteEnabled = false
    })
    host.querySelector('.route-decision-trigger').click()
    await settle()
    const modal = host.querySelector('.test-rules-modal')
    assert.match(text(modal), /全局自动路由：关闭/)
    assert.match(text(modal), /当前模式「手动顺序」不使用路由规则/)
    assert.equal(modal.querySelector('input'), null)
    assert.equal(modal.querySelector('select'), null)
  })

  it('shows a simulator error without hiding the decision record and allows retry', async () => {
    await mount(value => { value.simulateFail = true })
    host.querySelector('.route-decision-trigger').click()
    await settle()
    const modal = host.querySelector('.test-rules-modal')
    assert.match(text(modal), /调度模拟失败/)
    assert.match(text(modal), /调度模拟暂不可用/)
    assert.match(text(modal), /基础候选顺序/)
    const retry = [...modal.querySelectorAll('button')].find(node => text(node) === '重试')
    assert.ok(retry)
    retry.click()
    await settle()
    assert.match(text(modal), /策略 按序/)
    assert.doesNotMatch(text(modal), /调度模拟失败/)
  })

  it('shows an empty decision explanation and closes the modal when switching models', async () => {
    await mount()
    host.querySelector('.route-decision-trigger').click()
    await settle()
    assert.equal(host.querySelector('.test-rules-modal')?.dataset.modalTitle, '路由决策')
    host.querySelector(`[data-model-id="${modelB}"]`).click()
    await settle()
    assert.equal(host.querySelector('.test-rules-modal'), null)
    host.querySelector('.route-decision-trigger').click()
    await settle()
    assert.match(text(host.querySelector('.test-rules-modal')), /没有可解释的路由决策记录/)
    assert.match(text(host.querySelector('.test-rules-modal')), /没有可模拟的候选凭据/)
  })
})
