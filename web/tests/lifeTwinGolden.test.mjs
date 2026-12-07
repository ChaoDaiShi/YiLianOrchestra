import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

const data = await readFile(new URL('../../contracts/life-twin/golden-v1.1.tsv', import.meta.url), 'utf8')
const cases = []
for (const line of data.split(/\r?\n/u).filter(row => row.trim() && !row.startsWith('#'))) {
  const [tag, ...values] = line.split('\t')
  if (tag === 'case') cases.push({ values, rows: [] })
  else cases.at(-1).rows.push([tag, ...values])
}

let server, model, analysis
before(async () => {
  server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false,
    server: { middlewareMode: true, ws: false },
  })
  model = await server.ssrLoadModule('/src/lifeTwin.ts')
  analysis = await server.ssrLoadModule('/src/lifeTwinAnalysis.ts')
})
after(async () => { await server?.close() })

const close = (actual, expected) => {
  if (expected === '-') assert.equal(actual, null)
  else assert.ok(Math.abs(actual - Number(expected)) <= 1e-6, String(actual) + ' differs from ' + expected)
}

for (const { values: [name, now, timezone], rows } of cases) {
  test('shared V1.1 fixture · ' + name, () => {
    const state = model.emptyTwin()
    for (const [tag, ...fields] of rows) {
      if (tag === 'event') {
        const [id, domain, type, occurredAt, observedAt, zone, source, ref, evidence, confidence, shape, end, value, unit, category] = fields
        state.events.push({
          id, domain, kind: type === 'agenda' ? 'appointment' : type,
          title: category === '-' ? id : category,
          occurredAt: new Date(occurredAt).toISOString(), observedAt: new Date(observedAt).toISOString(), timezone: zone,
          sourceType: source, consentScope: source, sourceReference: ref, evidenceKind: evidence, confidence: Number(confidence), shape,
          endedAt: end !== '-' ? new Date(end).toISOString() : undefined,
          minutes: unit === 'minutes' ? Number(value) : undefined, cents: unit === 'CNY' ? Math.round(Number(value) * 100) : undefined,
          privacyClass: 'local_private', retentionUntil: null, schemaVersion: 1,
        })
        state.consent[source] = true
      }
      if (tag === 'correct') {
        const [id, minutes, observedAt] = fields
        Object.assign(state.events.find(event => event.id === id), { minutes: Number(minutes), observedAt })
      }
      if (tag === 'revoke') state.consent[fields[0]] = false
      if (tag === 'budget') state.monthlyBudget = Math.round(Number(fields[0]) * 100)
    }
    const baselines = analysis.routineBaselines(state.events.filter(event => state.consent[event.sourceType]), now)
    for (const [tag, ...fields] of rows) {
      if (tag === 'baseline') {
        const [domain, type, source, period, rawCount, days, effective, duration, clock, coverage, maturity] = fields
        const actual = baselines.find(series => series.domain === domain && series.type === type &&
          series.source === source && series.period === period)
        if (maturity === 'no_evidence') {
          assert.equal(actual, undefined)
          continue
        }
        assert.ok(actual)
        assert.equal(actual.maturity, maturity)
        assert.equal(actual.rawCount, Number(rawCount))
        assert.equal(actual.days, Number(days))
        close(actual.effective, effective)
        close(actual.duration?.median ?? null, duration)
        close(actual.clock?.median ?? null, clock)
        assert.equal(actual.coverage.completeness !== null, coverage === 'true')
      }
      if (tag === 'finding') {
        const [kind, domains, evidence] = fields
        const actual = model.lifeProposals(state, now, timezone).find(finding => finding.kind === kind &&
          evidence.split(',').every(id => finding.evidenceIds.includes(id)))
        assert.ok(actual)
        assert.deepEqual([...actual.domains].sort(), domains.split(',').sort())
      }
    }
  })
}
