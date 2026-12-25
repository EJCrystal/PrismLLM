import { onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'
import { subscribeAdminEvents, type AdminEvent } from '../utils/adminEvents'

export function useAdminEvents(enabled: Readonly<Ref<boolean>>, receive: (event: AdminEvent, initialReady: boolean) => void) {
  const connected = ref(false)
  const active = ref(false)
  let stop: (() => void) | undefined
  onMounted(() => {
    active.value = true
    stop = watch(enabled, (value, previous, onCleanup) => {
      connected.value = false
      if (!value) return
      let initial = previous === undefined && !document.hidden
      let subscribing = true
      const unsubscribe = subscribeAdminEvents(event => {
        const initialReady = initial && event.type === 'ready'
        if (initialReady) initial = false
        receive(event, initialReady)
      }, connectedNow => {
        // 订阅时同步给出连接现状，之后的断开（包括握手失败）才意味着需要补刷。
        if (!subscribing && !connectedNow) initial = false
        connected.value = connectedNow
      })
      subscribing = false
      onCleanup(() => {
        unsubscribe()
        connected.value = false
      })
    }, { immediate: true })
  })
  onBeforeUnmount(() => {
    stop?.()
    connected.value = false
    active.value = false
  })
  return { connected, active }
}
