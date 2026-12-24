import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import {
  auditActionLabel,
  auditActionOptions,
  auditResultClass,
  auditResultLabel,
  auditDetailsRows,
  auditDetailsSummary,
} from '../src/utils/adminAudit'

describe('adminAudit: 管理操作审计展示', () => {
  it('把已知动作翻译为可读文案，未知动作保留原值', () => {
    assert.equal(auditActionLabel('client_key.rotate'), '轮换调用方密钥')
    assert.equal(auditActionLabel('client_key.revoke'), '撤销调用方密钥')
    assert.equal(auditActionLabel('model_price.batch'), '批量套用模型单价')
    assert.equal(auditActionLabel('model_route.pin.update'), '更新模型首选渠道')
    assert.equal(auditActionLabel('model_route.credential_policy.update'), '更新模型密钥路由策略')
    assert.equal(auditActionLabel('model_route.update'), '更新模型路由')
    assert.equal(auditActionLabel('model_default_price.create'), '创建模型默认价')
    assert.equal(auditActionLabel('request_log.retention.update'), '更新请求日志保留策略')
    assert.equal(auditActionLabel('oauth_account.import'), '导入订阅账号')
    assert.equal(auditActionLabel('oauth_account.refresh'), '刷新订阅账号 Token')
    assert.equal(auditActionLabel('oauth_account.quota.refresh'), '读取订阅账号上游额度')
    assert.equal(auditActionLabel('antigravity.agy.profile.delete'), '清理孤儿 agy 档案')
    assert.equal(auditActionLabel('channel_egress_settings.update'), '更新渠道出口白名单')
    assert.equal(auditActionLabel('iq_test.run'), '运行智商检测')
    assert.equal(auditActionLabel('future.action'), 'future.action')
  })

  it('可按首选渠道变更筛选审计记录', () => {
    assert.deepEqual(auditActionOptions.find(option => option.value === 'model_route.pin.update'), {
      value: 'model_route.pin.update', label: '更新模型首选渠道',
    })
  })

  it('展示智商检测操作的关键参数', () => {
    assert.deepEqual(
      auditDetailsRows({
        action: 'iq_test.run',
        details: {
          channelId: 'c1',
          model: 'm1',
          benchmark: 'pelican',
          keyId: 'k1',
          protocol: 'chat_completions',
          judgeId: 'local',
          judgeVerdict: 'review',
        },
      }),
      [
        ['渠道 ID', 'c1'],
        ['模型', 'm1'],
        ['题目', '鹈鹕骑行'],
        ['凭据 ID', 'k1'],
        ['协议', 'chat_completions'],
        ['判分器', 'local'],
        ['判分结论', 'review'],
      ],
    )
  })

  it('展示智商检测人工判定的关键参数', () => {
    assert.equal(auditActionLabel('iq_test.manual_verdict'), '保存智商检测人工判定')
    assert.deepEqual(
      auditDetailsRows({
        action: 'iq_test.manual_verdict',
        details: { id: 12, verdict: 'passed', score: 5 },
      }),
      [
        ['记录 ID', 12],
        ['结论', '通过'],
        ['评分', '5 / 5'],
      ],
    )
  })

  it('展示指纹检测操作的关键参数', () => {
    assert.equal(auditActionLabel('model_test.fingerprint_run'), '运行指纹检测')
    assert.deepEqual(
      auditDetailsRows({
        action: 'model_test.fingerprint_run',
        details: {
          channelId: 'c1',
          model: 'm1',
          keyId: 'k1',
          protocol: 'messages',
          decision: 'scored',
          prediction: 'claude-haiku-4.5',
        },
      }),
      [
        ['渠道 ID', 'c1'],
        ['模型', 'm1'],
        ['凭据 ID', 'k1'],
        ['协议', 'messages'],
        ['判定', 'scored'],
        ['预测模型', 'claude-haiku-4.5'],
      ],
    )
  })

  it('展示订阅账号操作的关键参数', () => {
    assert.deepEqual(
      auditDetailsRows({
        action: 'oauth_account.import',
        details: { channelId: 'c1', keyId: 'k1', provider: 'chatgpt', proxyUrl: 'http://127.0.0.1:8080' },
      }),
      [['渠道 ID', 'c1'], ['密钥 ID', 'k1'], ['提供方', 'chatgpt'], ['账号代理', 'http://127.0.0.1:8080']],
    )
    assert.deepEqual(
      auditDetailsRows({ action: 'oauth_account.import', details: { channelId: 'c1', keyId: 'k1', provider: 'chatgpt' } }),
      [['渠道 ID', 'c1'], ['密钥 ID', 'k1'], ['提供方', 'chatgpt'], ['账号代理', '—']],
    )
    assert.deepEqual(
      auditDetailsRows({
        action: 'oauth_account.policy.update',
        details: { keyId: 'k1', windowLimit: null, windowSeconds: 10_800, maxConcurrentRequests: 2 },
      }),
      [['密钥 ID', 'k1'], ['窗口请求数', '不限制'], ['窗口时长（秒）', 10_800], ['单号最大并发', 2]],
    )
    assert.deepEqual(
      auditDetailsRows({ action: 'oauth_account.refresh', details: { keyId: 'k1', result: 'failed', errorCode: 'http_503' } }),
      [['密钥 ID', 'k1'], ['结果', '失败'], ['错误码', 'http_503']],
    )
    assert.deepEqual(
      auditDetailsRows({ action: 'oauth_account.cooldown.clear', details: { keyId: 'k1' } }),
      [['密钥 ID', 'k1']],
    )
    assert.deepEqual(
      auditDetailsRows({ action: 'oauth_account.quota.refresh', details: { keyId: 'k1', result: 'success' } }),
      [['密钥 ID', 'k1'], ['结果', '成功'], ['错误码', '—']],
    )
  })

  it('成功与失败使用明确文案和状态颜色', () => {
    assert.equal(auditResultLabel('success'), '成功')
    assert.equal(auditResultLabel('failure'), '失败')
    assert.equal(auditResultClass('success'), 'success')
    assert.equal(auditResultClass('failure'), 'danger')
  })

  it('展示自动禁用原因、计数和规则变更', () => {
    const entry = {
      action: 'channel_key.auto_disable',
      details: {
        channelName: 'openai', keyName: 'primary', message: '鉴权被拒 3 次',
        ruleId: 'auth_rejected', ruleName: '鉴权被拒', count: 3, threshold: 3,
        action: 'TEMPORARY', state: 'AUTO_TEMPORARY', disableUntil: 1_700_000_000_000,
        httpStatus: 403, upstreamErrorCode: 'invalid_api_key',
      },
    }
    assert.equal(auditActionLabel(entry.action), '自动禁用上游密钥')
    assert.equal(auditDetailsSummary(entry), 'openai / primary：鉴权被拒 3 次')
    assert.deepEqual(auditDetailsRows(entry).find(([label]) => label === '上游 HTTP'), ['上游 HTTP', 403])
    assert.deepEqual(auditDetailsRows(entry).find(([label]) => label === '命中规则'), ['命中规则', '鉴权被拒（auth_rejected）'])
    const update = {
      action: 'key_auto_disable_settings.update',
      details: {
        before: { enabled: false, rules: [] },
        after: { enabled: true, rules: [{ name: '凭据失效' }, { name: '上游不稳定' }] },
      },
    }
    assert.equal(auditDetailsRows(update)[0][1], '已关闭自动禁用')
    assert.equal(auditDetailsSummary(update), '凭据失效、上游不稳定')
    assert.deepEqual(auditDetailsRows({ action: 'admin.login' }), [])
  })

  it('区分探测成功恢复与后台到期恢复', () => {
    const base = { channelName: 'openai', keyName: 'primary', channelId: 'c1', keyId: 'k1', previousState: 'AUTO_TEMPORARY', state: 'ACTIVE' }
    const probe = { action: 'channel_key.auto_recover', details: { ...base, reason: 'probe_success' } }
    const expired = { action: 'channel_key.auto_recover', details: { ...base, reason: 'expired' } }
    assert.equal(auditDetailsSummary(probe), 'openai / primary：探测成功恢复')
    assert.equal(auditDetailsSummary(expired), 'openai / primary：到期自动恢复')
    assert.deepEqual(auditDetailsRows(expired).find(([label]) => label === '恢复原因'), ['恢复原因', '到期自动恢复'])
  })

  it('审计动作筛选下拉剔除已下线 OAuth 动作并保留当前活跃配置项', () => {
    const values = new Set(auditActionOptions.map((option) => option.value))
    assert.equal(values.has('oauth_account.import'), false)
    assert.equal(values.has('oauth_provider.enabled.update'), false)
    assert.equal(values.has('antigravity.agy.profile.delete'), false)
    assert.equal(values.has('channel_egress_settings.update'), false)
    assert.equal(values.has('system_prompt_settings.update'), true)
    assert.equal(values.has('redaction.settings.update'), false)
    assert.equal(values.has('model_routing_settings.update'), true)
  })
})
