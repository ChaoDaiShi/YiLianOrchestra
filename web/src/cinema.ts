export type CinemaFormat = 'standard' | 'imax' | 'dolby_cinema' | 'dolby_atmos'

export type CinemaPreference = 'cost' | 'frame' | 'sound'
export type CinemaBenefit = Exclude<CinemaPreference, 'cost'>

export interface CinemaOffer {
  id: string
  format: CinemaFormat
  label: string
  total: number
  validUntil: string | null
  origin: 'manual' | 'provider'
  hall?: string
  providerFormat?: string | null
  quoteSource?: string
  evidence: Partial<Record<CinemaBenefit, string>>
}

export type ImportedCinemaQuote = Omit<CinemaOffer, 'origin' | 'evidence'>

export function showingId(provider: string, cinema: string, showing: string, startsAt: string): string {
  return JSON.stringify([provider, cinema, showing, startsAt])
}

export function refreshCinemaQuote(quote: ImportedCinemaQuote, previous?: CinemaOffer): CinemaOffer {
  const sameShowing = previous?.origin === 'provider' && previous.id === quote.id
    && previous.label === quote.label && previous.hall === quote.hall
    && previous.format === quote.format && previous.providerFormat === quote.providerFormat
  return { ...quote, origin: 'provider', evidence: sameShowing ? { ...previous.evidence } : {} }
}

export function isCurrentOffer(offer: CinemaOffer, now: number): boolean {
  return offer.validUntil === null || Date.parse(offer.validUntil) > now
}

export function chooseCinema(
  offers: CinemaOffer[], budget: number | null, preference: CinemaPreference, now: number,
) {
  const available = offers.filter(offer => Number.isSafeInteger(offer.total) && offer.total >= 0
    && isCurrentOffer(offer, now))
  const affordable = available.filter(offer => budget === null || offer.total <= budget)
    .sort((a, b) => a.total - b.total || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0))
  const cheapest = affordable[0]
  if (!cheapest) return { status: available.length ? 'over_budget' : 'no_quote' } as const
  if (preference === 'cost') return { status: 'recommended', offer: cheapest, premium: 0 } as const
  const supported = affordable.find(offer => !!offer.evidence[preference]?.trim())
  if (!supported) return { status: 'no_confirmed_match', fallback: cheapest } as const
  return { status: 'recommended', offer: supported, premium: supported.total - cheapest.total } as const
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
