import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import {
  buildChannelKeyRateLimitPayload,
  channelKeyDailyUsageSummary,
  channelKeyRateLimitSummary,
  normalizeChannelKeyRateLimit,
  validateChannelKeyRateLimit,
} from '../src/utils/channelKeyRateLimit'

const defaults = {
  enabled: false,
  requestsPerMinute: null,
  maxConcurrentRequests: null,
  dailyRequestLimit: null,
  dailyTokenLimit: null,
  dailyUsdLimit: null,
  dailyResetTimezone: 'UTC',
  dailyResetTime: '00:00',
}

describe('channelKeyRateLimit: 渠道密钥限流规则', () => {
  it('未配置规则默认不限流', () => {
    assert.deepEqual(normalizeChannelKeyRateLimit(), defaults)
    assert.equal(channelKeyRateLimitSummary(), '未配置，不限流')
  })

  it('支持只配置 RPM、只配置并发或同时配置', () => {
    assert.deepEqual(
      buildChannelKeyRateLimitPayload({ enabled: true, requestsPerMinute: '60', maxConcurrentRequests: '' }),
      {
        enabled: true,
        requestsPerMinute: 60,
        maxConcurrentRequests: null,
        dailyRequestLimit: null,
        dailyTokenLimit: null,
        dailyUsdLimit: null,
        dailyResetTimezone: 'UTC',
        dailyResetTime: '00:00',
      },
    )
    assert.deepEqual(
      buildChannelKeyRateLimitPayload({ enabled: true, requestsPerMinute: null, maxConcurrentRequests: '4' }),
      {
        enabled: true,
        requestsPerMinute: null,
        maxConcurrentRequests: 4,
        dailyRequestLimit: null,
        dailyTokenLimit: null,
        dailyUsdLimit: null,
        dailyResetTimezone: 'UTC',
        dailyResetTime: '00:00',
      },
    )
    assert.equal(
      channelKeyRateLimitSummary({ enabled: true, requestsPerMinute: 1200, maxConcurrentRequests: 8 }),
      'RPM 1,200 · 并发 8',
    )
  })

  it('关闭规则时保留已有数值但不执行限流', () => {
    const rule = { enabled: false, requestsPerMinute: 60, maxConcurrentRequests: 3 }
    assert.deepEqual(buildChannelKeyRateLimitPayload(rule), {
      ...defaults,
      enabled: false,
      requestsPerMinute: 60,
      maxConcurrentRequests: 3,
    })
    assert.equal(channelKeyRateLimitSummary(rule), '已关闭（保留 RPM 60 · 并发 3）')
  })

  it('支持每日请求、token、USD 上限与重置规则', () => {
    const rule = {
      enabled: true,
      dailyRequestLimit: '1000',
      dailyTokenLimit: '2000000',
      dailyUsdLimit: '5.5',
      dailyResetTimezone: ' Asia/Shanghai ',
      dailyResetTime: '08:30',
    }
    const payload = buildChannelKeyRateLimitPayload(rule)
    assert.deepEqual(payload, {
      enabled: true,
      requestsPerMinute: null,
      maxConcurrentRequests: null,
      dailyRequestLimit: 1000,
      dailyTokenLimit: 2_000_000,
      dailyUsdLimit: '5.5',
      dailyResetTimezone: 'Asia/Shanghai',
      dailyResetTime: '08:30',
    })
    assert.equal(
      channelKeyRateLimitSummary(payload),
      '每日请求 1,000 次 · 每日 2.00M token · 每日 $5.5 · 重置 08:30（Asia/Shanghai）',
    )
    assert.equal(
      channelKeyRateLimitSummary({ ...payload, enabled: false }),
      '已关闭（保留 每日请求 1,000 次 · 每日 2.00M token · 每日 $5.5 · 重置 08:30（Asia/Shanghai））',
    )
  })

  it('编辑已知字段时透传服务端新增字段', () => {
    const rule = {
      enabled: true,
      requestsPerMinute: 60,
      maxConcurrentRequests: 2,
      futureWindowSeconds: 30,
    }
    assert.deepEqual(buildChannelKeyRateLimitPayload(rule), {
      ...defaults,
      enabled: true,
      requestsPerMinute: 60,
      maxConcurrentRequests: 2,
      futureWindowSeconds: 30,
    })
  })

  it('启用规则时至少需要一个限额', () => {
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true }),
      /至少填写每分钟请求数、最大并发请求数或任一每日上限/,
    )
  })

  it('合法数字字符串校验后收敛为 number，浮点值保留拒绝', () => {
    const normalized = buildChannelKeyRateLimitPayload({
      enabled: true,
      requestsPerMinute: '60',
      maxConcurrentRequests: '4',
    })
    assert.equal(typeof normalized.requestsPerMinute, 'number')
    assert.equal(typeof normalized.maxConcurrentRequests, 'number')
    assert.deepEqual(normalized, {
      ...defaults,
      enabled: true,
      requestsPerMinute: 60,
      maxConcurrentRequests: 4,
    })
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, requestsPerMinute: 1.2 }),
      /每分钟请求数必须是 1\.\.1000000 的整数/,
    )
  })

  it('非数字文本按非法值拒绝，不能静默变成不限流', () => {
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, requestsPerMinute: 'abc' }),
      /每分钟请求数必须是 1\.\.1000000 的整数/,
    )
  })

  it('拒绝越界和非整数配置', () => {
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, requestsPerMinute: 0 }),
      /1\.\.1000000/,
    )
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, maxConcurrentRequests: 1.5 }),
      /1\.\.100000 的整数/,
    )
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, dailyRequestLimit: -1 }),
      /每日请求数上限必须是非负整数/,
    )
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, dailyTokenLimit: 1.5 }),
      /每日 token 上限必须是非负整数/,
    )
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, dailyUsdLimit: '-0.01' }),
      /每日费用上限必须是非负数字/,
    )
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, dailyUsdLimit: '0.000000001' }),
      /每日费用上限必须是非负数字/,
    )
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, dailyUsdLimit: '10000000000' }),
      /每日费用上限必须小于 10000000000/,
    )
  })

  it('将数字输入产生的科学计数法规范为普通小数，保留八位精度', () => {
    assert.equal(
      buildChannelKeyRateLimitPayload({ enabled: true, dailyUsdLimit: 1e-8 }).dailyUsdLimit,
      '0.00000001',
    )
    assert.equal(
      buildChannelKeyRateLimitPayload({ enabled: true, dailyUsdLimit: '1e-8' }).dailyUsdLimit,
      '0.00000001',
    )
    assert.throws(
      () => buildChannelKeyRateLimitPayload({ enabled: true, dailyUsdLimit: 1e-9 }),
      /每日费用上限必须是非负数字/,
    )
  })

  it('校验重置时区与时刻，空白回落默认值', () => {
    assert.throws(
      () => validateChannelKeyRateLimit({ enabled: true, dailyRequestLimit: 1, dailyResetTimezone: 'Mars/Olympus' }),
      /每日重置时区无效/,
    )
    assert.throws(
      () => validateChannelKeyRateLimit({ enabled: true, dailyRequestLimit: 1, dailyResetTime: '24:00' }),
      /每日重置时间必须是 HH:mm 格式/,
    )
    const payload = buildChannelKeyRateLimitPayload({
      enabled: true,
      dailyRequestLimit: 1,
      dailyResetTimezone: ' ',
      dailyResetTime: '',
    })
    assert.equal(payload.dailyResetTimezone, 'UTC')
    assert.equal(payload.dailyResetTime, '00:00')
  })

  it('展示当前周期已用每日额度，仅包含配置的上限维度', () => {
    const rule = {
      enabled: true,
      dailyRequestLimit: 100,
      dailyTokenLimit: 1000,
      dailyUsdLimit: '2',
    }
    const usage = { requests: 3, tokens: 120, usdCost: '0.25' }
    assert.equal(
      channelKeyDailyUsageSummary(rule, usage),
      '本周期已用：请求 3 / 100 次 · token 120 / 1,000 · $0.25 / 2',
    )
    assert.equal(channelKeyDailyUsageSummary({ enabled: true, requestsPerMinute: 60 }, usage), '')
    assert.equal(
      channelKeyDailyUsageSummary({ enabled: true, dailyRequestLimit: 10 }, null),
      '本周期已用：请求 0 / 10 次',
    )
  })
})
