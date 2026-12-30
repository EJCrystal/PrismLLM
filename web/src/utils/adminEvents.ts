import { api } from '../api'
import { ref } from 'vue'
import type { RuntimeOccupancy } from '../types/api'

export type AdminEvent =
  | { type: 'ready'; providerVersion?: string }
  | { type: 'providers' | 'request-logs' | 'routing' }
  | { type: 'occupancy'; occupancy: RuntimeOccupancy }

interface Subscriber {
  event: (event: AdminEvent) => void
  connection: (connected: boolean) => void
}

const subscribers = new Set<Subscriber>()
export const adminConnection = ref<'idle' | 'connecting' | 'connected'>('idle')
let source: EventSource | null = null
let connected = false
let blocked = false
let watchdog: ReturnType<typeof setTimeout> | undefined
let lastSessionCheck = 0

function updateConnection(value: boolean): void {
  connected = value
  adminConnection.value = value ? 'connected' : subscribers.size ? 'connecting' : 'idle'
  for (const subscriber of subscribers) subscriber.connection(value)
}

function closeConnection(): void {
  clearTimeout(watchdog)
  const connection = source
  source = null
  connection?.close()
  updateConnection(false)
}

function publish(event: AdminEvent): void {
  for (const subscriber of subscribers) subscriber.event(event)
}

function startConnection(): void {
  if (source && typeof EventSource !== 'undefined' && typeof EventSource.CLOSED === 'number' && source.readyState === EventSource.CLOSED) {
    closeConnection()
  }
  if (source || blocked || !subscribers.size || document.hidden || typeof EventSource === 'undefined') return
  const connection = new EventSource('/admin/api/events', { withCredentials: true })
  adminConnection.value = 'connecting'
  source = connection
  const alive = () => {
    clearTimeout(watchdog)
    watchdog = setTimeout(() => {
      closeConnection()
      if (!blocked && subscribers.size > 0 && !document.hidden) startConnection()
    }, 30_000)
  }
  alive()
  for (const type of ['ready', 'providers', 'request-logs', 'routing'] as const) {
    connection.addEventListener(type, event => {
      if (source !== connection) return
      alive()
      if (type !== 'ready') return publish({ type })
      updateConnection(true)
      let version: unknown
      try {
        version = JSON.parse((event as MessageEvent).data)?.providerVersion
      } catch { /* 旧服务或异常帧仍按无版本的握手处理。 */ }
      publish(typeof version === 'string' && version ? { type, providerVersion: version } : { type })
    })
  }
  connection.addEventListener('occupancy', (event) => {
    if (source !== connection) return
    alive()
    try {
      const occupancy: RuntimeOccupancy = JSON.parse((event as MessageEvent).data)
      if (!occupancy || !Number.isFinite(occupancy.sampledAt) || !Array.isArray(occupancy.channels) || !Array.isArray(occupancy.clientKeys)) return
      publish({ type: 'occupancy', occupancy })
    } catch {}
  })
  connection.addEventListener('heartbeat', alive)
  connection.addEventListener('session-expired', () => {
    if (source !== connection) return
    blocked = true
    closeConnection()
    window.dispatchEvent(new CustomEvent('gateway:unauthorized'))
  })
  connection.onerror = () => {
    if (source !== connection) return
    updateConnection(false)
    if (Date.now() - lastSessionCheck >= 10_000) {
      lastSessionCheck = Date.now()
      void api.me().catch(() => {})
    }
  }
}

function visibilityChanged(): void {
  if (document.hidden) closeConnection()
  else startConnection()
}

export function subscribeAdminEvents(event: Subscriber['event'], connection: Subscriber['connection']): () => void {
  const subscriber = { event, connection }
  subscribers.add(subscriber)
  connection(connected)
  if (subscribers.size === 1) {
    blocked = false
    document.addEventListener('visibilitychange', visibilityChanged)
    startConnection()
  } else if (connected) {
    event({ type: 'ready' })
  }
  return () => {
    subscribers.delete(subscriber)
    if (!subscribers.size) {
      document.removeEventListener('visibilitychange', visibilityChanged)
      closeConnection()
      blocked = false
    }
  }
}
