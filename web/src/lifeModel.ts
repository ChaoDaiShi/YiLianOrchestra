import { amountInCents } from './cinema'
import { readIdentity } from './identity'

export const lifeTargets = ['lifeatlas', 'taskbridge', 'socialmirror'] as const
export type LifeTarget = typeof lifeTargets[number]
export type LifeRecordKind = 'goal' | 'rule' | 'preference' | 'observation' | 'memory'
export type CinemaWeight = 'cost' | 'frame' | 'sound'

export interface LifeRecordDraft {
  kind: LifeRecordKind
  content: string
  target: LifeTarget | 'all' | null
  keywords: string[]
}

export interface LifeRecord extends LifeRecordDraft {
  id: string
  active: boolean
}

type StoragePort = Pick<Storage, 'getItem' | 'setItem'>

export interface LifeModel {
  records: LifeRecord[]
  cinema: { enabled: boolean; budget: string; preference: CinemaWeight | null }
}

const storageKey = 'yilian-life-model-v1'

export function emptyModel(): LifeModel {
  return { records: [], cinema: { enabled: false, budget: '', preference: null } }
}

function activeModelKey(): string {
  const identity = readIdentity()
  return identity?.session_id ? storageKey + ':' + identity.user_id : storageKey
}

function loadModel(storage: StoragePort, key: string): LifeModel {
  try {
    const data = JSON.parse(storage.getItem(key) ?? 'null') as LifeModel | null
    if (data && Array.isArray(data.records) && data.cinema) return data
  } catch {
    return emptyModel()
  }
  return emptyModel()
}

export function readLifeModel(storage?: StoragePort): LifeModel {
  return loadModel(storage ?? localStorage, storage ? storageKey : activeModelKey())
}

export function readLegacyLifeModel(): LifeModel {
  return loadModel(localStorage, storageKey)
}

export function saveLifeModel(model: LifeModel, storage?: StoragePort) {
  (storage ?? localStorage).setItem(storage ? storageKey : activeModelKey(), JSON.stringify(model))
}

function normalized(text: string) {
  return text.normalize('NFKC').trim().toLowerCase()
}

export function splitKeywords(text: string): string[] {
  return text.split(/[，,、；;\s]+/u).map(value => value.trim()).filter(Boolean)
}

export function upsertRecord(model: LifeModel, draft: LifeRecordDraft, id?: string): LifeModel {
  const content = draft.content.trim()
  const keywords = draft.kind === 'memory' ? [...new Set(draft.keywords.map(value => value.trim()).filter(Boolean))] : []
  if (!content) throw new Error('请填写记录内容。')
  if (draft.kind === 'memory' && !keywords.length) throw new Error('请为私有记忆填写至少一个关键词。')
  if (draft.kind === 'rule' && !draft.target) throw new Error('请选择准则的限制范围。')

  const previous = model.records.find(record => record.id === id)
  const target = draft.kind === 'observation' || draft.kind === 'memory' ? null : draft.target
  const record = { kind: draft.kind, content, keywords, target, id: previous?.id ?? crypto.randomUUID(),
    active: previous?.active ?? true }
  const records = previous ? model.records.map(item => item.id === previous.id ? record : item) : [record, ...model.records]
  return { ...model, records }
}

export function setRecordActive(model: LifeModel, id: string, active: boolean): LifeModel {
  return { ...model, records: model.records.map(record => record.id === id ? { ...record, active } : record) }
}

export function removeRecord(model: LifeModel, id: string): LifeModel {
  return { ...model, records: model.records.filter(record => record.id !== id) }
}

export function blocksTarget(model: LifeModel, target: LifeTarget): boolean {
  return model.records.some(record => record.kind === 'rule' && record.active &&
    (record.target === 'all' || record.target === target))
}

export function readCinemaPreferences(storage?: StoragePort): { budget: string; preference: CinemaWeight } | null {
  const model = readLifeModel(storage)
  const { enabled, budget, preference } = model.cinema
  if (!enabled || blocksTarget(model, 'lifeatlas') || !preference) return null
  return { budget, preference }
}

export function validCinemaBudget(budget: string): boolean {
  return !budget.trim() || amountInCents(budget) !== null
}

export function nextSteps(model: LifeModel) {
  return lifeTargets.filter(target => !blocksTarget(model, target)).map(target => {
    const reasons = model.records.filter(record => record.active && record.target === target &&
      (record.kind === 'goal' || record.kind === 'preference'))
    const goalCount = reasons.filter(record => record.kind === 'goal').length
    return { target, reasons, goalCount }
  }).filter(step => step.reasons.length > 0)
    .sort((left, right) => right.goalCount - left.goalCount || right.reasons.length - left.reasons.length)
}

export function searchMemories(model: LifeModel, query: string) {
  const terms = [...new Set(splitKeywords(query).map(normalized))].filter(Boolean)
  if (!terms.length) return []
  return model.records.filter(record => record.kind === 'memory' && record.active).flatMap(record => {
    const content = normalized(record.content)
    const tags = record.keywords.map(keyword => ({ label: keyword, value: normalized(keyword) }))
    if (!terms.every(term => content.includes(term) || tags.some(tag => tag.value.includes(term)))) return []
    const keywords = tags.filter(tag => terms.some(term => tag.value.includes(term))).map(tag => tag.label)
    return [{ record, keywords, contentTerms: terms.filter(term => content.includes(term)) }]
  }).sort((left, right) => right.keywords.length - left.keywords.length)
}
