import { authorizedFetch, responseData, type Session } from './identity'
import { dimensions, dimensionState, domainNames, type Domain, type LifeTwin } from './lifeTwin'
import { openSnapshot, sealSnapshot, type PersonalEnvelope, type SyncVersion } from './personalSync'

const summaryAad = 'YiLian ORCHESTRA life twin summary v1'
const maturity = { observation: 'initial_observation', baseline: 'initial_baseline', verified: 'verified_routine' } as const
export const summaryMaturity = { initial_observation: '初步观察', initial_baseline: '初步基线', verified_routine: '已验证规律' } as const
type SummaryMaturity = keyof typeof summaryMaturity
export interface LifeTwinSummary {
  schema_version: 1
  generated_at: string
  domains: { domain: Domain; maturity: SummaryMaturity; sample_count: number }[]
}

export function makeSummary(state: LifeTwin, selected: Domain[], now: string): LifeTwinSummary {
  const domains = dimensions.flatMap(([domain]) => {
    if (!selected.includes(domain)) return []
    const result = dimensionState(state, domain, now)
    return result.maturity === 'unknown' ? [] : [{ domain, maturity: maturity[result.maturity], sample_count: result.sampleCount }]
  })
  return { schema_version: 1, generated_at: now, domains }
}

export const sealSummary = (value: LifeTwinSummary, passphrase: string) => sealSnapshot(value, passphrase, summaryAad)

export async function openSummary(envelope: PersonalEnvelope, passphrase: string): Promise<LifeTwinSummary> {
  const value = await openSnapshot(envelope, passphrase, summaryAad) as LifeTwinSummary | null
  if (!value || value.schema_version !== 1 || typeof value.generated_at !== 'string' ||
    !Number.isFinite(Date.parse(value.generated_at)) || !Array.isArray(value.domains) ||
    value.domains.length < 1 || value.domains.length > dimensions.length || Object.keys(value).length !== 3 ||
    value.domains.some(row => !row || Object.keys(row).length !== 3 ||
      !Object.hasOwn(domainNames, row.domain) || !Object.hasOwn(summaryMaturity, row.maturity) ||
      !Number.isSafeInteger(row.sample_count) || row.sample_count < 1) ||
    new Set(value.domains.map(row => row.domain)).size !== value.domains.length) {
    throw new Error('已解密的生活孪生摘要不符合当前格式。')
  }
  return value
}

export async function summaryExchange(identity: Session, method: 'GET' | 'PUT' | 'DELETE', body?: object): Promise<SyncVersion> {
  return responseData<SyncVersion>(await authorizedFetch('/life-twin/summary-sync', {
    method, cache: 'no-store', headers: body ? { 'Content-Type': 'application/json' } : undefined,
    body: body ? JSON.stringify(body) : undefined,
  }, identity))
}
