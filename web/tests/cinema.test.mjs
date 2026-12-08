import assert from 'node:assert/strict'
import { test } from 'node:test'
import { amountInCents, chooseCinema, refreshCinemaQuote, showingId } from '../src/cinema.ts'

const now = Date.parse('2026-12-07T12:00:00Z')
const id = (number, cinema = 'venue') => showingId('fixture', cinema, number, '2026-12-07T14:00:00Z')
const sample = (number, total, format, evidence = {}, validUntil = null) => ({
  id: id(number), label: number, format, total, evidence, validUntil, origin: 'manual',
})
const unknown = sample('A', 6200, 'imax')
const verified = sample('B', 7800, 'imax', { frame: '本场放映方确认有扩展画幅' })
const regular = sample('C', 5400, 'standard')

test('same-format offers keep distinct showing and venue identity', () => {
  assert.notEqual(unknown.id, verified.id)
  assert.notEqual(id('A'), id('A', 'other venue'))
  for (const offers of [[unknown, verified, regular], [regular, verified, unknown]]) {
    const result = chooseCinema(offers, 9000, 'frame', now)
    assert.equal(result.status, 'recommended')
    assert.equal(result.offer.id, verified.id)
    assert.equal(result.premium, 2400)
  }
})
test('same options, different preference and one-off total cap', () => {
  const offers = [unknown, verified, regular]
  assert.equal(chooseCinema(offers, 9000, 'cost', now).offer.id, regular.id)
  const constrained = chooseCinema(offers, 7500, 'frame', now)
  assert.equal(constrained.status, 'no_confirmed_match')
  assert.equal(constrained.fallback.id, regular.id)
  assert.equal(chooseCinema(offers, 9000, 'frame', now).offer.id, verified.id)
})
test('provider format, whitespace and an unrelated benefit do not prove frame', () => {
  const provider = { ...unknown, origin: 'provider', providerFormat: 'IMAX 1.43', evidence: { frame: '  ', sound: '音轨证据' } }
  assert.equal(chooseCinema([provider], 9000, 'frame', now).status, 'no_confirmed_match')
  assert.equal(chooseCinema([provider], 9000, 'sound', now).offer.id, unknown.id)
})
test('expired and malformed quotes are excluded; cutoff is exclusive', () => {
  for (const validUntil of ['2026-12-07T12:00:00Z', 'not a timestamp']) {
    assert.equal(chooseCinema([{ ...verified, validUntil }], null, 'frame', now).status, 'no_quote')
  }
  assert.equal(chooseCinema([{ ...unknown, total: NaN }], null, 'cost', now).status, 'no_quote')
  assert.equal(chooseCinema([verified], 7500, 'cost', now).status, 'over_budget')
})
test('exact total cap and tie are deterministic', () => {
  assert.equal(amountInCents('78.01'), 7801)
  assert.equal(amountInCents('-1'), null)
  assert.equal(chooseCinema([verified], 7800, 'frame', now).offer.id, verified.id)
  const same = sample('D', 5400, 'standard')
  assert.equal(chooseCinema([same, regular], 5400, 'cost', now).offer.id, regular.id)
})

test('refreshing only amount and expiry keeps showing evidence and reranks against the same cap', () => {
  const before = { ...verified, origin: 'provider', hall: 'IMAX 1', providerFormat: 'IMAX' }
  const { origin, evidence, ...quote } = before
  const refreshed = refreshCinemaQuote({ ...quote, total: 8000, validUntil: '2026-12-07T13:00:00Z' }, before)
  assert.deepEqual(refreshed.evidence, evidence)
  assert.notEqual(refreshed.evidence, evidence)
  assert.equal(chooseCinema([refreshed, regular], 9000, 'frame', now).offer.total, 8000)
  assert.equal(chooseCinema([refreshed, regular], 7900, 'frame', now).status, 'no_confirmed_match')
})
test('new or materially changed showing cannot inherit old evidence', () => {
  const before = { ...verified, origin: 'provider', hall: 'IMAX 1', providerFormat: 'IMAX' }
  const { origin, evidence, ...quote } = before
  for (const change of [{ id: id('other') }, { label: 'other film' }, { hall: 'Hall 2' },
    { format: 'standard' }, { providerFormat: 'other tag' }]) {
    assert.deepEqual(refreshCinemaQuote({ ...quote, ...change }, before).evidence, {})
  }
  assert.deepEqual(refreshCinemaQuote(quote).evidence, {})
})
