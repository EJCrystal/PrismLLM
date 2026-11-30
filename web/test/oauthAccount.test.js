import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import {
  availableOAuthModels,
  buildOAuthModels,
  buildOAuthMappingChanges,
  oauthMappingDraft,
  oauthMappingDraftEquals,
  buildOAuthPolicyPayload,
  filterOAuthModels,
  formatCooldownRemaining,
  formatQuotaReset,
  formatUsedPercent,
  formatWindowSeconds,
  isOAuthAccountCooling,
  isOAuthQuotaBlocked,
  oauthAccountModelCatalog,
  oauthAccountModelOptions,
  oauthAccountModelsView,
  oauthCanSyncCatalog,
  oauthAccountStatus,
  oauthAccountMatchesFilter,
  oauthAccountMatchesStatus,
  oauthAccountPlanBadge,
  oauthAuthStateBadge,
  oauthAuthStateLabel,
  oauthLoginCallbackError,
  oauthPolicySummary,
  oauthProviderLabel,
  oauthProviderProtocols,
  oauthQuotaCreditsLabel,
  oauthQuotaErrorHint,
  oauthQuotaErrorLabel,
  oauthQuotaGroupLabel,
  oauthQuotaGroups,
  oauthQuotaPreview,
  oauthQuotaSummary,
  oauthQuotaTone,
  oauthQuotaWindows,
  oauthRuntimeSummary,
  oauthSupportsModelCatalog,
  oauthTestModels,
} from '../src/utils/oauthAccount'

const NOW = 1_762_400_000_000

