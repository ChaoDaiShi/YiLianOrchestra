import { amountInCents } from './cinema'
import { readIdentity } from './identity'

export const dimensions = [
  ['D01', '生活节律'], ['D02', '时间与日程'], ['D03', '日常行为'], ['D04', '学习与知识'],
  ['D05', '工作与任务'], ['D06', '消费与预算'], ['D07', '空间与出行'], ['D08', '社交与协作'],
  ['D09', '数字生活'], ['D10', '设备与资源'], ['D11', '娱乐与兴趣'], ['D12', '身心与精力'],
  ['D13', '环境与外部因素'], ['D14', '生活知识与技能'], ['D15', '目标与个人准则'], ['D16', '安全与风险'],
] as const
export type Domain = typeof dimensions[number][0]
export const domainNames = Object.fromEntries(dimensions) as Record<Domain, string>

export const sources = { manual: '本人登记', spending_import: '手动导入账目', learning_feedback: '知涟学习反馈' } as const
export type Source = keyof typeof sources
export const kinds = { observation: '已发生的观察', expense: '支出', appointment: '日程', task: '待办计划',
  knowledge: '知识状态' } as const
export type EventKind = keyof typeof kinds
export const knowledgeStates = { unfamiliar: '表示陌生', learned: '已学习', verified: '练习通过' } as const
export type KnowledgeState = keyof typeof knowledgeStates
export const maturityLabels = { unknown: '无证据', observation: '初步观察', baseline: '初步基线',
  verified: '已验证规律' } as const
export type Maturity = keyof typeof maturityLabels

export interface EventDraft {
  dimension: Domain
  kind: EventKind
  title: string
  start: string
  timezone: string
  end?: string
  minutes?: number
  travelMinutes?: number
  cents?: number
  day?: string
  knowledge?: KnowledgeState
}

export interface LifeEvent {
  id: string
  domain: Domain
  kind: EventKind
  title: string
  shape: 'point' | 'duration' | 'interval' | 'state_change'
  occurredAt: string
  observedAt: string
  timezone: string
  endedAt?: string
  minutes?: number
  travelMinutes?: number
  cents?: number
  day?: string
  knowledge?: KnowledgeState
  sourceType: Source
  sourceReference?: string
  evidenceKind: 'user_reported' | 'planned' | 'outcome'
  consentScope: Source
  privacyClass: 'local_private'
  retentionUntil: null
  schemaVersion: 1
}

interface Baseline {
  title: string
  samples: number
  medianMinutes: number
  spreadMinutes: number
  typicalTime: string | null
  start: string
  end: string
  trendMinutes: number | null
}

export type ProposalKind = 'budget_limit' | 'schedule_overlap' | 'duration_shift' | 'schedule_opportunity'
type Revision = { id: string; start: string; end: string }
interface Proposal {
  key: string
  kind: ProposalKind
  domains: Domain[]
  evidenceIds: string[]
  title: string
  why: string
  uncertainty: string
  revision?: Revision
}

interface Intervention {
  key: string
  kind: ProposalKind
  title: string
  basis: string
  evidenceIds: string[]
  status: 'applied' | 'declined'
  at: string
  receipt: string
  outcome?: 'helpful' | 'not_helpful'
}

export interface LifeTwin {
  schemaVersion: 1
  focus: Domain | null
  goalId: string | null
  paused: boolean
  opportunities: boolean
  consent: Record<Source, boolean>
  monthlyBudget: number | null
  events: LifeEvent[]
  interventions: Intervention[]
}
type StoragePort = Pick<Storage, 'getItem' | 'setItem'>
const minute = 60_000
const day = 1_440 * minute
const hour = 60 * minute
const localKey = (actor: string | null) => 'yilian-life-twin-v1:' + (actor ? 'account:' + encodeURIComponent(actor) : 'device')
export const currentZone = () => Intl.DateTimeFormat().resolvedOptions().timeZone
export const twinActor = () => readIdentity()?.user_id ?? null
export const money = (cents: number) => new Intl.NumberFormat('zh-CN', {
  style: 'currency', currency: 'CNY',
}).format(cents / 100)

