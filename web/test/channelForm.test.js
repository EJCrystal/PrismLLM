import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { buildChannelPayload, buildChannelTogglePayload, canonicalModelSnapshot, channelRoutingHint, channelRoutingStatus, isKeyRoutable, mergeProbedProtocols, modelProtocolSnapshot, normalizeModelProtocolList, normalizeProtocolBaseUrls, parseManualModelIds, pruneModelProtocolsToChannel, removeProbeAddedProtocols, sameProtocolBaseUrls, toggleModelProtocolOverride } from '../src/utils/channelForm'
import { createQuotaDraft } from '../src/utils/channelQuota'

describe('渠道请求透传', () => {
  const base = { name: 'agent', baseUrl: 'https://upstream.example/v1', protocols: ['responses'], enabled: true }
  it('显式开启和关闭都提交，编辑开关不会清除已保存的请求覆盖', () => {
    const requestOverrides = { userAgent: 'stored' }
    for (const requestPassthrough of [true, false]) {
      const payload = buildChannelPayload({ ...base, requestPassthrough, requestOverrides }, ['m1'], {}, {}, [])
      assert.equal(payload.requestPassthrough, requestPassthrough)
      assert.deepEqual(payload.requestOverrides, requestOverrides)
    }
  })
  it('附加白名单支持逗号、换行和去重，清空时显式提交空数组', () => {
    const payload = (requestPassthroughHeadersText, requestPassthrough = true) => buildChannelPayload(
      { ...base, requestPassthrough, requestPassthroughHeadersText }, ['m1'], {}, {}, [],
    )
    assert.deepEqual(payload(' X-Agent-Feature, X-App-Version\r\nx-agent-feature，X-Other ').requestPassthroughHeaders,
      ['x-agent-feature', 'x-app-version', 'x-other'])
    assert.deepEqual(payload(' , \n').requestPassthroughHeaders, [])
    assert.deepEqual(payload('X-Added, x-added', false).requestPassthroughHeaders, ['x-added'])
    assert.deepEqual(payload('', false).requestPassthroughHeaders, [])
    assert.equal('requestPassthroughHeaders' in payload(undefined, false), false)
  })
  it('旧表单和单独启停渠道时省略透传字段', () => {
    assert.equal('requestPassthrough' in buildChannelPayload(base, ['m1'], {}, {}, []), false)
    assert.equal('requestPassthrough' in buildChannelTogglePayload({ ...base, requestPassthrough: true }, false), false)
    assert.equal('requestPassthroughHeaders' in buildChannelPayload(base, ['m1'], {}, {}, []), false)
    assert.equal('requestPassthroughHeaders' in buildChannelTogglePayload({ ...base, requestPassthroughHeaders: ['x-test'] }, false), false)
  })
})

