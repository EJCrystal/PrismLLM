import { after, afterEach, before, beforeEach, describe, it, mock } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'http://127.0.0.1/', pretendToBeVisual: true })
for (const name of ['window', 'document', 'Document', 'Node', 'NodeFilter', 'Element', 'HTMLElement', 'HTMLButtonElement', 'HTMLInputElement', 'HTMLSelectElement', 'HTMLIFrameElement', 'SVGElement', 'MutationObserver', 'Event', 'EventTarget', 'MouseEvent', 'KeyboardEvent', 'CustomEvent', 'MessageEvent', 'localStorage']) globalThis[name] = dom.window[name]
globalThis.getComputedStyle = dom.window.getComputedStyle.bind(dom.window)
globalThis.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window)
globalThis.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window)
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} }
dom.window.HTMLElement.prototype.scrollIntoView = () => {}
Object.defineProperty(document, 'hidden', { configurable: true, writable: true, value: false })
Object.defineProperty(document, 'visibilityState', { configurable: true, writable: true, value: 'visible' })

const { createApp, nextTick, ssrContextKey } = await import('vue')
const { parse } = await import('@vue/compiler-sfc')
const { compile: compileTemplate } = await import('@vue/compiler-dom')
const { transform } = await import('esbuild')
const { createServer } = await import('vite')
const vue = (await import('@vitejs/plugin-vue')).default
const runtime = await import('vue')

function makeSnapshot() {
  const now = Date.now()
  const candidateA = {
    channelId: 'channel-workbuddy', channelName: 'WorkBuddy AI', credentialId: 'key-workbuddy-a', credentialName: 'demo-user@example.com',
    upstreamModel: 'deepseek-v4.1-flash', protocols: ['chat_completions'], position: 0, order: 0,
    state: 'active', activeRequests: 1, attempts: 1, lastStatusCode: null, lastErrorCode: null,
    lastElapsedMs: 800, lastFirstTokenMs: 180, lastUsedAt: now - 800, tokensPerSecond: 87, skipReason: null,
    cooldownUntil: null, cooldownReason: null, cooldownScope: null,
  }
  const candidateB = {
    channelId: 'channel-workbuddy', channelName: 'WorkBuddy', credentialId: 'key-workbuddy-b', credentialName: '团队备用密钥',
    upstreamModel: 'deepseek-v4.1-flash', protocols: ['chat_completions'], position: 1, order: 1,
    state: 'success', activeRequests: 0, attempts: 2, lastStatusCode: 200, lastErrorCode: null,
    lastElapsedMs: 1200, lastFirstTokenMs: 260, lastUsedAt: now - 5000, tokensPerSecond: 55, skipReason: null,
    cooldownUntil: null, cooldownReason: null, cooldownScope: null,
  }
  const candidateC = {
    channelId: 'channel-prism', channelName: 'Prism', credentialId: 'key-prism-c', credentialName: 'prism-main-key',
    upstreamModel: 'deepseek-flash', protocols: ['chat_completions'], position: 2, order: 2,
    state: 'skipped', activeRequests: 0, attempts: 0, lastStatusCode: null, lastErrorCode: null,
    lastElapsedMs: null, lastFirstTokenMs: null, lastUsedAt: now - 5000, tokensPerSecond: null, skipReason: 'cooldown',
    cooldownUntil: now + 30_000, cooldownReason: 'rate_limited', cooldownScope: 'candidate',
  }
  return {
    instanceId: 'test-instance',
    sampledAt: now,
    activityWindowMs: 60_000,
    routes: [{
      modelId: 'deepseek-v4.1-flash', mode: 'manual', routeFingerprint: 'fedcba9876543210', strategy: 'adaptive', priorityMode: 'hard',
      schedulerEnabled: true, activeRequests: 1, lastUsedAt: now - 800,
      candidates: [candidateA, candidateB, candidateC],
    }],
    traces: [
      {
        seq: 4, requestId: 'req-active', startedAt: now - 1200, updatedAt: now - 100, finishedAt: null,
        clientKeyId: 'key-cindy', clientKeyName: 'Cindy', modelId: 'deepseek-v4.1-flash', protocol: 'chat_completions', stream: true,
        state: 'streaming', statusCode: null, errorCode: null, failureStage: null,
        routeMode: 'manual', routeFingerprint: 'fedcba9876543210', strategy: 'adaptive', priorityMode: 'hard', schedulerEnabled: true,
        elapsedMs: 1200, firstTokenMs: 180, inputTokens: 120, outputTokens: 448, totalTokens: 568, bytesOut: 56000,
        tokensPerSecond: null,
        candidates: [
          { channelId: 'channel-workbuddy', channelName: 'WorkBuddy AI', credentialId: 'key-workbuddy-a', credentialName: 'demo-user@example.com', upstreamModel: 'deepseek-v4.1-flash', position: 0, order: 0 },
          { channelId: 'channel-workbuddy', channelName: 'WorkBuddy', credentialId: 'key-workbuddy-b', credentialName: '团队备用密钥', upstreamModel: 'deepseek-v4.1-flash', position: 1, order: 1 },
          { channelId: 'channel-prism', channelName: 'Prism', credentialId: 'key-prism-c', credentialName: 'prism-main-key', upstreamModel: 'deepseek-flash', position: 2, order: 2 },
        ],
        attempts: [{
          index: 1, channelId: 'channel-workbuddy', channelName: 'WorkBuddy AI', credentialId: 'key-workbuddy-a', credentialName: 'demo-user@example.com',
          upstreamModel: 'deepseek-v4.1-flash', upstreamProtocol: 'chat_completions', state: 'active', statusCode: null,
          errorCode: null, failoverFromIndex: null, failoverReason: null, elapsedMs: 800, firstTokenMs: 180,
          outputTokens: 448, tokensPerSecond: null, startedAt: now - 1200, finishedAt: null,
        }],
        skipped: [{
          channelId: 'channel-prism', channelName: 'Prism', credentialId: 'key-prism-c', credentialName: 'prism-main-key',
          upstreamModel: 'deepseek-flash', reason: 'cooldown', at: now - 1150,
        }],
      },
      {
        seq: 3, requestId: 'req-recovered', startedAt: now - 5000, updatedAt: now - 3500, finishedAt: now - 3500,
        clientKeyId: 'key-cindy', clientKeyName: 'Cindy', modelId: 'deepseek-v4.1-flash', protocol: 'chat_completions', stream: false,
        state: 'succeeded', statusCode: 200, errorCode: null, failureStage: null,
        routeMode: 'manual', routeFingerprint: 'fedcba9876543210', strategy: 'adaptive', priorityMode: 'hard', schedulerEnabled: true,
        elapsedMs: 1500, firstTokenMs: null, inputTokens: 100, outputTokens: 200, totalTokens: 300, bytesOut: 0, tokensPerSecond: 133.3,
        attempts: [
          {
            index: 1, channelId: 'channel-workbuddy', channelName: 'WorkBuddy', credentialId: 'key-workbuddy-b', credentialName: '团队备用密钥',
            upstreamModel: 'deepseek-v4.1-flash', upstreamProtocol: 'chat_completions', state: 'failed', statusCode: 429,
            errorCode: 'upstream_error', failoverFromIndex: null, failoverReason: null, elapsedMs: 700, firstTokenMs: null,
            outputTokens: null, tokensPerSecond: null, startedAt: now - 5000, finishedAt: now - 4300,
          },
          {
            index: 2, channelId: 'channel-workbuddy', channelName: 'WorkBuddy', credentialId: 'key-workbuddy-b', credentialName: '团队备用密钥',
            upstreamModel: 'deepseek-v4.1-flash', upstreamProtocol: 'chat_completions', state: 'success', statusCode: 200,
            errorCode: null, failoverFromIndex: 1, failoverReason: 'rate_limit_error', elapsedMs: 800, firstTokenMs: null,
            outputTokens: 200, tokensPerSecond: 250, startedAt: now - 4300, finishedAt: now - 3500,
          },
        ],
        skipped: [],
      },
      {
        seq: 2, requestId: 'req-failed', startedAt: now - 8000, updatedAt: now - 7800, finishedAt: now - 7800,
        clientKeyId: 'key-other', clientKeyName: 'workbuddy@example.com', modelId: 'other/model', protocol: 'responses', stream: true,
        state: 'failed', statusCode: 502, errorCode: 'no_candidate', failureStage: 'routing',
        routeMode: 'manual', routeFingerprint: '0000000000000002', strategy: 'ordered', priorityMode: 'hard', schedulerEnabled: false,
        elapsedMs: 200, firstTokenMs: null, inputTokens: null, outputTokens: null, totalTokens: null, bytesOut: 0, tokensPerSecond: null,
        attempts: [], skipped: [],
      },
    ],
  }
}

const clone = value => structuredClone(value)
const text = node => node?.textContent.replace(/\s+/g, ' ').trim() ?? ''
const motionCount = scope => [...scope.querySelectorAll('*')].filter(node => node.tagName.toLowerCase() === 'animatemotion').length
const settle = async () => { await nextTick(); await delay(40); await nextTick() }

