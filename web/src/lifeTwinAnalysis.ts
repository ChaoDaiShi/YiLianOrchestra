import type { Domain, LifeEvent, Source } from './lifeTwin'

export const MODEL_VERSION = 'life-twin/1.1'
export const HISTORY_DAYS = 56
const dayMs = 86_400_000
const eventWeights = { user_reported: 1, direct_observation: 1, proxy_observation: 0.5, planned: 0, outcome: 1 }
export const effectiveWeight = (event: LifeEvent) => (event.confidence ?? 1) * eventWeights[event.evidenceKind]
export type Period = 'all' | 'weekday' | 'weekend' | 'day_1' | 'day_2' | 'day_3' | 'day_4' | 'day_5' | 'day_6' | 'day_7'
export type RoutineMaturity = 'early_observation' | 'early_baseline' | 'verified_routine'
export type Interval = { start: number; end: number }
export type ObservationCoverage = Interval & { source: Source; checkedAt: number; status: 'observed' | 'unavailable' | 'revoked' }

const clocks = new Map<string, Intl.DateTimeFormat>()
const dates = new Map<string, Intl.DateTimeFormat>()
function localDate(at: number, zone: string) {
  if (!dates.has(zone)) dates.set(zone, new Intl.DateTimeFormat('sv-SE', { timeZone: zone, dateStyle: 'short' }))
  return dates.get(zone)!.format(at)
}
export function firstInstantOfDay(date: string, zone: string) {
  const utc = Date.parse(date)
  let lower = utc - dayMs
  let upper = utc + dayMs
  while (lower < upper) {
    const point = Math.floor((lower + upper) / 2)
    if (localDate(point, zone) >= date) upper = point
    else lower = point + 1
  }
  if (localDate(lower, zone) !== date) throw new Error('该日期在所选时区不存在。')
  return new Date(lower).toISOString()
}
function localClock(at: number, zone: string) {
  if (!clocks.has(zone)) clocks.set(zone, new Intl.DateTimeFormat('sv-SE', { timeZone: zone, hourCycle: 'h23',
    hour: '2-digit', minute: '2-digit', second: '2-digit' }))
  const [h, m, s] = clocks.get(zone)!.format(at).split(':').map(Number)
  return h * 60 + m + s / 60
}
const localDay = (event: LifeEvent) => event.day ?? localDate(Date.parse(event.occurredAt), event.timezone)

function coveredDates(start: number, end: number, zone: string) {
  const dates = []
  const stop = Date.parse(localDate(end - 1, zone))
  for (let at = Date.parse(localDate(start, zone)); at <= stop; at += dayMs) dates.push(at)
  return dates
}

export function sourceQuality(windows: ObservationCoverage[], start: number, end: number, zone: string) {
  const present = windows.filter(row => row.checkedAt <= end && row.start < end && row.end > start)
  const observed: Interval[] = []
  for (const row of present.filter(row => row.status === 'observed').sort((a, b) => a.start - b.start)) {
    const interval = { start: Math.max(row.start, start), end: Math.min(row.end, end) }
    const previous = observed.at(-1)
    if (previous && previous.end >= interval.start) previous.end = Math.max(previous.end, interval.end)
    else if (interval.end > interval.start) observed.push(interval)
  }
  const missing: Interval[] = []
  let cursor = start
  for (const row of observed) {
    if (cursor < row.start) missing.push({ start: cursor, end: row.start })
    cursor = row.end
  }
  if (cursor < end) missing.push({ start: cursor, end })
  const completeness = present.length ? observed.reduce((sum, row) => sum + row.end - row.start, 0) / (end - start) : null
  const observedDays = new Set(observed.flatMap(row => coveredDates(row.start, row.end, zone))).size
  const theoreticalDays = coveredDates(start, end, zone).length
  const reliability = completeness === null ? 'unknown' : completeness >= 0.8 && observedDays >= 12 ? 'high' :
    completeness >= 0.5 ? 'partial' : 'limited'
  return { observed, missing, completeness, observedDays, theoreticalDays, reliability, unavailable: present.filter(row => row.status !== 'observed') }
}

type Sample = { value: number; weight: number }
export function quantile(values: Sample[], fraction: number): number {
  const sorted = [...values].sort((a, b) => a.value - b.value)
  const limit = sorted.reduce((sum, sample) => sum + sample.weight, 0) * fraction
  let total = 0
  for (const [index, sample] of sorted.entries()) {
    total += sample.weight
    if (total > limit) return sample.value
    if (Math.abs(total - limit) < 1e-9 && index !== sorted.length - 1) return (sample.value + sorted[index + 1].value) / 2
  }
  return sorted.at(-1)!.value
}

function stats(samples: Sample[]) {
  if (samples.length === 0) return null
  const median = quantile(samples, 0.5)
  const mad = quantile(samples.map(row => ({ ...row, value: Math.abs(row.value - median) })), 0.5)
  const q1 = quantile(samples, 0.25)
  const q3 = quantile(samples, 0.75)
  const halves = Math.floor(samples.length / 2)
  const older = samples.slice(0, samples.length - halves)
  const trend = samples.length >= 6 ? quantile(samples.slice(-halves), 0.5) - quantile(older, 0.5) : null
  const ewma = samples.slice(1).reduce((last, row) => last + 0.3 * row.weight * (row.value - last), samples[0].value)
  return { median, mad, q1, q3, ewma, trend }
}

const wrap = (value: number) => (value % 1440 + 1440) % 1440
export const clockDifference = (value: number, anchor: number) => (value - anchor + 2160) % 1440 - 720
const toClock = (event: LifeEvent) => localClock(Date.parse(event.occurredAt), event.timezone)
export const clockLabel = (value: number) => new Date(wrap(Math.round(value)) * 60_000).toISOString().slice(11, 16)