describe('oauthAccount: 列表检索与安全额度预览', () => {
  const account = {
    name: '开发账号', accountEmail: 'operator@example.invalid', provider: 'antigravity',
    enabled: true, authState: 'ACTIVE', channels: [{ id: 'channel', name: '开发渠道' }],
    runtime: { cooldownUntil: NOW + 60_000, quotaBlockedUntil: NOW + 120_000 },
  }
  const filter = { query: '', provider: '', status: 'all' }

  it('凭据就绪不排除冷却和额度阻断，停用不掩盖授权状态', () => {
    assert.equal(oauthAccountMatchesStatus(account, 'ready', NOW), true)
    assert.equal(oauthAccountMatchesStatus(account, 'cooling', NOW), true)
    assert.equal(oauthAccountMatchesStatus(account, 'cooling', NOW + 60_000), false)
    assert.equal(oauthAccountMatchesStatus({ ...account, enabled: false }, 'ready', NOW), false)
    assert.equal(oauthAccountMatchesStatus({ ...account, enabled: false, authState: 'REAUTH_REQUIRED' }, 'reauth', NOW), true)
    assert.equal(oauthAccountMatchesStatus(account, 'reauth', NOW), false)
  })

  it('检索邮箱、名称、渠道及折叠的完整模型名，条件取交集', () => {
    const names = ['a-model', 'b-model', 'c-model', 'gemini-4-argon-long-id']
    for (const query of ['  OPERATOR@EXAMPLE ', '开发账号', '开发渠道', 'GEMINI-4-ARGON']) {
      assert.equal(oauthAccountMatchesFilter(account, names, { ...filter, query }, NOW), true)
    }
    assert.equal(oauthAccountMatchesFilter(account, names, { query: 'argon', provider: 'antigravity', status: 'ready' }, NOW), true)
    assert.equal(oauthAccountMatchesFilter(account, names, { ...filter, provider: 'chatgpt' }, NOW), false)
    assert.equal(oauthAccountMatchesFilter(account, names, { ...filter, status: 'reauth' }, NOW), false)
    assert.equal(oauthAccountMatchesFilter(account, names, { ...filter, query: 'missing' }, NOW), false)
    assert.equal(oauthAccountMatchesFilter({ ...account, accountEmail: null, channels: [] }, [], { ...filter, query: '   ' }, NOW), true)
  })

  const window = (usedPercent, seconds = 18_000) => ({
    usedPercent, remainingPercent: 100 - usedPercent, windowSeconds: seconds, resetsAt: NOW + 3_600_000,
  })
  const groupedQuota = {
    primary: null, secondary: null, allowed: true, error: null,
    groups: [
      { name: 'Gemini', windows: [window(5), window(20, 604_800)] },
      { name: 'Claude', windows: [window(80)] },
      { name: 'Gemini 4 Argon', windows: [window(100)] },
      { name: 'Claude and GPT', windows: [window(79.9)] },
      { name: '低消耗模型', windows: [window(10)] },
      { name: '另一模型', windows: [window(2)] },
    ],
  }
  const quotaAccount = { quota: groupedQuota, runtime: { quotaBlockedUntil: null } }

  it('所有警告和耗尽组始终可见，额外保留两组最高消耗的正常额度', () => {
    const result = oauthQuotaPreview(quotaAccount, NOW)
    assert.deepEqual(result.visible.map((group) => group.label), ['Gemini 4 Argon', 'Claude', 'Claude & GPT', 'Gemini'])
    assert.deepEqual(result.hidden.map((group) => group.label), ['低消耗模型', '另一模型'])
    assert.deepEqual(result.visible.at(-1).windows.map((item) => item.label), ['5 小时', '7 天'])
    assert.equal(result.visible[0].windows[0].resetsAt, NOW + 3_600_000)
    assert.deepEqual(groupedQuota.groups.map((group) => group.name), ['Gemini', 'Claude', 'Gemini 4 Argon', 'Claude and GPT', '低消耗模型', '另一模型'])
  })

  it('账号阻断、上游明确拒绝或额度读取错误时不折叠任何组', () => {
    for (const value of [
      { ...quotaAccount, runtime: { quotaBlockedUntil: NOW + 1 } },
      { ...quotaAccount, quota: { ...groupedQuota, allowed: false } },
      { ...quotaAccount, quota: { ...groupedQuota, error: 'quota_read_timeout' } },
    ]) {
      const result = oauthQuotaPreview(value, NOW)
      assert.equal(result.visible.length, 6)
      assert.equal(result.hidden.length, 0)
    }
    assert.equal(oauthQuotaPreview({ ...quotaAccount, runtime: { quotaBlockedUntil: NOW } }, NOW).hidden.length, 2)
  })

  it('同消耗保留输入组顺序，无分组账号保持全部窗口，缺失额度返回空列表', () => {
    const result = oauthQuotaPreview({ ...quotaAccount, quota: {
      ...groupedQuota, groups: [{ name: 'A', windows: [window(1)] }, { name: 'B', windows: [window(1)] }, { name: 'C', windows: [window(1)] }],
    } }, NOW)
    assert.deepEqual(result.visible.map((group) => group.label), ['A', 'B'])
    assert.deepEqual(result.hidden.map((group) => group.label), ['C'])
    const flat = oauthQuotaPreview({ ...quotaAccount, quota: { ...groupedQuota, groups: [], primary: window(20), secondary: window(100, 604_800) } }, NOW)
    assert.deepEqual(flat.visible[0].windows.map((item) => item.usedPercent), [20, 100])
    assert.equal(flat.hidden.length, 0)
    assert.deepEqual(oauthQuotaPreview({ ...quotaAccount, quota: null }, NOW), { visible: [], hidden: [] })
  })
})

