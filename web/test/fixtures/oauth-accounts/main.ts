import { installOAuthFixtureFetch } from './fake-fetch.js'

// Install before importing or mounting production components. No App/auth bootstrap.
const mock = installOAuthFixtureFetch(window)
const params = new URLSearchParams(window.location.search)
const scenario = params.get('scenario')
if (scenario === 'quota-create') {
  const fixtureFetch = window.fetch
  window.fetch = async (input, init) => {
    if (String(input) === '/admin/api/quota-providers' && (!init?.method || init.method === 'GET')) {
      return new Response(JSON.stringify([{ id: 'new-api', displayName: 'New API' }, { id: 'sub2api', displayName: 'Sub2API' }]), { headers: { 'Content-Type': 'application/json' } })
    }
    return fixtureFetch(input, init)
  }
}
if (scenario === 'bounded-queue') {
  const channel = mock.fixture.channels.find(channel => channel.kind === 'custom')!
  Object.assign(mock.fixture, {
    occupancy: {
      sampledAt: mock.fixture.now,
      channels: [{ channelId: channel.id, concurrentRequests: 3, waitingRequests: 20, keys: [{ keyId: 'fixture-queue-key', concurrentRequests: 3, waitingRequests: 20 }] }],
      clientKeys: [],
    },
  })
}
if (scenario === 'occupancy-models') {
  const channel = mock.fixture.channels.find(channel => channel.kind === 'custom')!
  channel.keys = [
    { id: 'fixture-key-primary', name: '主密钥', enabled: true, priority: 1, models: channel.models },
    { id: 'fixture-key-backup', name: '备用密钥', enabled: true, priority: 2, models: channel.models },
  ] as typeof channel.keys
  channel.modelMappings = [{ upstreamModel: 'gpt-5', canonicalModelId: 'openai/gpt-5' }] as typeof channel.modelMappings
  const subscription = mock.fixture.channels.find(channel => channel.provider === 'chatgpt')!
  const account = mock.fixture.accounts.find(account => account.provider === 'chatgpt')!
  Object.assign(mock.fixture, {
    occupancy: {
      sampledAt: mock.fixture.now,
      channels: [
        { channelId: channel.id, concurrentRequests: 6, waitingRequests: 2, keys: [
          { keyId: 'fixture-key-primary', concurrentRequests: 5, waitingRequests: 2, models: [{ upstreamModel: 'gpt-5', concurrentRequests: 3 }, { upstreamModel: 'gemini-3-pro', concurrentRequests: 2 }] },
          { keyId: 'fixture-key-backup', concurrentRequests: 1, waitingRequests: 0, models: [{ upstreamModel: 'vendor/very-long-upstream-model-name-for-responsive-layout-verification', concurrentRequests: 1 }] },
        ] },
        { channelId: subscription.id, concurrentRequests: 2, waitingRequests: 0, keys: [{ keyId: account.id, concurrentRequests: 2, models: [{ upstreamModel: 'gpt-5', concurrentRequests: 2 }] }] },
      ],
      clientKeys: [],
    },
  })
}
if (scenario === 'empty-provider') {
  const provider = params.get('provider') || 'chatgpt'
  mock.fixture.accounts = mock.fixture.accounts.filter(account => account.provider !== provider)
  if (params.get('provisioned') !== 'true') mock.fixture.channels = mock.fixture.channels.filter(channel => channel.provider !== provider)
}
if (scenario === 'candidate-failure') mock.fixture.controls.failSuggestions = true
if (scenario === 'mapping-failure') mock.fixture.controls.failMappingReads = 1
if (scenario === 'conflict') mock.fixture.controls.conflictNextSave = true
if (scenario === 'saved-refresh-failure') mock.fixture.controls.failMappingAfterSave = true
if (scenario === 'sync-conflict') mock.fixture.controls.syncConflict = { upstreamModel: 'gemini-3-pro', canonicalModelId: 'other-account/sync-public-id' }
if (scenario === 'unknown') {
  const account = mock.fixture.accounts.find(item => item.id === 'fixture-ag-grouped')
  account.models = ['gemini-3-pro', 'custom-upstream']
}
if (scenario === 'sync-draft') {
  mock.fixture.syncCatalogs['fixture-ag-grouped'] = ['gemini-3-pro', 'gemini-new-sync-fixture']
  mock.fixture.automaticMappings['gemini-3-pro'] = 'google/updated-sync-pro'
}
document.documentElement.dataset.theme = params.get('theme') === 'dark' ? 'dark' : 'light'

const [{ createApp }, { default: FixtureShell }] = await Promise.all([
  import('vue'),
  import('./FixtureShell.vue'),
  import('../../../src/style.css'),
])
createApp(FixtureShell, { fixture: mock.fixture }).mount('#app')
