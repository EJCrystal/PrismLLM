export function createChannel(overrides = {}) {
  return {
    id: 'fixture-channel', name: 'Fixture API', baseUrl: 'https://example.invalid/v1',
    authType: 'bearer', protocolAuthTypes: {}, protocols: ['chat_completions'],
    enabled: true, credentialSet: true, createdAt: 1, updatedAt: 1,
    models: ['gpt-5'], modelMappings: [{ upstreamModel: 'gpt-5', canonicalModelId: null, mappingSource: null }],
    priority: 1, keys: [], egressProxies: [], modelMappingRevision: 0,
    requestOverrides: {}, quota: { providerId: '', config: {}, credentialSource: 'CHANNEL_KEY', credentialSet: false },
    keyDisablePolicySet: false, keyDisableMode: 'inherit',
    ...overrides,
  }
}

export function createChannels() {
  return [
    createChannel({ id: 'fixture-first-channel', name: '01 API' }),
    createChannel({ id: 'fixture-second-channel', name: '02 API' }),
    createChannel({ id: 'fixture-secondary-channel', name: 'Fixture API' }),
  ]
}
