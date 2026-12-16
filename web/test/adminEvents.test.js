import { afterEach, beforeEach, describe, it, mock } from 'node:test'
import assert from 'node:assert/strict'
import { subscribeAdminEvents } from '../src/utils/adminEvents'
import { api } from '../src/api'

describe('管理面实时事件连接', () => {
  const originals = { document: globalThis.document, window: globalThis.window, EventSource: globalThis.EventSource }
  let sources
  let cleanups
  let events
  let states
  beforeEach(() => {
    sources = []
    cleanups = []
    events = []
    states = []
    globalThis.document = Object.assign(new EventTarget(), { hidden: false })
    globalThis.window = new EventTarget()
    globalThis.EventSource = class extends EventTarget {
      constructor(url, options) {
        super()
        this.url = url
        this.options = options
        this.closed = false
        sources.push(this)
      }
      close() { this.closed = true }
      send(type, data = '{}') { this.dispatchEvent(new MessageEvent(type, { data })) }
    }
    mock.method(api, 'me', async () => ({}))
    mock.timers.enable({ apis: ['setTimeout'] })
  })
  afterEach(() => {
    for (const cleanup of cleanups) cleanup()
    mock.restoreAll()
    mock.timers.reset()
    Object.assign(globalThis, originals)
  })
  function subscribe() {
    const cleanup = subscribeAdminEvents(event => events.push(event), state => states.push(state))
    cleanups.push(cleanup)
    return cleanup
  }

  it('同一标签页共享一条携带 Cookie 的连接，最后一个订阅离开才关闭', () => {
    const first = subscribe()
    subscribe()
    assert.equal(sources.length, 1)
    assert.equal(sources[0].url, '/admin/api/events')
    assert.equal(sources[0].options.withCredentials, true)
    sources[0].send('ready')
    assert.deepEqual(events, [{ type: 'ready' }, { type: 'ready' }])
    assert.equal(states.at(-1), true)
    first()
    cleanups.shift()
    assert.equal(sources[0].closed, false)
    cleanups.pop()()
    assert.equal(sources[0].closed, true)
  })

  it('接收变更和占用快照，忽略格式错误的数据', () => {
    subscribe()
    const occupancy = { sampledAt: 123, channels: [], clientKeys: [] }
    sources[0].send('request-logs')
    sources[0].send('providers')
    sources[0].send('routing')
    sources[0].send('occupancy', JSON.stringify(occupancy))
    sources[0].send('occupancy', '{bad-json')
    sources[0].send('occupancy', 'null')
    sources[0].send('occupancy', '{}')
    assert.deepEqual(events, [{ type: 'request-logs' }, { type: 'providers' }, { type: 'routing' }, { type: 'occupancy', occupancy }])
  })

  it('隐藏页面关闭连接，返回页面重新连接并以 ready 补齐状态', () => {
    subscribe()
    sources[0].send('ready')
    document.hidden = true
    document.dispatchEvent(new Event('visibilitychange'))
    assert.equal(sources[0].closed, true)
    assert.equal(states.at(-1), false)
    document.hidden = false
    document.dispatchEvent(new Event('visibilitychange'))
    assert.equal(sources.length, 2)
    sources[1].send('ready')
    assert.equal(states.at(-1), true)
    assert.equal(events.length, 2)
    sources[0].send('providers')
    assert.equal(events.length, 2)
  })

  it('30 秒没有任何帧时重建连接，心跳重置超时', () => {
    subscribe()
    mock.timers.tick(20_000)
    sources[0].send('heartbeat')
    mock.timers.tick(20_000)
    assert.equal(sources.length, 1)
    mock.timers.tick(10_000)
    assert.equal(sources[0].closed, true)
    assert.equal(sources.length, 2)
  })

  it('连接失败进入断线状态并检查会话，ready 后恢复', () => {
    subscribe()
    sources[0].send('ready')
    sources[0].onerror()
    assert.equal(states.at(-1), false)
    sources[0].send('ready')
    assert.equal(states.at(-1), true)
    assert.equal(events.length, 2)
  })

  it('会话失效立即关闭并触发统一退出，不自动重建', () => {
    subscribe()
    let unauthorized = 0
    window.addEventListener('gateway:unauthorized', () => { unauthorized++ })
    sources[0].send('session-expired')
    assert.equal(sources[0].closed, true)
    assert.equal(unauthorized, 1)
    mock.timers.tick(60_000)
    document.dispatchEvent(new Event('visibilitychange'))
    assert.equal(sources.length, 1)
  })

  it('不支持 EventSource 时不建立连接并保持轮询兜底状态', () => {
    globalThis.EventSource = undefined
    subscribe()
    assert.equal(sources.length, 0)
    assert.deepEqual(states, [false])
  })

  it('快速显隐和断流重建始终只保留一个连接，旧连接事件不会串入', () => {
    subscribe()
    const first = sources[0]
    for (let index = 0; index < 3; index += 1) {
      document.hidden = true
      document.dispatchEvent(new Event('visibilitychange'))
      document.hidden = false
      document.dispatchEvent(new Event('visibilitychange'))
    }
    assert.equal(sources.length, 4)
    assert.equal(sources.filter(item => !item.closed).length, 1)
    assert.equal(first.closed, true)
    const active = sources.at(-1)

    active.send('ready')
    const afterReady = events.length
    active.send('ready')
    assert.equal(sources.length, 4, 'ready after reconnect must reuse the existing stream')
    assert.equal(events.length, afterReady + 1)
    first.send('providers')
    assert.equal(events.length, afterReady + 1, 'closed stream events must be ignored')

    mock.timers.tick(30_000)
    assert.equal(active.closed, true)
    assert.equal(sources.length, 5)
    assert.equal(sources.filter(item => !item.closed).length, 1)
  })
})
