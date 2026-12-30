import { ref } from 'vue'
import type { ClientKey, ClientKeyCreated } from '../types/api'
import { revealIssuedSecret } from './secretReveal'

export interface ClientKeyActionsOptions {
  confirmAction: (message: string) => boolean
  rotateRequest: (id: string) => Promise<ClientKeyCreated>
  revokeRequest: (id: string) => Promise<unknown>
  notify: (message: string, type?: string) => void
  reload: () => Promise<void>
  showSecret: (record: ClientKeyCreated, mode: 'rotate') => void
  onMissingSecret: (key: Pick<ClientKey, 'id' | 'name'>) => void
}

export function useClientKeyActions({
  confirmAction,
  rotateRequest,
  revokeRequest,
  notify,
  reload,
  showSecret,
  onMissingSecret,
}: ClientKeyActionsOptions) {
  const pendingKeyId = ref<string | null>(null)
  const pendingAction = ref<'rotate' | 'revoke' | null>(null)

  async function rotate(key: Pick<ClientKey, 'id' | 'revokedAt' | 'name'>): Promise<boolean> {
    if (pendingKeyId.value != null || key.revokedAt != null) return false
    if (!confirmAction('确定轮换调用方密钥「' + key.name + '」？旧密钥会立即失效。')) return false
    pendingKeyId.value = key.id
    pendingAction.value = 'rotate'
    try {
      const revealed = await revealIssuedSecret(rotateRequest(key.id), record => showSecret(record, 'rotate'))
      if (!revealed) onMissingSecret(key)
      // 明文或恢复提示先接管离开保护，刷新列表期间仍用 pendingKeyId 防止重复操作。
      pendingAction.value = null
      if (revealed) notify('调用方密钥已轮换，旧密钥已失效')
      await reload()
      return revealed
    } catch (cause) {
      notify(cause instanceof Error ? cause.message : String(cause), 'error')
      return false
    } finally {
      pendingKeyId.value = null
      pendingAction.value = null
    }
  }

  async function revoke(key: Pick<ClientKey, 'id' | 'revokedAt' | 'name'>): Promise<boolean> {
    if (pendingKeyId.value != null || key.revokedAt != null) return false
    if (!confirmAction('确定永久撤销调用方密钥「' + key.name + '」？撤销后不能重新启用或轮换。')) return false
    pendingKeyId.value = key.id
    pendingAction.value = 'revoke'
    try {
      await revokeRequest(key.id)
      notify('调用方密钥已永久撤销')
      await reload()
      return true
    } catch (cause) {
      notify(cause instanceof Error ? cause.message : String(cause), 'error')
      return false
    } finally {
      pendingKeyId.value = null
      pendingAction.value = null
    }
  }

  return { pendingKeyId, pendingAction, rotate, revoke }
}
