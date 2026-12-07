import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

let server, sync
before(async () => {
  server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, server: { middlewareMode: true, ws: false },
  })
  sync = await server.ssrLoadModule('/src/personalSync.ts')
})
after(async () => { await server?.close() })

const empty = { records: [], cinema: { enabled: false, budget: '', preference: null } }
const record = (id, content) => ({ id, kind: 'memory', content, target: null, keywords: ['计划'], active: true })

test('personal model envelope interoperates with the Android UTF-8 test vector', async () => {
  const envelope = {
    alg: 'A256GCM-PBKDF2-SHA256',
    salt: 'AAECAwQFBgcICQoLDA0ODw==',
    nonce: 'EBESExQVFhcYGRob',
    ciphertext: 'D04NdDdpBKUjxz3cMEwEPIvSJwUMAjt/isL9ErICMppQWkpRduusKpUVWpQ0dteSsQyJXU52lABdXj/+Eg2SlDfD6v3GxOAVIV3J478IdgGE49J21OXZ',
  }
  assert.deepEqual(await sync.openModel(envelope, '万象序同步🌊 pass'), empty)
  await assert.rejects(sync.openModel(envelope, 'incorrect passphrase'), /口令/)
})

test('version payload is encrypted locally and decrypts to the exact chosen model', async () => {
  const local = { ...empty, records: [record('local', '预约社区活动室')] }
  const passphrase = '握紧自己的数据 stable'
  const envelope = await sync.sealModel(local, passphrase)
  assert.ok(!JSON.stringify(envelope).includes('社区活动室'))
  assert.deepEqual(await sync.openModel(envelope, passphrase), local)
})

test('concurrent changes require an explicit choice and preserve both sides’ independent records', () => {
  const local = { ...empty, records: [record('both', '本地编辑'), record('alone', '本机独有')] }
  const remote = { ...empty, cinema: { enabled: true, budget: '100', preference: 'frame' },
    records: [record('both', '远端编辑'), record('other', '云端独有')] }
  assert.equal(sync.compareModels(local, remote).differences.length, 1)
  assert.throws(() => sync.mergeModels(local, remote, {}), /冲突/)
  assert.deepEqual(sync.mergeModels(local, remote, { both: 'remote' }, 'local'), {
    ...empty, records: [remote.records[0], local.records[1], remote.records[1]],
  })
})
