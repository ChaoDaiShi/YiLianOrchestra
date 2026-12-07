import { authorizedFetch, responseData, type Session } from './identity'
import { lifeTargets, type LifeModel, type LifeRecord } from './lifeModel'

const alg = 'A256GCM-PBKDF2-SHA256'
const encoder = new TextEncoder()
const modelAad = 'YiLian ORCHESTRA personal model v1'
const allowedKinds = new Set(['goal', 'rule', 'preference', 'observation', 'memory'])
const allowedTargets = new Set([null, 'all', ...lifeTargets])
const allowedCinema = new Set([null, 'cost', 'frame', 'sound'])
export type ModelChoice = 'local' | 'remote'

export interface PersonalEnvelope {
  alg: typeof alg
  salt: string
  nonce: string
  ciphertext: string
}

export interface SyncVersion {
  revision: number
  envelope: PersonalEnvelope | null
  updated_at: string | null
}

function toBase64(bytes: Uint8Array): string {
  let binary = ''
  for (let offset = 0; offset < bytes.length; offset += 8192) {
    binary += String.fromCharCode(...bytes.subarray(offset, offset + 8192))
  }
  return btoa(binary)
}

const fromBase64 = (raw: string) => Uint8Array.from(atob(raw), c => c.charCodeAt(0))

async function modelKey(passphrase: string, salt: Uint8Array<ArrayBuffer>): Promise<CryptoKey> {
  const material = await crypto.subtle.importKey('raw', encoder.encode(passphrase), 'PBKDF2', false, ['deriveKey'])
  return crypto.subtle.deriveKey({ name: 'PBKDF2', hash: 'SHA-256', salt, iterations: 600_000 }, material,
    { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt'])
}

export async function sealModel(model: LifeModel, passphrase: string): Promise<PersonalEnvelope> {
  return sealSnapshot(model, passphrase, modelAad)
}

export async function sealSnapshot(value: object, passphrase: string, context: string): Promise<PersonalEnvelope> {
  const bytes = encoder.encode(JSON.stringify(value))
  if (bytes.length + 16 > 1024 * 1024) throw new Error('当前数据超过同步大小上限。')
  const salt = crypto.getRandomValues(new Uint8Array(16))
  const nonce = crypto.getRandomValues(new Uint8Array(12))
  const key = await modelKey(passphrase, salt)
  const data = await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce, additionalData: encoder.encode(context) }, key, bytes)
  return { alg, salt: toBase64(salt), nonce: toBase64(nonce), ciphertext: toBase64(new Uint8Array(data)) }
}

function isModel(value: unknown): value is LifeModel {
  if (!value || typeof value !== 'object') return false
  const model = value as LifeModel
  if (!Array.isArray(model.records) || !model.cinema) return false
  const ids = new Set<string>()
  for (const record of model.records) {
    if (!record || typeof record.id !== 'string' || !record.id || ids.has(record.id)
      || typeof record.content !== 'string' || typeof record.active !== 'boolean'
      || !allowedKinds.has(record.kind) || !allowedTargets.has(record.target)
      || !Array.isArray(record.keywords) || !record.keywords.every(phrase => typeof phrase === 'string')) return false
    ids.add(record.id)
  }
  return typeof model.cinema.enabled === 'boolean' && typeof model.cinema.budget === 'string'
    && allowedCinema.has(model.cinema.preference)
}

export async function openModel(envelope: PersonalEnvelope, passphrase: string): Promise<LifeModel> {
  const parsed = await openSnapshot(envelope, passphrase, modelAad)
  if (!isModel(parsed)) throw new Error('已解密的个人模型不符合当前格式。')
  return parsed
}

export async function openSnapshot(envelope: PersonalEnvelope, passphrase: string, context: string): Promise<unknown> {
  if (envelope.alg !== alg) throw new Error('无法读取此版本的加密快照。')
  const salt = fromBase64(envelope.salt)
  const nonce = fromBase64(envelope.nonce)
  const key = await modelKey(passphrase, salt)
  try {
    const data = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: nonce, additionalData: encoder.encode(context) }, key,
      fromBase64(envelope.ciphertext))
    return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(data))
  } catch {
    throw new Error('同步口令不匹配，或加密快照已损坏。')
  }
}

function equivalentRecord(a: LifeRecord, b: LifeRecord): boolean {
  return a.id === b.id && a.kind === b.kind && a.content === b.content && a.target === b.target && a.active === b.active
    && a.keywords.length === b.keywords.length && a.keywords.every((value, index) => value === b.keywords[index])
}

export function compareModels(local: LifeModel, remote: LifeModel) {
  const current = new Map(local.records.map(record => [record.id, record]))
  const differences = remote.records.flatMap(record => {
    const existing = current.get(record.id)
    return existing && !equivalentRecord(existing, record) ? [{ id: record.id, local: existing, remote: record }] : []
  })
  const cinemaDiffers = local.cinema.enabled !== remote.cinema.enabled ||
    local.cinema.budget !== remote.cinema.budget || local.cinema.preference !== remote.cinema.preference
  return { differences, cinemaDiffers,
    localOnly: local.records.filter(row => !remote.records.some(candidate => candidate.id === row.id)).length,
    remoteOnly: remote.records.filter(row => !current.has(row.id)).length }
}

export function mergeModels(local: LifeModel, remote: LifeModel, choices: Record<string, ModelChoice>,
                            cinemaChoice?: ModelChoice): LifeModel {
  const review = compareModels(local, remote)
  if (review.differences.some(change => !choices[change.id]) || (review.cinemaDiffers && !cinemaChoice)) {
    throw new Error('请逐项确认冲突采用的版本。')
  }
  const records = new Map(local.records.map(record => [record.id, record]))
  for (const record of remote.records) {
    if (!records.has(record.id) || choices[record.id] === 'remote') records.set(record.id, record)
  }
  return { records: [...records.values()], cinema: cinemaChoice === 'remote' ? remote.cinema : local.cinema }
}

export async function syncExchange(identity: Session, method: 'GET' | 'PUT' | 'DELETE', body?: object): Promise<SyncVersion> {
  return responseData<SyncVersion>(await authorizedFetch('/personal-model/sync', {
    method, cache: 'no-store', headers: body ? { 'Content-Type': 'application/json' } : undefined,
    body: body ? JSON.stringify(body) : undefined,
  }, identity))
}
