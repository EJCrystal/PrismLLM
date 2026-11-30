import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { errorMessage } from '../src/utils/errorMessage'

describe('errorMessage', () => {
  it('优先使用非空 Error 消息，并保留其它值的字符串形式', () => {
    assert.equal(errorMessage(new Error('请求失败')), '请求失败')
    assert.equal(errorMessage(new Error('')), 'Error')
    assert.equal(errorMessage(null), 'null')
    assert.equal(errorMessage('已知错误'), '已知错误')
  })
})
