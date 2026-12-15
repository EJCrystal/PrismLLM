import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import {
  credentialOriginLabel,
  modelRouteStatusTone,
  normalizePolicyDraft,
  parseChannelTags,
  policySnapshot,
  ruleMatchTypeLabel,
  supportsSoftPriority,
  supportsTopK,
} from '../src/utils/modelRouting.ts'

describe('modelRouting helpers', () => {
  it('normalizes scheduling policies according to backend strategy constraints', () => {
    assert.equal(supportsSoftPriority('adaptive'), true)
    assert.equal(supportsSoftPriority('weighted'), true)
    assert.equal(supportsSoftPriority('ordered'), false)
    assert.equal(supportsSoftPriority('round_robin'), false)
    assert.equal(supportsSoftPriority('least_busy'), false)

    assert.equal(supportsTopK('adaptive'), true)
    assert.equal(supportsTopK('weighted'), false)

    const coerced = normalizePolicyDraft({
      modelId: 'm1',
      strategy: 'ordered',
      priorityMode: 'soft',
      topK: 150,
      revision: 3,
    })
    assert.equal(coerced.priorityMode, 'hard')
    assert.equal(coerced.topK, 100)

    assert.equal(
      policySnapshot({ modelId: 'm1', strategy: 'adaptive', priorityMode: 'soft', topK: 2, revision: 1 }),
      policySnapshot({ modelId: 'm1', strategy: 'adaptive', priorityMode: 'soft', topK: 2, revision: 9 }),
    )
  })

  it('maps status tones, match types, and credential origins consistently', () => {
    assert.equal(modelRouteStatusTone({ configured: true, entryCount: 6, status: 'no_credentials' }), 'warning')
    assert.equal(modelRouteStatusTone({ configured: false, entryCount: 0, status: 'pending' }), 'warning')
    assert.equal(modelRouteStatusTone({ configured: true, entryCount: 2, status: 'model_removed' }), 'warning')
    assert.equal(modelRouteStatusTone({ configured: true, entryCount: 2, status: 'active' }), 'neutral')
    assert.equal(modelRouteStatusTone({ configured: true, entryCount: 0, status: 'disabled' }), 'neutral')
    assert.equal(ruleMatchTypeLabel('glob'), '通配符')
    assert.equal(credentialOriginLabel('rule'), '规则')
  })

  it('parses channel tags separated by ASCII or Chinese commas with deduplication', () => {
    assert.deepEqual(parseChannelTags('prod, high-performance，prod,  fast , '), ['prod', 'high-performance', 'fast'])
    assert.deepEqual(parseChannelTags(''), [])
  })
})