describe('oauthAccount: 订阅账号看板展示', () => {
  it('提供方与授权状态使用可读标签和徽标', () => {
    assert.equal(oauthProviderLabel('chatgpt'), 'ChatGPT')
    assert.equal(oauthProviderLabel('antigravity'), 'Antigravity')
    assert.equal(oauthProviderLabel('custom'), 'custom')
    assert.equal(oauthAuthStateLabel('ACTIVE'), '正常')
    assert.equal(oauthAuthStateLabel('REAUTH_REQUIRED'), '需重新授权')
    assert.equal(oauthAuthStateBadge('ACTIVE'), 'success')
    assert.equal(oauthAuthStateBadge('REAUTH_REQUIRED'), 'danger')
    assert.deepEqual(oauthAccountStatus({ enabled: true, authState: 'ACTIVE' }), {
      label: '正常',
      tone: 'success',
    })
    // 停用优先于 token 状态：状态列只显示一个徽标，不能同时出现「正常」和「已停用」。
    assert.deepEqual(oauthAccountStatus({ enabled: false, authState: 'ACTIVE' }), {
      label: '已停用',
      tone: 'neutral',
    })
    assert.deepEqual(oauthAccountStatus({ enabled: false, authState: 'REAUTH_REQUIRED' }), {
      label: '已停用',
      tone: 'neutral',
    })
  })

  it('窗口时长按整单位展示，非整单位退回秒数', () => {
    assert.equal(formatWindowSeconds(10_800), '3 小时')
    assert.equal(formatWindowSeconds(604_800), '7 天')
    assert.equal(formatWindowSeconds(1_800), '30 分钟')
    assert.equal(formatWindowSeconds(90), '90 秒')
    assert.equal(formatWindowSeconds(0), '—')
  })

  it('调度摘要包含窗口、并发与冷却剩余时间', () => {
    const policy = { windowLimit: 40, windowSeconds: 10_800, maxConcurrentRequests: 2 }
    const runtime = { windowUsed: 12, cooldownUntil: NOW + 90_000, consecutiveRateLimits: 2, activeRequests: 1 }
    assert.equal(oauthPolicySummary(policy), '40 次 / 3 小时 · 并发上限 2')
    assert.equal(oauthPolicySummary({ ...policy, windowLimit: null }), '不限窗口 · 并发上限 2')
    assert.equal(oauthRuntimeSummary({ policy, runtime }, NOW), '窗口 12/40 · 当前并发 1/2 · 冷却剩余 2 分钟')
    assert.equal(isOAuthAccountCooling({ runtime }, NOW), true)
    assert.equal(isOAuthAccountCooling({ runtime: { ...runtime, cooldownUntil: NOW } }, NOW), false)
  })

  it('冷却剩余时间向上取整并按量级选择单位', () => {
    assert.equal(formatCooldownRemaining(NOW + 500, NOW), '1 秒')
    assert.equal(formatCooldownRemaining(NOW + 61_000, NOW), '2 分钟')
    assert.equal(formatCooldownRemaining(NOW + 3_600_000, NOW), '1 小时')
    assert.equal(formatCooldownRemaining(null, NOW), null)
    assert.equal(formatCooldownRemaining(NOW - 1, NOW), null)
  })

  it('账号模型列优先显示显式授权，并剔除目录里已不存在的模型', () => {
    const channels = [
      { id: 'c1', models: ['gemini-3-pro', 'gemini-3-flash'] },
      { id: 'c2', models: ['claude-sonnet-4-5'] },
    ]
    // 显式授权优先于目录；已不在当前目录里的模型不会参与路由，不能继续展示成可用。
    assert.deepEqual(
      oauthAccountModelsView(
        {
          models: ['gpt-5', 'gemini-3-flash', 'gemini-3-pro'],
          modelCatalog: ['gemini-3-pro', 'gemini-3-flash'],
          channelIds: ['c1', 'c2'],
        },
        channels,
      ),
      { names: ['gemini-3-flash', 'gemini-3-pro'], visible: ['gemini-3-flash', 'gemini-3-pro'], hidden: [], inherited: false },
    )
    // 只勾选目录内的一部分模型时，表格也只显示这一部分。
    assert.deepEqual(
      oauthAccountModelsView(
        { models: ['gemini-3-pro'], modelCatalog: ['gemini-3-pro', 'gemini-3-flash'], channelIds: ['c1'] },
        channels,
      ),
      { names: ['gemini-3-pro'], visible: ['gemini-3-pro'], hidden: [], inherited: false },
    )
    // 未单独限制时使用账号自己的上游目录。
    assert.deepEqual(
      oauthAccountModelsView(
        { models: [], modelCatalog: ['claude-sonnet-4-5', 'gemini-3-pro'], channelIds: ['c1'] },
        channels,
      ),
      {
        names: ['claude-sonnet-4-5', 'gemini-3-pro'],
        visible: ['claude-sonnet-4-5', 'gemini-3-pro'],
        hidden: [],
        inherited: true,
      },
    )
    // 未同步目录时退回所关联渠道的模型并集。
    assert.deepEqual(
      oauthAccountModelsView({ models: [], modelCatalog: null, channelIds: ['c1', 'c2'] }, channels),
      {
        names: ['claude-sonnet-4-5', 'gemini-3-flash', 'gemini-3-pro'],
        visible: ['claude-sonnet-4-5', 'gemini-3-flash', 'gemini-3-pro'],
        hidden: [],
        inherited: true,
      },
    )
  })

  it('模型列表只展示前几个，其余折叠成 +N', () => {
    const view = oauthAccountModelsView(
      { models: ['m1', 'm2', 'm3', 'm4', 'm5'], modelCatalog: null, channelIds: [] },
      [],
      2,
    )
    assert.deepEqual(view.visible, ['m1', 'm2'])
    assert.deepEqual(view.hidden, ['m3', 'm4', 'm5'])
    assert.equal(view.names.length, 5)
    assert.equal(view.inherited, false)
  })
})

