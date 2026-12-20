import type { ChannelKeyState } from './api'
import type { ChannelKeyDailyUsage } from './api'
import type { ChannelKeyRateLimitDraft } from '../utils/channelKeyRateLimit'
import type { ChannelQuotaDraft } from '../utils/channelQuota'

export interface KeyModelOption {
  id: string
  name?: string | null
  ownedBy?: string | null
  authorized?: boolean
}

export interface ChannelKeyEditorDraft {
  localId: string
  id: string | null
  name: string
  credential: string
  state: ChannelKeyState
  originalState: ChannelKeyState
  priority: number | string | null
  weight: number | string | null
  stateVersion: number | null
  egressProxyId: string | null
  autoDisableReason: string | null
  autoDisableUntil: number | null
  /** 探测租约到期时间；后端返回，编辑时原样带上，不参与提交。 */
  probeUntil: number | null
  rateLimit: ChannelKeyRateLimitDraft & Record<string, unknown>
  dailyUsage?: ChannelKeyDailyUsage
  quota?: ChannelQuotaDraft
  models: string[]
  autoSyncModels: boolean
  modelsSyncedAt: number | null
  availableModels: KeyModelOption[]
  manualModels: string[]
  showManualModels: boolean
  manualModelsText: string
  manualModelsError: string
  modelsLoading: boolean
  modelsError: string
  modelsRequestId: number
  modelsSourceChanged: boolean
}
