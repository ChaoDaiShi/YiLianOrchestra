import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  addGoal, configureGoal, deleteGoal, dismissPrompt, recordEvent, recordFeedback,
  offerPrompt, readMicroRipple, saveMicroRipple, summarizeGoal, submitSocialFeedback,
} from '../src/microRipple.ts'

const day = 24 * 60 * 60 * 1000
const t = Date.parse('2026-12-07T10:15:00+08:00')
const settings = { title: '在讨论前写下关键问题', sources: ['manual'], prompts: true, cooldownHours: 48 }
const record = (goal, timestamp, now = t) => recordEvent(goal, { source: 'manual', at: timestamp }, now)

function storage() {
  const entries = new Map()
  return { getItem: key => entries.get(key) ?? null, setItem: (key, value) => entries.set(key, value) }
}

test('empty local scope has no goals, and deletion only removes its own records', () => {
  const data = storage()
  const account = readMicroRipple(data, 'first')
  assert.deepEqual(account.goals, [])
  const goal = addGoal(account, { ...settings, linkedGoalId: 'explicit-personal-goal' })
  record(goal, t)
  saveMicroRipple(data, 'first', account)
  assert.equal(readMicroRipple(data, 'first').goals[0].linkedGoalId, 'explicit-personal-goal')
  assert.deepEqual(readMicroRipple(data, 'second').goals, [])
  assert.deepEqual(readMicroRipple(data, null).goals, [])
  deleteGoal(account, goal.id)
  saveMicroRipple(data, 'first', account)
  assert.deepEqual(readMicroRipple(data, 'first').goals, [])
})

test('duplicate timestamps and insufficient repeat evidence produce no prompt', () => {
  const model = { goals: [] }
  const goal = addGoal(model, settings)
  record(goal, t - day * 8)
  record(goal, t - day)
  assert.equal(record(goal, t - day), false)
  record(goal, t)
  assert.equal(offerPrompt(goal, t), null)
  record(goal, t - day * 0.5)
  assert.equal(offerPrompt(goal, t), null)
  record(goal, t - day * 2)
  const prompt = offerPrompt(goal, t)
  assert.equal(prompt.source, 'manual')
  assert.equal(prompt.basis.independentDays, 3)
  assert.equal(offerPrompt(goal, t).id, prompt.id)
  assert.equal(summarizeGoal(goal).events.manual, 5)
})

test('a prompt can be ignored, cooldown blocks new evidence, and feedback is voluntary', () => {
  const model = { goals: [] }
  const goal = addGoal(model, settings)
  for (const at of [t - day * 2, t - day, t]) record(goal, at)
  const first = offerPrompt(goal, t)
  dismissPrompt(goal, first.id)
  assert.equal(offerPrompt(goal, t + day * 2), null)
  for (const at of [t + day, t + day * 2, t + day * 3]) record(goal, at, t + day * 3)
  assert.equal(offerPrompt(goal, t + day * 1.2), null)
  const second = offerPrompt(goal, t + day * 3)
  assert.notEqual(second.id, first.id)
  assert.deepEqual(summarizeGoal(goal).feedback, { helpful: 0, not_helpful: 0 })
  recordFeedback(goal, second.id, 'not_helpful')
  assert.equal(summarizeGoal(goal).ignored, 1)
  assert.deepEqual(summarizeGoal(goal).feedback, { helpful: 0, not_helpful: 1 })
})

test('record-only and paused paths stay quiet even with three genuine records', () => {
  const model = { goals: [] }
  const goal = addGoal(model, { ...settings, prompts: false })
  for (const at of [t - day * 2, t - day, t]) record(goal, at)
  assert.equal(offerPrompt(goal, t), null)
  configureGoal(goal, { ...settings, paused: true })
  assert.throws(() => record(goal, t + 1, t + 1), /暂停/)
  assert.equal(offerPrompt(goal, t), null)
  configureGoal(goal, { ...settings, paused: false })
  assert(offerPrompt(goal, t))
  configureGoal(goal, { ...settings, sources: ['social_feedback'] })
  assert.equal(offerPrompt(goal, t), null)
  assert.throws(() => record(goal, t), /来源/)
  assert.equal(summarizeGoal(goal).ignored, 0)
})

test('optional social feedback stores only evidence, and one response cannot count twice', () => {
  const model = { goals: [] }
  const manual = addGoal(model, settings)
  const linked = addGoal(model, { ...settings, sources: ['social_feedback'] })
  assert.throws(() => submitSocialFeedback(model, manual.id, 'reply-one', 'helpful', t), /来源/)
  assert.equal(submitSocialFeedback(model, linked.id, 'reply-one', 'helpful', t), true)
  assert.equal(submitSocialFeedback(model, linked.id, 'reply-one', 'not_helpful', t + day), false)
  assert.deepEqual(linked.events, [{ id: 'reply-one', source: 'social_feedback', at: t, feedback: 'helpful' }])
  assert.throws(() => submitSocialFeedback({ goals: [] }, linked.id, 'reply-two', 'helpful', t), /找不到/)
  assert.equal(offerPrompt(linked, t), null)
})
