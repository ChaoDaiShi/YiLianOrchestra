import { MODEL_VERSION, routineBaselines } from './lifeTwinAnalysis.ts'
import type { LifeEvent } from './lifeTwin.ts'

export const eventSources = { manual: '本人登记', social_feedback: '言涟自愿反馈' } as const
export type EventSource = keyof typeof eventSources
export type Feedback = 'helpful' | 'not_helpful'

export interface GoalSettings {
  title: string
  sources: EventSource[]
  prompts: boolean
  cooldownHours: number
  linkedGoalId?: string
  paused?: boolean
}

interface BehaviorEvent {
  id: string
  source: EventSource
  at: number
  feedback?: Feedback
}

export interface Prompt {
  id: string
  source: EventSource
  eventIds: string[]
  shownAt: number
  status: 'open' | 'ignored' | 'stopped' | Feedback
  basis?: { independentDays: number; modelVersion: string }
}

export interface MicroGoal extends GoalSettings {
  id: string
  events: BehaviorEvent[]
  reminders: Prompt[]
}

export interface MicroRipple {
  goals: MicroGoal[]
}

type StoragePort = Pick<Storage, 'getItem' | 'setItem'>
const hour = 60 * 60 * 1000
const day = 24 * hour
const windowDays = 7

export function microRippleKey(actorId: string | null) {
  return 'yilian-micro-ripple-v1:' + (actorId ? `account:${encodeURIComponent(actorId)}` : 'device')
}

export function readMicroRipple(storage: StoragePort, actorId: string | null): MicroRipple {
  try {
    const saved = JSON.parse(storage.getItem(microRippleKey(actorId)) ?? 'null') as MicroRipple | null
    if (saved && Array.isArray(saved.goals)) return saved
  } catch {
    return { goals: [] }
  }
  return { goals: [] }
}

export function saveMicroRipple(storage: StoragePort, actorId: string | null, model: MicroRipple) {
  storage.setItem(microRippleKey(actorId), JSON.stringify(model))
}

function settingsFor(settings: GoalSettings): GoalSettings {
  const title = settings.title.trim()
  const sources = [...new Set(settings.sources)]
  if (!title || title.length > 160) throw new Error('请填写 1 到 160 字的目标。')
  if (!sources.length || sources.some(source => !Object.hasOwn(eventSources, source))) {
    throw new Error('请至少选择一种事件来源。')
  }
  if (!Number.isInteger(settings.cooldownHours) || settings.cooldownHours < 1 || settings.cooldownHours > 720) {
    throw new Error('冷却时间须为 1 到 720 小时。')
  }
  return { title, sources, prompts: settings.prompts, cooldownHours: settings.cooldownHours,
    paused: settings.paused ?? false, linkedGoalId: settings.linkedGoalId }
}

export function addGoal(model: MicroRipple, settings: GoalSettings): MicroGoal {
  const goal = { ...settingsFor(settings), id: crypto.randomUUID(), events: [], reminders: [] }
  model.goals.unshift(goal)
  return goal
}

export function configureGoal(goal: MicroGoal, settings: GoalSettings) {
  Object.assign(goal, settingsFor(settings))
  for (const prompt of goal.reminders) {
    if (prompt.status === 'open' && (goal.paused || !goal.prompts || !goal.sources.includes(prompt.source))) {
      prompt.status = 'stopped'
    }
  }
}

export function deleteGoal(model: MicroRipple, id: string) {
  model.goals = model.goals.filter(goal => goal.id !== id)
}

export function recordEvent(goal: MicroGoal, event: Omit<BehaviorEvent, 'id'> & { id?: string }, now = Date.now()): boolean {
  if (goal.paused) throw new Error('这个目标已暂停。')
  if (!goal.sources.includes(event.source)) throw new Error('这个目标未启用该事件来源。')
  if (!Number.isFinite(event.at) || event.at > now) throw new Error('请选择已经发生的时间。')
  if (goal.events.some(previous => event.id ? previous.id === event.id :
    previous.source === event.source && previous.at === event.at)) return false
  const entry: BehaviorEvent = { id: event.id ?? crypto.randomUUID(), source: event.source, at: event.at }
  if (event.source === 'social_feedback' && event.feedback) entry.feedback = event.feedback
  goal.events.push(entry)
  return true
}

export function submitSocialFeedback(model: MicroRipple, goalId: string, responseId: string, feedback: Feedback, at = Date.now()) {
  const goal = model.goals.find(item => item.id === goalId)
  if (!goal) throw new Error('找不到所选目标。')
  if (model.goals.some(item => item.events.some(event => event.source === 'social_feedback' && event.id === responseId))) return false
  return recordEvent(goal, { source: 'social_feedback', id: responseId, at, feedback }, at)
}

export function offerPrompt(goal: MicroGoal, now = Date.now()): Prompt | null {
  if (goal.paused || !goal.prompts) return null
  const latest = goal.reminders.at(-1)
  const cutoff = now - windowDays * day
  if (latest?.status === 'open' && latest.shownAt >= cutoff) return latest
  if (latest && now - latest.shownAt < goal.cooldownHours * hour * (latest.status === 'not_helpful' ? 2 : 1)) return null
  const used = new Set(goal.reminders.flatMap(item => item.eventIds))
  const timezone = Intl.DateTimeFormat().resolvedOptions().timeZone
  for (const source of goal.sources) {
    const evidence = goal.events.filter(event => event.source === source && !used.has(event.id) && event.at >= cutoff && event.at <= now)
      .sort((left, right) => left.at - right.at)
    const observations: LifeEvent[] = evidence.map(event => {
      const occurredAt = new Date(event.at).toISOString()
      return { id: event.id, domain: source === 'manual' ? 'D03' : 'D08', kind: 'observation', title: goal.title,
        shape: 'point', occurredAt, observedAt: occurredAt, timezone, sourceType: 'manual', consentScope: 'manual',
        evidenceKind: 'user_reported', privacyClass: 'local_private', retentionUntil: null, schemaVersion: 1 }
    })
    const baseline = routineBaselines(observations, new Date(now).toISOString()).find(item =>
      item.period === 'all' && item.maturity !== 'early_observation')
    if (!baseline) continue
    const prompt: Prompt = { id: crypto.randomUUID(), source, eventIds: baseline.evidence.map(event => event.id),
      shownAt: now, status: 'open', basis: { independentDays: baseline.days, modelVersion: MODEL_VERSION } }
    goal.reminders.push(prompt)
    return prompt
  }
  return null
}

function closePrompt(goal: MicroGoal, id: string, status: 'ignored' | Feedback) {
  const prompt = goal.reminders.find(item => item.id === id && item.status === 'open')
  if (prompt) prompt.status = status
}

export function dismissPrompt(goal: MicroGoal, id: string) {
  closePrompt(goal, id, 'ignored')
}

export function recordFeedback(goal: MicroGoal, id: string, feedback: Feedback) {
  closePrompt(goal, id, feedback)
}

export function summarizeGoal(goal: MicroGoal) {
  return {
    events: { manual: goal.events.filter(item => item.source === 'manual').length,
      social_feedback: goal.events.filter(item => item.source === 'social_feedback').length },
    shown: goal.reminders.length,
    ignored: goal.reminders.filter(item => item.status === 'ignored').length,
    feedback: { helpful: goal.reminders.filter(item => item.status === 'helpful').length,
      not_helpful: goal.reminders.filter(item => item.status === 'not_helpful').length },
  }
}
