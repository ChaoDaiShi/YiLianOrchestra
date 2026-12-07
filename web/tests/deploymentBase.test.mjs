import assert from 'node:assert/strict'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

for (const base of ['/', '/yilian-orchestra/']) {
  test(`API requests respect the build base ${base}`, async (t) => {
    const server = await createServer({
      root: fileURLToPath(new URL('..', import.meta.url)),
      base, configFile: false, server: { middlewareMode: true, ws: false },
    })
    t.after(() => server.close())
    const store = new Map()
    t.mock.method(globalThis, 'fetch', async (url) => {
      requests.push(url)
      if (requests.length === 1) return new Response('{}', { status: 401 })
      if (requests.length === 2) return Response.json({ token: 'renewed' })
      return Response.json({})
    })
    const originalSessionStorage = Object.getOwnPropertyDescriptor(globalThis, 'sessionStorage')
    Object.defineProperty(globalThis, 'sessionStorage', {
      configurable: true, value: { getItem: (key) => store.get(key), setItem: (key, value) => store.set(key, value) },
    })
    const originalLocalStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
    Object.defineProperty(globalThis, 'localStorage', {
      configurable: true, value: { removeItem: () => {} },
    })
    t.after(() => {
      for (const [key, descriptor] of [['sessionStorage', originalSessionStorage], ['localStorage', originalLocalStorage]]) {
        if (descriptor) Object.defineProperty(globalThis, key, descriptor)
        else Reflect.deleteProperty(globalThis, key)
      }
    })
    const requests = []
    const { authorizedFetch, saveIdentity } = await server.ssrLoadModule('/src/identity.ts')
    const actor = saveIdentity({ user_id: 'test', display_name: 'test', session_id: 'session', token: 'old', refresh_token: 'sample' })
    const response = await authorizedFetch('/accounts/me', {}, actor)
    assert.equal(response.status, 200)
    assert.deepEqual(requests, [`${base}v1/accounts/me`, `${base}v1/accounts/refresh`, `${base}v1/accounts/me`])
  })
}