describe('供应商表单中的可选上游额度查询', () => {
  const form = { name: 'provider', baseUrl: 'https://upstream.example/v1', protocols: ['chat_completions'], enabled: true }
  const payload = keys => buildChannelPayload(form, ['model'], {}, {}, keys)

  it('默认不启用，新旧调用方均不发送额度配置', () => {
    const result = payload([{ name: 'default', credential: 'model-key', models: ['model'], quota: createQuotaDraft() }])
    assert.equal('quota' in result.keys[0], false)
    assert.equal('quota' in result, false)
    assert.equal('quota' in payload([{ name: 'legacy', credential: 'model-key' }]).keys[0], false)
  })

  it('创建时将不同密钥的额度配置放进同一个请求，专用令牌不进入 JSON 参数', () => {
    const first = createQuotaDraft()
    Object.assign(first, { providerId: 'new-api', userId: ' 00123 ', credential: ' system-secret ', configText: '{"baseUrl":"https://upstream.example"}' })
    const second = createQuotaDraft()
    second.providerId = 'sub2api'
    const result = payload([
      { name: 'first', credential: 'model-key-1', quota: first },
      { name: 'second', credential: 'model-key-2', quota: second },
    ])
    assert.deepEqual(result.keys[0].quota, {
      providerId: 'new-api', credentialSource: 'DEDICATED', credential: 'system-secret',
      config: { baseUrl: 'https://upstream.example', authMode: 'system', userId: '123' },
    })
    assert.deepEqual(result.keys[1].quota, { providerId: 'sub2api', credentialSource: 'CHANNEL_KEY', config: {} })
    assert.equal(result.keys[0].credential, 'model-key-1')
    assert.equal(JSON.stringify(result.keys[0].quota.config).includes('secret'), false)
    assert.equal('quota' in result, false)
  })

  it('编辑不改额度时不重写旧设置，即使旧插件当前不可用', () => {
    const quota = createQuotaDraft({ providerId: 'unloaded-plugin', config: { custom: true }, credentialSource: 'DEDICATED', credentialSet: true })
    const result = payload([{ id: 'existing', name: 'saved', quota }])
    assert.equal('quota' in result.keys[0], false)
    assert.equal(quota.credential, '')
  })

  it('修改同插件配置时空白保留原专用令牌，可显式替换、清除或禁用', () => {
    const quota = createQuotaDraft({ providerId: 'new-api', config: { authMode: 'system', userId: '123' }, credentialSource: 'DEDICATED', credentialSet: true })
    quota.configText = '{"baseUrl":"https://upstream.example/site"}'
    const key = { id: 'existing', name: 'saved', quota }
    assert.equal('credential' in payload([key]).keys[0].quota, false)
    quota.credential = ' replacement '
    assert.equal(payload([key]).keys[0].quota.credential, 'replacement')
    quota.credential = ''
    quota.clearCredential = true
    assert.equal(payload([key]).keys[0].quota.clearCredential, true)
    quota.providerId = ''
    quota.configText = '{invalid'
    assert.deepEqual(payload([key]).keys[0].quota, { providerId: '', config: {} })
  })

  it('新启用或更换插件时不能把其他插件的已保存凭据当作可用令牌', () => {
    const quota = createQuotaDraft({ providerId: 'sub2api', config: {}, credentialSource: 'DEDICATED', credentialSet: true })
    Object.assign(quota, { providerId: 'new-api', userId: '123' })
    assert.throws(() => payload([{ name: 'changed', quota }]), /系统访问令牌/)
    const fresh = createQuotaDraft()
    Object.assign(fresh, { providerId: 'sub2api', credentialSource: 'DEDICATED' })
    assert.throws(() => payload([{ name: 'new', quota: fresh }]), /专用查询凭据/)
  })

  it('启用额度查询后拒绝无效 JSON、用户 ID 和冲突的凭据操作', () => {
    const quota = createQuotaDraft()
    quota.providerId = 'new-api'
    quota.credential = 'token'
    const key = { name: 'invalid', quota }
    assert.throws(() => payload([key]), /用户 ID/)
    quota.userId = '123'
    quota.configText = '[]'
    assert.throws(() => payload([key]), /JSON 对象/)
    quota.configText = '{}'
    quota.clearCredential = true
    assert.throws(() => payload([key]), /同时/)
  })
})

describe('定时同步上游模型', () => {
  it('保存新密钥的同步开关时不要求预填目录，也不改写其他密钥的选择', () => {
    const form = { name: 'upstream', baseUrl: 'https://upstream.example/v1', protocols: ['chat_completions'], enabled: true }
    const payload = buildChannelPayload(form, ['pinned'], {}, {}, [
      { name: 'follow', credential: 'sync-credential', autoSyncModels: true, models: [] },
      { id: 'manual', name: 'manual', models: ['pinned'] },
    ])
    assert.equal(payload.keys[0].autoSyncModels, true)
    assert.deepEqual(payload.keys[0].models, [])
    assert.equal('autoSyncModels' in payload.keys[1], false)
    assert.deepEqual(payload.keys[1].models, ['pinned'])
    assert.deepEqual(payload.modelMappings.map(mapping => mapping.upstreamModel), ['pinned'])
  })
})

describe('channelForm: 脏状态模型映射快照', () => {
  it('忽略空白映射，保留非空原值并按键排序', () => {
    assert.deepEqual(
      canonicalModelSnapshot({ z: '  mapped-z  ', empty: '', whitespace: '  \t ', a: 'mapped-a' }),
      [['a', 'mapped-a'], ['z', '  mapped-z  ']],
    )
  })

  it('空映射的增删和键插入顺序不影响快照', () => {
    assert.deepEqual(
      canonicalModelSnapshot({ second: 'value-2', first: 'value-1', cleared: '' }),
      canonicalModelSnapshot({ first: 'value-1', second: 'value-2' }),
    )
  })
})