function circularStats(samples: Sample[]) {
  const angle = 2 * Math.PI / 1440
  const [x, y] = samples.reduce(([x, y], row) =>
    [x + row.weight * Math.cos(row.value * angle), y + row.weight * Math.sin(row.value * angle)], [0, 0])
  const anchor = wrap(Math.atan2(y, x) / angle)
  const measure = stats(samples.map(row => ({ ...row, value: clockDifference(row.value, anchor) })))!
  return { ...measure, median: wrap(measure.median + anchor), q1: wrap(measure.q1 + anchor),
    q3: wrap(measure.q3 + anchor), ewma: wrap(measure.ewma + anchor) }
}

export function periodFor(event: LifeEvent): Period[] {
  const weekDay = new Date(localDay(event)).getUTCDay() || 7
  return ['day_' + weekDay as Period, weekDay >= 6 ? 'weekend' : 'weekday', 'all']
}

const seriesType = (event: LifeEvent) => event.kind === 'appointment' ? 'agenda' : event.kind
const unitFor = (event: LifeEvent) => event.cents !== undefined ? 'CNY' : event.minutes !== undefined ? 'minutes' : null
const categoryFor = (event: LifeEvent) => event.title

export function knownObservations(events: LifeEvent[], now: string, cutoff = Date.parse(now) - HISTORY_DAYS * dayMs) {
  const end = Date.parse(now)
  const ids = new Set<string>()
  const references = new Set<string>()
  return events.filter(event => {
    const at = Date.parse(event.occurredAt)
    const occurred = event.day ? event.day <= localDate(end, event.timezone) : at <= end
    if (at < cutoff || !occurred || Date.parse(event.observedAt) > end || effectiveWeight(event) <= 0 ||
      (event.endedAt && Date.parse(event.endedAt) > end) ||
      (event.retentionUntil && Date.parse(event.retentionUntil) <= end)) return false
    const key = JSON.stringify([event.sourceType, event.sourceReference ?? event.id, seriesType(event), at])
    if (ids.has(event.id)) return false
    ids.add(event.id)
    if (references.has(key)) return false
    references.add(key)
    return true
  }).sort((a, b) => Date.parse(a.occurredAt) - Date.parse(b.occurredAt))
}

function featureSample(records: LifeEvent[]) {
  const days = new Map<string, LifeEvent[]>()
  for (const event of records) {
    const date = localDay(event)
    const rows = days.get(date) ?? []
    rows.push(event)
    days.set(date, rows)
  }
  const weights = new Map<string, number>()
  let effective = 0
  for (const day of days.values()) {
    const dayWeight = Math.max(...day.map(effectiveWeight))
    const total = day.reduce((sum, event) => sum + effectiveWeight(event), 0)
    effective += dayWeight
    for (const row of day) weights.set(row.id, effectiveWeight(row) / total * dayWeight)
  }
  return { days, weights, effective }
}

export function routineBaselines(events: LifeEvent[], now: string, coverage: ObservationCoverage[] = []) {
  const end = Date.parse(now)
  const start = end - HISTORY_DAYS * dayMs
  const series = new Map<string, LifeEvent[]>()
  for (const event of knownObservations(events, now, start)) {
    if (event.shape === 'state_change') continue
    const key = JSON.stringify([event.domain, seriesType(event), categoryFor(event), unitFor(event), event.sourceType])
    const rows = series.get(key) ?? []
    rows.push(event)
    series.set(key, rows)
  }
  return [...series.values()].flatMap(records => {
    const latest = records.at(-1)!
    const quality = sourceQuality(coverage.filter(row => row.source === latest.sourceType), start, end, latest.timezone)
    const periods = new Map<Period, LifeEvent[]>()
    for (const event of records) {
      for (const period of periodFor(event)) {
        const rows = periods.get(period) ?? []
        rows.push(event)
        periods.set(period, rows)
      }
    }
    return [...periods].map(([period, rows]) => {
      const { days, weights, effective } = featureSample(rows)
      const eventWeight = (event: LifeEvent) => weights.get(event.id)!
      const clock = circularStats(rows.map(event => ({ value: toClock(event), weight: eventWeight(event) })))
      const duration = stats(rows.flatMap(event => event.minutes === undefined ? [] : [{ value: event.minutes, weight: eventWeight(event) }]))
      const numeric = stats(rows.flatMap(event => event.cents === undefined ? [] : [{ value: event.cents / 100, weight: eventWeight(event) }]))
      let maturity: RoutineMaturity = days.size >= 3 && effective >= 3 ? 'early_baseline' : 'early_observation'
      const sampleSpan = Date.parse(localDate(end, latest.timezone)) - Date.parse(localDate(Date.parse(rows[0].occurredAt), latest.timezone))
      if (days.size >= 16 && effective >= 12 && quality.reliability === 'high' && sampleSpan >= 28 * dayMs) {
        const [past, recent] = [[...days.values()].slice(0, -4), [...days.values()].slice(-4)]
        const history = circularStats(past.map(([event]) => ({ value: toClock(event), weight: effectiveWeight(event) })))
        if (recent.every(([event]) => Math.abs(clockDifference(toClock(event), history.median)) <= Math.max(45, history.mad * 3))) {
          maturity = 'verified_routine'
        }
      }
      return { domain: latest.domain as Domain, type: seriesType(latest), source: latest.sourceType,
        title: latest.title, period, rawCount: rows.length, days: days.size, effective, coverage: quality,
        duration, numeric, clock, maturity, evidence: rows, start: localDay(rows[0]), end: localDay(rows.at(-1)!) }
    })
  })
}
