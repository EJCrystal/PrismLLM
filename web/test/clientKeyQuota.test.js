import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { buildClientKeyPayload, concurrencySummary, dailyResetSummary, quotaForecast, quotaSummary } from '../src/utils/clientKeyQuota'

describe('clientKeyQuota: 调用方密钥额度配置', () => {
  it('按实际重置边界预测最先耗尽的额度，隐藏本期不会用完或样本不足的估算', () => {
    const quotaUsage = { dailyUsdCost: '8', dailyTokens: 60, periodStart: 0, sampledAt: 3600000, nextResetAt: 7200000 }
    const key = { enabled: true, dailyUsdLimit: '10', dailyTokenLimit: 100, quotaUsage }
    assert.match(quotaForecast(key), /^费用已用 80.0%.*用尽$/)
    assert.equal(quotaForecast({ ...key, dailyTokenLimit: 60 }), 'Token额度已用尽')
    assert.equal(quotaForecast({ ...key, expiresAt: 3900000 }), '')
    assert.equal(quotaForecast({ ...key, quotaUsage: { ...quotaUsage, sampledAt: 5000 } }), '')
    assert.equal(quotaForecast({ ...key, quotaUsage: { ...quotaUsage, nextResetAt: 4500000 } }), '')
  })

  it('费用相差最小计价单位时保留未耗尽状态，实际达到上限才提示已用尽', () => {
    const quotaUsage = { periodStart: 0, sampledAt: 3_600_000, nextResetAt: 7_200_000 }
    const forecast = dailyUsdCost => quotaForecast({
      enabled: true, dailyUsdLimit: '9999999999.99999999', quotaUsage: { ...quotaUsage, dailyUsdCost },
    })
    assert.match(forecast('9999999999.99999998'), /^费用已用 >99\.9%，按本期均速预计 /)
    assert.equal(forecast('9999999999.99999999'), '费用额度已用尽')
    assert.equal(forecast('10000000000'), '费用额度已用尽')
    assert.equal(forecast(undefined), '')
    assert.equal(forecast('bad'), '')
  })

  it('空限额不提交为 0，保持不限制语义', () => {
    const payload = buildClientKeyPayload({
      name: ' search-service ',
      enabled: true,
      dailyTokenLimit: '',
      dailyUsdLimit: ' ',
      dailyRequestLimit: '',
      dailyResetTimezone: 'UTC',
      dailyResetTime: '00:00',
      maxConcurrentRequests: '',
      requestsPerMinute: '',
    }, null)

    assert.deepEqual(payload, {
      name: 'search-service',
      enabled: true,
      expiresAt: null,
      dailyTokenLimit: null,
      dailyUsdLimit: null,
      dailyRequestLimit: null,
      dailyResetTimezone: 'UTC',
      dailyResetTime: '00:00',
      maxConcurrentRequests: null,
      requestsPerMinute: null,
    })
  })

  it('保留数字上限字符串和整数配置', () => {
    const payload = buildClientKeyPayload({
      name: 'batch',
      enabled: false,
      dailyTokenLimit: '1000000',
      dailyUsdLimit: '5.00000000',
      dailyRequestLimit: '2000',
      dailyResetTimezone: ' Asia/Shanghai ',
      dailyResetTime: '08:30',
      maxConcurrentRequests: '4',
      requestsPerMinute: '120',
    }, 1_700_000_000_000)

    assert.equal(payload.dailyTokenLimit, 1_000_000)
    assert.equal(payload.dailyUsdLimit, '5.00000000')
    assert.equal(payload.dailyRequestLimit, 2000)
    assert.equal(payload.dailyResetTimezone, 'Asia/Shanghai')
    assert.equal(payload.dailyResetTime, '08:30')
    assert.equal(payload.maxConcurrentRequests, 4)
    assert.equal(payload.requestsPerMinute, 120)
    assert.equal(payload.expiresAt, 1_700_000_000_000)
  })

  it('显示每日用量、费用与并发进度', () => {
    const summary = quotaSummary({
      dailyTokenLimit: 100,
      dailyRequestLimit: 20,
      dailyUsdLimit: '1.5',
      maxConcurrentRequests: 3,
      requestsPerMinute: 60,
      quotaUsage: {
        dailyTokens: 25,
        dailyUsdCost: '0.25',
        dailyRequests: 7,
        concurrentRequests: 1,
        currentMinuteRequests: 7,
      },
    })

    assert.equal(summary, '25 / 100 token · 7 / 20 次 · $0.25 / 1.5 · 7 / 60 次/分钟')
  })

  it('每日请求数达到上限时标记，未配置上限时不展示', () => {
    assert.equal(
      quotaSummary({ dailyRequestLimit: 10, quotaUsage: { dailyRequests: 9 } }),
      '9 / 10 次',
    )
    assert.equal(
      quotaSummary({ dailyRequestLimit: 10, quotaUsage: { dailyRequests: 10 } }),
      '10 / 10 次（已达上限）',
    )
    assert.equal(
      quotaSummary({ dailyTokenLimit: 100, quotaUsage: { dailyTokens: 5, dailyRequests: 3 } }),
      '5 / 100 token',
    )
  })

  it('仅在配置每日上限时展示重置规则并回退旧响应默认值', () => {
    assert.equal(dailyResetSummary({ dailyTokenLimit: null, dailyUsdLimit: null, dailyRequestLimit: null }), '')
    assert.equal(
      dailyResetSummary({ dailyRequestLimit: 10, dailyResetTimezone: 'Asia/Shanghai', dailyResetTime: '08:30' }),
      '每日 08:30（Asia/Shanghai）重置',
    )
    assert.equal(dailyResetSummary({ dailyTokenLimit: 10 }), '每日 00:00（UTC）重置')
  })

  it('无配置时显示未设置限额', () => {
    assert.equal(quotaSummary({ dailyTokenLimit: null, maxConcurrentRequests: null }), '未设置限额')
  })

  it('每日 Token 用量与上限统一缩写，达到 1000M 时换算为 B', () => {
    assert.equal(quotaSummary({ dailyTokenLimit: 2_000_000_000, quotaUsage: { dailyTokens: 1_000_000_000 } }), '1B / 2B token')
    assert.equal(quotaSummary({ dailyTokenLimit: 1_500_000_000, quotaUsage: { dailyTokens: 999_000_000 } }), '999.00M / 1.5B token')
    assert.equal(quotaSummary({ dailyTokenLimit: 1_000_000_000, quotaUsage: { dailyTokens: 999_999_999 } }), '1B / 1B token')
    assert.equal(quotaSummary({ dailyTokenLimit: 1_000_000_000 }), '0 / 1B token')
    assert.equal(quotaSummary({ dailyTokenLimit: 100, quotaUsage: { dailyTokens: 0 } }), '0 / 100 token')
  })

  it('紧凑显示下仍能按原始数值区分未达上限与已达上限', () => {
    assert.equal(quotaSummary({ dailyTokenLimit: 2_000_000_000, quotaUsage: { dailyTokens: 1_996_000_000 } }), '2B / 2B token')
    assert.equal(quotaSummary({ dailyTokenLimit: 2_000_000_000, quotaUsage: { dailyTokens: 2_000_000_000 } }), '2B / 2B token（已达上限）')
    assert.equal(quotaSummary({ dailyTokenLimit: 2_000_000_000, quotaUsage: { dailyTokens: 2_004_000_000 } }), '2B / 2B token（已达上限）')
  })

  it('实时并发占用优先展示上限，未配置上限时只展示在途数', () => {
    assert.equal(concurrencySummary({ maxConcurrentRequests: 3 }, 2), '并发 2 / 3')
    assert.equal(concurrencySummary({ maxConcurrentRequests: null }, 2), '在途 2')
  })

  it('费用上限按 USD 提交', () => {
    const payload = buildClientKeyPayload({
      name: 'service-usd',
      enabled: true,
      dailyUsdLimit: '10.50',
      dailyRequestLimit: '',
      dailyResetTimezone: '',
      dailyResetTime: '',
    }, null)

    assert.equal(payload.dailyUsdLimit, '10.50')
    assert.equal(payload.dailyRequestLimit, null)
    assert.equal(payload.dailyResetTimezone, null)
    assert.equal(payload.dailyResetTime, null)
  })

  it('费用上限将科学计数法规范为普通小数', () => {
    const payload = buildClientKeyPayload({
      name: 'tiny-usd',
      enabled: true,
      dailyUsdLimit: 1e-8,
      dailyRequestLimit: '',
      dailyResetTimezone: '',
      dailyResetTime: '',
    }, null)

    assert.equal(payload.dailyUsdLimit, '0.00000001')
  })
})
