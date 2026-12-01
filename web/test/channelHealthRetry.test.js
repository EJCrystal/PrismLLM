import { beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { getEventListeners } from 'node:events'
import { setImmediate as flushPromises } from 'node:timers/promises'
import { api } from '../src/api'
import { ApiError } from '../src/types/api'

async function advanceRetry(context, delayMs) {
  await flushPromises()
  context.mock.timers.tick(delayMs)
  await flushPromises()
}

describe('渠道健康度自动重试', () => {
  beforeEach((context) => {
    context.mock.timers.enable({ apis: ['setTimeout'] })
  })

  it('详情连接失败后等待再重试，沿用原请求参数和取消信号', async (context) => {
    const controller = new AbortController()
    const detail = { report: { window: '7d', channels: [] }, availability: [] }
    const calls = []
    const fetchMock = context.mock.method(globalThis, 'fetch', async (input, options) => {
      calls.push({ input, options })
      if (calls.length === 1) throw new TypeError('Failed to fetch')
      return Response.json(detail)
    })

    const pending = api.getChannelHealthDetail('channel/id', '7d', { signal: controller.signal })
    await advanceRetry(context, 299)
    assert.equal(fetchMock.mock.callCount(), 1)
    await advanceRetry(context, 1)
    assert.deepEqual(await pending, detail)
    assert.equal(fetchMock.mock.callCount(), 2)
    assert.equal(calls[1].input, '/admin/api/channels/channel%2Fid/health?window=7d')
    assert.equal(calls[1].options.signal, controller.signal)
    assert.equal(calls[1].options.credentials, 'include')
    assert.equal(getEventListeners(controller.signal, 'abort').length, 0)
  })

  it('概览响应体读取中断时也会重试', async (context) => {
    const report = { window: '24h', channels: [] }
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => {
      if (fetchMock.mock.callCount() === 0) {
        return { status: 200, text: async () => { throw new TypeError('terminated') } }
      }
      return Response.json(report)
    })

    const pending = api.getChannelHealth()
    await advanceRetry(context, 300)
    assert.deepEqual(await pending, report)
    assert.equal(fetchMock.mock.callCount(), 2)
  })

  for (const status of [502, 503, 504]) {
    it(`健康度 ${status} 临时错误恢复后返回结果`, async (context) => {
      const fetchMock = context.mock.method(globalThis, 'fetch', async () => (
        fetchMock.mock.callCount() === 0
          ? new Response('<html>temporarily unavailable</html>', { status })
          : Response.json({ channels: [] })
      ))

      const pending = api.getChannelHealth()
      await advanceRetry(context, 300)
      assert.deepEqual(await pending, { channels: [] })
      assert.equal(fetchMock.mock.callCount(), 2)
    })
  }

  it('持续断连最多请求三次，第二次补试退避到 900 毫秒', async (context) => {
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => {
      throw new TypeError('Failed to fetch')
    })
    const rejected = assert.rejects(api.getChannelHealthDetail('channel-1'), (error) => {
      assert.equal(error instanceof ApiError, true)
      assert.equal(error.status, 0)
      assert.equal(error.code, 'network_error')
      return true
    })

    await advanceRetry(context, 300)
    assert.equal(fetchMock.mock.callCount(), 2)
    await advanceRetry(context, 899)
    assert.equal(fetchMock.mock.callCount(), 2)
    await advanceRetry(context, 1)
    await rejected
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 3)
  })

  it('重试耗尽后保留服务端错误信息', async (context) => {
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => Response.json({
      error: { code: 'temporarily_unavailable', message: '服务繁忙' },
    }, { status: 503 }))
    const rejected = assert.rejects(api.getChannelHealth(), (error) => {
      assert.equal(error.status, 503)
      assert.equal(error.code, 'temporarily_unavailable')
      assert.equal(error.message, '服务繁忙')
      return true
    })

    await advanceRetry(context, 300)
    await advanceRetry(context, 900)
    await rejected
    assert.equal(fetchMock.mock.callCount(), 3)
  })

  for (const status of [400, 403, 404, 409, 422, 429, 500]) {
    it(`健康度 ${status} 错误不自动重试`, async (context) => {
      const fetchMock = context.mock.method(globalThis, 'fetch', async () => Response.json({
        error: { code: 'request_failed', message: '请求失败' },
      }, { status }))

      await assert.rejects(api.getChannelHealth(), (error) => error.status === status)
      context.mock.timers.runAll()
      assert.equal(fetchMock.mock.callCount(), 1)
    })
  }

  it('无效 JSON 不自动重试', async (context) => {
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => new Response('<html>invalid</html>'))
    await assert.rejects(api.getChannelHealth(), (error) => error.code === 'invalid_response')
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 1)
  })

  it('未登录错误立即通知页面，不自动重试', async (context) => {
    const originalWindow = globalThis.window
    const dispatchEvent = context.mock.fn()
    globalThis.window = { dispatchEvent }
    context.after(() => {
      if (originalWindow === undefined) delete globalThis.window
      else globalThis.window = originalWindow
    })
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => Response.json({
      error: { code: 'unauthorized', message: '请登录' },
    }, { status: 401 }))

    await assert.rejects(api.getChannelHealth(), (error) => error.status === 401)
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 1)
    assert.equal(dispatchEvent.mock.callCount(), 1)
    assert.equal(dispatchEvent.mock.calls[0].arguments[0].type, 'gateway:unauthorized')
  })

  it('重试沿用整体超时，不会因补试延长截止时间', async (context) => {
    const controller = new AbortController()
    setTimeout(() => controller.abort(), 1_000)
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => {
      throw new TypeError('Failed to fetch')
    })
    const rejected = assert.rejects(api.getChannelHealth('24h', { signal: controller.signal }), { name: 'AbortError' })

    await advanceRetry(context, 300)
    assert.equal(fetchMock.mock.callCount(), 2)
    await advanceRetry(context, 700)
    await rejected
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 2)
    assert.equal(getEventListeners(controller.signal, 'abort').length, 0)
  })

  it('等待重试时取消请求会立即结束并清理等待，不再发起请求', async (context) => {
    const controller = new AbortController()
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => {
      throw new TypeError('Failed to fetch')
    })
    const rejected = assert.rejects(api.getChannelHealth('24h', { signal: controller.signal }), { name: 'AbortError' })
    await flushPromises()
    assert.equal(getEventListeners(controller.signal, 'abort').length, 1)
    controller.abort()
    await rejected
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 1)
    assert.equal(getEventListeners(controller.signal, 'abort').length, 0)
  })

  it('已经取消的请求不会发起首次请求', async (context) => {
    const controller = new AbortController()
    controller.abort()
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => Response.json({ channels: [] }))
    await assert.rejects(api.getChannelHealth('24h', { signal: controller.signal }), { name: 'AbortError' })
    assert.equal(fetchMock.mock.callCount(), 0)
  })

  it('请求进行中被取消不会重试', async (context) => {
    const controller = new AbortController()
    const fetchMock = context.mock.method(globalThis, 'fetch', async (_input, options) => (
      new Promise((_resolve, reject) => {
        options.signal.addEventListener('abort', () => reject(options.signal.reason), { once: true })
      })
    ))
    const rejected = assert.rejects(api.getChannelHealth('24h', { signal: controller.signal }), { name: 'AbortError' })
    controller.abort()
    await rejected
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 1)
  })

  it('不扩大到其他读取端点', async (context) => {
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => {
      throw new TypeError('Failed to fetch')
    })
    await assert.rejects(api.listChannels(), (error) => {
      assert.equal(error.code, 'network_error')
      assert.equal(error.message, '未能收到完整的网关响应，请检查网络连接；服务端可能仍在处理请求')
      return true
    })
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 1)
  })

  it('即使调用方覆盖健康度请求方法，写请求也不自动重试', async (context) => {
    const originalDocument = globalThis.document
    globalThis.document = { cookie: '' }
    context.after(() => {
      if (originalDocument === undefined) delete globalThis.document
      else globalThis.document = originalDocument
    })
    const fetchMock = context.mock.method(globalThis, 'fetch', async () => {
      throw new TypeError('Failed to fetch')
    })
    await assert.rejects(api.getChannelHealth('24h', { method: 'POST' }), (error) => error.code === 'network_error')
    await assert.rejects(api.clearChannelCooldown('channel-1', { scope: 'channel' }), (error) => error.code === 'network_error')
    context.mock.timers.runAll()
    assert.equal(fetchMock.mock.callCount(), 2)
  })
})