export function emptyTwin(): LifeTwin {
  return { schemaVersion: 1, focus: null, goalId: null, paused: false, opportunities: false,
    consent: { manual: true, spending_import: false, learning_feedback: false },
    monthlyBudget: null, events: [], interventions: [] }
}

export function readTwin(storage: StoragePort, actor: string | null): LifeTwin {
  try {
    const state = JSON.parse(storage.getItem(localKey(actor)) ?? 'null') as LifeTwin | null
    return state?.schemaVersion === 1 ? state : emptyTwin()
  } catch {
    return emptyTwin()
  }
}

export function saveTwin(storage: StoragePort, actor: string | null, state: LifeTwin) {
  storage.setItem(localKey(actor), JSON.stringify(state))
}

export function twinExport(state: LifeTwin, at: string) {
  const eventTypes: Record<EventKind, string> = { observation: 'observation', expense: 'expense',
    appointment: 'agenda', task: 'task', knowledge: 'knowledge' }
  const events = state.events.map(event => ({
    event_id: event.id, domain: event.domain, event_type: eventTypes[event.kind],
    occurred_at: event.occurredAt, observed_at: event.observedAt, timezone: event.timezone,
    source_type: event.sourceType, source_reference: event.sourceReference ?? event.id,
    evidence_kind: event.evidenceKind, shape: event.shape, ended_at: event.endedAt ?? null,
    value: event.cents === undefined ? event.minutes ?? null : event.cents / 100,
    unit: event.cents === undefined ? (event.minutes === undefined ? null : 'minutes') : 'CNY',
    label: event.title, category: event.kind === 'expense' ? event.title : null, confidence: 1,
    consent_scope: event.consentScope, privacy_class: 'private_local',
    retention_until: event.retentionUntil, schema_version: 1,
  }))
  const local_event_fields = Object.fromEntries(state.events.flatMap(event => {
    if (event.day === undefined && event.travelMinutes === undefined && event.knowledge === undefined) return []
    return [[event.id, { date_only: event.day, travel_minutes: event.travelMinutes, knowledge_status: event.knowledge }]]
  }))
  return { schema_version: 1, exported_at: at, events, local_event_fields,
    preferences: { focus: state.focus, goal_id: state.goalId, paused: state.paused,
      opportunities: state.opportunities, monthly_budget_cents: state.monthlyBudget },
    consents: state.consent, interventions: state.interventions }
}

export function setConsent(state: LifeTwin, source: Source, enabled: boolean): LifeTwin {
  return { ...state, consent: { ...state.consent, [source]: enabled } }
}

export function dateInZone(at: string, timezone: string) {
  return new Intl.DateTimeFormat('sv-SE', { timeZone: timezone, dateStyle: 'short' }).format(new Date(at))
}

export function timeInZone(at: string, timezone: string) {
  return new Intl.DateTimeFormat('zh-CN', { timeZone: timezone, hour: '2-digit', minute: '2-digit',
    hourCycle: 'h23' }).format(new Date(at))
}

export function eventDate(event: LifeEvent) {
  return event.day ?? dateInZone(event.occurredAt, event.timezone)
}

function checkedTime(value: string) {
  const parsed = new Date(value)
  if (!Number.isFinite(parsed.getTime())) throw new Error('请选择有效的日期与时间。')
  return parsed.toISOString()
}

