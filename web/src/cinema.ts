export type CinemaFormat = 'standard' | 'imax' | 'dolby_cinema' | 'dolby_atmos'

export interface ImportedCinemaQuote {
  format: CinemaFormat
  label: string
  total: number
  validUntil: string
}

export interface CinemaCatalog {
  pricing_status: 'unavailable'
  options: {
    id: CinemaFormat
    label: string
    claim: {
      id: string
      topic: string
      region: string
      risk: 'low'
      version: number
      review_due: string
      summary: string
      details: string
      applies_when: string
      sources: { publisher: string; url: string; accessed_at: string; license: string; validity: string }[]
    }
  }[]
}

export function amountInCents(input: string): number | null {
  if (!/^\d{1,9}(?:\.\d{1,2})?$/.test(input.trim())) return null
  return Math.round(Number(input) * 100)
}
