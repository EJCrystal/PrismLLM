import { computed, nextTick, onBeforeUnmount, ref, type Ref } from 'vue'
import { api } from '../api'
import type { Channel, RuntimeOccupancy } from '../types/api'
import { useAutoRefresh } from './useAutoRefresh'

export function useChannelOccupancy(automaticRefreshEnabled: Readonly<Ref<boolean>>, realtimeConnected: Readonly<Ref<boolean>>) {
  let disposed = false
  // 实时占用来自单实例内存计数，独立轮询，避免为了几秒级的在途数反复拉取渠道配置。
  const occupancy = ref<RuntimeOccupancy | null>(null)
  const occupancyTarget = ref<Channel | null>(null)
  const occupancyLoading = ref(false)
  const occupancyError = ref('')
  let occupancyTrigger: HTMLElement | null = null
  let occupancyController: AbortController | null = null
  const activeOccupancyRefreshMs = computed(() => automaticRefreshEnabled.value && !realtimeConnected.value ? 5_000 : 0)
  let occupancyRevision = 0
  const occupancyByChannel = computed(() => new Map((occupancy.value?.channels ?? []).map((row) => [row.channelId, row])))

  function channelConcurrent(channelId: string): number {
    return occupancyByChannel.value.get(channelId)?.concurrentRequests ?? 0
  }

  function channelOccupancyLabel(channelId: string): string {
    return `在途 ${channelConcurrent(channelId)}`
  }

  function channelKeyConcurrent(channelId: string | null, keyId: string | null): number {
    if (!channelId || !keyId) return 0
    return occupancyByChannel.value.get(channelId)?.keys.find((key) => key.keyId === keyId)?.concurrentRequests ?? 0
  }

  function channelOccupancyTitle(channel: Channel): string {
    const row = occupancyByChannel.value.get(channel.id)
    if (!row) return `${channel.name}：实时占用暂不可用`
    if (!row.keys.length) return `${channel.name}：当前没有在途请求`
    const detail = row.keys.map((key) => {
      const name = channel.keys.find((item) => item.id === key.keyId)?.name || key.keyId
      return `${name} 在途 ${key.concurrentRequests}`
    })
    return `${channel.name}：当前在途 ${row.concurrentRequests} 个请求（${detail.join('，')}）`
  }

  async function loadOccupancy(): Promise<void> {
    if (occupancyLoading.value || disposed) return
    const request = ++occupancyRevision
    occupancyLoading.value = true
    const controller = new AbortController()
    occupancyController = controller
    const timeout = setTimeout(() => controller.abort(), 10_000)
    try {
      const result = await api.getOccupancy({ signal: controller.signal })
      if (request === occupancyRevision && !disposed) {
        occupancy.value = result
        occupancyError.value = ''
      }
    } catch {
      if (request === occupancyRevision && !disposed) occupancyError.value = '读取在途请求失败'
    } finally {
      clearTimeout(timeout)
      occupancyController = null
      occupancyLoading.value = false
    }
  }

  function openOccupancy(channel: Channel, event?: Event): void {
    occupancyTrigger = (event?.currentTarget as HTMLElement | null) ?? null
    occupancyTarget.value = channel
    void loadOccupancy()
  }

  function isVisibleElement(element: HTMLElement | null | undefined): element is HTMLElement {
    return element != null && element.isConnected && element.getClientRects().length > 0
  }

  function visibleOccupancyTrigger(channelId: string | undefined): HTMLElement | null {
    if (!channelId) return null
    return Array.from(document.querySelectorAll<HTMLElement>('.channel-occupancy'))
      .find(button => button.dataset.occupancyChannel === channelId && isVisibleElement(button)) ?? null
  }

  function visibleChannelRegion(channelId: string | undefined): HTMLElement | null {
    if (!channelId) return null
    return Array.from(document.querySelectorAll<HTMLElement>('[data-occupancy-region]'))
      .find(region => region.dataset.occupancyRegion === channelId && isVisibleElement(region)) ?? null
  }

  function firstVisibleButton(region: HTMLElement | null): HTMLButtonElement | null {
    return Array.from(region?.querySelectorAll<HTMLButtonElement>('button:not(:disabled)') ?? [])
      .find(button => isVisibleElement(button)) ?? null
  }

  async function closeOccupancy(): Promise<void> {
    const channelId = occupancyTarget.value?.id
    occupancyTarget.value = null
    await nextTick()
    // 桌面表格与手机卡片按视口互斥显示，占用入口还会随计数归零移除：
    // 原触发器不可见且入口已消失时，聚焦当前视口内同一渠道行/卡片中的首个可见按钮，不能让焦点落到 body。
    const target = isVisibleElement(occupancyTrigger)
      ? occupancyTrigger
      : visibleOccupancyTrigger(channelId) ?? firstVisibleButton(visibleChannelRegion(channelId)) ?? null
    target?.focus({ preventScroll: true })
    occupancyTrigger = null
  }

  function updateOccupancy(snapshot: RuntimeOccupancy) {
    // 推送到达后忽略较早发出的轮询结果。
    occupancyRevision++
    occupancy.value = snapshot
    occupancyError.value = ''
  }

  useAutoRefresh(activeOccupancyRefreshMs, () => { void loadOccupancy() }, () => document.hidden, { refreshOnVisible: true })
  onBeforeUnmount(() => {
    disposed = true
    occupancyController?.abort()
  })

  return {
    occupancy, occupancyTarget, occupancyLoading, occupancyError, occupancyByChannel,
    channelConcurrent, channelOccupancyLabel, channelKeyConcurrent, channelOccupancyTitle,
    loadOccupancy, openOccupancy, closeOccupancy, updateOccupancy,
  }
}
