import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

let server
let twin
let summary
before(async () => {
  server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false,
    server: { middlewareMode: true, ws: false },
  })
  twin = await server.ssrLoadModule('/src/lifeTwin.ts')
  summary = await server.ssrLoadModule('/src/lifeTwinSummary.ts')
})

after(async () => { await server?.close() })

const now = '2026-12-07T12:00:00.000Z'
const zone = 'Asia/Shanghai'
const evidence = (at, fields) => ({ dimension: 'D09', kind: 'observation', title: '晚间用机',
  start: at, timezone: zone, ...fields })

test('empty state covers all 16 dimensions and remains quiet', () => {
  const state = twin.emptyTwin()
  assert.equal(twin.dimensions.length, 16)
  assert.equal(twin.dimensionState(state, 'D09', now).maturity, 'unknown')
  assert.deepEqual(twin.lifeProposals(state, now), [])
})

test('manual observations remain private and revoking a source removes it from model evidence', () => {
  const start = '2026-12-06T14:00:00.000Z'
  const state = twin.saveEvent(twin.emptyTwin(), evidence(start), now)
  const observation = state.events[0]
  assert.equal(observation.occurredAt, start)
  assert.equal(observation.observedAt, now)
  assert.equal(observation.sourceType, 'manual')
  assert.equal(observation.evidenceKind, 'user_reported')
  assert.equal(observation.privacyClass, 'local_private')
  const revoked = twin.setConsent(state, 'manual', false)
  assert.equal(twin.dimensionState(revoked, 'D09', now).maturity, 'unknown')
  assert.equal(revoked.events.length, 1)
  assert.throws(() => twin.saveEvent(revoked, evidence(start), now), /授权/)
  assert.equal(twin.removeEvent(revoked, observation.id).events.length, 0)
})

test('initial baseline compares repeated comparable observations against a later duration', () => {
  let state = twin.emptyTwin()
  for (const [i, minutes] of [30, 32, 31, 80].entries()) {
    const day = String(i + 2).padStart(2, '0')
    state = twin.saveEvent(state, evidence(`2026-12-${day}T14:00:00.000Z`, {
      minutes,
    }), now)
  }
  const overview = twin.dimensionState(state, 'D09', now)
  assert.equal(overview.maturity, 'baseline')
  assert.equal(overview.baseline.medianMinutes, 31.5)
  const plan = twin.lifeProposals(state, now)[0]
  assert.equal(plan.kind, 'duration_shift')
  assert.equal(plan.evidenceIds.length, 4)
  assert.equal(twin.lifeProposals({ ...state, paused: true }, now).length, 0)
})

test('budget calculation compares reviewed expenses with an explicit monthly limit', () => {
  const csv = '日期,类别,金额\n2026-11-30,交通,5.00\n2026-12-01,交通,7.25\n2026-12-02,餐饮,18.75'
  const entries = twin.parseSpendingCsv(csv, zone)
  let state = { ...twin.emptyTwin(), monthlyBudget: 2500 }
  assert.throws(() => twin.importSpending(state, entries, now), /授权/)
  state = twin.setConsent(state, 'spending_import', true)
  state = twin.importSpending(state, entries, now)
  state = twin.importSpending(state, entries, now)
  assert.equal(state.events.length, 3)
  assert.equal(twin.budgetState(state, now, zone).remaining, -100)
  assert.throws(() => twin.parseSpendingCsv('日期,类别,金额\n2026-02-31,交通,6', zone), /日期/)
  assert.equal(twin.lifeProposals(state, now, zone)[0].kind, 'budget_limit')
})

test('a date-only expense counts from the local day boundary even when UTC is in the prior month', () => {
  const at = '2026-11-30T18:00:00Z'
  const rows = twin.parseSpendingCsv('日期,类别,金额\n2026-12-01,交通,2.50', zone)
  assert.equal(rows[0].start, '2026-11-30T16:00:00.000Z')
  const state = twin.importSpending(twin.setConsent(twin.emptyTwin(), 'spending_import', true), rows, at)
  assert.equal(twin.budgetState(state, at, zone).spent, 250)
})

test('travel-for-schedule overlap can be applied or declined with a local receipt', () => {
  let state = twin.emptyTwin()
  state = twin.saveEvent(state, evidence('2026-12-08T02:00:00Z', {
    kind: 'appointment', dimension: 'D02', title: '课程', end: '2026-12-08T03:00:00Z', travelMinutes: 45,
  }), now)
  state = twin.saveEvent(state, evidence('2026-12-08T01:00:00Z', {
    kind: 'task', dimension: 'D04', title: '复习', end: '2026-12-08T01:45:00Z',
  }), now)
  assert.equal(twin.dimensionState(state, 'D04', now).maturity, 'unknown')
  const [proposal] = twin.lifeProposals(state, now)
  assert.equal(proposal.kind, 'schedule_overlap')
  assert.equal(proposal.revision.start, '2026-12-08T03:00:00.000Z')
  const ignored = twin.respondToProposal(state, proposal, 'declined', now)
  assert.equal(ignored.events[0].occurredAt, state.events[0].occurredAt)
  assert.equal(twin.lifeProposals(ignored, now).length, 0)
  const applied = twin.respondToProposal(state, proposal, 'applied', now)
  assert.equal(applied.events.find(event => event.kind === 'task').occurredAt, proposal.revision.start)
  assert.equal(applied.interventions[0].status, 'applied')
  assert.equal(twin.lifeProposals(applied, now).length, 0)
})

