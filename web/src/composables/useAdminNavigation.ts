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
  let position = 0
  let reverting = false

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
    if (reverting || !canLeave()) return
    change(id, state ?? states.get(id) ?? {})
    window.history.pushState({ prismIndex: ++position }, '', current)
  }

  function saveState(id: T, state: ViewState) {
    if (view.value !== id || reverting) return
    states.set(id, state)
    const next = fragment(id, state)
    if (next === current) return
    current = next
    window.history.replaceState({ prismIndex: position }, '', current)
    currentLink.value = window.location.href
  }

  function restore() {
    const hash = window.location?.hash || '#' + home
    const saved = window.history?.state?.prismIndex
    // 浏览器直接修改片段时也会新增一条同文档历史记录。
    const next = Number.isSafeInteger(saved) ? saved : current ? position + 1 : 0
    if (reverting && next === position) {
      reverting = false
      return
    }
    if (current && hash !== current && !canLeave()) {
      // 回到原位置，保留本次后退之前的前进历史。
      reverting = true
      window.history.go(position - next)
      return
    }
    reverting = false
    position = next
    if (saved !== position) window.history?.replaceState({ prismIndex: position }, '')
    if (hash === current) return
    const [name, query] = hash.slice(1).split('?')
    const id = Object.hasOwn(views, name) ? name as T : home
    const params = id === 'logs' || id === 'usage-reports' ? Object.fromEntries(new URLSearchParams(query)) : {}
    change(id, params)
  }

  function reset() {
    states.clear()
    scroll.clear()
    current = ''
    reverting = false
    change(home, {})
    window.history.replaceState({ prismIndex: position }, '', window.location.pathname + window.location.search)
  }

  onMounted(() => {
    restore()
    window.addEventListener('popstate', restore)
  })
  onBeforeUnmount(() => window.removeEventListener('popstate', restore))
  return { view, initialState, currentLink, navigation, selectView, saveState, reset }
}
