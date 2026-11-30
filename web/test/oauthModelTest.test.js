import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { api } from '../src/api'
import { ApiError } from '../src/types/api'
import { runOAuthModelTest } from '../src/utils/oauthModelTest'

const payload = { model: 'authorized-model', protocol: 'gemini', prompt: 'hello' }
const result = { success: true, model: payload.model, protocol: 'gemini', latencyMs: 9000, prompt: 'hello', responseText: 'OK' }
const respond = (value, status = 200) => new Response(JSON.stringify(value), { status })

function mockRequests(test, handler) {
  const originalFetch = globalThis.fetch
  const originalDocument = globalThis.document
  const calls = []
  globalThis.document = { cookie: '' }
  globalThis.fetch = async (url, options = {}) => {
    const call = { url: String(url), ...options, headers: new Headers(options.headers) }
    calls.push(call)
    return handler(call, calls)
  }
  test.after(() => { globalThis.fetch = originalFetch; globalThis.document = originalDocument })
  return calls
}

describe('AGY model test result delivery', () => {
  it('starts once and retrieves the result using the same client-generated id', async (test) => {
    let jobId
    const calls = mockRequests(test, (call) => {
      if (call.method === 'POST') {
        jobId = call.headers.get('X-Model-Test-Id')
        return respond({ jobId, status: 'running' }, 202)
      }
      assert.equal(call.url, '/admin/api/oauth-accounts/account%2Fone/model-tests/' + jobId)
      return respond({ jobId, status: 'completed', result })
    })
    assert.deepEqual(await runOAuthModelTest('account/one', payload, { background: true }), result)
    assert.deepEqual(calls.map(call => call.method), ['POST', 'GET'])
    assert.equal(calls[0].headers.get('Prefer'), 'respond-async')
    assert.deepEqual(JSON.parse(calls[0].body), payload)
  })

  it('a polling HTTP error means the result is unknown, not that the test failed', async (test) => {
    const calls = mockRequests(test, (call) => call.method === 'POST'
      ? respond({ jobId: call.headers.get('X-Model-Test-Id'), status: 'running' }, 202)
      : respond({ error: { message: '暂时不可用' } }, 503))
    await assert.rejects(runOAuthModelTest('account', payload, { background: true }), error => {
      assert.equal(error instanceof ApiError, false)
      assert.match(error.message, /测试结果查询失败（HTTP 503）.*执行结果未确认.*请勿重复提交/)
      return true
    })
    assert.deepEqual(calls.map(call => call.method), ['POST', 'GET'])
  })

  it('a lost start response is recovered by polling, never by repeating POST', async (test) => {
    let jobId
    const calls = mockRequests(test, (call) => {
      if (call.method === 'POST') {
        jobId = call.headers.get('X-Model-Test-Id')
        throw new TypeError('Failed to fetch')
      }
      return respond({ jobId, status: 'completed', result })
    })
    assert.deepEqual(await runOAuthModelTest('account', payload, { background: true }), result)
    assert.equal(calls.filter(call => call.method === 'POST').length, 1)
  })

  it('a gateway error during submit recovers through read-only polling', async (test) => {
    let jobId
    const calls = mockRequests(test, (call) => {
      if (call.method === 'POST') {
        jobId = call.headers.get('X-Model-Test-Id')
        return new Response('<html>Bad Gateway</html>', { status: 502 })
      }
      return respond({ jobId, status: 'completed', result })
    })
    assert.deepEqual(await runOAuthModelTest('account', payload, { background: true }), result)
    assert.deepEqual(calls.map(call => call.method), ['POST', 'GET'])
  })

  it('a structured submit rejection is not treated as recoverable', async (test) => {
    const calls = mockRequests(test, () => respond({ error: { code: 'model_test_capacity', message: '暂存测试任务已满' } }, 503))
    await assert.rejects(runOAuthModelTest('account', payload, { background: true }), error => {
      assert.ok(error instanceof ApiError)
      assert.equal(error.code, 'model_test_capacity')
      return true
    })
    assert.equal(calls.length, 1)
  })

  it('generates a UUID job id where crypto.randomUUID is unavailable', async (test) => {
    const originalCrypto = globalThis.crypto
    Object.defineProperty(globalThis, 'crypto', {
      value: {
        getRandomValues: (array) => {
          for (let i = 0; i < array.length; i += 1) array[i] = (i * 37 + 11) & 0xff
          return array
        },
      },
      configurable: true,
    })
    test.after(() => Object.defineProperty(globalThis, 'crypto', { value: originalCrypto, configurable: true }))
    let jobId
    const calls = mockRequests(test, (call) => {
      if (call.method === 'POST') {
        jobId = call.headers.get('X-Model-Test-Id')
        return respond({ jobId, status: 'running' }, 202)
      }
      return respond({ jobId, status: 'completed', result })
    })
    assert.deepEqual(await runOAuthModelTest('account', payload, { background: true }), result)
    assert.match(jobId, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
    assert.deepEqual(calls.map(call => call.method), ['POST', 'GET'])
  })

  it('a dropped polling connection only repeats the read', async (test) => {
    let jobId
    let reads = 0
    const calls = mockRequests(test, (call) => {
      if (call.method === 'POST') {
        jobId = call.headers.get('X-Model-Test-Id')
        return respond({ jobId, status: 'running' }, 202)
      }
      if (++reads === 1) throw new TypeError('connection reset')
      return respond({ jobId, status: 'completed', result })
    })
    assert.deepEqual(await runOAuthModelTest('account', payload, { background: true }), result)
    assert.deepEqual(calls.map(call => call.method), ['POST', 'GET', 'GET'])
  })

  it('authorization errors do not start polling or bypass model restrictions', async (test) => {
    const calls = mockRequests(test, () => respond({ error: { code: 'model_not_authorized', message: 'not authorized' } }, 400))
    await assert.rejects(runOAuthModelTest('account', payload, { background: true }), error => error.code === 'model_not_authorized')
    assert.equal(calls.length, 1)
  })

  it('expired or restarted jobs remain unknown rather than being resubmitted', async (test) => {
    const calls = mockRequests(test, (call) => call.method === 'POST'
      ? respond({ jobId: call.headers.get('X-Model-Test-Id'), status: 'running' }, 202)
      : respond({ error: { code: 'model_test_not_found' } }, 404))
    await assert.rejects(runOAuthModelTest('account', payload, { background: true }), /执行结果未确认.*请勿重复提交/)
    assert.deepEqual(calls.map(call => call.method), ['POST', 'GET'])
  })

  it('closing the view cancels polling without another model request', async (test) => {
    const controller = new AbortController()
    const calls = mockRequests(test, (call) => {
      controller.abort()
      return respond({ jobId: call.headers.get('X-Model-Test-Id'), status: 'running' }, 202)
    })
    await assert.rejects(runOAuthModelTest('account', payload, { background: true, signal: controller.signal }), error => error.name === 'AbortError')
    assert.equal(calls.length, 1)
  })

  it('legacy OAuth callers retain the synchronous response contract', async (test) => {
    const calls = mockRequests(test, () => respond(result))
    assert.deepEqual(await runOAuthModelTest('account', payload), result)
    assert.equal(calls.length, 1)
    assert.equal(calls[0].headers.has('Prefer'), false)
  })

  it('an interrupted response body is a transport error, not proof the service stopped', async (test) => {
    mockRequests(test, () => ({ status: 200, text: async () => { throw new TypeError('terminated') } }))
    await assert.rejects(api.testOAuthAccountModel('account', payload), error => {
      assert.ok(error instanceof ApiError)
      assert.equal(error.code, 'network_error')
      assert.equal(error.status, 0)
      assert.match(error.message, /服务端可能仍在处理请求/)
      return true
    })
  })
})