describe('oauthAccount: 策略表单', () => {
  it('策略表单把空窗口转为不限制，并校验取值范围', () => {
    assert.deepEqual(
      buildOAuthPolicyPayload({ windowLimit: '', windowSeconds: '10800', maxConcurrentRequests: '1' }),
      { windowLimit: null, windowSeconds: 10_800, maxConcurrentRequests: 1 },
    )
    assert.deepEqual(
      buildOAuthPolicyPayload({ windowLimit: '40', windowSeconds: 3600, maxConcurrentRequests: 2 }),
      { windowLimit: 40, windowSeconds: 3_600, maxConcurrentRequests: 2 },
    )
    assert.throws(() => buildOAuthPolicyPayload({ windowLimit: '0', windowSeconds: '3600', maxConcurrentRequests: '1' }), /1\.\.100000/)
    assert.throws(() => buildOAuthPolicyPayload({ windowLimit: '', windowSeconds: '30', maxConcurrentRequests: '1' }), /60\.\.604800/)
    assert.throws(() => buildOAuthPolicyPayload({ windowLimit: '', windowSeconds: '3600', maxConcurrentRequests: '0' }), /1\.\.1000/)
    assert.throws(() => buildOAuthPolicyPayload({ windowLimit: '1.5', windowSeconds: '3600', maxConcurrentRequests: '1' }), /必须是整数/)
  })
})