describe('channelForm: 手动添加上游模型', () => {
  it('批量粘贴时忽略空白和重复 ID，保留模型名中的符号与大小写', () => {
    assert.deepEqual(
      parseManualModelIds('  vendor/Model-1:latest\nmodel-2,model-3，model-4;model-5；model-6\tmodel-7  vendor/Model-1:latest  '),
      ['vendor/Model-1:latest', 'model-2', 'model-3', 'model-4', 'model-5', 'model-6', 'model-7'],
    )
  })

  it('拒绝空列表和超过后端长度限制的 ID', () => {
    assert.throws(() => parseManualModelIds(' \n,，;；\t'), /至少一个上游模型 ID/)
    assert.throws(() => parseManualModelIds(`valid-model,${'x'.repeat(201)}`), /不能超过 200 个字符/)
    assert.deepEqual(parseManualModelIds('x'.repeat(200)), ['x'.repeat(200)])
  })

  it('无需上游发现结果即可保存手动模型及对外 ID 映射', () => {
    const models = parseManualModelIds('vendor/model-1,model-2,vendor/model-1')
    const payload = buildChannelPayload(
      { name: 'manual-channel', baseUrl: 'https://example.com/v1', protocols: ['chat_completions'], enabled: true },
      models,
      { 'vendor/model-1': 'public-model' },
      {},
      [{ name: '默认密钥', credential: 'secret', models }],
    )

    assert.deepEqual(payload.keys[0].models, ['vendor/model-1', 'model-2'])
    assert.deepEqual(payload.modelMappings, [
      { upstreamModel: 'vendor/model-1', canonicalModelId: 'public-model', mappingSource: 'manual', protocols: [] },
      { upstreamModel: 'model-2', canonicalModelId: null, mappingSource: null, protocols: [] },
    ])
  })
})

