import { emptyTwin, twinStorageKey, type LifeTwin } from './lifeTwin'

const dbName = 'yilian-life-twin'
const profiles = 'profiles'
let opening: Promise<IDBDatabase> | undefined

function openDatabase() {
  if (!opening) {
    opening = new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open(dbName, 1)
      request.onupgradeneeded = () => request.result.createObjectStore(profiles)
      request.onerror = () => reject(request.error)
      request.onsuccess = () => {
        const database = request.result
        database.onversionchange = () => {
          database.close()
          opening = undefined
        }
        resolve(database)
      }
    }).catch(cause => {
      opening = undefined
      throw cause
    })
  }
  return opening
}

export async function updateStoredTwin(actor: string | null, update?: (current: LifeTwin) => LifeTwin): Promise<LifeTwin> {
  const database = await openDatabase()
  const key = twinStorageKey(actor)
  return new Promise((resolve, reject) => {
    const transaction = database.transaction(profiles, 'readwrite')
    const store = transaction.objectStore(profiles)
    const request = store.get(key)
    let value: LifeTwin
    let migration = false
    let failure: unknown

    request.onsuccess = () => {
      try {
        let stored = request.result as LifeTwin | undefined
        if (!stored) {
          const previous = localStorage.getItem(key)
          if (previous !== null) {
            stored = JSON.parse(previous) as LifeTwin
            if (stored?.schemaVersion !== 1 || !Array.isArray(stored.events) || !Array.isArray(stored.interventions)) {
              throw new Error('无法读取旧版本记录。原记录仍可从当前浏览器恢复。')
            }
            migration = true
          }
        }
        const current = stored ?? emptyTwin()
        value = update ? update(current) : current
        if (migration || value !== current) store.put(value, key)
      } catch (cause) {
        failure = cause
        transaction.abort()
      }
    }

    transaction.onabort = () => reject(failure ?? transaction.error)
    transaction.oncomplete = () => {
      if (migration) localStorage.removeItem(key)
      resolve(value)
    }
  })
}

export function storageMessage(cause: unknown): string {
  if (cause instanceof DOMException && cause.name === 'QuotaExceededError') {
    return '浏览器存储空间不足。本次修改未保存，可以先导出已有记录。'
  }
  return cause instanceof Error && cause.message ? cause.message : '无法访问本机生活孪生。'
}
