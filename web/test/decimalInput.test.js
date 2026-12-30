import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { usdUnits } from '../src/utils/decimalInput'

describe('decimalInput: USD 最小单位', () => {
  it('将最多八位小数精确换算为 10⁻⁸ 美元整数单位', () => {
    assert.equal(usdUnits('9999999999.99999998'), 999999999999999998n)
    assert.equal(usdUnits('9999999999.99999999'), 999999999999999999n)
    assert.equal(usdUnits('1.2'), 120000000n)
    assert.equal(usdUnits('1.123456789'), null)
    assert.equal(usdUnits('1e2'), null)
    assert.equal(usdUnits(''), null)
  })
})
