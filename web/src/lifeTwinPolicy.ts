import { dateInZone, timeInZone, type Proposal, type ProposalKind } from './lifeTwin'

export interface InterventionSettings {
  paused: boolean
  quietFrom: string
  quietUntil: string
  dailyBudget: number
  mutedUntil: string | null
  disabled: ProposalKind[]
}

export interface Notice {
  key: string
  kind: ProposalKind
  at: string
}

export const defaultPolicy = (): InterventionSettings => ({
  paused: false, quietFrom: '22:00', quietUntil: '07:00', dailyBudget: 2, mutedUntil: null, disabled: [],
})

export const feedbackLabels = { helpful: '有帮助', not_helpful: '没有帮助', no_repeat: '不需要再提醒',
  bad_time: '时间不合适', mismatch: '与实际情况不符', goal_reached: '实际目标达成',
  goal_missed: '实际目标未达成' } as const
export type Feedback = keyof typeof feedbackLabels

type PolicyResult = { decision: 'NO_ACTION'; reason: 'paused' | 'disabled' | 'evidence' } |
  { decision: 'DEFER'; reason: 'quiet' | 'muted' | 'budget' | 'cooldown' } |
  { decision: 'SUGGEST' | 'REQUEST_CONFIRMATION' | 'EXECUTE_AUTHORIZED' }

export function decideIntervention(proposal: Proposal, settings: InterventionSettings, now: string, zone: string,
  seen: Notice[], authorized = false): PolicyResult {
  if (!proposal.evidenceIds.length) return { decision: 'NO_ACTION', reason: 'evidence' }
  if (authorized && proposal.revision) return { decision: 'EXECUTE_AUTHORIZED' }
  if (settings.paused) return { decision: 'NO_ACTION', reason: 'paused' }
  if (settings.disabled.includes(proposal.kind)) return { decision: 'NO_ACTION', reason: 'disabled' }
  const at = timeInZone(now, zone)
  const { quietFrom: from, quietUntil: until } = settings
  const quiet = from < until ? at >= from && at < until : from > until && (at >= from || at < until)
  if (quiet) return { decision: 'DEFER', reason: 'quiet' }
  if (settings.mutedUntil && settings.mutedUntil > now) return { decision: 'DEFER', reason: 'muted' }
  if (!seen.some(notice => notice.key === proposal.key)) {
    const today = dateInZone(now, zone)
    if (seen.filter(notice => dateInZone(notice.at, zone) === today).length >= settings.dailyBudget) {
      return { decision: 'DEFER', reason: 'budget' }
    }
    const cutoff = Date.parse(now) - 4 * 3_600_000
    if (seen.some(notice => notice.kind === proposal.kind && Date.parse(notice.at) > cutoff)) {
      return { decision: 'DEFER', reason: 'cooldown' }
    }
  }
  return { decision: proposal.revision ? 'REQUEST_CONFIRMATION' : 'SUGGEST' }
}

export function planNotices(proposals: Proposal[], policy: InterventionSettings, now: string, zone: string, seen: Notice[]) {
  const queue = [...seen]
  const displayed: Proposal[] = []
  const deferred: Extract<PolicyResult, { decision: 'DEFER' }>['reason'][] = []
  for (const proposal of proposals) {
    const result = decideIntervention(proposal, policy, now, zone, queue)
    if (result.decision === 'DEFER') deferred.push(result.reason)
    if (result.decision === 'SUGGEST' || result.decision === 'REQUEST_CONFIRMATION') {
      displayed.push(proposal)
      if (!queue.some(notice => notice.key === proposal.key)) queue.push({ key: proposal.key, kind: proposal.kind, at: now })
    }
  }
  return { displayed, deferred, notices: queue }
}
