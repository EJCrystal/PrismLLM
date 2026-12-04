import { after, before, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp, h } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { createMockOAuthChannels } from './fixtures/oauth-accounts/accounts.js'

describe('在途请求的密钥与模型明细', () => {
  let server, component
  const channel = () => ({
    ...createMockOAuthChannels()[2],
    keys: [{ id: 'key-a', name: '主密钥', apiKey: 'secret-must-not-render' }, { id: 'key-b', name: '备用密钥' }],
    modelMappings: [{ upstreamModel: 'actual-model', canonicalModelId: 'public-model' }],
  })
  const modal = {
    props: ['title', 'eyebrow', 'mobileFullscreen'],
    setup: (props, { slots }) => () => h('section', [h('h2', props.title), slots.subhead?.(), slots.default?.(), slots.footer?.()]),
  }

  before(async () => {
    server = await createServer({ configFile: false, envFile: false, plugins: [vue()], optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, hmr: false }, appType: 'custom' })
    component = (await server.ssrLoadModule('/src/components/ChannelOccupancyModal.vue')).default
  })
  after(async () => { await server?.close() })

  async function render(props = {}) {
    let state
    const html = await renderToString(createSSRApp({
      ...component,
      setup(props, context) {
        state = component.setup(props, context)
        return { ...state, Modal: modal }
      },
    }, { channel: channel(), sampledAt: 1_800_000_000_000, ...props }))
    return { html, state }
  }

  it('按密钥和模型在途数排序，保留实际上游名及对外映射，不暴露密钥', async () => {
    const keys = [
      { keyId: 'key-b', concurrentRequests: 1, models: [{ upstreamModel: 'other-model', concurrentRequests: 1 }] },
      { keyId: 'key-a', concurrentRequests: 4, models: [{ upstreamModel: 'z-model', concurrentRequests: 1 }, { upstreamModel: 'actual-model', concurrentRequests: 3 }] },
    ]
    const { html, state } = await render({ occupancy: { concurrentRequests: 5, keys } })
    assert.deepEqual(state.groups.value.map(group => group.name), ['主密钥', '备用密钥'])
    assert.deepEqual(state.groups.value[0].models.map(model => model.upstreamModel), ['actual-model', 'z-model'])
    assert.ok(html.includes('实际上游模型'))
    assert.ok(html.includes('对外：public-model'))
    assert.ok(!html.includes(channel().keys[0].apiKey))
    assert.equal(state.total.value, 5)
    assert.deepEqual(keys[0].models.map(model => model.upstreamModel), ['other-model'])
  })

  it('订阅凭据显示账号名称，而不是裸 ID 或未知密钥', async () => {
    const { html, state } = await render({
      channel: { ...channel(), kind: 'provider', keys: [] },
      accounts: [{ id: 'account-a', name: '开发订阅账号' }],
      occupancy: { concurrentRequests: 1, keys: [{ keyId: 'account-a', concurrentRequests: 1, models: [{ upstreamModel: 'gpt-5', concurrentRequests: 1 }] }] },
    })
    assert.equal(state.groups.value[0].name, '开发订阅账号')
    assert.equal(state.groups.value[0].isAccount, true)
    assert.ok(html.includes('订阅账号与模型'))
    assert.ok(!html.includes('未知密钥'))
  })

  it('只有等待时仍显示密钥，不把等待归入模型在途，也不显示空闲密钥', async () => {
    const { html, state } = await render({ occupancy: { concurrentRequests: 0, waitingRequests: 20, keys: [
      { keyId: 'key-a', concurrentRequests: 0, waitingRequests: 20, models: [] },
      { keyId: 'key-b', concurrentRequests: 0, models: [] },
    ] } })
    assert.equal(state.total.value, 0)
    assert.equal(state.waiting.value, 20)
    assert.equal(state.groups.value.length, 1)
    assert.equal(state.groups.value[0].models.length, 0)
    assert.ok(html.includes('等待 20'))
    assert.ok(!html.includes('此快照未包含模型明细'))
  })

  it('兼容没有模型明细的旧快照，并区分无快照和真实空闲', async () => {
    const legacy = await render({ occupancy: { concurrentRequests: 2, keys: [{ keyId: 'key-a', concurrentRequests: 2 }] } })
    assert.ok(legacy.html.includes('此快照未包含模型明细'))
    const missing = await render({ sampledAt: undefined, refreshing: true })
    assert.equal(missing.state.total.value, null)
    assert.ok(missing.html.includes('正在读取在途请求'))
    assert.ok(!missing.html.includes('当前没有在途或等待请求'))
    const idle = await render()
    assert.equal(idle.state.total.value, 0)
    assert.ok(idle.html.includes('当前没有在途或等待请求'))
  })

  it('失败显示保留快照提示，暂停刷新不会宣称自动更新', async () => {
    const { html } = await render({ error: '读取在途请求失败', automaticRefresh: false })
    assert.ok(html.includes('当前保留上次快照'))
    assert.ok(html.includes('自动刷新已暂停'))
    assert.ok(html.includes('仅当前实例'))
    assert.ok(!html.includes('每 5 秒刷新'))
    const missing = await render({ sampledAt: undefined, error: '读取在途请求失败' })
    assert.ok(missing.html.includes('请重试'))
    assert.ok(!missing.html.includes('保留上次快照'))
  })

  it('推送模式显示真实更新方式，关闭后明确标记暂停', async () => {
    const live = await render({ realtime: true })
    assert.ok(live.html.includes('实时推送'))
    assert.ok(!live.html.includes('每 5 秒刷新'))
    const paused = await render({ realtime: true, automaticRefresh: false })
    assert.ok(paused.html.includes('自动刷新已暂停'))
    assert.ok(!paused.html.includes('实时推送'))
  })

  it('已删除凭据用清楚的回退名称与 ID 识别，模型文本安全转义', async () => {
    const { html, state } = await render({ occupancy: { concurrentRequests: 1, keys: [{ keyId: 'removed-key', concurrentRequests: 1, models: [{ upstreamModel: '<img src=x onerror=alert(1)>', concurrentRequests: 1 }] }] } })
    assert.equal(state.groups.value[0].name, '未知密钥')
    assert.ok(html.includes('removed-key'))
    assert.ok(html.includes('&lt;img'))
    assert.ok(!html.includes('<img src=x'))
  })
})
