export function errorMessage(cause: unknown): string {
  return cause instanceof Error && cause.message ? cause.message : String(cause)
}

export function cancellationLabel(errorCode?: string | null, statusCode?: number | null, state?: string): string {
  if (errorCode === 'client_disconnect') return '客户端断开'
  if (errorCode === 'client_cancelled' || errorCode === 'responses_cancelled') return '客户端取消'
  if (state === 'cancelled') return '已取消'
  return statusCode === 499 ? '取消或断开' : ''
}
