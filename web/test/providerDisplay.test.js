import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { buildProviderListItems, providerMatchesFilters, providerModelFilterOptions } from '../src/utils/providerDisplay'
import { createChannel } from './fixtures/channels.js'

describe('API 提供商列表', () => {
  it('每个渠道对应一个提供商，保留原始模型和启用状态', () => {
    const channels = [createChannel({ name: '  Main API  ' }), createChannel({ id: 'disabled', enabled: false })]
    const before = structuredClone(channels)
    const items = buildProviderListItems(channels)
    assert.equal(items.length, 2)
    assert.equal(items[0].displayName, 'Main API')
    assert.equal(items[0].channel, channels[0])
    assert.equal(items[1].enabled, false)
    assert.deepEqual(channels, before)
  })

  it('按提供商名称、启用状态和模型过滤', () => {
    const item = buildProviderListItems([createChannel({ name: 'Main API' })])[0]
    assert.equal(providerMatchesFilters(item, 'enabled', 'gpt-5', 'main'), true)
    assert.equal(providerMatchesFilters(item, 'disabled', '', ''), false)
    assert.equal(providerMatchesFilters(item, 'all', 'missing', ''), false)
    assert.equal(providerMatchesFilters(item, 'all', '', 'unknown'), false)
  })

  it('模型筛选项去重且空列表不产生内置提供商', () => {
    assert.deepEqual(buildProviderListItems([]), [])
    assert.deepEqual(providerModelFilterOptions(buildProviderListItems([createChannel(), createChannel({ id: 'second' })])), ['gpt-5'])
  })
})