describe('oauthAccount: 上游额度展示', () => {
  const quota = {
    primary: { usedPercent: 100, remainingPercent: 0, windowSeconds: 18_000, resetsAt: NOW + 600_000 },
    secondary: { usedPercent: 42.5, remainingPercent: 57.5, windowSeconds: 604_800, resetsAt: NOW + 86_400_000 },
    allowed: false,
    creditsBalance: 12.5,
    creditsUnlimited: false,
    resetCredits: 1,
    checkedAt: NOW,
    error: null,
  }

  it('按窗口时长标注并保留使用率', () => {
    const windows = oauthQuotaWindows(quota)
    assert.equal(windows.length, 2)
    assert.equal(windows[0].label, '5 小时')
    assert.equal(windows[1].label, '7 天')
    assert.equal(windows[1].usedPercent, 42.5)
    assert.deepEqual(oauthQuotaWindows(null), [])
  })

  it('使用率分级用于进度条配色', () => {
    assert.equal(oauthQuotaTone(12), 'success')
    assert.equal(oauthQuotaTone(79.9), 'success')
    assert.equal(oauthQuotaTone(80), 'warning')
    assert.equal(oauthQuotaTone(100), 'danger')
  })

  it('credits 与紧凑摘要', () => {
    assert.equal(oauthQuotaCreditsLabel(quota), 'Credits 12.5')
    assert.equal(oauthQuotaCreditsLabel({ ...quota, creditsUnlimited: true }), 'Credits 不限')
    assert.equal(oauthQuotaCreditsLabel({ ...quota, creditsBalance: null }), null)
    assert.equal(oauthQuotaSummary(quota), '5 小时 已用 100% · 7 天 已用 42.5% · Credits 12.5')
    assert.equal(oauthQuotaSummary(null), null)
  })

  it('Antigravity 按模型家族分组展示窗口', () => {
    const grouped = {
      ...quota,
      groups: [
        {
          name: 'Gemini',
          windows: [
            { usedPercent: 0.61, remainingPercent: 99.39, windowSeconds: 18_000, resetsAt: NOW + 4 * 3_600_000 },
            { usedPercent: 8.68, remainingPercent: 91.32, windowSeconds: 604_800, resetsAt: NOW + 3 * 86_400_000 },
          ],
        },
        {
          name: 'Claude and GPT',
          windows: [
            { usedPercent: 0, remainingPercent: 100, windowSeconds: 18_000, resetsAt: null },
          ],
        },
        { name: '空分组', windows: [] },
      ],
    }
    assert.equal(oauthQuotaGroupLabel('Gemini'), 'Gemini')
    assert.equal(oauthQuotaGroupLabel('Claude and GPT'), 'Claude & GPT')
    assert.equal(oauthQuotaGroupLabel('Claude'), 'Claude')
    assert.equal(oauthQuotaGroupLabel('Gemini 4 Argon'), 'Gemini 4 Argon')

    const groups = oauthQuotaGroups(grouped)
    assert.equal(groups.length, 2)
    assert.equal(groups[0].label, 'Gemini')
    assert.deepEqual(groups[0].windows.map((window) => window.label), ['5 小时', '7 天'])
    assert.equal(groups[1].label, 'Claude & GPT')
    assert.deepEqual(oauthQuotaGroups(quota), [])
    assert.deepEqual(oauthQuotaGroups(null), [])
  })

  it('使用率保留一位小数，重置时间按量级展示', () => {
    assert.equal(formatUsedPercent(0), '0')
    assert.equal(formatUsedPercent(0.04), '0.1')
    assert.equal(formatUsedPercent(0.61), '0.6')
    assert.equal(formatUsedPercent(8.68), '8.7')
    assert.equal(formatUsedPercent(42.5), '42.5')
    assert.equal(formatUsedPercent(100), '100')

    assert.equal(formatQuotaReset(NOW + 30_000, NOW), '1 分钟后重置')
    assert.equal(formatQuotaReset(NOW + 2 * 3_600_000, NOW), '2 小时后重置')
    assert.equal(formatQuotaReset(NOW + 49 * 3_600_000, NOW), '3 天后重置')
    assert.equal(formatQuotaReset(NOW - 1, NOW), null)
    assert.equal(formatQuotaReset(null, NOW), null)
  })

  it('额度读取失败时给出可读原因，未知错误码保留原文', () => {
    assert.equal(oauthQuotaErrorLabel(null), null)
    assert.equal(oauthQuotaErrorLabel(''), null)
    assert.equal(oauthQuotaErrorLabel('project_missing'), '未获取到 Antigravity 项目')
    assert.equal(oauthQuotaErrorLabel('quota_read_timeout'), '额度读取超时')
    assert.equal(oauthQuotaErrorLabel('credential_unavailable'), '凭据不可用，请刷新 token')
    assert.equal(oauthQuotaErrorLabel('upstream_429'), '读取失败：upstream_429')
  })

  it('模型授权只列出所关联渠道的模型，保存时去重并支持全部模型', () => {
    const channels = [
      { id: 'a', models: ['gemini-3-pro', 'gemini-3-flash'] },
      { id: 'b', models: ['gemini-3-flash', 'claude-sonnet'] },
      { id: 'c', models: ['gpt-5'] },
    ]
    assert.deepEqual(availableOAuthModels(channels, ['a', 'b']), ['claude-sonnet', 'gemini-3-flash', 'gemini-3-pro'])
    assert.deepEqual(availableOAuthModels(channels, []), [])
    // 账号目录优先于渠道模型；未同步时才回落到渠道模型，已授权但目录暂缺的模型保留可见。
    assert.deepEqual(
      oauthAccountModelCatalog({ modelCatalog: ['gemini-3-flash'] }, ['gpt-5']),
      ['gemini-3-flash'],
    )
    assert.deepEqual(oauthAccountModelCatalog({ modelCatalog: null }, ['gpt-5']), ['gpt-5'])
    assert.deepEqual(
      oauthAccountModelOptions(
        { models: ['gemini-3-pro'], modelCatalog: ['gemini-3-flash'] },
        ['gpt-5'],
      ),
      ['gemini-3-flash', 'gemini-3-pro'],
    )
    assert.deepEqual(
      oauthAccountModelOptions({ models: [], modelCatalog: null }, ['gpt-5']),
      ['gpt-5'],
    )
    assert.deepEqual(buildOAuthModels(true, ['gemini-3-pro'], 'gpt-5'), [])
    assert.deepEqual(buildOAuthModels(false, ['gemini-3-pro'], 'gpt-5, gemini-3-pro\n claude-sonnet '), [
      'claude-sonnet',
      'gemini-3-pro',
      'gpt-5',
    ])
    assert.deepEqual(buildOAuthModels(false, [], ''), [])
  })

  it('映射增量区分模式和来源，auto/upstream省略canonical，manual trim 1..200', () => {
    const automatic = { upstreamModel: 'm', publicModelId: 'vendor/m', mode: 'auto', canonicalModelId: 'vendor/m', automaticCanonicalModelId: 'vendor/m', mappingSource: null }
    const preserved = { ...automatic, mode: 'manual', publicModelId: 'legacy/m', canonicalModelId: 'legacy/m', mappingSource: 'models_dev' }
    assert.deepEqual(oauthMappingDraft(preserved), { mode: 'manual', canonicalModelId: 'legacy/m' })
    assert.deepEqual(oauthMappingDraft({ ...automatic, mode: 'upstream', publicModelId: 'm', canonicalModelId: null, mappingSource: 'models_dev' }), { mode: 'upstream', canonicalModelId: 'm' })
    assert.deepEqual(oauthMappingDraft(automatic), { mode: 'auto', canonicalModelId: 'vendor/m' })
    assert.equal(oauthMappingDraftEquals({ mode: 'manual', canonicalModelId: 'vendor/m' }, oauthMappingDraft(automatic)), false)
    assert.equal(oauthMappingDraftEquals({ mode: 'manual', canonicalModelId: ' vendor/m ' }, { mode: 'manual', canonicalModelId: 'vendor/m' }), true)
    assert.equal(oauthMappingDraftEquals({ mode: 'auto', canonicalModelId: 'old' }, { mode: 'auto', canonicalModelId: 'new' }), true)
    const drafts = { m: { mode: 'manual', canonicalModelId: ' vendor/m ' }, a: { mode: 'auto', canonicalModelId: 'ignore' }, u: { mode: 'upstream', canonicalModelId: 'ignore' }, unchanged: { mode: 'manual', canonicalModelId: 'same' } }
    assert.deepEqual(buildOAuthMappingChanges(drafts, new Set(['u', 'm', 'a'])), [
      { upstreamModel: 'a', mode: 'auto' }, { upstreamModel: 'm', mode: 'manual', canonicalModelId: 'vendor/m' }, { upstreamModel: 'u', mode: 'upstream' },
    ])
    assert.deepEqual(buildOAuthMappingChanges(drafts, []), [])
    for (const value of ['', '  ', 'x'.repeat(201)]) assert.throws(() => buildOAuthMappingChanges({ m: { mode: 'manual', canonicalModelId: value } }, ['m']), /1\.\.200/)
    assert.equal(buildOAuthMappingChanges({ m: { mode: 'manual', canonicalModelId: 'x'.repeat(200) } }, ['m'])[0].canonicalModelId.length, 200)
  })

  it('模型选择器支持搜索过滤，目录同步只对 Code Assist 提供方开放', () => {
    const models = [
      'claude-opus-5-5-high',
      'gemini-3.8-flash-high',
      'gemini-4-argon-high',
      'gpt-oss-120b-medium',
    ]
    assert.deepEqual(filterOAuthModels(models, ''), models)
    assert.deepEqual(filterOAuthModels(models, '  '), models)
    assert.deepEqual(filterOAuthModels(models, '  GEMINI '), [
      'gemini-3.8-flash-high',
      'gemini-4-argon-high',
    ])
    assert.deepEqual(filterOAuthModels(models, 'claude'), ['claude-opus-5-5-high'])
    assert.deepEqual(filterOAuthModels(models, 'no-match'), [])
    assert.equal(oauthSupportsModelCatalog('antigravity'), true)
    assert.equal(oauthSupportsModelCatalog('chatgpt'), true)
    assert.equal(oauthSupportsModelCatalog('custom'), false)
    // 目录按账号读取：停用账号仍可用自己的凭据同步，待重新授权则不行。
    assert.equal(oauthCanSyncCatalog({ authState: 'ACTIVE' }), true)
    assert.equal(oauthCanSyncCatalog({ authState: 'REAUTH_REQUIRED' }), false)
  })

  it('连通性测试的协议与模型来自官方端点渠道和账号授权', () => {
    const channels = [
      { id: 'provider', models: ['gemini-3-pro', 'gemini-3-flash', 'claude-sonnet'] },
      { id: 'other', models: ['gpt-5'] },
    ]
    assert.deepEqual(oauthProviderProtocols('antigravity'), ['gemini'])
    assert.deepEqual(oauthProviderProtocols('chatgpt'), ['responses'])
    assert.deepEqual(oauthProviderProtocols('custom'), [])
    assert.deepEqual(
      oauthTestModels({ models: [], channelIds: ['provider'] }, channels),
      ['claude-sonnet', 'gemini-3-flash', 'gemini-3-pro'],
    )
    assert.deepEqual(
      oauthTestModels({ models: ['gemini-3-pro'], channelIds: ['provider'] }, channels),
      ['gemini-3-pro'],
    )
    assert.deepEqual(oauthTestModels({ models: [], channelIds: [] }, channels), [])
    // 已同步目录的账号只用自己的目录，不同账号不共享模型集合。
    assert.deepEqual(
      oauthTestModels(
        { models: [], channelIds: ['provider'], modelCatalog: ['gemini-3-flash'] },
        channels,
      ),
      ['gemini-3-flash'],
    )
    assert.deepEqual(
      oauthTestModels(
        { models: ['gemini-3-pro'], channelIds: ['provider'], modelCatalog: ['gemini-3-flash', 'gemini-3-pro'] },
        channels,
      ),
      ['gemini-3-pro'],
    )
  })

  for (const authMethod of ['oauth', 'agy']) {
    it(authMethod + ' 连通性测试只显示当前账号目录与授权的交集', () => {
      const channels = [{ id: 'provider', models: ['legacy-model', 'other-account-model'] }]
      const account = {
        authMethod, models: ['legacy-model', 'catalog-allowed'], channelIds: ['provider'],
        modelCatalog: ['catalog-allowed', 'catalog-unauthorized'],
      }
      assert.deepEqual(oauthTestModels(account, channels), ['catalog-allowed'])
      assert.deepEqual(oauthTestModels({ ...account, models: [] }, channels), ['catalog-allowed', 'catalog-unauthorized'])
      assert.deepEqual(oauthTestModels({ ...account, models: ['legacy-model'] }, channels), [])
      assert.deepEqual(oauthTestModels({ ...account, modelCatalog: [] }, channels), [])
      assert.deepEqual(
        oauthTestModels({ ...account, modelCatalog: null }, channels),
        authMethod === 'agy' ? [] : ['legacy-model'],
      )
      assert.deepEqual(
        oauthTestModels({ ...account, models: [], modelCatalog: null }, channels),
        authMethod === 'agy' ? [] : ['legacy-model', 'other-account-model'],
      )
    })
  }

  it('项目发现失败只把开通列为可能的处理步骤', () => {
    assert.equal(oauthQuotaErrorHint(null), null)
    assert.equal(oauthQuotaErrorHint('quota_read_timeout'), null)
    assert.match(oauthQuotaErrorHint('project_missing'), /若账号尚未开通/)
    assert.match(oauthQuotaErrorHint('project_missing'), /Antigravity 应用/)
  })

  it('浏览器登录回调只接受带 code 或 error 的地址', () => {
    assert.equal(oauthLoginCallbackError(''), '请粘贴浏览器最终停留的地址')
    assert.equal(oauthLoginCallbackError('   '), '请粘贴浏览器最终停留的地址')
    assert.match(oauthLoginCallbackError('http://localhost:1455/auth/callback'), /缺少 code/)
    assert.equal(
      oauthLoginCallbackError('http://localhost:1455/auth/callback?code=abc&state=xyz'),
      null,
    )
    assert.equal(oauthLoginCallbackError('?code=abc&state=xyz'), null)
    assert.equal(oauthLoginCallbackError('code=abc'), null)
    assert.equal(
      oauthLoginCallbackError('http://localhost:1455/auth/callback?error=access_denied&state=xyz'),
      null,
    )
    assert.match(oauthLoginCallbackError('https://example.com/auth/callback'), /缺少 code/)
  })

  it('额度拦截只在后端给出未过期的恢复时间时生效', () => {
    assert.equal(isOAuthQuotaBlocked({ runtime: { quotaBlockedUntil: NOW + 60_000 } }, NOW), true)
    assert.equal(isOAuthQuotaBlocked({ runtime: { quotaBlockedUntil: NOW } }, NOW), false)
    assert.equal(isOAuthQuotaBlocked({ runtime: { quotaBlockedUntil: null } }, NOW), false)
    assert.match(
      oauthRuntimeSummary(
        {
          policy: { windowLimit: null, windowSeconds: 10_800, maxConcurrentRequests: 2 },
          runtime: {
            windowUsed: 0,
            cooldownUntil: null,
            consecutiveRateLimits: 0,
            activeRequests: 0,
            quotaBlockedUntil: NOW + 60_000,
          },
        },
        NOW,
      ),
      /额度用尽/,
    )
  })

  it('将订阅档位规范为官方风格徽标', () => {
    assert.deepEqual(oauthAccountPlanBadge('PRO', 'antigravity'), { label: 'Pro', tier: 'pro', title: 'Google AI Pro' })
    assert.deepEqual(oauthAccountPlanBadge('Google AI Pro', 'antigravity'), { label: 'Pro', tier: 'pro', title: 'Google AI Pro' })
    assert.deepEqual(oauthAccountPlanBadge('PRO'), { label: 'Pro', tier: 'pro', title: 'Pro' })
    assert.deepEqual(oauthAccountPlanBadge('ULTRA', 'antigravity'), { label: 'Ultra', tier: 'ultra', title: 'Google AI Ultra' })
    assert.deepEqual(oauthAccountPlanBadge('plus', 'chatgpt'), { label: 'Plus', tier: 'plus', title: 'ChatGPT Plus' })
    assert.deepEqual(oauthAccountPlanBadge('team', 'chatgpt'), { label: 'Team', tier: 'team', title: 'team' })
    assert.deepEqual(oauthAccountPlanBadge('free', 'chatgpt'), { label: 'Free', tier: 'free', title: 'free' })
    assert.deepEqual(oauthAccountPlanBadge('Enterprise Custom'), { label: 'Enterprise Custom', tier: 'other', title: 'Enterprise Custom' })
    assert.equal(oauthAccountPlanBadge(null), null)
    assert.equal(oauthAccountPlanBadge('   '), null)
  })
})