function normalize(draft: EventDraft, at: string, source: Source, previous?: LifeEvent, sourceReference?: string): LifeEvent {
  const title = draft.title.trim()
  if (!title) throw new Error('请填写记录名称。')
  const isPlan = draft.kind === 'appointment' || draft.kind === 'task'
  const occurredAt = checkedTime(draft.start)
  if (!isPlan && occurredAt > at && !draft.day) throw new Error('请选择已经发生的时间。')
  const endedAt = isPlan ? checkedTime(draft.end ?? '') : undefined
  if (endedAt && endedAt <= occurredAt) throw new Error('结束时间须晚于开始时间。')
  const minutes = draft.kind === 'observation' ? draft.minutes : undefined
  const travelMinutes = draft.kind === 'appointment' ? draft.travelMinutes : undefined
  if ([minutes, travelMinutes].some(value => value !== undefined && (!Number.isInteger(value) || value < 0))) {
    throw new Error('时长请输入非负的整数分钟。')
  }
  if (minutes !== undefined && Date.parse(occurredAt) + minutes * minute > Date.parse(at)) {
    throw new Error('已发生的观察须在当前时间之前结束。')
  }
  if (draft.kind === 'expense' && (!draft.cents || !Number.isSafeInteger(draft.cents) || draft.cents < 1)) {
    throw new Error('请输入大于零且最多含两位小数的金额。')
  }
  return {
    id: previous?.id ?? crypto.randomUUID(),
    domain: draft.kind === 'expense' ? 'D06' : draft.kind === 'appointment' ? 'D02' : draft.dimension,
    kind: draft.kind, title, occurredAt, observedAt: at, timezone: draft.timezone, endedAt, minutes, travelMinutes,
    shape: isPlan ? 'interval' : draft.kind === 'knowledge' ? 'state_change' : minutes === undefined ? 'point' : 'duration',
    cents: draft.kind === 'expense' ? draft.cents : undefined,
    day: draft.kind === 'expense' ? draft.day : undefined,
    knowledge: draft.kind === 'knowledge' ? draft.knowledge : undefined,
    sourceType: source, sourceReference: previous?.sourceReference ?? sourceReference,
    evidenceKind: isPlan ? 'planned' : draft.knowledge === 'verified' ? 'outcome' : 'user_reported',
    consentScope: source, privacyClass: 'local_private', retentionUntil: null, schemaVersion: 1,
  }
}

export function saveEvent(state: LifeTwin, draft: EventDraft, at: string, id?: string): LifeTwin {
  const previous = state.events.find(event => event.id === id)
  const source = previous?.sourceType ?? 'manual'
  if (!state.consent[source]) throw new Error('请先在数据控制中授权该来源。')
  const event = normalize(draft, at, source, previous)
  const events = previous ? state.events.map(item => item.id === id ? event : item) : [event, ...state.events]
  return { ...state, events }
}

export function recordKnowledge(state: LifeTwin, reference: string, title: string, knowledge: KnowledgeState, at: string): LifeTwin {
  if (!state.consent.learning_feedback) return state
  const latest = state.events.find(event => event.sourceType === 'learning_feedback' && event.sourceReference === reference)
  if (latest?.knowledge === knowledge) return state
  const event = normalize({ dimension: 'D14', kind: 'knowledge', title, start: at,
    timezone: currentZone(), knowledge }, at, 'learning_feedback', undefined, reference)
  return { ...state, events: [event, ...state.events] }
}

export function removeEvent(state: LifeTwin, id: string): LifeTwin {
  return { ...state, events: state.events.filter(event => event.id !== id),
    interventions: state.interventions.filter(item => !item.evidenceIds.includes(id)) }
}

export function parseSpendingCsv(text: string, timezone: string): EventDraft[] {
  const [header, ...rows] = text.trim().split(/\r?\n/)
  if (header.replaceAll('，', ',') !== '日期,类别,金额' || !rows.length) {
    throw new Error('请使用首行为「日期,类别,金额」且含有记录的 CSV。')
  }
  return rows.filter(row => row.trim()).map((row, index) => {
    const [date, title, amount, extra] = row.split(/[,，]/u).map(value => value.trim())
    const start = new Date(date + 'T00:00:00Z')
    if (!/^\d{4}-\d{2}-\d{2}$/u.test(date) || !Number.isFinite(start.getTime()) ||
      start.toISOString().slice(0, 10) !== date) throw new Error('第 ' + (index + 2) + ' 行日期无效。')
    const cents = amountInCents(amount ?? '')
    if (extra !== undefined || !title || cents === null || cents <= 0) {
      throw new Error('请检查第 ' + (index + 2) + ' 行的类别与正数金额。')
    }
    return { dimension: 'D06', kind: 'expense', title, start: start.toISOString(),
      timezone, day: date, cents }
  })
}

