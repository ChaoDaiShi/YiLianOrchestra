export type GoalStatus = 'CREATED' | 'PROPOSED' | 'APPROVED' | 'REPLANNING' | 'COMPLETED'

export interface Session {
  user_id: string
  display_name: string
  token: string
}

export interface Participant {
  id: string
  display_name: string
  role: 'owner' | 'member'
}

export interface Candidate {
  id: string
  start_at: string
  end_at: string
  invalidated: boolean
  accepted_count: number
  rejected_count: number
  my_evaluation: boolean | null
  approval_count: number
  my_approved: boolean
}

export interface Goal {
  id: string
  title: string
  invite_code: string | null
  status: GoalStatus
  revision: number
  plan_revision: number
  participants: Participant[]
  candidates: Candidate[]
  active_candidate_id: string | null
  events: { kind: string; created_at: string; description: string }[]
  receipt: { candidate_id: string; note: string; recorded_at: string; actor_id: string } | null
}

export class ApiError extends Error {
  constructor(readonly status: number, message: string) {
    super(message)
  }
}

const pendingCommands = new Map<string, string>()

function commandKey(command: string): string {
  const existing = pendingCommands.get(command)
  if (existing) return existing

  const random = crypto.getRandomValues(new Uint8Array(16))
  const key = Array.from(random, byte => byte.toString(16).padStart(2, '0')).join('')
  pendingCommands.set(command, key)
  return key
}

export async function request<T>(path: string, actor?: Session, body?: object): Promise<T> {
  const headers = new Headers()
  const method = body ? 'POST' : 'GET'
  const serialized = body ? JSON.stringify(body) : undefined
  const command = serialized ? JSON.stringify([method, path, serialized, actor?.user_id]) : undefined

  if (actor) headers.set('Authorization', 'Bearer ' + actor.token)
  if (command) {
    headers.set('Content-Type', 'application/json')
    headers.set('Idempotency-Key', commandKey(command))
  }

  const response = await fetch('/v1' + path, { method, headers, body: serialized })
  if (!response.ok) {
    const payload = await response.json().catch(() => null)
    if (command && response.status >= 400 && response.status < 500 && response.status !== 408) {
      pendingCommands.delete(command)
    }
    throw new ApiError(response.status, typeof payload?.detail === 'string' ? payload.detail : '')
  }

  // A success is definitive once its body has reached the client.
  const payload: T = await response.json()
  if (command) pendingCommands.delete(command)
  return payload
}

const goalPath = (id: string) => '/goals/' + encodeURIComponent(id)

export const api = {
  createSession: (display_name: string) => request<Session>('/sessions', undefined, { display_name }),
  list: (actor: Session) => request<Goal[]>('/goals', actor),
  read: (actor: Session, id: string) => request<Goal>(goalPath(id), actor),
  join: (actor: Session, id: string, invite_code: string) =>
    request<Goal>(goalPath(id) + '/join', actor, { expected_revision: 0, invite_code }),
  evaluate: (actor: Session, goal: Goal, candidate_id: string, acceptable: boolean) =>
    request<Goal>(goalPath(goal.id) + '/evaluate', actor, { expected_revision: goal.revision, candidate_id, acceptable }),
  approve: (actor: Session, goal: Goal, candidate_id: string) =>
    request<Goal>(goalPath(goal.id) + '/approve', actor, { expected_revision: goal.revision, candidate_id }),
}
