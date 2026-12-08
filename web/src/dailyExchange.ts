export type DailyExchangeRow = {
  id: string
  title: string
  type: 'task' | 'agenda'
  start_at?: string
  end_at?: string
  done: boolean
  canceled: boolean
  provenance: 'USER_CONFIRMED_IMPORT'
}

function validTime(value: unknown): string | undefined {
  if (value == null || value === '') return undefined
  if (typeof value !== 'string' || !/T.*(?:Z|[+-]\d{2}:\d{2})$/.test(value) || !Number.isFinite(Date.parse(value))) {
    throw new Error('日程时间需要带时区。请检查 Android 导出文件。')
  }
  return value
}

export function readDailyExchange(text: string): DailyExchangeRow[] {
  const raw = JSON.parse(text)
  if (raw?.schema_version !== 1 || raw.privacy_scope !== 'LOCAL_PRIVATE' || !Array.isArray(raw.entries) || raw.entries.length > 1500) {
    throw new Error('请选择万象序导出的事务文件。')
  }
  const seen = new Set<string>()
  return raw.entries.map((item: Record<string, unknown>) => {
    if (typeof item?.id !== 'string' || !/^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/i.test(item.id) ||
      typeof item.title !== 'string' || !item.title.trim() || item.title.length > 120 ||
      (item.type !== 'agenda' && item.type !== 'task') ||
      !['active','reported_done','canceled','archived'].includes(String(item.status))) {
      throw new Error('导入文件含有格式不正确的事务。请重新导出。')
    }
    const id = 'android-import:' + item.id
    if (seen.has(id)) throw new Error('导入文件含有重复事务标识。')
    seen.add(id)
    const start = validTime(item.start_at)
    const end = validTime(item.end_at)
    if (item.type === 'agenda' && (!start || !end || Date.parse(end) <= Date.parse(start))) {
      throw new Error('日程需要明确且有序的开始和结束时刻。')
    }
    return { id, title: item.title.trim(), type: item.type, start_at: start, end_at: end,
      done: item.status === 'reported_done', canceled: item.status === 'canceled' || item.status === 'archived',
      provenance: 'USER_CONFIRMED_IMPORT' }
  })
}
