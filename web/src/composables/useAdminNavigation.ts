import { nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'

export type ViewState = Record<string, string>

// q、requestId、traceId、logId 和密钥标识仅存当前页面内存。链接中只写入通过校验的结构化筛选项。
function sharedFilters(state: ViewState) {
  const filters: ViewState = {}
  function include(key: string, pattern: RegExp) {
    const value = state[key]
    if (value && pattern.test(value)) filters[key] = value
  }
  include('from', /^\d{1,16}$/)
  include('to', /^\d{1,16}$/)
  include('timezoneOffsetMinutes', /^-?\d{1,3}$/)
  include('preset', /^(today|yesterday|last15m|last1h|last24h|last7d|last30d|custom|all)$/)
  include('dimension', /^(clientKey|channel|model|channelKey|protocol|error)$/)
  include('trendMetric', /^(requests|tokens|cost|rate)$/)
  include('outcome', /^(success|recovered|failed|cancelled|other|abnormal)$/)
  include('httpStatus', /^(2xx|4xx_5xx|[1-5]\d{2})$/)
  include('protocol', /^(chat_completions|responses|messages|gemini)$/)
  include('channelId', /^[a-zA-Z0-9_-]{1,36}$/)
  include('failedAttemptChannel', /^[a-zA-Z0-9_-]{1,36}$/)
  include('errorCode', /^[a-zA-Z0-9_.:-]{1,100}$/)
  const modelName = /^[\p{L}\p{N}_.:@/+~-]{1,200}$/u
  include('model', modelName)
  include('upstreamModel', modelName)
  if (filters.failedAttemptChannel) {
    include('attemptModel', modelName)
    include('attemptError', /^[a-zA-Z0-9_.:-]{1,200}$/)
  }
  return filters
}

/** 切页创建历史记录，页内修改只更新当前记录。 */
export function useAdminNavigation<T extends string>(views: Record<T, unknown>, home: T, canLeave: () => boolean, onNavigate: () => void) {
  const view = shallowRef<T>(home)
  const states = new Map<T, ViewState>()
  const localEntries = new Map<number, { fragment: string; state: ViewState }>()
  const initialState = shallowRef<ViewState>({})
  const navigation = ref(0)
  const currentLink = ref('')
  const limitedLink = ref(false)
  const scroll = new Map<T, number>()
  let current = ''
  let position = 0
  let reverting = false

  function remember(id: T, state: ViewState) {
    states.set(id, state)
    const shared = sharedFilters(state)
    const query = new URLSearchParams(shared).toString()
    current = '#' + id + (query ? '?' + query : '')
    const location = window.location
    currentLink.value = (location ? location.origin + location.pathname : '') + current
    limitedLink.value = Object.keys(shared).length !== Object.values(state).filter(Boolean).length
    if (limitedLink.value) localEntries.set(position, { fragment: current, state })
    else localEntries.delete(position)
  }

  function change(id: T, state: ViewState) {
    if (current) scroll.set(view.value, window.scrollY)
    const top = states.has(id) ? scroll.get(id) ?? 0 : 0
    view.value = id
    remember(id, state)
    initialState.value = state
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
    for (const index of localEntries.keys()) {
      if (index > position) localEntries.delete(index)
    }
    position++
    change(id, state ?? states.get(id) ?? {})
    window.history.pushState({ prismIndex: position }, '', current)
  }

  function saveState(id: T, state: ViewState) {
    if (view.value !== id || reverting) return
    const previous = current
    remember(id, state)
    if (previous === current) return
    window.history.replaceState({ prismIndex: position }, '', current)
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
    if (next === position && hash === current) return
    position = next
    const [name, query] = hash.slice(1).split('?')
    const id = Object.hasOwn(views, name) ? name as T : home
    const local = saved === position ? localEntries.get(position) : undefined
    const params = id === 'logs' || id === 'usage-reports' ? sharedFilters(Object.fromEntries(new URLSearchParams(query))) : {}
    change(id, local?.fragment === hash ? local.state : params)
    if (hash !== current || saved !== position) {
      const url = window.location?.hash ? current : undefined
      window.history?.replaceState({ prismIndex: position }, '', url)
    }
  }

  function reset() {
    states.clear()
    localEntries.clear()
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
  return { view, initialState, currentLink, limitedLink, navigation, selectView, saveState, reset }
}
