import { ref } from 'vue'
import { ApiError } from '../types/api'
import type { ClientKeyCreated } from '../types/api'

export type SecretMode = 'create' | 'rotate'

/** 操作已成功但无法展示明文时返回 false。普通请求错误仍由表单处理。 */
export async function revealIssuedSecret(request: Promise<ClientKeyCreated>, reveal: (record: ClientKeyCreated) => void): Promise<boolean> {
  let accepted = false
  try {
    const record = await request
    accepted = true
    if (typeof record?.key !== 'string' || !record.key.trim()) return false
    reveal(record)
    return true
  } catch (cause) {
    // 无效 JSON 可在成功响应解析阶段抛出，此时服务端已经写入。
    if (accepted || (cause instanceof ApiError && cause.status >= 200 && cause.status < 300)) return false
    throw cause
  }
}

export function useSecretReveal() {
  const secret = ref<ClientKeyCreated | null>(null)
  const secretMode = ref<SecretMode>('create')

  function showSecret(record: ClientKeyCreated, mode: SecretMode = 'create'): void {
    secret.value = record
    secretMode.value = mode
  }

  function closeSecret() {
    secret.value = null
    secretMode.value = 'create'
  }

  return { secret, secretMode, showSecret, closeSecret }
}
