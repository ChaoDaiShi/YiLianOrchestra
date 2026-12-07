import type { Candidate, GoalStatus } from './api'

export const statusLabel: Record<GoalStatus, string> = {
  CREATED: '等待方案',
  PROPOSED: '征求反馈',
  APPROVED: '安排已确认',
  REPLANNING: '正在重规划',
  COMPLETED: '参与者已报告完成',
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
export const receiptKindLabel: Record<string, string> = {
  SYSTEM_ACCEPTED: '平台已受理',
  INTERNAL_CONFIRMATION: '系统内已确认',
  USER_REPORTED: '参与者报告',
  DEVICE_OBSERVED: '设备返回结果',
  PROVIDER_OBSERVED: '外部服务返回结果',
  MIXED_ASSESSMENT: '含设备结果与参与者报告',
}

export const workflowProvenanceLabel = {
  LEGACY_TEMPLATE_FIELDS: '此历史运行匹配旧版模板的预填字段，使用相关数据前请核对原始来源。',
  RETIRED_ROUTE_ESTIMATE: '此历史运行含已停用的旧版路线估算，请重新查询真实路线。',
}
