import type { Channel } from '../types/api'
import { channelDisplayModels, type ChannelDisplayModel, type ChannelStatusFilter } from './channelDisplay'

export interface ProviderListItem {
  key: string
  displayName: string
  channel: Channel
  baseUrl: string
  protocols: string[]
  enabled: boolean
  updatedAt: number
  displayModels: ChannelDisplayModel[]
}

export function buildProviderListItems(channels: readonly Channel[]): ProviderListItem[] {
  return channels.map((channel) => ({
    key: channel.id,
    displayName: channel.name.trim(),
    channel,
    baseUrl: channel.baseUrl,
    protocols: channel.protocols,
    enabled: channel.enabled,
    updatedAt: channel.updatedAt,
    displayModels: channelDisplayModels(channel),
  }))
}

export function providerModelFilterOptions(items: readonly ProviderListItem[]): string[] {
  const models = new Set<string>()
  for (const item of items) {
    for (const model of item.displayModels) models.add(model.displayName)
  }
  return [...models].sort()
}

export function providerMatchesFilters(
  item: ProviderListItem,
  status: ChannelStatusFilter,
  model: string,
  keyword: string,
): boolean {
  if (status === 'enabled' && !item.enabled) return false
  if (status === 'disabled' && item.enabled) return false
  const query = keyword.trim().toLocaleLowerCase()
  if (query && !item.displayName.toLocaleLowerCase().includes(query)) return false
  return !model || item.displayModels.some((entry) => entry.displayName === model)
}