export function importSpending(state: LifeTwin, rows: EventDraft[], at: string): LifeTwin {
  if (!state.consent.spending_import) throw new Error('请先在数据控制中授权账目导入。')
  const current = new Set(state.events.filter(event => event.sourceType === 'spending_import').map(event => event.sourceReference))
  const occurrences = new Map<string, number>()
  const events = [...state.events]
  for (const row of rows) {
    if (row.day! > dateInZone(at, row.timezone)) throw new Error('消费记录须为已经发生的日期。')
    const key = [row.day, row.title, row.cents].join('\u001f')
    const occurrence = (occurrences.get(key) ?? 0) + 1
    occurrences.set(key, occurrence)
    const reference = key + '\u001f' + occurrence
    if (!current.has(reference)) events.unshift(normalize(row, at, 'spending_import', undefined, reference))
  }
  return { ...state, events }
}

function usable(state: LifeTwin) {
  return state.events.filter(event => state.consent[event.consentScope])
}

function median(values: number[]) {
  const sorted = [...values].sort((a, b) => a - b)
  const midpoint = Math.floor(sorted.length / 2)
  return sorted.length % 2 ? sorted[midpoint] : (sorted[midpoint - 1] + sorted[midpoint]) / 2
}

function durationSeries(events: LifeEvent[], now: string) {
  const series = new Map<string, Map<string, LifeEvent & { minutes: number }>>()
  const cutoff = new Date(Date.parse(now) - 42 * day).toISOString()
  for (const event of events) {
    if (event.kind !== 'observation' || event.minutes === undefined || event.occurredAt < cutoff || event.occurredAt > now) continue
    const key = event.title.normalize('NFKC').trim().toLowerCase() + '\u001f' + event.timezone
    const daily = series.get(key) ?? new Map()
    const date = eventDate(event)
    if (!daily.has(date) || daily.get(date)!.occurredAt < event.occurredAt) {
      daily.set(date, { ...event, minutes: event.minutes })
    }
    series.set(key, daily)
  }
  return [...series.values()].map(daily => [...daily.values()].sort((a, b) => a.occurredAt.localeCompare(b.occurredAt)))
    .filter(series => series.length >= 3)
    .sort((a, b) => b.length - a.length || b.at(-1)!.occurredAt.localeCompare(a.at(-1)!.occurredAt))
}

export function dimensionState(state: LifeTwin, domain: Domain, now: string) {
  const events = usable(state).filter(event => event.domain === domain && event.evidenceKind !== 'planned' && event.occurredAt <= now)
  const series = durationSeries(events, now)[0]
  let baseline: Baseline | null = null
  let maturity: Maturity = events.length ? 'observation' : 'unknown'
  if (series) {
    const durations = series.map(event => event.minutes)
    const center = median(durations)
    const clock = series.map(event => {
      const [hours, minutes] = timeInZone(event.occurredAt, event.timezone).split(':').map(Number)
      return hours * 60 + minutes
    })
    const typicalClock = Math.round(median(clock))
    const time = new Date(typicalClock * minute).toISOString().slice(11, 16)
    const learned = series.length >= 10 && Date.parse(series.at(-1)!.occurredAt) - Date.parse(series[0].occurredAt) >= 14 * day
    const prior = durations.slice(0, -3)
    const priorMedian = prior.length ? median(prior) : center
    const priorSpread = prior.length ? median(prior.map(value => Math.abs(value - priorMedian))) : 0
    const prospective = learned && durations.slice(-3).every(value =>
      Math.abs(value - priorMedian) <= Math.max(10, priorSpread * 3))
    maturity = prospective ? 'verified' : 'baseline'
    baseline = { title: series[0].title, samples: series.length, medianMinutes: center,
      spreadMinutes: median(durations.map(value => Math.abs(value - center))),
      typicalTime: Math.max(...clock) - Math.min(...clock) <= 720 ? time : null,
      start: eventDate(series[0]), end: eventDate(series.at(-1)!),
      trendMinutes: durations.length >= 6 ? median(durations.slice(-3)) - median(durations.slice(0, -3)) : null }
  }
  return { maturity, sampleCount: events.length, baseline }
}

export function budgetState(state: LifeTwin, now: string, timezone = currentZone()) {
  const month = dateInZone(now, timezone).slice(0, 7)
  const events = usable(state).filter(event => event.kind === 'expense' && eventDate(event).startsWith(month))
  const categories = new Map<string, number>()
  let spent = 0
  for (const event of events) {
    spent += event.cents!
    categories.set(event.title, (categories.get(event.title) ?? 0) + event.cents!)
  }
  return { month, events, spent, remaining: state.monthlyBudget === null ? null : state.monthlyBudget - spent,
    categories: [...categories].sort((a, b) => b[1] - a[1]) }
}

