import release from '../../contracts/product-release.json'

export interface Session {
  user_id: string
  display_name: string
  token: string
  /** Formal accounts use individually revocable sessions. */
  session_id?: string
  refresh_token?: string
  expires_at?: string
  refresh_expires_at?: string
  handle?: string
}

export interface AccountEnrollment extends Session {
  recovery_code?: string
}

export class ApiError extends Error {
  constructor(readonly status: number, message: string) {
    super(message)
  }
}

const sessionKey = 'yilian-orchestra-participant'
const apiBase = import.meta.env.BASE_URL + 'v1'
const protocolHeader = 'X-Orchestra-Protocol'
const renewals = new Map<string, Promise<Session | null>>()

export function readIdentity(): Session | null {
  try {
    return JSON.parse(sessionStorage.getItem(sessionKey) ?? localStorage.getItem(sessionKey) ?? 'null') as Session | null
  } catch {
    return null
  }
}

export function saveIdentity(value: AccountEnrollment): Session {
  const { recovery_code: _code, ...session } = value
  const stored = JSON.stringify(session)
  sessionStorage.setItem(sessionKey, stored)
  if (session.session_id) localStorage.removeItem(sessionKey)
  else localStorage.setItem(sessionKey, stored)
  return session
}

export function clearIdentity() {
  sessionStorage.removeItem(sessionKey)
  localStorage.removeItem(sessionKey)
}

export async function responseData<T>(response: Response): Promise<T> {
  if (!response.ok) {
    const error = await response.json().catch(() => null)
    throw new ApiError(response.status, typeof error?.detail === 'string' ? error.detail : '服务请求失败')
  }
  return response.status === 204 ? undefined as T : response.json()
}

async function renew(actor: Session): Promise<Session | null> {
  const id = actor.session_id
  const current = readIdentity()
  if (!id || current?.session_id !== id || !current.refresh_token) return null
  if (current.token !== actor.token) return current
  const inProgress = renewals.get(id)
  if (inProgress) return inProgress
  const pending = (async () => {
    const response = await fetch(apiBase + '/accounts/refresh', {
      method: 'POST', cache: 'no-store', headers: { 'Content-Type': 'application/json', [protocolHeader]: String(release.protocol.max) },
      body: JSON.stringify({ refresh_token: current.refresh_token }),
    })
    if (response.status === 401) {
      if (readIdentity()?.session_id === id) clearIdentity()
      return null
    }
    const updated = await responseData<Session>(response)
    if (readIdentity()?.session_id !== id) return null
    return saveIdentity({ ...current, ...updated })
  })()
  renewals.set(id, pending)
  try {
    return await pending
  } finally {
    renewals.delete(id)
  }
}

export async function authorizedFetch(path: string, init: RequestInit = {}, identity?: Session | null): Promise<Response> {
  const headers = new Headers(init.headers)
  headers.set(protocolHeader, String(release.protocol.max))
  const stored = readIdentity()
  const actor = identity?.session_id && identity.session_id === stored?.session_id ? stored : identity
  if (actor) headers.set('Authorization', 'Bearer ' + actor.token)
  const first = await fetch(apiBase + path, { ...init, headers })
  if (first.status !== 401 || !actor?.session_id) return first
  const updated = await renew(actor)
  if (!updated) return first
  headers.set('Authorization', 'Bearer ' + updated.token)
  return fetch(apiBase + path, { ...init, headers })
}

export async function accountRequest<T>(path: string, method: string, body?: object, identity?: Session | null): Promise<T> {
  const response = await authorizedFetch('/accounts' + path, {
    method, cache: 'no-store', headers: body ? { 'Content-Type': 'application/json' } : undefined,
    body: body ? JSON.stringify(body) : undefined,
  }, identity)
  return responseData<T>(response)
}