describe('ModelRouteLiveView 实时路由页面', () => {
  let server
  let view
  let api
  let originalGetRoutingLive
  let originalEventSource
  let originalGetBoundingClientRect
  let originalMatchMedia
  let app
  let host
  let snapshot
  let loadCalls
  let fakeSources
  let mockViewport

  before(async () => {
    server = await createServer({
      root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false,
      cacheDir: join(tmpdir(), 'prism-live-routing-tests'), plugins: [vue()],
      optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false, proxy: {} }, appType: 'custom',
    })
    api = (await server.ssrLoadModule('/src/api.ts')).api
    originalGetRoutingLive = api.getRoutingLive
    const icon = await loadClientComponent(server, 'Icon')
    const errorState = await loadClientComponent(server, 'ErrorState', { Icon: icon })
    const routingScore = await loadClientComponent(server, 'RoutingScore')
    view = await loadClientComponent(server, 'ModelRouteLiveView', { Icon: icon, ErrorState: errorState, RoutingScore: routingScore })
  })

  beforeEach(() => {
    snapshot = makeSnapshot()
    loadCalls = 0
    fakeSources = []
    originalMatchMedia = window.matchMedia
    mockViewport = { width: 900, height: 2000 }
    originalGetBoundingClientRect = dom.window.Element.prototype.getBoundingClientRect
    dom.window.Element.prototype.getBoundingClientRect = function () {
      const box = (left, top, width, height) => ({
        x: left, y: top, left, top, right: left + width, bottom: top + height, width, height,
        toJSON() { return this },
      })
      if (this.classList?.contains('live-stage-canvas')) return box(0, 0, mockViewport.width, mockViewport.height)
      if (this.classList?.contains('live-hub')) return box(300, 130, 124, 100)
      if (this.dataset?.sourceKey) {
        const nodes = this.parentElement ? [...this.parentElement.querySelectorAll('.live-source-node')] : [this]
        return box(20, 40 + Math.max(0, nodes.indexOf(this)) * 90, 124, 80)
      }
      if (this.dataset?.routeKey) {
        const nodes = this.parentElement ? [...this.parentElement.querySelectorAll('.live-route-card')] : [this]
        return box(mockViewport.width - 380, 40 + Math.max(0, nodes.indexOf(this)) * 320, 360, 300)
      }
      if (this.dataset?.candidateKey) {
        const list = this.parentElement
        const route = list?.closest('.live-route-card')
        const routeList = route?.parentElement
        const routeIndex = routeList ? [...routeList.querySelectorAll('.live-route-card')].indexOf(route) : 0
        const nodes = list ? [...list.querySelectorAll('.live-candidate')] : [this]
        return box(mockViewport.width - 360, 80 + Math.max(0, routeIndex) * 320 + Math.max(0, nodes.indexOf(this)) * 60, 320, 52)
      }
      return box(0, 0, 0, 0)
    }
    originalEventSource = globalThis.EventSource
    globalThis.EventSource = class extends EventTarget {
      constructor(url, options) {
        super()
        this.url = url
        this.options = options
        this.closed = false
        fakeSources.push(this)
      }
      close() { this.closed = true }
    }
    api.getRoutingLive = async () => { loadCalls += 1; return clone(snapshot) }
  })

  afterEach(async () => {
    app?.unmount(); app = null
    await settle()
    host?.remove(); host = null
    api.getRoutingLive = originalGetRoutingLive
    globalThis.EventSource = originalEventSource
    window.matchMedia = originalMatchMedia
    dom.window.Element.prototype.getBoundingClientRect = originalGetBoundingClientRect
    try { localStorage.clear() } catch {}
  })

  after(async () => { await server?.close(); dom.window.close() })

  async function mount() {
    host = document.createElement('div')
    document.body.append(host)
    app = createApp({ render: () => runtime.h(view) })
    app.provide(ssrContextKey, { modules: new Set() })
    app.mount(host)
    await settle()
  }

  const makeScore = (overrides = {}) => ({
    total: 0.86, success: 0.32, latency: 0.24, load: 0.20, weight: 0.10, priority: null,
    samples: 120, liveSamples: 8, successSource: 'live', latencySource: 'historical', groupSize: 1,
    applied: true, reason: null, sampledAt: Date.now() - 100, stream: true, protocol: 'chat_completions',
    strategy: 'adaptive', priorityMode: 'hard', ...overrides,
  })

  it('候选实时参考分更新，但历史决策分、展开状态和未变连线保持稳定', async () => {
    snapshot.routes[0].candidates[0].score = makeScore()
    snapshot.traces[0].candidates[0].score = makeScore({ total: 0.71, sampledAt: Date.now() - 1200 })
    await mount()
    const score = host.querySelector('.routing-score[data-kind="current"]')
    assert.match(text(score.querySelector('summary')), /当前参考分\s*86.0 \/ 100/)
    assert.equal(score.querySelector('.routing-score-detail'), null, 'closed score details should not render hidden metric rows')
    score.open = true
    score.dispatchEvent(new Event('toggle'))
    await settle()
    assert.match(text(score), /成功率贡献32.0/)
    assert.match(text(score), /延迟贡献24.0/)
    assert.match(text(score), /历史样本 120 · 实时样本 8/)
    assert.match(text(score), /实时 EWMA.*近 24 小时/)
    assert.match(text(score), /流式 · 首 token 延迟/)
    assert.ok(score.querySelector('time').dateTime)
    host.querySelector('.live-trace-button').click()
    await settle()
    assert.match(text(host.querySelector('.routing-score[data-kind="decision"] summary')), /决策分\s*71.0/)
    const wire = host.querySelector('.live-wire.is-active')
    const flight = host.querySelector('.live-flight:not(.is-return)')
    const initialCalls = loadCalls
    snapshot.routes[0].candidates[0].score = makeScore({ total: 0.64, liveSamples: 16, sampledAt: Date.now() + 10 })
    snapshot.sampledAt = Date.now() + 10
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(170)
    await settle()
    assert.ok(loadCalls > initialCalls)
    assert.equal(host.querySelector('.routing-score[data-kind="current"]'), score)
    assert.equal(score.open, true)
    assert.match(text(score.querySelector('summary')), /64.0/)
    assert.match(text(score), /实时样本 16/)
    assert.match(text(host.querySelector('.routing-score[data-kind="decision"] summary')), /决策分\s*71.0/)
    assert.equal(host.querySelector('.live-wire.is-active'), wire)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), flight)
  })

  it('兼容无评分的快照并说明冷启动、单候选和非流式评分', async () => {
    snapshot.routes[0].candidates[2].attempts = 1
    snapshot.routes[0].candidates[0].score = makeScore({
      applied: false, reason: 'cold_start', samples: 2, liveSamples: 0,
      successSource: 'neutral', latencySource: 'neutral', stream: false,
    })
    snapshot.routes[0].candidates[1].score = makeScore({
      applied: false, reason: 'single_candidate', priority: 0.25, groupSize: 2, priorityMode: 'soft',
    })
    await mount()
    const scores = host.querySelectorAll('.routing-score[data-kind="current"]')
    for (const score of scores) {
      score.open = true
      score.dispatchEvent(new Event('toggle'))
    }
    await settle()
    assert.match(text(scores[0]), /未参与排序/)
    assert.match(text(scores[0]), /冷启动：样本不足且无在途负载/)
    assert.match(text(scores[0]), /中性值/)
    assert.match(text(scores[0]), /非流式 · 总耗时/)
    assert.match(text(scores[1]), /仅一个可用候选/)
    assert.match(text(scores[1]), /优先级贡献25.0/)
    assert.match(text(scores[1]), /2 个别名取均值/)
    assert.match(text(host.querySelector('.routing-score-unavailable')), /当前参考分 —/)
    host.querySelector('.live-trace-button').click()
    await settle()
    assert.match(text(host.querySelector('.live-trace-detail')), /决策分未记录/)
  })

  it('频繁展开和候选重排后评分跟随候选身份，不重新挂载动画', async () => {
    snapshot.routes[0].candidates[0].score = makeScore()
    snapshot.routes[0].candidates[1].score = makeScore({ total: 0.52 })
    await mount()
    const first = host.querySelector('.routing-score[data-kind="current"]')
    const flight = host.querySelector('.live-flight:not(.is-return)')
    for (let index = 0; index < 12; index++) {
      first.open = !first.open
      first.dispatchEvent(new Event('toggle'))
    }
    await settle()
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), flight)
    snapshot.routes[0].candidates.reverse()
    snapshot.sampledAt = Date.now() + 10
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(170)
    await settle()
    const candidate = [...host.querySelectorAll('.live-candidate')].find(node => text(node).includes('demo-user@example.com'))
    assert.equal(candidate.querySelector('.routing-score'), first)
    assert.match(text(first.querySelector('summary')), /86.0/)
  })

  it('配置变更事件及时刷新参考分，关闭调度不会改变历史决策分', async () => {
    snapshot.routes[0].candidates[0].score = makeScore()
    snapshot.traces[0].candidates[0].score = makeScore({ total: 0.71 })
    await mount()
    host.querySelector('.live-trace-button').click()
    await settle()
    fakeSources[0].dispatchEvent(new MessageEvent('ready', { data: '{}' }))
    await delay(170)
    await settle()
    const before = loadCalls
    snapshot.sampledAt += 1000
    snapshot.routes[0].candidates[0].score = makeScore({ total: 0.53, stream: false, strategy: 'weighted', priorityMode: 'soft', priority: 0.25 })
    fakeSources[0].dispatchEvent(new MessageEvent('providers', { data: '{}' }))
    await delay(170)
    await settle()
    assert.ok(loadCalls > before)
    const score = host.querySelector('.routing-score[data-kind="current"]')
    score.open = true
    score.dispatchEvent(new Event('toggle'))
    await settle()
    assert.match(text(score), /53.0/)
    assert.match(text(score), /非流式 · 总耗时/)
    assert.match(text(score), /优先级贡献25.0/)
    snapshot.sampledAt += 1000
    snapshot.routes[0].candidates[0].score = null
    for (let index = 0; index < 20; index++) {
      fakeSources[0].dispatchEvent(new MessageEvent('providers', { data: '{}' }))
    }
    const burstStart = loadCalls
    await delay(170)
    await settle()
    assert.equal(loadCalls - burstStart, 1)
    assert.equal(host.querySelector('.routing-score[data-kind="current"]'), null)
    assert.match(text(host.querySelector('.routing-score-unavailable')), /当前参考分 —/)
    assert.match(text(host.querySelector('.routing-score[data-kind="decision"] summary')), /决策分\s*71.0/)
  })

  it('配置变更发生在采样中时合并补刷，不漏掉最新评分', async () => {
    snapshot.routes[0].candidates[0].score = makeScore()
    await mount()
    const stale = clone(snapshot)
    let resolveStale
    let calls = 0
    api.getRoutingLive = () => {
      calls++
      return calls === 1 ? new Promise(resolve => { resolveStale = resolve }) : Promise.resolve(clone(snapshot))
    }
    const refresh = [...host.querySelectorAll('button')].find(node => text(node) === '刷新')
    refresh.click()
    await nextTick()
    snapshot.sampledAt += 1000
    snapshot.routes[0].candidates[0].score = makeScore({ total: 0.42 })
    for (let index = 0; index < 20; index++) {
      fakeSources[0].dispatchEvent(new MessageEvent('providers', { data: '{}' }))
    }
    await delay(170)
    assert.equal(calls, 1)
    resolveStale(stale)
    await delay(170)
    await settle()
    assert.equal(calls, 2)
    assert.match(text(host.querySelector('.routing-score[data-kind="current"] summary')), /42.0/)
  })

  it('单凭据组明确说明分数不参与竞争，多个别名不冒充多个候选组', async () => {
    snapshot.routes[0].candidates[0].score = makeScore({ applied: false, reason: 'single_group', groupSize: 3 })
    await mount()
    const score = host.querySelector('.routing-score[data-kind="current"]')
    score.open = true
    score.dispatchEvent(new Event('toggle'))
    await settle()
    assert.match(text(score), /未参与排序/)
    assert.match(text(score), /优先级桶只有一个凭据组/)
    assert.match(text(score), /3 个别名取均值/)
  })

  it('旧采样不能覆盖最新参考分，决策分和展开状态不随乱序变化', async () => {
    snapshot.routes[0].candidates[0].score = makeScore()
    snapshot.traces[0].candidates[0].score = makeScore({ total: 0.71 })
    await mount()
    host.querySelector('.live-trace-button').click()
    const score = host.querySelector('.routing-score[data-kind="current"]')
    score.open = true
    score.dispatchEvent(new Event('toggle'))
    await settle()
    const stale = clone(snapshot)
    snapshot.sampledAt += 1000
    snapshot.routes[0].candidates[0].score = makeScore({ total: 0.42 })
    const refresh = [...host.querySelectorAll('button')].find(node => text(node) === '刷新')
    refresh.click()
    await settle()
    api.getRoutingLive = async () => clone(stale)
    refresh.click()
    await settle()
    assert.equal(host.querySelector('.routing-score[data-kind="current"]'), score)
    assert.equal(score.open, true)
    assert.match(text(score.querySelector('summary')), /42.0/)
    assert.match(text(host.querySelector('.routing-score[data-kind="decision"] summary')), /决策分\s*71.0/)
  })

  it('展示实时调用方、模型候选、在途状态、冷却与请求轨迹', async () => {
    await mount()
    const content = text(host)
    assert.match(content, /实时 · 网关正在做的决定/)
    assert.match(content, /deepseek-v4\.1-flash/)
    assert.match(content, /WorkBuddy AI/)
    assert.match(content, /demo-user@example\.com/)
    assert.match(content, /回答中/)
    assert.match(content, /冷却中/)
    assert.match(content, /重试成功/)
    assert.match(content, /仅统计保留轨迹/)
    assert.equal(host.querySelectorAll('.live-candidate').length, 3)
    assert.equal(host.querySelectorAll('.live-trace').length, 3)
    assert.equal(host.querySelector('.route-decision-trigger'), null)
    assert.ok(host.querySelector('.live-source-node.tone-brand, .live-source-node.tone-reasoning, .live-source-node.tone-success, .live-source-node.tone-warning'))
    assert.ok(host.querySelector('.live-route-card.is-active.tone-brand, .live-route-card.is-active.tone-reasoning, .live-route-card.is-active.tone-success, .live-route-card.is-active.tone-warning'))
    assert.ok(host.querySelector('.live-candidate.is-active[class*="tone-"]'))
    assert.ok(host.querySelector('.live-wire.is-active'), 'active request should draw a flowing wire')
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 106$/)
    assert.ok(host.querySelector('.live-sky .live-flight'), 'active request should have a moving packet')
    assert.ok(host.querySelector('.live-held-dot'), 'active attempt should hold a dot at the target')
    assert.ok(host.querySelector('.live-trace.tone-brand, .live-trace.tone-reasoning, .live-trace.tone-success, .live-trace.tone-warning'))
    assert.ok(host.querySelector('.live-hub.is-active'))
    assert.ok(host.querySelector('.live-hub.is-tick'))
    assert.ok(loadCalls >= 1)

    const recoveredTrace = [...host.querySelectorAll('.live-trace-button')].find(node => text(node).includes('重试成功'))
    assert.ok(recoveredTrace)
    recoveredTrace.click()
    await settle()
    assert.ok(host.querySelector('.live-wire.is-failed'), 'failed attempt should draw a failed wire when its trace is selected')
    assert.match(host.querySelector('.live-wire.is-failed').getAttribute('d'), /540 166$/)
    assert.match(text(host.querySelector('.live-trace-detail')), /故障切换自 #1/)

    const activeTrace = host.querySelector('.live-trace-button')
    activeTrace.click()
    await settle()
    const detail = host.querySelector('.live-trace-detail')
    assert.ok(detail)
    assert.match(text(detail), /req-active/)
    assert.match(text(detail), /候选顺序/)
    assert.match(text(detail), /#1 WorkBuddy AI \/ demo-user@example\.com \/ deepseek-v4\.1-flash/)
    assert.match(text(detail), /路由跳过/)
    assert.match(text(detail), /冷却中/)

    activeTrace.click()
    await settle()
    assert.equal(host.querySelector('.live-trace-detail'), null)
  })

  for (const masked of [false, true]) {
    it('同名密钥在候选、跳过和尝试路径中仍能区分所属渠道' + (masked ? '（账号打码）' : ''), async () => {
      const trace = snapshot.traces[0]
      const sourceCandidate = trace.candidates[0]
      const sourceAttempt = trace.attempts[0]
      const sourceSkip = trace.skipped[0]
      const channelNames = ['渠道甲', '渠道乙']
      trace.candidates = channelNames.map((channelName, index) => ({
        ...sourceCandidate,
        channelId: 'same-name-channel-' + index, channelName, credentialId: 'same-name-key-' + index,
        position: index, order: index,
      }))
      trace.attempts = trace.candidates.map((candidate, index) => ({
        ...sourceAttempt, ...candidate, index: index + 1,
        state: index === 0 ? 'failed' : 'active',
        finishedAt: index === 0 ? trace.startedAt + 200 : null,
      }))
      trace.skipped = trace.candidates.map(candidate => ({ ...sourceSkip, ...candidate }))
      snapshot.routes[0].candidates = trace.candidates.map(candidate => ({
        ...snapshot.routes[0].candidates[0], ...candidate,
      }))
      await mount()
      if (masked) {
        host.querySelector('.live-mask-button').click()
        await settle()
      }

      const credentialName = masked ? 'de•••@example.com' : 'demo-user@example.com'
      const labels = channelNames.map(channelName => channelName + ' / ' + credentialName)
      const traceButton = host.querySelector('.live-trace-button')
      const pathNodes = [...traceButton.querySelectorAll('.live-trace-node')].filter(node => node.querySelector('code'))
      assert.equal(pathNodes.length, 2)
      pathNodes.forEach((node, index) => assert.ok(text(node).includes(labels[index])))

      traceButton.click()
      await settle()
      const detail = host.querySelector('.live-trace-detail')
      const candidates = [...detail.querySelectorAll('.live-decision-candidate')]
      candidates.forEach((node, index) => {
        assert.ok(text(node).includes(labels[index]))
        assert.equal(text(node.querySelector('code')), sourceCandidate.upstreamModel)
      })
      assert.deepEqual([...detail.querySelectorAll('.live-attempt-row strong')].map(text), labels)
      const skipped = [...detail.querySelectorAll('.live-skip-chip')]
      assert.equal(skipped.length, 2)
      skipped.forEach((node, index) => assert.ok(text(node).includes(labels[index])))
      if (masked) assert.doesNotMatch(text(detail), /demo-user@example\.com/)
    })
  }

  it('在途模型和空闲模型都不叠加旧的占位虚线', async () => {
    const idleRoute = clone(snapshot.routes[0])
    idleRoute.modelId = 'idle/model'
    idleRoute.activeRequests = 0
    idleRoute.candidates = [clone(idleRoute.candidates[1])]
    snapshot.routes.push(idleRoute)
    await mount()

    assert.equal(host.querySelectorAll('.live-route-card').length, 2)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.equal(host.querySelectorAll('.live-wire').length, 1)
    assert.equal(host.querySelectorAll('.live-wire.is-idle').length, 0)
    assert.ok(host.querySelector('.live-flight'))
    assert.ok(host.querySelector('.live-held-dot'))
  })

  it('没有保留请求时展示模型卡片但不绘制占位连线', async () => {
    snapshot.traces = []
    snapshot.routes[0].activeRequests = 0
    snapshot.routes[0].candidates.forEach(candidate => { candidate.activeRequests = 0 })
    await mount()

    assert.equal(host.querySelectorAll('.live-route-card').length, 1)
    assert.equal(host.querySelectorAll('.live-wire').length, 0)
    assert.equal(host.querySelectorAll('.live-flight').length, 0)
    assert.equal(host.querySelectorAll('.live-held-dot').length, 0)
  })

  it('请求完成后清空连线，查看历史轨迹时只绘制真实路径', async () => {
    snapshot.traces = [snapshot.traces[0]]
    await mount()
    assert.equal(host.querySelectorAll('.live-wire').length, 1)

    const finishedAt = Date.now()
    const trace = snapshot.traces[0]
    trace.state = 'succeeded'
    trace.statusCode = 200
    trace.finishedAt = finishedAt
    trace.updatedAt = finishedAt
    trace.attempts[0].state = 'success'
    trace.attempts[0].statusCode = 200
    trace.attempts[0].finishedAt = finishedAt
    snapshot.sampledAt = finishedAt
    snapshot.routes[0].activeRequests = 0
    snapshot.routes[0].candidates[0].activeRequests = 0
    snapshot.routes[0].candidates[0].state = 'success'
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()

    assert.equal(host.querySelectorAll('.live-wire').length, 0)
    assert.equal(host.querySelectorAll('.live-flight').length, 0)
    assert.equal(host.querySelectorAll('.live-held-dot').length, 0)

    const completedTrace = host.querySelector('.live-trace-button')
    completedTrace.click()
    await settle()
    assert.equal(host.querySelectorAll('.live-wire.is-selected').length, 1)
    assert.equal(host.querySelectorAll('.live-wire').length, 1)
    assert.equal(host.querySelectorAll('.live-wire.is-idle').length, 0)

    completedTrace.click()
    await settle()
    assert.equal(host.querySelectorAll('.live-wire').length, 0)
  })

  for (const fingerprint of ['fedcba9876543210', '0000000123456789']) {
    it('路由指纹 ' + fingerprint + ' 显示前八位并在悬停时保留完整值', async () => {
      snapshot.traces[0].routeFingerprint = fingerprint
      await mount()
      host.querySelector('.live-trace-button').click()
      await settle()

      const metadata = host.querySelector('.live-trace-id')
      const fingerprintCode = metadata.querySelector('code[title]')
      assert.match(text(metadata), new RegExp('路由指纹 ' + fingerprint.slice(0, 8)))
      assert.doesNotMatch(text(metadata), /路由版本/)
      assert.doesNotMatch(text(metadata), new RegExp(fingerprint))
      assert.equal(text(fingerprintCode), fingerprint.slice(0, 8))
      assert.equal(fingerprintCode.getAttribute('title'), fingerprint)
    })
  }

  it('没有路由指纹时不显示指纹标签', async () => {
    snapshot.traces[0].routeFingerprint = null
    await mount()
    host.querySelector('.live-trace-button').click()
    await settle()

    assert.doesNotMatch(text(host.querySelector('.live-trace-id')), /路由指纹|路由版本/)
  })

  it('有请求的6.1模型展示全部可用渠道，无请求的6.2模型保持隐藏', async () => {
    const route = snapshot.routes[0]
    route.modelId = 'gpt-6.1-sol'
    const unused = (candidate, overrides) => ({
      ...candidate, activeRequests: 0, attempts: 0, lastUsedAt: null, state: 'idle',
      lastStatusCode: null, lastElapsedMs: null, lastFirstTokenMs: null, tokensPerSecond: null,
      skipReason: null, cooldownUntil: null, cooldownReason: null, cooldownScope: null, ...overrides,
    })
    route.candidates[1] = unused(route.candidates[1], { channelId: 'unused-alternate', channelName: '备用6.1渠道' })
    route.candidates[2] = unused(route.candidates[2], { channelId: 'unrouted-alternate', channelName: '未路由6.1渠道', state: 'unrouted' })
    snapshot.traces = [snapshot.traces[0]]
    snapshot.traces[0].modelId = route.modelId
    const hiddenRoute = {
      ...clone(route), modelId: 'gpt-6.2-sol', activeRequests: 0, lastUsedAt: null,
      candidates: [unused(route.candidates[1], { channelName: '仅支持6.2渠道', upstreamModel: 'gpt-6.2-sol' })],
    }
    snapshot.routes.push(hiddenRoute)
    await mount()

    assert.equal(host.querySelectorAll('.live-route-card').length, 1)
    assert.equal(host.querySelectorAll('.live-candidate').length, 3)
    assert.match(text(host), /gpt-6[.]1-sol/)
    assert.doesNotMatch(text(host.querySelector('.live-routes')), /6[.]2/)
    for (const key of ['key-workbuddy-b', 'key-prism-c']) {
      const candidate = host.querySelector('[data-candidate-key*="' + key + '"]')
      assert.match(text(candidate), /近期未调用/)
      assert.equal(candidate.classList.contains('is-active'), false)
      assert.equal(candidate.classList.contains('is-hit'), false)
    }
    assert.match(text(host.querySelector('[data-candidate-key*="key-prism-c"]')), /未纳入路由/)
    assert.equal(host.querySelectorAll('.live-wire').length, 1, 'unused channels do not create request wires')
    const flight = host.querySelector('.live-flight:not(.is-return)')
    assert.ok(flight)

    route.candidates.push(unused(route.candidates[1], { channelId: 'new-alternate', channelName: '新增6.1渠道', order: 3 }))
    snapshot.sampledAt += 1000
    fakeSources[0].dispatchEvent(new MessageEvent('providers', { data: '{}' }))
    await delay(170)
    await settle()
    assert.equal(host.querySelectorAll('.live-candidate').length, 4)
    assert.match(text(host), /新增6[.]1渠道/)
    assert.doesNotMatch(text(host.querySelector('.live-routes')), /6[.]2/)
    assert.equal(host.querySelectorAll('.live-wire').length, 1)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), flight, 'catalog changes preserve the active request animation')
  })

  it('近期有实际请求的模型保留全部候选，模型过期后一并移除渠道与连线', async () => {
    snapshot = makeSnapshot()
    const sampledAt = Date.now()
    snapshot.activityWindowMs = 10_000

    const intervals = []
    const originalSetInterval = globalThis.setInterval
    const originalNow = Date.now
    const originalPerformanceNow = performance.now
    let elapsed = 0
    performance.now = () => elapsed
    globalThis.setInterval = (callback, ms) => {
      intervals.push({ callback, ms })
      return 100_000 + intervals.length
    }
    try {
      await mount()
      assert.equal(host.querySelectorAll('.live-route-card').length, 1)
      assert.equal(host.querySelectorAll('.live-candidate').length, 3)
      assert.match(text(host.querySelector('[data-candidate-key*="key-prism-c"]')), /近期未调用/)

      const clock = intervals.find(interval => interval.ms === 1000)
      assert.ok(clock, 'the page clock should drive local activity expiry')
      const completedAt = sampledAt + 15_000
      Date.now = () => completedAt
      elapsed += 15_000
      clock.callback()
      await settle()
      assert.equal(host.querySelectorAll('.live-route-card').length, 1, 'an in-flight request remains visible past the activity window')

      const completed = clone(snapshot)
      completed.sampledAt = completedAt
      completed.routes[0].activeRequests = 0
      completed.routes[0].lastUsedAt = completedAt
      completed.routes[0].candidates[0].activeRequests = 0
      completed.routes[0].candidates[0].state = 'success'
      completed.routes[0].candidates[0].lastUsedAt = completedAt
      completed.traces[0].updatedAt = completedAt
      completed.traces[0].finishedAt = completedAt
      completed.traces[0].state = 'succeeded'
      completed.traces[0].attempts[0].state = 'success'
      completed.traces[0].attempts[0].finishedAt = completedAt
      snapshot = completed
      fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
      await delay(170)
      await settle()
      assert.equal(host.querySelectorAll('.live-route-card').length, 1, 'a just-completed request remains visible')

      Date.now = () => completedAt + 10_001
      elapsed += 10_001
      clock.callback()
      await settle()
      assert.equal(host.querySelectorAll('.live-route-card').length, 0)
      assert.equal(host.querySelectorAll('.live-candidate').length, 0)
      assert.equal(host.querySelectorAll('.live-wire').length, 0)
      assert.ok(host.querySelector('.live-routes-empty'))
    } finally {
      Date.now = originalNow
      performance.now = originalPerformanceNow
      globalThis.setInterval = originalSetInterval
    }
  })

  for (const clockOffset of [-120_000, 120_000]) {
    it('服务端活动窗口不受浏览器时差 ' + clockOffset + ' 和本地校时影响', async () => {
      snapshot = makeSnapshot()
      const sampledAt = snapshot.sampledAt
      snapshot.activityWindowMs = 10_000
      snapshot.routes[0].activeRequests = 0
      snapshot.routes[0].candidates = [{
        ...snapshot.routes[0].candidates[0], activeRequests: 0, state: 'success', lastUsedAt: sampledAt,
      }]
      snapshot.traces[0].state = 'succeeded'
      snapshot.traces[0].finishedAt = sampledAt
      snapshot.traces[0].attempts[0].state = 'success'
      snapshot.traces[0].attempts[0].finishedAt = sampledAt
      snapshot.traces = [snapshot.traces[0]]
      const intervals = []
      const originalSetInterval = globalThis.setInterval
      const originalNow = Date.now
      const originalPerformanceNow = performance.now
      let elapsed = 0
      let localNow = sampledAt + clockOffset
      Date.now = () => localNow
      performance.now = () => elapsed
      globalThis.setInterval = (callback, ms) => {
        if (ms !== 1000) return originalSetInterval(callback, ms)
        intervals.push({ callback, ms })
        return 200_000 + intervals.length
      }
      try {
        await mount()
        assert.equal(host.querySelectorAll('.live-route-card').length, 1)
        host.querySelector('.live-trace-button').click()
        await settle()
        assert.equal(host.querySelectorAll('.live-wire.is-selected').length, 1)
        const clock = intervals.find(interval => interval.ms === 1000)
        assert.ok(clock)
        elapsed = 9_999
        localNow -= clockOffset * 2
        clock.callback()
        await settle()
        assert.equal(host.querySelectorAll('.live-route-card').length, 1)
        elapsed = 10_001
        clock.callback()
        await settle()
        assert.equal(host.querySelectorAll('.live-route-card').length, 0)
        assert.equal(host.querySelectorAll('.live-wire').length, 0)
        assert.equal(host.querySelectorAll('.live-flight').length, 0)
      } finally {
        Date.now = originalNow
        performance.now = originalPerformanceNow
        globalThis.setInterval = originalSetInterval
      }
    })
  }

  it('重复采样快照不会延长已经开始的活动倒计时', async () => {
    snapshot = makeSnapshot()
    snapshot.activityWindowMs = 10_000
    snapshot.routes[0].activeRequests = 0
    snapshot.routes[0].candidates = [{
      ...snapshot.routes[0].candidates[0], activeRequests: 0, state: 'success', lastUsedAt: snapshot.sampledAt,
    }]
    snapshot.traces = []
    const originalPerformanceNow = performance.now
    const originalSetInterval = globalThis.setInterval
    const intervals = []
    let elapsed = 0
    performance.now = () => elapsed
    globalThis.setInterval = (callback, ms) => {
      if (ms !== 1000) return originalSetInterval(callback, ms)
      intervals.push({ callback, ms })
      return 300_000 + intervals.length
    }
    try {
      await mount()
      assert.equal(host.querySelectorAll('.live-route-card').length, 1)
      elapsed = 6_000
      host.querySelector('.live-routing-actions .button').click()
      await settle()
      const clock = intervals.find(interval => interval.ms === 1000)
      assert.ok(clock)
      elapsed = 10_001
      clock.callback()
      await settle()
      assert.equal(host.querySelectorAll('.live-route-card').length, 0)
    } finally {
      performance.now = originalPerformanceNow
      globalThis.setInterval = originalSetInterval
    }
  })

  it('账号打码会同时遮住模型候选与调用方名称', async () => {
    await mount()
    assert.match(text(host), /demo-user@example\.com/)
    const maskButton = host.querySelector('.live-mask-button')
    assert.ok(maskButton)
    maskButton.click()
    await settle()
    assert.equal(maskButton.getAttribute('aria-pressed'), 'true')
    assert.doesNotMatch(text(host), /demo-user@example\.com/)
    assert.match(text(host), /de•••@example\.com/)
    assert.match(text(host), /Ci••••dy/)
    assert.equal(localStorage.getItem('prism.liveRouting.mask'), '1')
  })

  it('仅看异常时保留失败与故障切换后的重试成功请求', async () => {
    await mount()
    const filter = host.querySelector('.live-issue-filter input')
    filter.checked = true
    filter.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    const traces = [...host.querySelectorAll('.live-trace')]
    assert.equal(traces.length, 2)
    assert.match(text(host), /重试成功/)
    assert.match(text(host), /no_candidate/)
  })

  it('收到 routing 实时事件后重新读取快照', async () => {
    await mount()
    const initial = loadCalls
    assert.ok(fakeSources.length >= 1)
    const candidate = snapshot.routes[0].candidates[0]
    candidate.state = 'failed'
    candidate.activeRequests = 0
    candidate.lastStatusCode = 502
    candidate.lastErrorCode = 'upstream_error'
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()
    assert.ok(loadCalls > initial)
    assert.ok(host.querySelector('.live-candidate.is-danger.is-hit'), 'failed candidate should shake when its state changes')
  })

  it('读取失败时显示错误状态并允许重试', async () => {
    api.getRoutingLive = async () => { throw new Error('网络中断') }
    await mount()
    assert.match(text(host), /实时路由读取失败/)
    assert.match(text(host), /网络中断/)
    snapshot = makeSnapshot()
    api.getRoutingLive = async () => { loadCalls += 1; return clone(snapshot) }
    const retry = [...host.querySelectorAll('button')].find(node => /重试/.test(text(node)))
    assert.ok(retry)
    retry.click()
    await settle()
    assert.match(text(host), /deepseek-v4\.1-flash/)
  })

  it('高并发下合并同一链路并限制动画数量，避免重复节点与卡顿', async () => {
    snapshot = makeSnapshot()
    const now = Date.now()
    const activeTemplate = snapshot.traces[0]
    snapshot.traces = Array.from({ length: 5 }, (_, index) => ({
      ...clone(activeTemplate),
      seq: 10 + index,
      requestId: `heavy-active-${index}`,
      startedAt: now - 1200 + index,
    }))
    snapshot.routes[0].candidates[0].activeRequests = 5
    snapshot.routes[0].activeRequests = 5
    await mount()
    assert.equal(host.querySelectorAll('.live-trace').length, 5)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1, 'same source and target should share one wire')
    const flights = [...host.querySelectorAll('.live-flight:not(.is-return)')]
    assert.equal(flights.length, 1)
    assert.equal(flights[0].getAttribute('data-flow-count'), '5')
    assert.equal(host.querySelectorAll('.live-held-dot').length, 1)
    assert.match(text(host.querySelector('.live-candidate.is-active')), /5 在途/)
    assert.match(text(host.querySelector('.live-source-node.is-active')), /5 个在途/)
  })

  it('长链路默认折叠路由与候选，保留活跃候选，展开后保持完整可见', async () => {
    snapshot = makeSnapshot()
    const now = Date.now()
    const baseRoute = snapshot.routes[0]
    const activeCandidate = { ...clone(baseRoute.candidates[0]), order: 5, position: 5, activeRequests: 1, state: 'active' }
    const idleCandidates = Array.from({ length: 5 }, (_, index) => ({
      ...clone(baseRoute.candidates[1]),
      credentialId: `key-idle-${index}`,
      credentialName: `备用密钥 ${index + 1}`,
      order: index,
      position: index,
      state: 'idle',
      activeRequests: 0,
      attempts: 1,
      lastUsedAt: now - 1000,
      lastStatusCode: null,
      lastErrorCode: null,
      tokensPerSecond: null,
    }))
    snapshot.routes = Array.from({ length: 6 }, (_, index) => ({
      ...clone(baseRoute),
      modelId: index === 0 ? baseRoute.modelId : `heavy/model-${index}`,
      activeRequests: index === 0 ? 1 : 0,
      lastUsedAt: now - 1000 - index,
      candidates: index === 0
        ? [...idleCandidates, activeCandidate]
        : Array.from({ length: 6 }, (_, candidateIndex) => ({
            ...clone(baseRoute.candidates[1]),
            credentialId: `key-route-${index}-${candidateIndex}`,
            credentialName: `模型${index}密钥${candidateIndex + 1}`,
            order: candidateIndex,
            position: candidateIndex,
            state: 'idle',
            activeRequests: 0,
            attempts: 1,
            lastUsedAt: now - 1000,
          })),
    }))
    snapshot.traces = [snapshot.traces[0]]
    await mount()

    assert.equal(host.querySelectorAll('.live-route-card').length, 4)
    assert.match(text(host.querySelector('.live-routes-toggle')), /显示其余 2 个模型/)
    const firstRoute = host.querySelector('.live-route-card')
    assert.equal(firstRoute.querySelectorAll('.live-candidate').length, 4)
    assert.ok(firstRoute.querySelector('[data-candidate-key*="key-workbuddy-a"]'), 'active candidate must stay visible when folded')
    assert.match(text(firstRoute.querySelector('.live-route-toggle')), /展开其余 2 个候选/)
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 286$/)

    firstRoute.querySelector('.live-route-toggle').click()
    await settle()
    assert.equal(firstRoute.querySelectorAll('.live-candidate').length, 6)
    assert.match(text(firstRoute.querySelector('.live-route-toggle')), /收起候选/)
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 406$/, 'wire should follow the active row after expanding')

    firstRoute.querySelector('.live-route-toggle').click()
    await settle()
    assert.equal(firstRoute.querySelectorAll('.live-candidate').length, 4)
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 286$/, 'wire should return after collapsing')

    host.querySelector('.live-routes-toggle').click()
    await settle()
    assert.equal(host.querySelectorAll('.live-route-card').length, 6)
    assert.match(text(host.querySelector('.live-routes-toggle')), /收起多余模型/)

    const expandedRoute = host.querySelector('.live-route-card')
    const rapidToggle = expandedRoute.querySelector('.live-route-toggle')
    rapidToggle.click()
    rapidToggle.click()
    rapidToggle.click()
    await settle()
    assert.equal(expandedRoute.querySelectorAll('.live-candidate').length, 6)
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 406$/)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 1)

    rapidToggle.click()
    await settle()
    assert.equal(expandedRoute.querySelectorAll('.live-candidate').length, 4)
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 286$/)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 1)
  })

  it('按模型名字典序固定展示路由卡片，活跃度变化不改变顺序', async () => {
    snapshot = makeSnapshot()
    const now = Date.now()
    const baseRoute = snapshot.routes[0]
    const baseCandidate = clone(baseRoute.candidates[0])
    const makeRoute = (modelId, activeRequests) => ({
      ...clone(baseRoute),
      modelId,
      activeRequests,
      lastUsedAt: now - 1000,
      candidates: [{
        ...clone(baseCandidate),
        activeRequests,
        state: activeRequests > 0 ? 'active' : 'success',
        lastUsedAt: now - 1000,
        attempts: 1,
      }],
    })
    snapshot.routes = [makeRoute('zeta-model', 0), makeRoute('alpha-model', 0), makeRoute('beta-model', 0)]
    snapshot.traces = []
    await mount()
    const cardOrder = () => [...host.querySelectorAll('.live-route-card')].map(card => card.dataset.routeKey)
    assert.deepEqual(cardOrder(), ['alpha-model', 'beta-model', 'zeta-model'])

    const active = clone(snapshot)
    active.sampledAt = now + 1000
    active.routes = active.routes.map(route => route.modelId === 'zeta-model'
      ? { ...route, activeRequests: 1, candidates: route.candidates.map(candidate => ({ ...candidate, activeRequests: 1, state: 'active' })) }
      : route)
    snapshot = active
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(200)
    await settle()
    const activeZeta = host.querySelector('[data-route-key="zeta-model"]')
    assert.ok(activeZeta)
    assert.ok(activeZeta.classList.contains('is-active'))
    assert.match(text(activeZeta), /1 在途/)
    assert.deepEqual(cardOrder(), ['alpha-model', 'beta-model', 'zeta-model'])
  })

  it('大量并发候选只保留前 16 条流动动画，其余降级为静态亮线', async () => {
    snapshot = makeSnapshot()
    const now = Date.now()
    const baseRoute = snapshot.routes[0]
    const templateCandidate = baseRoute.candidates[0]
    const candidates = Array.from({ length: 20 }, (_, index) => ({
      ...clone(templateCandidate),
      credentialId: `key-heavy-${index}`,
      credentialName: `并发密钥 ${index + 1}`,
      order: index,
      position: index,
      state: 'active',
      activeRequests: 1,
    }))
    snapshot.routes = [{ ...clone(baseRoute), activeRequests: 20, candidates }]
    snapshot.traces = candidates.map((candidate, index) => ({
      ...clone(snapshot.traces[0]),
      seq: 100 + index,
      requestId: `burst-${index}`,
      startedAt: now - 100 - index,
      state: 'attempting',
      attempts: [{
        ...clone(snapshot.traces[0].attempts[0]),
        channelId: candidate.channelId,
        channelName: candidate.channelName,
        credentialId: candidate.credentialId,
        credentialName: candidate.credentialName,
        upstreamModel: candidate.upstreamModel,
      }],
      skipped: [],
    }))
    await mount()

    assert.equal(host.querySelectorAll('.live-candidate').length, 20)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 20)
    assert.equal(host.querySelectorAll('.live-wire.is-active.is-static').length, 4)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 16)
  })

  it('窗口缩放时重新对齐连线并重建飞行路径，尺寸不变时不重启动画', async () => {
    await mount()
    const initialWire = host.querySelector('.live-wire.is-active')
    const initialFlight = host.querySelector('.live-flight:not(.is-return)')
    const canvas = host.querySelector('.live-stage-canvas')
    assert.match(initialWire.getAttribute('d'), /540 106$/)
    assert.match(initialFlight.innerHTML, /540 106/)

    mockViewport.width = 1100
    window.dispatchEvent(new Event('resize'))
    await settle()
    assert.equal(canvas.classList.contains('is-resizing'), true)
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /740 106$/)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), initialFlight, 'active resize must not remount packets on every frame')
    window.dispatchEvent(new Event('resize'))
    await delay(10)
    assert.equal(canvas.classList.contains('is-resizing'), true)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), initialFlight)
    await delay(160)
    await settle()
    assert.equal(canvas.classList.contains('is-resizing'), false)
    const resizedWire = host.querySelector('.live-wire.is-active')
    const resizedFlight = host.querySelector('.live-flight:not(.is-return)')
    assert.match(resizedWire.getAttribute('d'), /740 106$/)
    assert.match(resizedFlight.innerHTML, /740 106/)
    assert.notEqual(resizedFlight, initialFlight, 'changed geometry should restart the moving packet on the new path')

    window.dispatchEvent(new Event('resize'))
    await settle()
    assert.equal(canvas.classList.contains('is-resizing'), true)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), resizedFlight)
    await delay(160)
    await settle()
    assert.equal(canvas.classList.contains('is-resizing'), false)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), resizedFlight, 'unchanged geometry must not restart packets')
    assert.equal(host.querySelector('.live-wire.is-active'), resizedWire)
  })

  it('横竖屏切换时先对齐连线，稳定后再重建飞行路径', async () => {
    await mount()
    const initialFlight = host.querySelector('.live-flight:not(.is-return)')
    mockViewport.width = 700
    mockViewport.height = 1400
    window.dispatchEvent(new Event('orientationchange'))
    await settle()
    assert.equal(host.querySelector('.live-stage-canvas').classList.contains('is-resizing'), true)
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /340 106$/)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), initialFlight)

    await delay(160)
    await settle()
    assert.equal(host.querySelector('.live-stage-canvas').classList.contains('is-resizing'), false)
    const restored = host.querySelector('.live-flight:not(.is-return)')
    assert.notEqual(restored, initialFlight)
    assert.match(restored.innerHTML, /340 106/)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
  })

  it('请求切换候选、进入流式并结束时同步更新连线、停驻点与动画', async () => {
    await mount()
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 106$/)
    assert.equal(host.querySelectorAll('.live-flight').length, 2, 'streaming request has outbound and return packets')
    const initialFlight = host.querySelector('.live-flight:not(.is-return)')

    const route = snapshot.routes[0]
    route.candidates[0].state = 'failed'
    route.candidates[0].activeRequests = 0
    route.candidates[0].lastStatusCode = 502
    route.candidates[0].lastErrorCode = 'upstream_error'
    route.candidates[1].state = 'active'
    route.candidates[1].activeRequests = 1
    const trace = snapshot.traces[0]
    trace.state = 'attempting'
    const baseAttempt = trace.attempts[0]
    trace.attempts = [
      { ...clone(baseAttempt), state: 'failed', statusCode: 502, errorCode: 'upstream_error', finishedAt: Date.now() - 100 },
      {
        ...clone(baseAttempt),
        index: 2,
        channelId: route.candidates[1].channelId,
        channelName: route.candidates[1].channelName,
        credentialId: route.candidates[1].credentialId,
        credentialName: route.candidates[1].credentialName,
        upstreamModel: route.candidates[1].upstreamModel,
        failoverFromIndex: 1,
        failoverReason: 'rate_limit_error',
        state: 'active',
        finishedAt: null,
      },
    ]
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()

    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 166$/)
    assert.match(host.querySelector('.live-wire.is-failed').getAttribute('d'), /540 106$/)
    assert.equal(host.querySelectorAll('.live-flight.is-return').length, 0)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 1)
    assert.notEqual(host.querySelector('.live-flight:not(.is-return)'), initialFlight)
    const held = host.querySelector('.live-held-dot')
    assert.equal(held.style.left, '534px')
    assert.equal(held.style.top, '166px')
    assert.ok(host.querySelector('.live-candidate.is-danger.is-hit'))

    const outbound = host.querySelector('.live-flight:not(.is-return)')
    trace.state = 'streaming'
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()
    assert.equal(host.querySelectorAll('.live-flight.is-return').length, 1)
    assert.equal(host.querySelector('.live-flight:not(.is-return)'), outbound, 'entering streaming must not restart the outbound packet')

    const finishedAt = Date.now()
    trace.state = 'succeeded'
    trace.finishedAt = finishedAt
    trace.elapsedMs = 1200
    trace.statusCode = 200
    trace.attempts = trace.attempts.map((attempt, index) => index === 1
      ? { ...attempt, state: 'success', statusCode: 200, finishedAt }
      : attempt)
    route.activeRequests = 0
    route.candidates[1].activeRequests = 0
    route.candidates[1].state = 'success'
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()
    assert.equal(host.querySelector('.live-wire.is-active'), null)
    assert.equal(host.querySelector('.live-flight'), null)
    assert.equal(host.querySelector('.live-held-dot'), null)
    assert.match(text(host.querySelector('.live-trace.is-success')), /成功/)
  })

  it('快速切换请求并移除选中轨迹时只保留最终选中路径', async () => {
    await mount()
    const recovered = [...host.querySelectorAll('.live-trace-button')].find(node => text(node).includes('重试成功'))
    const active = host.querySelector('.live-trace-button')
    assert.ok(recovered && active)

    recovered.click()
    active.click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace-detail').length, 1)
    assert.match(text(host.querySelector('.live-trace-detail')), /req-active/)
    assert.equal(host.querySelectorAll('.live-wire.is-selected').length, 0)
    assert.equal(host.querySelectorAll('.live-wire.is-active.is-picked').length, 1)

    ;[...host.querySelectorAll('.live-trace-button')].find(node => text(node).includes('重试成功')).click()
    await settle()
    assert.equal(host.querySelectorAll('.live-wire.is-selected').length, 1)

    snapshot.traces = snapshot.traces.filter(trace => trace.requestId !== 'req-recovered')
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()
    assert.equal(host.querySelector('.live-trace-detail'), null)
    assert.equal(host.querySelectorAll('.live-wire.is-selected').length, 0)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
  })

  it('候选快速从失败恢复时立即清除抖动并还原活跃连线', async () => {
    await mount()
    const candidate = snapshot.routes[0].candidates[0]
    candidate.state = 'failed'
    candidate.activeRequests = 0
    candidate.lastStatusCode = 502
    candidate.lastErrorCode = 'upstream_error'
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()
    assert.ok(host.querySelector('.live-candidate.is-danger.is-hit'))

    candidate.state = 'active'
    candidate.activeRequests = 1
    candidate.lastStatusCode = null
    candidate.lastErrorCode = null
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(160)
    await settle()
    assert.equal(host.querySelector('.live-candidate.is-danger.is-hit'), null)
    assert.ok(host.querySelector('.live-candidate.is-active'))
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 106$/)
    assert.equal(host.querySelector('.live-wire.is-failed'), null)
  })

  it('页面隐藏再返回时恢复连接、刷新快照并重建连线动画', async () => {
    await mount()
    const firstSource = fakeSources[0]
    const before = loadCalls
    document.hidden = true
    document.visibilityState = 'hidden'
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()
    assert.equal(firstSource.closed, true)
    assert.equal(host.querySelector('.live-routing-view').classList.contains('is-page-hidden'), true)
    assert.equal(motionCount(host), 0, 'hidden page should stop SMIL motion packets')

    document.hidden = false
    document.visibilityState = 'visible'
    document.dispatchEvent(new Event('visibilitychange'))
    await delay(160)
    await settle()
    assert.ok(fakeSources.length >= 2)
    assert.ok(loadCalls > before)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 1)
    assert.ok(host.querySelector('.live-held-dot'))
    assert.equal(host.querySelector('.live-routing-view').classList.contains('is-page-hidden'), false)
    assert.ok(motionCount(host) > 0, 'returning to the page should restore motion packets')
  })

  it('快速连续切换标签页只保留一个连接，并在返回后恢复连线动画', async () => {
    await mount()
    const initialFlight = host.querySelector('.live-flight:not(.is-return)')
    const before = loadCalls
    for (let index = 0; index < 3; index += 1) {
      document.hidden = true
      document.visibilityState = 'hidden'
      document.dispatchEvent(new Event('visibilitychange'))
      await delay(12)
      document.hidden = false
      document.visibilityState = 'visible'
      document.dispatchEvent(new Event('visibilitychange'))
      await delay(12)
    }
    await delay(200)
    await settle()

    assert.equal(host.querySelector('.live-routing-view').classList.contains('is-page-hidden'), false)
    assert.equal(fakeSources.filter(source => !source.closed).length, 1)
    assert.ok(loadCalls > before)
    assert.ok(loadCalls - before <= 3, 'rapid tab switches should coalesce refreshes')
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 1)
    assert.equal(host.querySelectorAll('.live-flight.is-return').length, 1)
    assert.equal(host.querySelectorAll('.live-held-dot').length, 1)
    assert.ok(motionCount(host) > 0)
    assert.notEqual(host.querySelector('.live-flight:not(.is-return)'), initialFlight)
  })

  it('离开实时路由页时释放连接与监听，重新进入不残留旧连线', async () => {
    await mount()
    const firstSource = fakeSources[0]
    const before = loadCalls
    app.unmount()
    app = null
    await settle()
    host.remove()
    host = null
    assert.equal(firstSource.closed, true)

    document.dispatchEvent(new Event('visibilitychange'))
    window.dispatchEvent(new Event('resize'))
    await delay(120)
    assert.equal(loadCalls, before)

    await mount()
    assert.ok(fakeSources.length >= 2)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.equal(host.querySelectorAll('.live-wire.is-selected').length, 0)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 1)
  })

  it('网络断开时保留上次快照，重连后立即刷新并清除错误', async () => {
    await mount()
    const source = fakeSources[0]
    const offline = async () => { throw new Error('offline') }
    api.getRoutingLive = offline
    source.onerror?.()
    source.dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(180)
    await settle()
    assert.match(text(host), /实时刷新失败，正在显示上次结果/)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.ok(host.querySelector('.live-held-dot'))

    const next = clone(snapshot)
    next.sampledAt = (next.sampledAt || 0) + 10_000
    const second = clone(next.traces[0])
    second.requestId = 'req-active-2'
    second.startedAt = Date.now() - 100
    next.traces.push(second)
    next.routes[0].activeRequests = 2
    next.routes[0].candidates[0].activeRequests = 2
    snapshot = next
    api.getRoutingLive = async () => { loadCalls += 1; return clone(snapshot) }
    source.dispatchEvent(new MessageEvent('ready', { data: '{}' }))
    await delay(200)
    await settle()
    assert.equal(host.querySelector('.live-refresh-error'), null)
    assert.match(text(host.querySelector('.live-source-node.is-active')), /2 个在途/)
    assert.equal(host.querySelector('.live-flight:not(.is-return)').getAttribute('data-flow-count'), '2')
  })

  it('忽略采样时间更早的乱序快照，不让界面状态回退', async () => {
    snapshot = makeSnapshot()
    snapshot.sampledAt = 5000
    await mount()
    assert.match(text(host), /req-active|deepseek-v4\.1-flash/)
    const activeWire = host.querySelector('.live-wire.is-active')
    assert.ok(activeWire)

    const stale = clone(snapshot)
    stale.sampledAt = 4000
    stale.traces = stale.traces.filter(trace => trace.requestId !== 'req-active')
    stale.routes[0].activeRequests = 0
    stale.routes[0].candidates.forEach(candidate => {
      candidate.activeRequests = 0
      candidate.state = 'idle'
    })
    snapshot = stale
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(200)
    await settle()
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.equal(host.querySelectorAll('.live-held-dot').length, 1)
    assert.equal(host.querySelectorAll('.live-trace').length, 3)
    assert.equal(host.querySelector('.live-wire.is-active'), activeWire)

    const fresh = clone(stale)
    fresh.sampledAt = 6000
    fresh.routes[0].candidates[1].credentialName = '新候选名'
    snapshot = fresh
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(200)
    await settle()
    assert.match(text(host), /新候选名/)
  })

  it('切换实例后接受采样时间更早的快照，不沿用旧实例轨迹', async () => {
    snapshot = makeSnapshot()
    snapshot.sampledAt = 5000
    await mount()
    assert.ok(host.querySelector('.live-wire.is-active'))

    snapshot = {
      instanceId: 'instance-b',
      sampledAt: 4000,
      routes: [],
      traces: [],
    }
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(200)
    await settle()

    assert.equal(host.querySelectorAll('.live-trace').length, 0)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 0)
    assert.ok(host.querySelector('.live-routes-empty'))
  })

  it('请求短时间大量涌入时限频刷新并保持单个聚合链路与有界列表', async () => {
    await mount()
    const burst = makeSnapshot()
    burst.sampledAt = (snapshot.sampledAt || 0) + 1000
    const baseTrace = burst.traces[0]
    const now = Date.now()
    burst.traces = Array.from({ length: 60 }, (_, index) => ({
      ...clone(baseTrace),
      seq: 1000 + index,
      requestId: `burst-request-${index}`,
      startedAt: now - index,
    }))
    burst.routes[0].activeRequests = 60
    burst.routes[0].candidates[0].activeRequests = 60
    snapshot = burst
    const before = loadCalls
    for (let index = 0; index < 10; index += 1) {
      fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
      await delay(40)
    }
    await delay(180)
    await settle()
    const refreshes = loadCalls - before
    assert.ok(refreshes >= 1 && refreshes <= 6, `expected coalesced refreshes, got ${refreshes}`)
    assert.equal(host.querySelectorAll('.live-trace').length, 20)
    const traceToggle = host.querySelector('.live-traces-toggle')
    assert.match(text(traceToggle), /显示更多轨迹（剩余 40 条）/)
    traceToggle.click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace').length, 40)
    assert.match(text(host.querySelector('.live-traces-toggle')), /剩余 20 条/)
    host.querySelector('.live-traces-toggle').click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace').length, 60)
    assert.match(text(host.querySelector('.live-traces-toggle')), /收起较早轨迹/)
    host.querySelector('.live-traces-toggle').click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace').length, 20)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 1)
    assert.equal(host.querySelectorAll('.live-held-dot').length, 1)
    const flight = host.querySelector('.live-flight:not(.is-return)')
    assert.ok(flight)
    assert.equal(flight.getAttribute('data-flow-count'), '60')
    assert.match(text(host.querySelector('.live-candidate.is-active')), /60 在途/)
    assert.match(text(host.querySelector('.live-source-node.is-active')), /60 个在途/)
  })

  it('低分辨率窄屏跳过连线与动画计算，切回宽屏后恢复', async () => {
    let narrowMatches = true
    const queryListeners = new Map()
    window.matchMedia = (query) => ({
      media: query,
      matches: query.includes('900px') ? narrowMatches : false,
      addEventListener: (type, listener) => {
        if (type === 'change') queryListeners.set(query, listener)
      },
      removeEventListener: (type, listener) => {
        if (type === 'change' && queryListeners.get(query) === listener) queryListeners.delete(query)
      },
    })
    await mount()
    assert.equal(host.querySelectorAll('.live-wire').length, 0)
    assert.equal(host.querySelectorAll('.live-flight').length, 0)
    assert.equal(host.querySelectorAll('.live-held-dot').length, 0)
    assert.equal(host.querySelectorAll('.live-candidate').length, 3)
    assert.ok(host.querySelector('.live-hub'))

    narrowMatches = false
    queryListeners.get('(max-width: 900px)')({ matches: false })
    await settle()
    assert.ok(host.querySelector('.live-wire.is-active'))
    assert.ok(host.querySelector('.live-flight'))
    assert.ok(host.querySelector('.live-held-dot'))

    app.unmount()
    app = null
    await settle()
    host.remove()
    host = null
    assert.equal(queryListeners.size, 0, 'media query listeners should be released on unmount')
  })

  it('窄屏统计脚注使用自身高度，不按横向宽度基准撑高', () => {
    const source = readFileSync(new URL('../src/components/ModelRouteLiveView.vue', import.meta.url), 'utf8')
    const narrow = source.split('@media (max-width: 600px)')[1]?.split('@media (max-width: 380px)')[0] ?? ''
    assert.match(narrow, /\.live-stage-caption\s*\{[^}]*flex:\s*0 0 auto/)
  })

  it('冷却到期改变候选行位置后重新绘制连线', async () => {
    snapshot = makeSnapshot()
    const now = Date.now()
    const base = snapshot.routes[0]
    const idleCandidate = (index) => ({
      ...clone(base.candidates[1]),
      credentialId: `key-cooldown-${index}`,
      credentialName: `冷却候选 ${index + 1}`,
      order: index,
      position: index,
      state: 'idle',
      activeRequests: 0,
      attempts: 1,
      lastUsedAt: now - 1000,
      lastStatusCode: null,
      lastErrorCode: null,
      tokensPerSecond: null,
      cooldownUntil: null,
      cooldownReason: null,
      cooldownScope: null,
    })
    const active = { ...idleCandidate(3), state: 'active', activeRequests: 1 }
    const cooling = {
      ...idleCandidate(4),
      state: 'idle',
      skipReason: null,
      cooldownUntil: now + 400,
      cooldownReason: 'rate_limited',
      cooldownScope: 'candidate',
    }
    const route = {
      ...clone(base),
      modelId: 'cooldown/model',
      activeRequests: 1,
      candidates: [idleCandidate(0), idleCandidate(1), idleCandidate(2), active, cooling],
    }
    snapshot.routes = [route]
    const trace = clone(snapshot.traces[0])
    trace.requestId = 'cooldown-trace'
    trace.traceKey = 'cooldown-trace-key'
    trace.modelId = route.modelId
    trace.attempts = [{
      ...clone(trace.attempts[0]),
      index: 1,
      channelId: active.channelId,
      channelName: active.channelName,
      credentialId: active.credentialId,
      credentialName: active.credentialName,
      upstreamModel: active.upstreamModel,
    }]
    snapshot.traces = [trace]
    await mount()

    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 226$/)
    await delay(1300)
    await settle()
    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 286$/)
  })

  it('长时间运行后清理已消失路由的展开状态，重新出现时恢复默认折叠', async () => {
    snapshot = makeSnapshot()
    snapshot.sampledAt = 5000
    const baseRoute = snapshot.routes[0]
    const heavyRoute = {
      ...clone(baseRoute),
      modelId: 'heavy/model-prune',
      activeRequests: 0,
      candidates: Array.from({ length: 6 }, (_, index) => ({
        ...clone(baseRoute.candidates[1]),
        credentialId: `key-prune-${index}`,
        credentialName: `折叠密钥 ${index + 1}`,
        order: index,
        position: index,
        state: 'idle',
        activeRequests: 0,
        attempts: 1,
        lastUsedAt: Date.now() - 1000,
      })),
    }
    snapshot.routes = [clone(baseRoute), heavyRoute]
    await mount()
    const card = host.querySelector('[data-route-key="heavy/model-prune"]')
    assert.ok(card)
    assert.equal(card.querySelectorAll('.live-candidate').length, 4)
    card.querySelector('.live-route-toggle').click()
    await settle()
    assert.equal(card.querySelectorAll('.live-candidate').length, 6)

    const removed = clone(snapshot)
    removed.sampledAt = 6000
    removed.routes = [clone(baseRoute)]
    snapshot = removed
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(200)
    await settle()
    assert.equal(host.querySelector('[data-route-key="heavy/model-prune"]'), null)

    const readded = clone(removed)
    readded.sampledAt = 7000
    readded.routes = [clone(baseRoute), clone(heavyRoute)]
    snapshot = readded
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(200)
    await settle()
    const cardAgain = host.querySelector('[data-route-key="heavy/model-prune"]')
    assert.ok(cardAgain)
    assert.equal(cardAgain.querySelectorAll('.live-candidate').length, 4)
    assert.match(text(cardAgain.querySelector('.live-route-toggle')), /展开其余 2 个候选/)
  })

  it('选中较早轨迹时保留它的调用方节点并绘制选中连线', async () => {
    snapshot = makeSnapshot()
    const template = clone(snapshot.traces[1])
    const now = Date.now()
    snapshot.traces = Array.from({ length: 7 }, (_, index) => ({
      ...clone(template),
      requestId: `source-${index}`,
      traceKey: `source-key-${index}`,
      clientKeyId: `client-${index}`,
      clientKeyName: `调用方${index + 1}`,
      startedAt: now - 4000 - index * 1000,
      finishedAt: now - 3000 - index * 1000,
    }))
    await mount()
    assert.equal(host.querySelectorAll('.live-source-node').length, 6)
    assert.doesNotMatch(text(host.querySelector('.live-sources')), /调用方7/)

    const target = [...host.querySelectorAll('.live-trace-button')].find(button => text(button).includes('调用方7'))
    assert.ok(target)
    target.click()
    await settle()

    assert.equal(host.querySelectorAll('.live-source-node').length, 6)
    assert.match(text(host.querySelector('.live-sources')), /调用方7/)
    assert.ok(host.querySelector('.live-wire.is-selected'))
  })

  it('慢请求被新刷新取代，晚到的旧响应不会覆盖新快照或当前选择', async () => {
    await mount()
    const next = clone(snapshot)
    next.sampledAt = (next.sampledAt || 0) + 2000
    const second = clone(next.traces[0])
    second.requestId = 'req-active-slow-new'
    second.startedAt = Date.now() - 50
    next.traces.push(second)
    next.routes[0].activeRequests = 2
    next.routes[0].candidates[0].activeRequests = 2

    let resolveFirst
    let firstSignal
    let call = 0
    api.getRoutingLive = ({ signal }) => {
      call += 1
      if (call === 1) {
        firstSignal = signal
        return new Promise(resolve => { resolveFirst = resolve })
      }
      return Promise.resolve(clone(next))
    }
    const refresh = [...host.querySelectorAll('button')].find(node => text(node) === '刷新')
    refresh.click()
    await nextTick()
    await delay(140)
    assert.ok(firstSignal && !firstSignal.aborted)

    const recovered = [...host.querySelectorAll('.live-trace-button')].find(node => text(node).includes('重试成功'))
    recovered.click()
    await settle()
    fakeSources[0].dispatchEvent(new MessageEvent('ready', { data: '{}' }))
    await settle()
    assert.equal(firstSignal.aborted, true)
    assert.match(text(host.querySelector('.live-source-node.is-active')), /2 个在途/)
    assert.match(text(host.querySelector('.live-trace-detail')), /req-recovered/)

    const stale = clone(snapshot)
    stale.sampledAt = (snapshot.sampledAt || 0) + 500
    resolveFirst(stale)
    await settle()
    assert.match(text(host.querySelector('.live-source-node.is-active')), /2 个在途/)
    assert.equal(host.querySelector('.live-flight:not(.is-return)').getAttribute('data-flow-count'), '2')
    assert.match(text(host.querySelector('.live-trace-detail')), /req-recovered/)
  })

  it('慢请求超时后保留旧快照并显示超时提示，随后刷新可恢复', async () => {
    await mount()
    let pendingSignal
    api.getRoutingLive = ({ signal }) => new Promise((_, reject) => {
      pendingSignal = signal
      signal.addEventListener('abort', () => reject(new Error('aborted')), { once: true })
    })
    const refresh = [...host.querySelectorAll('button')].find(node => text(node) === '刷新')
    mock.timers.enable({ apis: ['setTimeout'] })
    try {
      refresh.click()
      await nextTick()
      assert.ok(pendingSignal && !pendingSignal.aborted)
      mock.timers.tick(10_000)
      await new Promise(resolve => setImmediate(resolve))
      await nextTick()
      assert.equal(pendingSignal.aborted, true)
      assert.match(text(host), /实时路由刷新超时，正在显示上次结果/)
      assert.ok(host.querySelector('.live-wire.is-active'))
      assert.equal(host.querySelectorAll('.live-held-dot').length, 1)
    } finally {
      mock.timers.reset()
    }

    snapshot = makeSnapshot()
    snapshot.sampledAt = (snapshot.sampledAt || 0) + 5000
    api.getRoutingLive = async () => { loadCalls += 1; return clone(snapshot) }
    const retry = [...host.querySelectorAll('button')].find(node => text(node) === '刷新')
    retry.click()
    await settle()
    assert.equal(host.querySelector('.live-refresh-error'), null)
    assert.ok(host.querySelector('.live-wire.is-active'))
  })

  it('底层未响应取消时超时仍可结束刷新，迟到评分不能覆盖恢复结果', async () => {
    snapshot.routes[0].candidates[0].score = makeScore()
    await mount()
    const stale = clone(snapshot)
    stale.sampledAt += 5000
    stale.routes[0].candidates[0].score = makeScore({ total: 0.99 })
    let resolveSlow
    let pendingSignal
    api.getRoutingLive = ({ signal }) => new Promise(resolve => {
      pendingSignal = signal
      resolveSlow = resolve
    })
    const refresh = [...host.querySelectorAll('button')].find(node => text(node) === '刷新')
    mock.timers.enable({ apis: ['setTimeout'] })
    try {
      refresh.click()
      await nextTick()
      mock.timers.tick(10_000)
      await new Promise(resolve => setImmediate(resolve))
      await nextTick()
      assert.equal(pendingSignal.aborted, true)
      assert.match(text(host), /实时路由刷新超时，正在显示上次结果/)
      assert.equal(refresh.disabled, false)
      assert.match(text(host.querySelector('.routing-score[data-kind="current"] summary')), /86.0/)
    } finally {
      mock.timers.reset()
    }
    snapshot.sampledAt += 1000
    snapshot.routes[0].candidates[0].score = makeScore({ total: 0.42 })
    api.getRoutingLive = async () => clone(snapshot)
    refresh.click()
    await settle()
    resolveSlow(stale)
    await settle()
    assert.equal(host.querySelector('.live-refresh-error'), null)
    assert.match(text(host.querySelector('.routing-score[data-kind="current"] summary')), /42.0/)
  })

  it('服务端重启后同一事件流恢复并清空旧轨迹与连线，不建立重复连接', async () => {
    await mount()
    const source = fakeSources[0]
    source.onerror?.()
    await settle()
    assert.match(text(host.querySelector('.live-connection-label')), /轮询兜底/)

    snapshot = { sampledAt: (snapshot.sampledAt || 0) + 5000, routes: [], traces: [] }
    const before = loadCalls
    source.dispatchEvent(new MessageEvent('ready', { data: '{}' }))
    await delay(200)
    await settle()

    assert.ok(loadCalls > before)
    assert.equal(fakeSources.length, 1, 'server restart reconnect must reuse the interrupted EventSource')
    assert.match(text(host.querySelector('.live-connection-label')), /实时已连接/)
    assert.equal(host.querySelectorAll('.live-trace').length, 0)
    assert.equal(host.querySelectorAll('.live-wire.is-active').length, 0)
    assert.equal(host.querySelectorAll('.live-flight').length, 0)
    assert.equal(host.querySelectorAll('.live-held-dot').length, 0)
    assert.ok(host.querySelector('.live-routes-empty'))
    assert.equal(host.querySelector('.live-refresh-error'), null)
  })

  it('重连后的首次快照刷新失败会立即重试恢复，不等待长轮询间隔', async () => {
    const intervals = []
    const originalSetInterval = globalThis.setInterval
    globalThis.setInterval = (callback, ms) => {
      const id = 10_000 + intervals.length
      intervals.push({ id, callback, ms })
      return id
    }
    try {
      await mount()
      const source = fakeSources[0]
      source.onerror?.()
      api.getRoutingLive = async () => { throw new Error('restarting') }
      source.dispatchEvent(new MessageEvent('ready', { data: '{}' }))
      await delay(200)
      await settle()
      assert.match(text(host), /实时刷新失败，正在显示上次结果/)

      snapshot = { instanceId: 'test-instance', sampledAt: (snapshot.sampledAt || 0) + 6000, routes: [], traces: [] }
      const before = loadCalls
      api.getRoutingLive = async () => { loadCalls += 1; return clone(snapshot) }
      const fallbackTimer = intervals.find(timer => timer.ms === 2_000)
      assert.ok(fallbackTimer, 'error state should poll every two seconds')
      fallbackTimer.callback()
      await settle()
      assert.ok(loadCalls > before)
      assert.equal(host.querySelector('.live-refresh-error'), null)
      assert.equal(host.querySelectorAll('.live-trace').length, 0)
      assert.equal(host.querySelectorAll('.live-wire.is-active').length, 0)
    } finally {
      globalThis.setInterval = originalSetInterval
    }
  })

  it('反复挂载和离开页面时窗口与文档监听器全部释放，不累积残留', async () => {
    const trackedTypes = new Set(['resize', 'orientationchange', 'visibilitychange'])
    const counts = new Map()
    const targets = [
      [window, 'window', window.addEventListener, window.removeEventListener],
      [document, 'document', document.addEventListener, document.removeEventListener],
    ]
    for (const [target, label, add, remove] of targets) {
      target.addEventListener = function (type, listener, options) {
        if (trackedTypes.has(type)) counts.set(`${label}:${type}`, (counts.get(`${label}:${type}`) || 0) + 1)
        return add.call(this, type, listener, options)
      }
      target.removeEventListener = function (type, listener, options) {
        if (trackedTypes.has(type)) counts.set(`${label}:${type}`, (counts.get(`${label}:${type}`) || 0) - 1)
        return remove.call(this, type, listener, options)
      }
    }
    try {
      for (let round = 0; round < 2; round += 1) {
        await mount()
        app.unmount()
        app = null
        await settle()
        host.remove()
        host = null
        for (const [key, count] of counts) {
          assert.equal(count, 0, `${key} listener leak after round ${round + 1}: ${count}`)
        }
      }
    } finally {
      for (const [target, , add, remove] of targets) {
        target.addEventListener = add
        target.removeEventListener = remove
      }
    }
  })

  it('切换模型和筛选条件时重置分页并清除不可见的选中项', async () => {
    snapshot = makeSnapshot()
    const baseSuccess = clone(snapshot.traces[1])
    baseSuccess.attempts = [{
      ...clone(baseSuccess.attempts[1]),
      index: 1,
      failoverFromIndex: null,
      failoverReason: null,
    }]
    baseSuccess.skipped = []
    const now = Date.now()
    snapshot.traces = [
      ...snapshot.traces,
      ...Array.from({ length: 25 }, (_, index) => ({
        ...clone(baseSuccess),
        seq: 200 + index,
        requestId: `heavy-filter-${index}`,
        modelId: 'heavy/model-filter',
        startedAt: now - 1000 - index,
      })),
    ]
    await mount()
    const select = host.querySelector('select[aria-label="筛选模型"]')
    const chooseModel = async (value) => {
      select.value = value
      select.dispatchEvent(new Event('change', { bubbles: true }))
      await settle()
    }
    assert.equal(host.querySelectorAll('.live-trace').length, 20)
    assert.match(text(host.querySelector('.live-traces-toggle')), /剩余 8 条/)

    await chooseModel('heavy/model-filter')
    assert.equal(host.querySelectorAll('.live-trace').length, 20)
    assert.match(text(host.querySelector('.live-traces-toggle')), /剩余 5 条/)
    host.querySelector('.live-traces-toggle').click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace').length, 25)
    ;[...host.querySelectorAll('.live-trace-button')].at(-1).click()
    await settle()
    assert.ok(host.querySelector('.live-trace-detail'))
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 1)

    await chooseModel('other/model')
    assert.equal(host.querySelectorAll('.live-trace').length, 1)
    assert.equal(host.querySelector('.live-trace-detail'), null)
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 0)

    await chooseModel('heavy/model-filter')
    assert.equal(host.querySelectorAll('.live-trace').length, 20, 'switching model filter must reset pagination')
    host.querySelector('.live-traces-toggle').click()
    await settle()
    ;[...host.querySelectorAll('.live-trace-button')].at(-1).click()
    await settle()
    assert.ok(host.querySelector('.live-trace-detail'))
    host.querySelector('.live-traces-toggle').click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace').length, 20)
    assert.equal(host.querySelector('.live-trace-detail'), null, 'collapsing pagination must clear a hidden selection')
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 0)

    ;[...host.querySelectorAll('.live-trace-button')][0].click()
    await settle()
    const issueFilter = host.querySelector('.live-issue-filter input')
    issueFilter.checked = true
    issueFilter.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(host.querySelectorAll('.live-trace').length, 0)
    assert.match(text(host.querySelector('.live-traces-empty')), /当前筛选条件下没有请求轨迹/)
    assert.equal(host.querySelector('.live-trace-detail'), null)
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 0)
    issueFilter.checked = false
    issueFilter.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    assert.equal(host.querySelectorAll('.live-trace').length, 20)
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 0)
  })

  it('模型从快照中消失时清除模型筛选和旧选中轨迹', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="筛选模型"]')
    select.value = 'other/model'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await settle()
    host.querySelector('.live-trace-button').click()
    await settle()
    assert.ok(host.querySelector('.live-trace-detail'))

    const next = clone(snapshot)
    next.sampledAt = (next.sampledAt || 0) + 5000
    next.traces = next.traces.filter(trace => trace.modelId !== 'other/model')
    snapshot = next
    fakeSources[0].dispatchEvent(new MessageEvent('routing', { data: '{}' }))
    await delay(200)
    await settle()

    assert.equal(host.querySelector('select[aria-label="筛选模型"]').value, '')
    assert.equal(host.querySelector('.live-trace-detail'), null)
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 0)
    assert.equal(host.querySelectorAll('.live-trace').length, 2)
  })

  it('快速刷新期间切换模型筛选后，响应不会覆盖当前筛选或恢复旧选中项', async () => {
    await mount()
    const select = host.querySelector('select[aria-label="筛选模型"]')
    const chooseModel = async (value) => {
      select.value = value
      select.dispatchEvent(new Event('change', { bubbles: true }))
      await settle()
    }
    await chooseModel('deepseek-v4.1-flash')
    const recovered = [...host.querySelectorAll('.live-trace-button')].find(node => text(node).includes('重试成功'))
    recovered.click()
    await settle()
    assert.ok(host.querySelector('.live-trace-detail'))

    let resolveRefresh
    api.getRoutingLive = () => new Promise(resolve => { resolveRefresh = resolve })
    const refresh = [...host.querySelectorAll('button')].find(node => text(node) === '刷新')
    refresh.click()
    await nextTick()
    await chooseModel('other/model')
    assert.equal(host.querySelector('.live-trace-detail'), null)
    assert.equal(host.querySelectorAll('.live-trace').length, 1)

    resolveRefresh(clone(snapshot))
    await settle()
    assert.equal(host.querySelector('select[aria-label="筛选模型"]').value, 'other/model')
    assert.equal(host.querySelectorAll('.live-trace').length, 1)
    assert.match(text(host.querySelector('.live-trace')), /no_candidate|other\/model/)
    assert.equal(host.querySelector('.live-trace-detail'), null)
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 0)
  })

  it('重复外部请求 ID 的轨迹按内部轨迹键独立选中', async () => {
    snapshot = makeSnapshot()
    const first = clone(snapshot.traces[0])
    first.requestId = 'duplicate-request-id'
    first.traceKey = 'trace-key-a'
    first.modelId = 'model-a'
    const second = clone(snapshot.traces[1])
    second.requestId = 'duplicate-request-id'
    second.traceKey = 'trace-key-b'
    second.modelId = 'model-b'
    snapshot.traces = [first, second]
    await mount()
    const buttons = [...host.querySelectorAll('.live-trace-button')]
    assert.equal(buttons.length, 2)

    buttons[0].click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 1)
    assert.match(text(host.querySelector('.live-trace.is-selected')), /model-a/)

    buttons[1].click()
    await settle()
    assert.equal(host.querySelectorAll('.live-trace.is-selected').length, 1)
    assert.match(text(host.querySelector('.live-trace.is-selected')), /model-b/)
  })

  it('共享候选凭据的双模型连线定位到各自模型卡片', async () => {
    snapshot = makeSnapshot()
    const base = snapshot.routes[0]
    const idleCandidates = base.candidates.map(candidate => ({
      ...clone(candidate),
      state: 'idle',
      activeRequests: 0,
      attempts: 1,
      lastUsedAt: Date.now() - 1000,
      lastStatusCode: null,
      lastErrorCode: null,
      tokensPerSecond: null,
    }))
    const routeA = { ...clone(base), modelId: 'shared/model-a', activeRequests: 0, candidates: idleCandidates }
    const routeB = {
      ...clone(base),
      modelId: 'shared/model-b',
      activeRequests: 1,
      candidates: [
        { ...clone(base.candidates[0]), state: 'active', activeRequests: 1 },
        { ...clone(base.candidates[1]), state: 'failed', activeRequests: 0, lastStatusCode: 502, lastErrorCode: 'upstream_error' },
      ],
    }
    snapshot.routes = [routeA, routeB]
    const trace = clone(snapshot.traces[0])
    trace.requestId = 'shared-candidate-trace'
    trace.traceKey = 'shared-candidate-trace-key'
    trace.modelId = 'shared/model-b'
    trace.state = 'attempting'
    const templateAttempt = trace.attempts[0]
    trace.attempts = [
      {
        ...clone(templateAttempt),
        index: 1,
        channelId: base.candidates[1].channelId,
        channelName: base.candidates[1].channelName,
        credentialId: base.candidates[1].credentialId,
        credentialName: base.candidates[1].credentialName,
        upstreamModel: base.candidates[1].upstreamModel,
        state: 'failed',
        statusCode: 502,
        errorCode: 'upstream_error',
        finishedAt: Date.now() - 100,
      },
      {
        ...clone(templateAttempt),
        index: 2,
        channelId: base.candidates[0].channelId,
        channelName: base.candidates[0].channelName,
        credentialId: base.candidates[0].credentialId,
        credentialName: base.candidates[0].credentialName,
        upstreamModel: base.candidates[0].upstreamModel,
        state: 'active',
        failoverFromIndex: 1,
        failoverReason: 'rate_limit_error',
        finishedAt: null,
      },
    ]
    snapshot.traces = [trace]
    await mount()

    assert.match(host.querySelector('.live-wire.is-active').getAttribute('d'), /540 426$/)
    assert.match(host.querySelector('.live-wire.is-failed').getAttribute('d'), /540 486$/)
  })

  it('同一调用方并发访问共享候选时两个模型各自保留活动连线', async () => {
    snapshot = makeSnapshot()
    const base = snapshot.routes[0]
    const sharedCandidate = { ...clone(base.candidates[0]), state: 'active', activeRequests: 1 }
    const routeA = { ...clone(base), modelId: 'shared/source-a', activeRequests: 1, candidates: [sharedCandidate] }
    const routeB = { ...clone(base), modelId: 'shared/source-b', activeRequests: 1, candidates: [clone(sharedCandidate)] }
    snapshot.routes = [routeA, routeB]
    const template = snapshot.traces[0]
    snapshot.traces = [routeA.modelId, routeB.modelId].map((modelId, index) => {
      const trace = clone(template)
      trace.requestId = `shared-source-${index}`
      trace.traceKey = `shared-source-key-${index}`
      trace.modelId = modelId
      trace.clientKeyId = 'key-cindy'
      trace.clientKeyName = 'Cindy'
      trace.state = 'streaming'
      trace.attempts = [{ ...clone(template.attempts[0]), index: 1 }]
      return trace
    })
    await mount()

    const wires = [...host.querySelectorAll('.live-wire.is-active')]
    assert.equal(wires.length, 2, 'each model should keep its own active wire')
    const paths = wires.map(wire => wire.getAttribute('d')).sort()
    assert.match(paths[0], /540 106$/)
    assert.match(paths[1], /540 426$/)
    assert.equal(host.querySelectorAll('.live-flight:not(.is-return)').length, 2)
  })

  it('共享候选只有其中一个模型在途时不会高亮或展开另一个模型', async () => {
    snapshot = makeSnapshot()
    const base = snapshot.routes[0]
    const shared = clone(base.candidates[0])
    const idleCandidate = (index) => ({
      ...clone(base.candidates[1]),
      credentialId: `key-idle-${index}`,
      credentialName: `备用密钥 ${index}`,
      order: index,
      position: index,
      state: 'idle',
      activeRequests: 0,
      attempts: 1,
      lastUsedAt: Date.now() - 1000,
      lastStatusCode: null,
      lastErrorCode: null,
      tokensPerSecond: null,
    })
    const sharedIdle = {
      ...clone(shared),
      order: 4,
      position: 4,
      state: 'idle',
      activeRequests: 0,
      attempts: 1,
      lastUsedAt: Date.now() - 1000,
      lastStatusCode: null,
      lastErrorCode: null,
      tokensPerSecond: null,
    }
    const sharedActive = { ...clone(shared), order: 4, position: 4, state: 'active', activeRequests: 1 }
    const routeA = {
      ...clone(base),
      modelId: 'shared/highlight-a',
      activeRequests: 1,
      candidates: [0, 1, 2, 3].map(idleCandidate).concat([sharedActive]),
    }
    const routeB = {
      ...clone(base),
      modelId: 'shared/highlight-b',
      activeRequests: 0,
      candidates: [0, 1, 2, 3].map(idleCandidate).concat([sharedIdle]),
    }
    snapshot.routes = [routeA, routeB]
    const trace = clone(snapshot.traces[0])
    trace.requestId = 'highlight-trace'
    trace.traceKey = 'highlight-trace-key'
    trace.modelId = routeA.modelId
    trace.state = 'streaming'
    trace.attempts = [{
      ...clone(trace.attempts[0]),
      index: 1,
      channelId: shared.channelId,
      credentialId: shared.credentialId,
      upstreamModel: shared.upstreamModel,
    }]
    snapshot.traces = [trace]
    await mount()

    const routes = [...host.querySelectorAll('.live-route-card')]
    assert.equal(routes.length, 2)
    const sharedKey = `${shared.channelId}|${shared.credentialId}|${shared.upstreamModel}`
    const idleRoute = routes[1]
    assert.equal(idleRoute.querySelectorAll('.live-candidate').length, 4)
    assert.equal(idleRoute.querySelector(`[data-candidate-key="${sharedKey}"]`), null)

    idleRoute.querySelector('.live-route-toggle').click()
    await settle()
    const sharedElement = idleRoute.querySelector(`[data-candidate-key="${sharedKey}"]`)
    assert.ok(sharedElement, 'shared candidate should appear after explicit expansion')
    assert.doesNotMatch(sharedElement.className, /(^|\s)tone-/)
  })
})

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
