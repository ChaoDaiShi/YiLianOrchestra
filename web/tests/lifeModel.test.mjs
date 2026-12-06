import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

let server
let life

before(async () => {
  server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false,
    server: { middlewareMode: true, ws: false },
  })
  life = await server.ssrLoadModule('/src/lifeModel.ts')
})

after(async () => { await server?.close() })

function localStorage() {
  const items = new Map()
  return { getItem: key => items.get(key) ?? null, setItem: (key, value) => items.set(key, value) }
}

const entry = (kind, content, target = null, keywords = []) => ({ kind, content, target, keywords })

test('cold start leaves goals, predictions and cinema preferences unknown', () => {
  const storage = localStorage()
  const model = life.readLifeModel(storage)
  assert.deepEqual(model.records, [])
  assert.deepEqual(life.nextSteps(model), [])
  assert.equal(life.readCinemaPreferences(storage), null)
})

test('explicit goals rank before preferences while hard rules gate matching capabilities', () => {
  let model = life.readLifeModel(localStorage())
  model = life.upsertRecord(model, entry('preference', '重视表达语气', 'socialmirror'))
  model = life.upsertRecord(model, entry('observation', '试过整理 Blender 工程', 'taskbridge'))
  model = life.upsertRecord(model, entry('goal', '想比较不同影院的音效', 'lifeatlas'))
  assert.deepEqual(life.nextSteps(model).map(step => step.target), ['lifeatlas', 'socialmirror'])
  assert.equal(life.nextSteps(model)[0].reasons[0].content, '想比较不同影院的音效')
  model = life.upsertRecord(model, entry('rule', '这段时间先不看影院建议', 'lifeatlas'))
  const rule = model.records.find(row => row.kind === 'rule')
  assert.deepEqual(life.nextSteps(model).map(step => step.target), ['socialmirror'])
  model = life.setRecordActive(model, rule.id, false)
  assert.deepEqual(life.nextSteps(model).map(step => step.target), ['lifeatlas', 'socialmirror'])
})

test('private memory can be found with reasons, edited, paused and deleted locally', () => {
  const storage = localStorage()
  let model = life.readLifeModel(storage)
  model = life.upsertRecord(model, entry('memory', '镜头采用广角，放在预览素材里。', null, ['Ｂｌｅｎｄｅｒ', '镜头']))
  model = life.upsertRecord(model, entry('observation', 'Blender 是一款工具', null, ['Blender']))
  life.saveLifeModel(model, storage)
  model = life.readLifeModel(storage)
  assert.deepEqual(life.searchMemories(model, ''), [])
  const [match] = life.searchMemories(model, 'blender 广角')
  assert.deepEqual(match.keywords, ['Ｂｌｅｎｄｅｒ'])
  assert.deepEqual(match.contentTerms, ['广角'])
  model = life.setRecordActive(model, match.record.id, false)
  assert.deepEqual(life.searchMemories(model, 'blender'), [])
  model = life.upsertRecord(model, entry('memory', '改用标准镜头。', null, ['镜头']), match.record.id)
  assert.equal(model.records.find(row => row.id === match.record.id).active, false)
  model = life.setRecordActive(model, match.record.id, true)
  assert.equal(life.searchMemories(model, '镜头')[0].record.content, '改用标准镜头。')
  model = life.removeRecord(model, match.record.id)
  assert.deepEqual(life.searchMemories(model, '镜头'), [])
  assert.deepEqual(life.nextSteps(model), [])
})

test('cinema preferences require saved consent and a selected weight', () => {
  const storage = localStorage()
  let model = life.readLifeModel(storage)
  life.saveLifeModel({ ...model, cinema: { enabled: false, budget: '75', preference: 'sound' } }, storage)
  assert.equal(life.readCinemaPreferences(storage), null)
  life.saveLifeModel({ ...model, cinema: { enabled: true, budget: '75', preference: null } }, storage)
  assert.equal(life.readCinemaPreferences(storage), null)
  model = { ...model, cinema: { enabled: true, budget: '75', preference: 'sound' } }
  life.saveLifeModel(model, storage)
  assert.deepEqual(life.readCinemaPreferences(storage), { budget: '75', preference: 'sound' })
  model = life.upsertRecord(model, entry('rule', '当前不启用知涟预填', 'lifeatlas'))
  life.saveLifeModel(model, storage)
  assert.equal(life.readCinemaPreferences(storage), null)
})