function budgetProposal(state: LifeTwin, now: string, timezone: string): Proposal[] {
  const budget = budgetState(state, now, timezone)
  if (budget.remaining === null || budget.remaining > 0 || !budget.events.length) return []
  const evidenceIds = budget.events.map(event => event.id)
  return [{ key: JSON.stringify(['budget_limit', budget.month, state.monthlyBudget,
    budget.events.map(event => [event.id, event.observedAt])]), kind: 'budget_limit', domains: ['D06'],
    evidenceIds, title: budget.remaining < 0 ? '本月已记录支出超出预算' : '本月已记录支出达到预算',
    why: '本月 ' + budget.events.length + ' 笔支出共 ' + money(budget.spent) + '，设定预算为 ' + money(state.monthlyBudget!),
    uncertainty: '按本机已录入的人民币流水计算。账目可能尚未记录完整。' }]
}

function scheduleProposals(state: LifeTwin, now: string, timezone: string): Proposal[] {
  const until = Date.parse(now) + 7 * day
  const intervals = usable(state).filter(event => event.evidenceKind === 'planned' &&
    event.endedAt! > now && Date.parse(event.occurredAt) <= until).map(event => ({
    event, start: Date.parse(event.occurredAt) - (event.travelMinutes ?? 0) * minute,
    end: Date.parse(event.endedAt!),
  })).sort((a, b) => a.start - b.start)
  function firstFree(after: number, length: number, task: typeof intervals[number]) {
    let from = after
    for (const interval of intervals) {
      if (interval !== task && from < interval.end && interval.start < from + length) from = interval.end
    }
    return from
  }
  const result: Proposal[] = []
  for (const task of intervals.filter(item => item.event.kind === 'task')) {
    const collision = intervals.find(item => item.event.kind === 'appointment' && task.start < item.end && item.start < task.end)
    if (!collision) continue
    const duration = task.end - task.start
    const next = firstFree(collision.end, duration, task)
    const revision = next + duration <= until ? { id: task.event.id,
      start: new Date(next).toISOString(), end: new Date(next + duration).toISOString() } : undefined
    const travel = collision.event.travelMinutes ?? 0
    const evidence = [task.event, collision.event]
    result.push({ key: JSON.stringify(['schedule_overlap', evidence.map(event => [event.id, event.observedAt])]),
      kind: 'schedule_overlap', domains: [...new Set<Domain>([task.event.domain, 'D02', ...(travel ? ['D07' as const] : [])])],
      evidenceIds: evidence.map(event => event.id), title: task.event.title + '与' + collision.event.title + '冲突',
      why: '待办与已登记的日程区间重叠' + (travel ? '，占用时间含提前 ' + travel + ' 分钟出行' : ''),
      uncertainty: '比较未来 7 天内已登记的时间段；出行耗时使用本人填写的估计。', revision })
  }
  const fixed = intervals.filter(item => item.event.kind === 'appointment')
  for (const [index, left] of fixed.entries()) {
    for (const right of fixed.slice(index + 1)) {
      if (right.start >= left.end) break
      const evidence = [left.event, right.event]
      result.push({ key: JSON.stringify(['schedule_overlap', evidence.map(event => [event.id, event.observedAt])]),
        kind: 'schedule_overlap', domains: ['D02'], evidenceIds: evidence.map(event => event.id),
        title: left.event.title + '与' + right.event.title + '冲突', why: '两项已登记日程的占用区间重叠。',
        uncertainty: '比较未来 7 天已登记的计划。出行缓冲由本人填写。' })
    }
  }
  if (!state.opportunities) return result
  const overlapping = new Set(result.flatMap(proposal => proposal.evidenceIds))
  const timedTasks = intervals.filter(item => item.event.kind === 'task' && !overlapping.has(item.event.id))
  for (const [index, left] of fixed.entries()) {
    const right = fixed[index + 1]
    const after = Math.max(left.end, Date.parse(now))
    if (!right || after >= right.start || dateInZone(new Date(after).toISOString(), timezone) !== eventDate(right.event)) continue
    for (const task of timedTasks) {
      const duration = task.end - task.start
      const start = firstFree(after, duration, task)
      const end = start + duration
      if (end > right.start || end > task.start ||
        dateInZone(new Date(start).toISOString(), timezone) !== eventDate(task.event)) continue
      const evidence = [left.event, right.event, task.event]
      const blockers = intervals.filter(item => item.event !== left.event && item.event !== right.event &&
        item !== task && item.end > after && item.start < start)
      result.push({ key: JSON.stringify(['schedule_opportunity', evidence.map(event => [event.id, event.observedAt])]),
        kind: 'schedule_opportunity', domains: [...new Set<Domain>([task.event.domain, 'D02'])],
        title: task.event.title + '可以提前安排',
        evidenceIds: [...evidence.map(event => event.id), ...blockers.map(item => item.event.id)],
        why: left.event.title + '与' + right.event.title + '之间可留出 ' + duration / minute + ' 分钟，足以提前安排这项待办。',
        uncertainty: '依据同日登记的日程、待办时长和出行缓冲推演。请核对未登记的安排。',
        revision: { id: task.event.id, start: new Date(start).toISOString(), end: new Date(end).toISOString() } })
      return result
    }
  }
  return result
}