test('schedule opportunity is opt-in and uses only a free slot between recorded appointments', () => {
  let state = twin.emptyTwin()
  state = twin.saveEvent(state, evidence('2026-12-08T02:00:00Z', {
    kind: 'appointment', dimension: 'D02', title: '课程', end: '2026-12-08T03:00:00Z',
  }), now)
  state = twin.saveEvent(state, evidence('2026-12-08T05:00:00Z', {
    kind: 'appointment', dimension: 'D02', title: '见面', end: '2026-12-08T06:00:00Z', travelMinutes: 15,
  }), now)
  state = twin.saveEvent(state, evidence('2026-12-08T07:00:00Z', {
    kind: 'task', dimension: 'D04', title: '复习', end: '2026-12-08T07:45:00Z',
  }), now)
  assert.deepEqual(twin.lifeProposals(state, now, zone), [])
  const [opportunity] = twin.lifeProposals({ ...state, opportunities: true }, now, zone)
  assert.equal(opportunity.kind, 'schedule_opportunity')
  assert.equal(opportunity.revision.start, '2026-12-08T03:00:00.000Z')
  assert.equal(opportunity.evidenceIds.length, 3)
})

test('personal browser storage stays scoped to the active identity', () => {
  const items = new Map()
  const storage = { getItem: key => items.get(key) ?? null, setItem: (key, value) => items.set(key, value) }
  const state = twin.saveEvent(twin.emptyTwin(), evidence('2026-12-06T14:00:00Z'), now)
  twin.saveTwin(storage, 'account-a', state)
  assert.equal(twin.readTwin(storage, 'account-a').events.length, 1)
  assert.equal(twin.readTwin(storage, 'account-b').events.length, 0)
  assert.equal(twin.readTwin(storage, null).events.length, 0)
})

test('summary includes only selected supported counts and has a distinct envelope authentication context', async () => {
  const sync = await server.ssrLoadModule('/src/personalSync.ts')
  const state = twin.saveEvent(twin.emptyTwin(), evidence('2026-12-06T14:00:00Z'), now)
  const value = summary.makeSummary(state, ['D01', 'D09', 'D09'], now)
  assert.deepEqual(value, { schema_version: 1, generated_at: now,
    domains: [{ domain: 'D09', maturity: 'initial_observation', sample_count: 1 }] })
  const envelope = await summary.sealSummary(value, '测试专用口令')
  assert.deepEqual(await summary.openSummary(envelope, '测试专用口令'), value)
  await assert.rejects(sync.openModel(envelope, '测试专用口令'), /口令/)
})

test('Web opens the fixed Android life twin summary ciphertext', async () => {
  const vector = {
    alg: 'A256GCM-PBKDF2-SHA256', salt: 'AAECAwQFBgcICQoLDA0ODw==', nonce: 'EBESExQVFhcYGRob',
    ciphertext: 'D04McjxjG6APk2L1HglJMcCGc0RPR2RqzdXyB7UKCJ8GQhYSKKj7MJpGHd1jJPeBuRSbQVY21j8ZF2//EwOW32Pevavxwr8kuUofkysw1pNQhurm3UPTVgpiwM76wh3TX3neIkzHmIl/ZWCfHR0n6/E+8SK1cd1TRpDpwN+cbG5Ll/j+SkQ2AA9/Q8zeG37nrf9Lj3TV',
  }
  assert.deepEqual(await summary.openSummary(vector, '万象序同步🌊 pass'), {
    schema_version: 1, generated_at: '2026-12-07T12:00:00Z',
    domains: [{ domain: 'D06', maturity: 'initial_baseline', sample_count: 8 }],
  })
})

test('local export uses the shared LifeEvent fields with calendar and amount details', () => {
  const state = twin.saveEvent(twin.emptyTwin(), evidence('2026-12-08T02:00:00Z', {
    kind: 'appointment', dimension: 'D02', title: '课程', end: '2026-12-08T03:00:00Z', travelMinutes: 45,
  }), now)
  const { events: [row], local_event_fields: extras } = twin.twinExport(state, now)
  assert.equal(row.event_id, state.events[0].id)
  assert.equal(row.event_type, 'agenda')
  assert.equal(row.evidence_kind, 'planned')
  assert.equal(row.privacy_class, 'private_local')
  assert.equal(row.ended_at, '2026-12-08T03:00:00.000Z')
  assert.equal(extras[row.event_id].travel_minutes, 45)
})

test('intervention policy defers quiet hours and enforces type cooldown and daily budget for new notices', async () => {
  const policy = await server.ssrLoadModule('/src/lifeTwinPolicy.ts')
  const candidate = { key: 'budget-1', kind: 'budget_limit', evidenceIds: ['bill'] }
  const settings = policy.defaultPolicy()
  const judge = (overrides = {}, visits = [], at = now, proposal = candidate) =>
    policy.decideIntervention(proposal, { ...settings, ...overrides }, at, zone, visits)
  assert.equal(judge({}, [], '2026-12-07T15:00:00Z').reason, 'quiet')
  assert.equal(judge({ dailyBudget: 0 }).decision, 'DEFER')
  assert.equal(judge({}, [{ key: 'other', kind: 'budget_limit', at: now }]).reason, 'cooldown')
  assert.equal(judge({ disabled: ['budget_limit'] }).decision, 'NO_ACTION')
  assert.equal(judge({}, [{ key: 'budget-1', kind: 'budget_limit', at: now }]).decision, 'SUGGEST')
  const requiring = { ...candidate, revision: { id: 'task', start: now, end: now } }
  assert.equal(judge({}, [], now, requiring).decision, 'REQUEST_CONFIRMATION')
  assert.equal(policy.decideIntervention(requiring, settings, now, zone, [], true).decision, 'EXECUTE_AUTHORIZED')
})
