import { afterEach, beforeEach, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { useTableColumns } from '../src/composables/useTableColumns'

describe('表格列配置', () => {
  const original = globalThis.localStorage
  const stored = new Map()
  const channel = { id: 'channel', label: '渠道', min: 100, width: 160, max: 360 }
  const ip = { id: 'ip', label: '来源 IP', width: 132, hidden: true }
  const setup = () => useTableColumns('test', [channel, ip], 64, 'legacy')

  beforeEach(() => {
    stored.clear()
    globalThis.localStorage = { getItem: key => stored.get(key) ?? null, setItem: (key, value) => stored.set(key, value) }
  })
  afterEach(() => { globalThis.localStorage = original })

  it('读取旧版列显隐，按可见列计算最小表宽，刷新后保留列宽，恢复默认时清除旧偏好', () => {
    stored.set('legacy', JSON.stringify({ ip: true, channel: false }))
    const table = setup()
    assert.equal(table.tableStyle.minWidth, '196px')
    table.resize(ip, 180)
    assert.equal(setup().tableStyle.minWidth, '244px')
    table.toggle(ip)
    assert.deepEqual(table.visibleColumns.map(column => column.id), ['ip'])
    table.toggle(channel)
    assert.equal(setup().tableStyle.minWidth, '404px')
    table.reset()
    assert.equal(setup().tableStyle.minWidth, '224px')
  })

  it('忽略损坏的偏好，防止全空表格和越界宽度', () => {
    stored.set('test.columns', '{')
    assert.equal(setup().visibility.channel, true)
    stored.set('test.columns', JSON.stringify({ channel: false, ip: false }))
    stored.set('test.widths', JSON.stringify({ channel: -1, ip: '20em' }))
    const table = setup()
    assert.deepEqual(table.sizes, { channel: 100, ip: 132 })
    assert.deepEqual(table.visibility, { channel: true, ip: false })
    table.resize(channel, 9999)
    assert.equal(table.sizes.channel, 360)
    table.resize(channel, NaN)
    assert.equal(table.sizes.channel, 160)
  })
})
