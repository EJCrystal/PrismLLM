import { computed, reactive } from 'vue'

export interface TableColumn {
  id: string
  label: string
  width: number
  min?: number
  max?: number
  hidden?: boolean
  required?: boolean
}

function readPreferences(key: string, legacyKey?: string): Record<string, unknown> {
  try {
    const raw = localStorage.getItem(key) ?? (legacyKey && localStorage.getItem(legacyKey))
    const parsed = JSON.parse(raw || '{}')
    return parsed && typeof parsed === 'object' ? parsed : {}
  } catch {
    return {}
  }
}

function persist(key: string, value: object) {
  try { localStorage.setItem(key, JSON.stringify(value)) } catch { /* 当前会话仍可调整列 */ }
}

/** 按稳定字段名保存，兼容新加的列和旧版日志偏好。操作列固定保留。 */
export function useTableColumns(key: string, columns: TableColumn[], actionsWidth: number, legacyKey?: string) {
  const visibilityKey = key + '.columns'
  const widthsKey = key + '.widths'
  const stored = readPreferences(visibilityKey, legacyKey)
  const widths = readPreferences(widthsKey)
  const visibility = reactive<Record<string, boolean>>({})
  const sizes = reactive<Record<string, number>>({})
  const visibleColumns = computed(() => columns.filter(column => visibility[column.id]))
  const tableStyle = computed(() => ({
    minWidth: visibleColumns.value.reduce((total, column) => total + sizes[column.id], actionsWidth) + 'px',
  }))

  function normalizeWidth(column: TableColumn, value: unknown): number {
    if (typeof value !== 'number' || !Number.isFinite(value)) return column.width
    return Math.min(column.max ?? 600, Math.max(column.min ?? column.width, Math.round(value)))
  }

  for (const column of columns) {
    const saved = stored[column.id]
    visibility[column.id] = Boolean(column.required) || (typeof saved === 'boolean' ? saved : !column.hidden)
    sizes[column.id] = normalizeWidth(column, widths[column.id])
  }
  if (!visibleColumns.value.length) {
    for (const column of columns) visibility[column.id] = !column.hidden
  }

  function toggle(column: TableColumn) {
    if (column.required || (visibility[column.id] && visibleColumns.value.length <= 1)) return
    visibility[column.id] = !visibility[column.id]
    persist(visibilityKey, visibility)
  }
  function resize(column: TableColumn, width: number) {
    sizes[column.id] = normalizeWidth(column, width)
    persist(widthsKey, sizes)
  }
  function reset() {
    for (const column of columns) {
      visibility[column.id] = !column.hidden
      sizes[column.id] = column.width
    }
    persist(visibilityKey, visibility)
    persist(widthsKey, sizes)
  }
  return reactive({ columns, visibility, sizes, visibleColumns, actionsWidth, tableStyle, toggle, resize, reset })
}
