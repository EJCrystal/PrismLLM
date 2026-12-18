import { watch } from 'vue'
import type { Channel, UpstreamRequestOverrides } from '../types/api'
import { sameProtocolBaseUrls } from './channelForm'
import { normalizeRequestOverrides } from './requestOverrides'

export interface RequestTracker {
  begin: () => number
  invalidate: () => void
  isCurrent: (candidateId: number) => boolean
}

export function createRequestTracker(onInvalidate: () => void = () => {}): RequestTracker {
  let requestId = 0

  return {
    begin() {
      requestId += 1
      return requestId
    },
    invalidate() {
      requestId += 1
      onInvalidate()
    },
    isCurrent(candidateId) {
      return candidateId === requestId
    },
  }
}

export interface ChannelRequestForm {
  baseUrl: string
  credential?: string | null
  authType: string
  protocolAuthTypes?: Record<string, string> | null
  protocolBaseUrls?: Record<string, string> | null
  requestOverrides?: UpstreamRequestOverrides | null
}

/** 变化的输入是否换掉了上游本身：baseUrl 或凭据变了，旧的模型授权不再代表当前上游。 */
export interface ChannelRequestInputsChange {
  upstreamIdentityChanged: boolean
}

export function watchChannelRequestInputs(
  form: ChannelRequestForm,
  {
    modelRequests,
    probeRequests,
    onInputsChanged,
    credentialSource = () => form.credential,
    settingsSource = () => undefined,
    shouldInvalidate = () => true,
  }: {
    modelRequests: Pick<RequestTracker, 'invalidate'>
    probeRequests: Pick<RequestTracker, 'invalidate'>
    onInputsChanged: (change: ChannelRequestInputsChange) => void
    credentialSource?: () => unknown
    settingsSource?: () => unknown
    /** 表单回填等非用户修改场景可返回 false，跳过模型授权与探测结果失效。 */
    shouldInvalidate?: () => boolean
  },
) {
  return watch(
    () => [
      form.baseUrl,
      credentialSource(),
      form.authType,
      JSON.stringify(form.protocolAuthTypes || {}),
      settingsSource(),
      JSON.stringify(form.protocolBaseUrls || {}),
    ],
    (current, previous) => {
      if (!shouldInvalidate()) return
      modelRequests.invalidate()
      probeRequests.invalidate()
      onInputsChanged({
        upstreamIdentityChanged: current[0] !== previous[0] || current[1] !== previous[1] || current[5] !== previous[5],
      })
    },
    { flush: 'sync' },
  )
}

export function hasCredentialDraft(keys: Array<{ credential?: string | null }> | null | undefined): boolean {
  return (keys || []).some((key) => String(key.credential ?? '').trim() !== '')
}

export function canProbeSavedChannel(
  savedChannel: Channel | null | undefined,
  {
    baseUrl,
    credential,
    authType,
    protocolAuthTypes,
    protocolBaseUrls,
    requestOverrides,
  }: {
    baseUrl: string | null | undefined
    credential: string | null | undefined
    authType: string | null | undefined
    protocolAuthTypes?: Record<string, string> | null
    protocolBaseUrls?: Record<string, string> | null
    requestOverrides?: UpstreamRequestOverrides | null
  },
): boolean {
  if (!savedChannel) return false
  if (requestOverrides === null) return false
  return String(baseUrl ?? '').trim() === String(savedChannel.baseUrl ?? '').trim()
    && !String(credential ?? '').trim()
    && authType === (savedChannel.authType || 'bearer')
    && JSON.stringify(protocolAuthTypes || {}) === JSON.stringify(savedChannel.protocolAuthTypes || {})
    && sameProtocolBaseUrls(protocolBaseUrls, savedChannel.protocolBaseUrls)
    && (requestOverrides === undefined || JSON.stringify(normalizeRequestOverrides(requestOverrides))
      === JSON.stringify(normalizeRequestOverrides(savedChannel.requestOverrides)))
}

export function sameProtocolSelection(left: unknown[] | null | undefined, right: unknown[] | null | undefined): boolean {
  if (!Array.isArray(left) || !Array.isArray(right) || left.length !== right.length) return false
  return left.every((protocol) => right.includes(protocol))
}