function durationProposals(state: LifeTwin, now: string): Proposal[] {
  return dimensions.flatMap(([domain]) => durationSeries(usable(state).filter(event => event.domain === domain), now)
    .flatMap(series => {
      const latest = series.at(-1)!
      if (series.length < 4 || Date.parse(now) - Date.parse(latest.occurredAt) > 48 * hour) return []
      const previous = series.slice(0, -1)
      const typical = median(previous.map(event => event.minutes))
      const spread = median(previous.map(event => Math.abs(event.minutes - typical)))
      if (Math.abs(latest.minutes - typical) < Math.max(15, spread * 3)) return []
      return [{ key: JSON.stringify(['duration_shift', series.map(event => [event.id, event.observedAt])]),
        kind: 'duration_shift' as const, domains: [domain], evidenceIds: series.map(event => event.id),
        title: latest.title + '时长偏离近期记录',
        why: '最近一次 ' + latest.minutes + ' 分钟；此前 ' + previous.length + ' 个有记录日期的中位时长为 ' + typical + ' 分钟。',
        uncertainty: '仅比较同名、同一时区的自报时长。缺失的日期未计入，也未推断原因或睡眠。' }]
    }))
}

export function lifeProposals(state: LifeTwin, now: string, timezone = currentZone()): Proposal[] {
  if (state.paused) return []
  const handled = new Set(state.interventions.map(item => item.key))
  return [...scheduleProposals(state, now, timezone), ...budgetProposal(state, now, timezone), ...durationProposals(state, now)]
    .filter(item => !handled.has(item.key))
    .sort((a, b) => Number(state.focus !== null && b.domains.includes(state.focus)) -
      Number(state.focus !== null && a.domains.includes(state.focus)))
}

export function respondToProposal(state: LifeTwin, proposal: Proposal, status: Intervention['status'], at: string): LifeTwin {
  let events = state.events
  let receipt = '本人保留当前安排。'
  if (status === 'applied') {
    const revision = proposal.revision
    if (!revision) throw new Error('该建议没有可以应用的本机变更。')
    events = events.map(event => event.id === revision.id ? {
      ...event, occurredAt: revision.start, endedAt: revision.end, observedAt: at,
    } : event)
    receipt = '本机计划已调整到 ' + dateInZone(revision.start, currentZone()) + ' ' + timeInZone(revision.start, currentZone())
  }
  return { ...state, events, interventions: [{ key: proposal.key, kind: proposal.kind, title: proposal.title,
    basis: proposal.why, evidenceIds: proposal.evidenceIds, status, at, receipt }, ...state.interventions] }
}

export function recordOutcome(state: LifeTwin, key: string, outcome: NonNullable<Intervention['outcome']>): LifeTwin {
  return { ...state, interventions: state.interventions.map(item => item.key === key ? { ...item, outcome } : item) }
}