describe('channelForm: 渠道保存请求体', () => {
  const baseForm = {
    name: ' deepseek ',
    baseUrl: ' https://example.com/v1 ',
    credential: '',
    authType: 'anthropic',
    protocols: ['chat_completions', 'responses'],
    enabled: true,
  }

  it('基础字段正确序列化', () => {
    const payload = buildChannelPayload(baseForm, ['deepseek-v4.1-flash'], {})

    assert.equal(payload.name, 'deepseek')
    assert.equal(payload.baseUrl, 'https://example.com/v1')
    assert.equal(payload.credential, null)
    assert.deepEqual(payload.protocols, ['chat_completions', 'responses'])
    assert.equal(payload.authType, 'anthropic')
  })

  it('按协议基础地址覆盖会去除空白并忽略空值，未配置时发送空对象', () => {
    assert.deepEqual(normalizeProtocolBaseUrls({
      gemini: ' https://anyrouter.top/v1beta ',
      messages: '   ',
    }), { gemini: 'https://anyrouter.top/v1beta' })
    const payload = buildChannelPayload({
      ...baseForm,
      protocolBaseUrls: { gemini: ' https://anyrouter.top/v1beta ', messages: '  ' },
    }, [], {})
    assert.deepEqual(payload.protocolBaseUrls, { gemini: 'https://anyrouter.top/v1beta' })
    assert.deepEqual(buildChannelPayload(baseForm, [], {}).protocolBaseUrls, {})
  })

  it('比较协议基础地址时忽略键顺序和空白', () => {
    assert.equal(sameProtocolBaseUrls(
      { gemini: ' https://anyrouter.top/v1beta ', messages: 'https://anyrouter.top' },
      { messages: 'https://anyrouter.top', gemini: 'https://anyrouter.top/v1beta' },
    ), true)
    assert.equal(sameProtocolBaseUrls(
      { gemini: 'https://anyrouter.top/v1beta' },
      { gemini: 'https://anyrouter.top/v1' },
    ), false)
  })

  it('正确生成规范 ID 映射和映射来源', () => {
    const payload = buildChannelPayload(
      baseForm,
      ['deepseek-v4.1-flash', 'qwen3.8-flash'],
      { 'deepseek-v4.1-flash': ' deepseek-flash ' },
    )

    assert.deepEqual(payload.modelMappings, [
      {
        upstreamModel: 'deepseek-v4.1-flash',
        canonicalModelId: 'deepseek-flash',
        mappingSource: 'manual',
        protocols: [],
      },
      {
        upstreamModel: 'qwen3.8-flash',
        canonicalModelId: null,
        mappingSource: null,
        protocols: [],
      },
    ])
  })

  it('允许多个上游模型映射为同一个对外 ID', () => {
    const payload = buildChannelPayload(
      baseForm,
      ['deepseek-flash', 'deepseek-v4.1-flash'],
      {
        'deepseek-flash': 'deepseek-flash',
        'deepseek-v4.1-flash': 'deepseek-flash',
      },
    )

    assert.deepEqual(payload.modelMappings, [
      {
        upstreamModel: 'deepseek-flash',
        canonicalModelId: 'deepseek-flash',
        mappingSource: 'manual',
        protocols: [],
      },
      {
        upstreamModel: 'deepseek-v4.1-flash',
        canonicalModelId: 'deepseek-flash',
        mappingSource: 'manual',
        protocols: [],
      },
    ])
  })

  it('提交渠道和密钥时不再发送已淘汰的路由字段', () => {
    const result = buildChannelPayload(
      { ...baseForm, priority: 7, tags: ['prod'] }, [], {}, {},
      [{ name: 'primary', credential: 'secret', priority: 1, weight: 10, models: ['m1'] }],
    )
    assert.equal('priority' in result, false)
    assert.equal('tags' in result, false)
    assert.equal('priority' in result.keys[0], false)
    assert.equal('weight' in result.keys[0], false)
  })

  it('显式空密钥池保留空数组，只有省略密钥池才使用旧版单凭据', () => {
    const form = { ...baseForm, credential: 'legacy' }
    assert.equal(buildChannelPayload(form, [], {}).credential, 'legacy')
    const empty = buildChannelPayload(form, [], {}, {}, [])
    assert.deepEqual(empty.keys, [])
    assert.equal(empty.credential, null)
  })

  it('行内启停只发送目标状态和读取时的版本', () => {
    const channel = {
      modelMappingRevision: 6,
      name: 'anthropic',
      baseUrl: 'https://api.anthropic.com/v1',
      authType: 'anthropic',
      protocols: ['messages', 'chat_completions', 'responses'],
      enabled: true,
    }

    assert.deepEqual(buildChannelTogglePayload(channel, false), { enabled: false, expectedModelMappingRevision: 6 })
  })

  it('启停渠道时不重写按协议基础地址，避免旧列表覆盖服务端配置', () => {
    const channel = {
      name: 'anyrouter',
      baseUrl: 'https://anyrouter.top/v1',
      authType: 'bearer',
      protocolAuthTypes: {},
      protocolBaseUrls: { gemini: 'https://anyrouter.top/v1beta' },
      protocols: ['chat_completions', 'gemini'],
      enabled: true,
    }
    assert.equal('protocolBaseUrls' in buildChannelTogglePayload(channel, false), false)
  })

  it('探测协议时保留已有优先级并追加新协议', () => {
    assert.deepEqual(
      mergeProbedProtocols(['messages', 'chat_completions'], ['chat_completions', 'responses', 'messages']),
      ['messages', 'chat_completions', 'responses'],
    )
    assert.deepEqual(mergeProbedProtocols([], ['chat_completions', 'responses']), ['chat_completions', 'responses'])
  })

  it('鉴权设置变化时只撤销协议探测新增的协议', () => {
    const manuallySelected = ['messages', 'chat_completions']
    const supported = ['chat_completions', 'responses', 'messages']
    const selected = mergeProbedProtocols(manuallySelected, supported)
    const probeAdded = supported.filter((protocol) => !manuallySelected.includes(protocol))

    assert.deepEqual(selected, ['messages', 'chat_completions', 'responses'])
    assert.deepEqual(removeProbeAddedProtocols(selected, probeAdded), manuallySelected)
    assert.deepEqual(removeProbeAddedProtocols(['messages', 'responses'], []), ['messages', 'responses'])
  })

  it('未修改的映射保留原 mappingSource', () => {
    const payload = buildChannelPayload(
      baseForm,
      ['deepseek-v4.1-flash'],
      { 'deepseek-v4.1-flash': 'deepseek-flash' },
      {
        'deepseek-v4.1-flash': {
          canonicalModelId: 'deepseek-flash',
          mappingSource: 'models_dev',
        },
      },
    )

    assert.equal(payload.modelMappings[0].mappingSource, 'models_dev')
  })

  it('修改映射后标记为 manual', () => {
    const payload = buildChannelPayload(
      baseForm,
      ['deepseek-v4.1-flash'],
      { 'deepseek-v4.1-flash': 'deepseek-flash-v2' },
      {
        'deepseek-v4.1-flash': {
          canonicalModelId: 'deepseek-flash',
          mappingSource: 'models_dev',
        },
      },
    )

    assert.equal(payload.modelMappings[0].mappingSource, 'manual')
  })

  it('提交密钥池时不发送旧版单凭据', () => {
    const payload = buildChannelPayload(
      { ...baseForm, credential: 'legacy-secret' },
      ['m1', 'm2'],
      {},
      {},
      [
        { id: 'key-1', name: ' primary ', credential: '', state: 'ACTIVE', models: ['m1', 'm1'] },
        { name: 'backup', credential: ' secret ', state: 'MANUAL_DISABLED', models: ['m2'] },
      ],
    )

    assert.deepEqual(payload.keys, [
      {
        id: 'key-1', name: 'primary', credential: null, state: 'ACTIVE', models: ['m1'],
        rateLimit: { enabled: false, requestsPerMinute: null, maxConcurrentRequests: null, dailyRequestLimit: null, dailyTokenLimit: null, dailyUsdLimit: null, dailyResetTimezone: 'UTC', dailyResetTime: '00:00' },
      },
      {
        id: null, name: 'backup', credential: 'secret', state: 'MANUAL_DISABLED', models: ['m2'],
        rateLimit: { enabled: false, requestsPerMinute: null, maxConcurrentRequests: null, dailyRequestLimit: null, dailyTokenLimit: null, dailyUsdLimit: null, dailyResetTimezone: 'UTC', dailyResetTime: '00:00' },
      },
    ])
  })

  it('多密钥模式下不提交顶层凭据，避免与 keys 互斥校验冲突', () => {
    const payload = buildChannelPayload(
      { ...baseForm, credential: 'legacy-secret' },
      ['m1'],
      {},
      {},
      [{ name: 'primary', credential: 'secret', state: 'ACTIVE', models: ['m1'] }],
    )
    assert.equal(payload.credential, null)
    assert.deepEqual(payload.keys.map((key) => key.name), ['primary'])
  })

  it('编辑已保存的密钥携带状态版本，避免覆盖同时发生的自动禁用', () => {
    const payload = buildChannelPayload(baseForm, ['m1'], {}, {}, [
      { id: 'key-1', stateVersion: 0, name: 'primary', state: 'MANUAL_DISABLED', models: ['m1'] },
    ])
    assert.equal(payload.keys[0].stateVersion, 0)
    assert.equal(payload.keys[0].state, 'MANUAL_DISABLED')
    assert.equal(payload.keys[0].credential, null)
    assert.deepEqual(payload.keys[0].rateLimit, {
      enabled: false,
      requestsPerMinute: null,
      maxConcurrentRequests: null,
      dailyRequestLimit: null,
      dailyTokenLimit: null,
      dailyUsdLimit: null,
      dailyResetTimezone: 'UTC',
      dailyResetTime: '00:00',
    })
  })

  it('提交渠道密钥的 RPM 和最大并发规则', () => {
    const payload = buildChannelPayload(baseForm, ['m1'], {}, {}, [
      {
        id: 'key-1',
        name: 'primary',
        credential: '',
        state: 'ACTIVE',
        models: ['m1'],
        rateLimit: { enabled: true, requestsPerMinute: 60, maxConcurrentRequests: 3, dailyRequestLimit: null, dailyTokenLimit: null, dailyUsdLimit: null, dailyResetTimezone: 'UTC', dailyResetTime: '00:00' },
      },
    ])

    assert.deepEqual(payload.keys[0].rateLimit, {
      enabled: true,
      requestsPerMinute: 60,
      maxConcurrentRequests: 3,
      dailyRequestLimit: null,
      dailyTokenLimit: null,
      dailyUsdLimit: null,
      dailyResetTimezone: 'UTC',
      dailyResetTime: '00:00',
    })
  })

  it('新建密钥提交 AUTO_* 状态被拒，已有未修改自动停用密钥省略 state', () => {
    assert.throws(
      () => buildChannelPayload(baseForm, ['m1'], {}, {}, [
        { name: 'new-key', state: 'AUTO_TEMPORARY', models: ['m1'] },
      ]),
      /ACTIVE 或 MANUAL_DISABLED/,
    )
    assert.throws(
      () => buildChannelPayload(baseForm, ['m1'], {}, {}, [
        { name: 'new-key', state: 'AUTO_PERMANENT', models: ['m1'] },
      ]),
      /ACTIVE 或 MANUAL_DISABLED/,
    )

    const payload = buildChannelPayload(baseForm, ['m1'], {}, {}, [
      { id: 'key-1', name: 'recovered', state: 'ACTIVE', models: ['m1'] },
      { id: 'key-2', name: 'still-temp', state: 'AUTO_TEMPORARY', models: ['m1'] },
      { id: 'key-3', name: 'still-perm', state: 'AUTO_PERMANENT', models: ['m1'] },
    ])
    assert.equal(payload.keys[0].state, 'ACTIVE')
    assert.equal(payload.keys[1].state, undefined)
    assert.equal('state' in payload.keys[1], false)
    assert.equal(payload.keys[2].state, undefined)
    assert.equal('state' in payload.keys[2], false)
  })

  it('isKeyRoutable 判断密钥可路由性与临时到期边界', () => {
    const now = 1000
    assert.equal(isKeyRoutable({ state: 'ACTIVE' }, now), true)
    assert.equal(isKeyRoutable({ state: 'MANUAL_DISABLED' }, now), false)
    assert.equal(isKeyRoutable({ state: 'AUTO_PERMANENT' }, now), false)
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 1001 }, now), false)
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 1000 }, now), true)
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 999 }, now), true)
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: null }, now), false)
    assert.equal(isKeyRoutable(null, now), false)
  })

  it('isKeyRoutable 在探测租约未结束时仍视为不可路由', () => {
    const now = 1000
    // 停用已到期，但探测租约尚未结束：后端仍不会选择这条密钥。
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 999, probeUntil: 1001 }, now), false)
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 999, probeUntil: 1000 }, now), true)
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 999, probeUntil: 999 }, now), true)
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 999, probeUntil: null }, now), true)
    // 停用尚未到期时租约不改变结论。
    assert.equal(isKeyRoutable({ state: 'AUTO_TEMPORARY', autoDisableUntil: 1001, probeUntil: 1001 }, now), false)
  })

  it('channelRoutingStatus 区分停用、密钥全部停用与正常启用', () => {
    const now = 1000
    assert.equal(channelRoutingStatus({ enabled: false, keys: [{ state: 'ACTIVE' }] }, now), 'DISABLED')
    assert.equal(channelRoutingStatus({ enabled: true, keys: [{ state: 'ACTIVE' }] }, now), 'ACTIVE')
    assert.equal(channelRoutingStatus({ enabled: true, keys: [{ state: 'MANUAL_DISABLED' }, { state: 'AUTO_PERMANENT' }] }, now), 'NO_ROUTABLE_KEYS')
    assert.equal(channelRoutingStatus({ enabled: true, keys: [{ state: 'AUTO_TEMPORARY', autoDisableUntil: 1000 }] }, now), 'ACTIVE')
    assert.equal(channelRoutingStatus({ enabled: true, keys: [{ state: 'AUTO_TEMPORARY', autoDisableUntil: 1001 }] }, now), 'NO_ROUTABLE_KEYS')
    assert.equal(channelRoutingStatus({ enabled: true, keys: [{ state: 'AUTO_TEMPORARY', autoDisableUntil: 999 }] }, now), 'ACTIVE')
    // 停用到期但探测租约未结束：后端不会路由，管理台也必须展示为无可用密钥。
    assert.equal(channelRoutingStatus({ enabled: true, keys: [{ state: 'AUTO_TEMPORARY', autoDisableUntil: 999, probeUntil: 1001 }] }, now), 'NO_ROUTABLE_KEYS')
    // 订阅账号不随渠道列表返回：零密钥渠道可能由账号支撑，不能据此判为不可用。
    assert.equal(channelRoutingStatus({ enabled: true, keys: [] }, now), 'NO_ROUTABLE_KEYS')
    assert.equal(channelRoutingStatus({ enabled: true }, now), 'NO_ROUTABLE_KEYS')
    assert.equal(channelRoutingStatus(null, now), 'DISABLED')
  })

  it('channelRoutingHint 区分未配置密钥与全部停用', () => {
    assert.equal(channelRoutingHint({ enabled: true, keys: [{ state: 'ACTIVE' }] }), '')
    assert.equal(channelRoutingHint({ enabled: false, keys: [] }), '')
    assert.equal(channelRoutingHint({ enabled: true, keys: [] }), '未配置密钥')
    assert.equal(channelRoutingHint({ enabled: true, keys: [{ state: 'MANUAL_DISABLED' }] }), '密钥全部停用')
  })

  it('模型级协议覆盖工具按渠道顺序归一化、切换与裁剪', () => {
    const channelProtocols = ['chat_completions', 'responses', 'gemini']
    assert.equal(normalizeModelProtocolList(null, channelProtocols), null)
    assert.equal(normalizeModelProtocolList([], channelProtocols), null)
    assert.deepEqual(
      normalizeModelProtocolList(['gemini', 'messages', 'chat_completions', 'gemini'], channelProtocols),
      ['gemini', 'chat_completions'],
    )
    assert.equal(normalizeModelProtocolList(['messages'], channelProtocols), null)

    assert.deepEqual(toggleModelProtocolOverride(undefined, 'gemini', channelProtocols), ['gemini'])
    assert.deepEqual(
      toggleModelProtocolOverride(['gemini'], 'chat_completions', channelProtocols),
      ['gemini', 'chat_completions'],
    )
    assert.deepEqual(toggleModelProtocolOverride(['chat_completions', 'gemini'], 'chat_completions', channelProtocols), ['gemini'])
    assert.equal(toggleModelProtocolOverride(['gemini'], 'gemini', channelProtocols), null)

    const overrides = {
      'gemini-4-neon': ['gemini'],
      'hybrid-model': ['chat_completions', 'gemini'],
    }
    const result = pruneModelProtocolsToChannel(overrides, ['chat_completions'])
    assert.deepEqual(result, { prunedCount: 1, resetCount: 1 })
    assert.equal('gemini-4-neon' in overrides, false)
    assert.deepEqual(overrides['hybrid-model'], ['chat_completions'])

    const orderedOverrides = { 'ordered-model': ['gemini', 'chat_completions'] }
    assert.deepEqual(
      pruneModelProtocolsToChannel(orderedOverrides, channelProtocols),
      { prunedCount: 0, resetCount: 0 },
    )
    assert.deepEqual(orderedOverrides['ordered-model'], ['gemini', 'chat_completions'])

    assert.deepEqual(
      modelProtocolSnapshot(
        { 'gpt-5': ['gemini', 'chat_completions'], 'orphan-model': ['gemini'] },
        ['gpt-5'],
        channelProtocols,
      ),
      [['gpt-5', ['gemini', 'chat_completions']]],
    )
  })

  it('buildChannelPayload 提交每个模型的协议覆盖，继承模型提交空数组', () => {
    const payload = buildChannelPayload(
      {
        name: 'AnyRouter',
        baseUrl: 'https://anyrouter.top/v1',
        protocolBaseUrls: { gemini: 'https://anyrouter.top/v1beta' },
        protocols: ['chat_completions', 'gemini'],
        enabled: true,
      },
      ['gemini-4-neon', 'gpt-5'],
      {},
      {},
      [{ name: '默认密钥', credential: 'sk-test', models: ['gemini-4-neon', 'gpt-5'] }],
      { 'gemini-4-neon': ['gemini', 'messages'] },
    )
    assert.deepEqual(payload.modelMappings, [
      { upstreamModel: 'gemini-4-neon', canonicalModelId: null, mappingSource: null, protocols: ['gemini'] },
      { upstreamModel: 'gpt-5', canonicalModelId: null, mappingSource: null, protocols: [] },
    ])
  })
})
