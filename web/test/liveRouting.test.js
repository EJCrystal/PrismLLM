import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import {
  formatLiveBytes,
  formatLiveDuration,
  formatLiveRelative,
  formatLiveSpeed,
  formatLiveTokens,
  liveAttemptTone,
  liveCandidateStatus,
  liveTraceDiagnosis,
  liveTraceOutcome,
  liveTraceSpeed,
  liveTraceStatusLabel,
  maskLiveName,
} from '../src/utils/liveRouting'

describe('实时路由展示工具', () => {
  it('诊断仅解释记录的跳过、尝试和冷却兜底，隐藏凭据名称', () => {
    const first = { channelId: 'a', credentialId: '1', upstreamModel: 'x', credentialName: 'private-name' }
    const fallback = { ...first, channelId: 'b' }
    const trace = {
      state: 'succeeded', finishedAt: 2, skipped: [{ reason: 'key_rate_limit_concurrency' }],
      candidates: [{ ...first, upstreamModel: 'y' }, first], fallbackCandidates: [fallback],
      attempts: [{ ...first, state: 'failed' }, { ...fallback, failoverFromIndex: 1, state: 'success' }],
    }
    assert.equal(liveTraceDiagnosis(trace), '首试常规候选第 2 位，跳过 1 次（密钥并发已满），故障切换 1 次，使用冷却兜底，重试成功。')
    const single = liveTraceDiagnosis({ ...trace, attempts: [first], skipped: [] })
    assert.equal(single, '首试常规候选第 2 位，成功。')
    assert.equal(liveTraceDiagnosis({ ...trace, attempts: [fallback], candidates: [fallback], skipped: [] }), '使用冷却兜底，成功。')
    assert.equal(liveTraceDiagnosis({ ...trace, attempts: [first], candidates: undefined, skipped: [] }), '成功。')
    const empty = { ...trace, candidates: [], fallbackCandidates: undefined, attempts: [], skipped: [] }
    assert.equal(liveTraceDiagnosis({ ...empty, state: 'failed' }), '未发起上游调用，失败。')
    assert.equal(liveTraceDiagnosis({ ...empty, state: 'routing', finishedAt: null }), '正在路由。')
  })

  it('格式化耗时、字节、token 与速度', () => {
    assert.equal(formatLiveDuration(0), '0 ms')
    assert.equal(formatLiveDuration(850), '850 ms')
    assert.equal(formatLiveDuration(1200), '1.2 秒')
    assert.equal(formatLiveDuration(12_000), '12 秒')
    assert.equal(formatLiveDuration(125_000), '2 分 5 秒')
    assert.equal(formatLiveBytes(56000), '54.7 KiB')
    assert.equal(formatLiveBytes(2 * 1024 * 1024), '2.0 MiB')
    assert.equal(formatLiveTokens(448), '448')
    assert.equal(formatLiveTokens(12_400), '12.4K')
    assert.equal(formatLiveSpeed(87.4), '≈ 87 token/秒')
    assert.equal(formatLiveSpeed(1500), '≈ 1.5K token/秒')
    assert.equal(formatLiveRelative(1000, 1000), '刚刚')
    assert.equal(formatLiveRelative(1000, 4000), '3 秒前')
    assert.equal(formatLiveRelative(1000, 121000), '2 分钟前')
  })

  it('区分回答中、成功、重试成功、失败与取消', () => {
    const active = { state: 'streaming', finishedAt: null, statusCode: null, errorCode: null, attempts: [] }
    const success = { state: 'succeeded', finishedAt: 10, statusCode: 200, errorCode: null, attempts: [{ state: 'success' }] }
    const recovered = { state: 'succeeded', finishedAt: 10, statusCode: 200, errorCode: null, attempts: [{ state: 'failed' }, { state: 'success' }] }
    const failed = { state: 'failed', finishedAt: 10, statusCode: 502, errorCode: 'no_candidate', attempts: [] }
    const cancelled = { state: 'cancelled', finishedAt: 10, statusCode: 499, errorCode: 'client_cancelled', attempts: [] }

    assert.equal(liveTraceOutcome(active), 'active')
    assert.equal(liveTraceOutcome(success), 'success')
    assert.equal(liveTraceOutcome(recovered), 'recovered')
    assert.equal(liveTraceOutcome(failed), 'failed')
    assert.equal(liveTraceOutcome(cancelled), 'cancelled')
    assert.equal(liveTraceStatusLabel(active), '回答中')
    assert.equal(liveTraceStatusLabel(recovered), '重试成功')
    assert.equal(liveTraceStatusLabel(cancelled), '已取消')
  })

  it('按回答、冷却、跳过、失败和空闲展示候选状态', () => {
    const now = 100_000
    assert.deepEqual(liveCandidateStatus({ state: 'active', activeRequests: 1, cooldownUntil: null, cooldownReason: null, skipReason: null, lastStatusCode: null, lastErrorCode: null }, now), {
      label: '回答中', tone: 'active', detail: '',
    })
    const cooldown = liveCandidateStatus({ state: 'idle', activeRequests: 0, cooldownUntil: now + 30_000, cooldownReason: 'rate_limited', skipReason: null, lastStatusCode: null, lastErrorCode: null }, now)
    assert.equal(cooldown.label, '冷却中')
    assert.match(cooldown.detail, /秒/)
    assert.match(cooldown.detail, /上游限流/)
    const skipped = liveCandidateStatus({ state: 'skipped', activeRequests: 0, cooldownUntil: null, cooldownReason: null, skipReason: 'key_disabled', lastStatusCode: null, lastErrorCode: null }, now)
    assert.equal(skipped.label, '已跳过')
    assert.equal(skipped.detail, '密钥已停用')
    const failed = liveCandidateStatus({ state: 'failed', activeRequests: 0, cooldownUntil: null, cooldownReason: null, skipReason: null, lastStatusCode: 502, lastErrorCode: 'upstream_error' }, now)
    assert.equal(failed.label, '最近失败')
    assert.match(failed.detail, /HTTP 502.*upstream_error/)
    const cancelled = liveCandidateStatus({ state: 'failed', lastStatusCode: 200, lastErrorCode: 'responses_cancelled' }, now)
    assert.deepEqual(cancelled, { label: '已取消', tone: 'warning', detail: '客户端取消' })
    assert.equal(liveAttemptTone({ state: 'cancelled', statusCode: 200 }), 'warning')
    assert.equal(liveCandidateStatus({ state: 'idle', activeRequests: 0, cooldownUntil: null, cooldownReason: null, skipReason: null, lastStatusCode: null, lastErrorCode: null }, now).label, '空闲')
    assert.deepEqual(liveCandidateStatus({ state: 'unrouted', activeRequests: 0, cooldownUntil: null, cooldownReason: null, skipReason: null, lastStatusCode: null, lastErrorCode: null }, now), {
      label: '未纳入路由', tone: 'muted', detail: '支持此模型，未参与当前路由',
    })
  })

  it('计算流式速度并对账号名称打码', () => {
    const trace = {
      state: 'streaming', finishedAt: null, startedAt: 1000, elapsedMs: 0,
      firstTokenMs: 200, outputTokens: 400, tokensPerSecond: null,
    }
    assert.ok(Math.abs(liveTraceSpeed(trace, 3000) - 400_000 / 1800) < 0.001)
    assert.equal(maskLiveName('wenj7487@gmail.com', true), 'we•••@gmail.com')
    assert.equal(maskLiveName('备用密钥 B', true), '备用•••• B')
    assert.equal(maskLiveName('主密钥', false), '主密钥')
  })
})
