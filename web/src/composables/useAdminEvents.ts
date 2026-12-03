import { onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'
import { subscribeAdminEvents, type AdminEvent } from '../utils/adminEvents'

export function useAdminEvents(enabled: Readonly<Ref<boolean>>, receive: (event: AdminEvent) => void) {
  const connected = ref(false)
  const active = ref(false)
  let stop: (() => void) | undefined
  onMounted(() => {
    active.value = true
    stop = watch(enabled, (value, _previous, onCleanup) => {
      connected.value = false
      if (!value) return
      const unsubscribe = subscribeAdminEvents(receive, (value) => { connected.value = value })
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
