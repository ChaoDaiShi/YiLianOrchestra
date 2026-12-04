import type { Candidate, GoalStatus } from './api'

export const statusLabel: Record<GoalStatus, string> = {
  CREATED: '等待方案',
  PROPOSED: '征求反馈',
  APPROVED: '安排已确认',
  REPLANNING: '正在重规划',
  COMPLETED: '活动已完成',
}

const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium' })
const dateTimeFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
const timeFormat = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const weekdayFormat = new Intl.DateTimeFormat('zh-CN', { weekday: 'long' })

export const dateTime = (value: string) => dateTimeFormat.format(new Date(value))
export const day = (value: string) => dateFormat.format(new Date(value))
export const weekday = (value: string) => weekdayFormat.format(new Date(value))
export function timeRange(candidate: Candidate): string {
  const start = timeFormat.format(new Date(candidate.start_at))
  const end = timeFormat.format(new Date(candidate.end_at))
  if (day(candidate.start_at) === day(candidate.end_at)) return start + ' – ' + end
  return start + ' – ' + day(candidate.end_at) + ' ' + end
}
