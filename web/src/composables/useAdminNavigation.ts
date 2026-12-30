import { nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'

export type ViewState = Record<string, string>

function fragment(view: string, state: ViewState) {
  const query = new URLSearchParams(state).toString()
  return '#' + view + (query ? '?' + query : '')
}

/** 筛选仅放在 URL 片段中。每次切页创建历史记录，页内修改只更新当前记录。 */
export function useAdminNavigation<T extends string>(views: Record<T, unknown>, home: T, canLeave: () => boolean, onNavigate: () => void) {
  const view = shallowRef<T>(home)
  const states = new Map<T, ViewState>()
  const initialState = shallowRef<ViewState>({})
  const navigation = ref(0)
  const currentLink = ref('')
  const scroll = new Map<T, number>()
  let current = ''

  function change(id: T, state: ViewState) {
    if (current) scroll.set(view.value, window.scrollY)
    const top = states.has(id) ? scroll.get(id) ?? 0 : 0
    view.value = id
    states.set(id, state)
    initialState.value = state
    current = fragment(id, state)
    currentLink.value = (window.location?.href.split('#')[0] ?? '') + current
    navigation.value++
    onNavigate()
    void nextTick(() => window.scrollTo?.(0, top))
  }

  function selectView(id: T, state?: ViewState) {
    if (id === view.value && !state) {
      onNavigate()
      return
    }
    if (!canLeave()) return
    change(id, state ?? states.get(id) ?? {})
    window.history.pushState(null, '', current)
  }

  function saveState(id: T, state: ViewState) {
    if (view.value !== id) return
    states.set(id, state)
    const next = fragment(id, state)
    if (next === current) return
    current = next
    window.history.replaceState(null, '', current)
    currentLink.value = window.location.href
  }

  function restore() {
    const hash = window.location?.hash || '#' + home
    if (hash === current) return
    if (current && !canLeave()) {
      window.history.pushState(null, '', current)
      return
    }
    const [name, query] = hash.slice(1).split('?')
    const id = Object.hasOwn(views, name) ? name as T : home
    const params = id === 'logs' || id === 'usage-reports' ? Object.fromEntries(new URLSearchParams(query)) : {}
    change(id, params)
  }

  function reset() {
    states.clear()
    scroll.clear()
    current = ''
    change(home, {})
    window.history.replaceState(null, '', window.location.pathname + window.location.search)
  }

  onMounted(() => {
    restore()
    window.addEventListener('popstate', restore)
  })
  onBeforeUnmount(() => window.removeEventListener('popstate', restore))
  return { view, initialState, currentLink, navigation, selectView, saveState, reset }
}
