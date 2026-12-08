<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api, request, type Session } from './api'
import { accountRequest, authorizedFetch, readIdentity, saveIdentity } from './identity'

type Executor = { state: string; reason: string | null }
type Device = { id: string; name: string; online: boolean; revoked: boolean; last_seen_at: string | null;
  execution?: Record<string, Executor>; active_tasks?: number; last_verified_at?: string | null;
  capabilities?: { platform: 'windows'; agent_version: string; blender_version: string | null; actions: string[] } | null }
type Evidence = { path: string; size_bytes: number; sha256: string }
type Candidate = Evidence & { id: string }
type Receipt = { source: Evidence; output: Evidence & { width: number; height: number }; frame: number; exit_code: number }
type Status = 'CREATED' | 'LOCATING' | 'APPROVAL_REQUIRED' | 'AUTHORIZED' | 'DISPATCHED' | 'ACKNOWLEDGED' | 'VERIFIED' | 'FAILED' | 'UNKNOWN' | 'CANCELLED'
type Task = {
  id: string; device_id: string; filename: string; size_bytes?: number | null; status: Status; revision: number
  candidates: Candidate[]; selected?: Candidate | null; frame?: number | null; error?: string | null
  receipt?: Receipt | null; created_at: string; updated_at: string; can_retry_lookup?: boolean
  events: { status: Status; revision: number; at: string }[]
}
type Pairing = { code: string; expires_at: string }

const emit = defineEmits<{ back: []; account: [] }>()
const props = defineProps<{ twinBack?: boolean; initialTask?: string }>()
const route = '/taskbridge'
const statuses: Record<Status, string> = {
  CREATED: '等待电脑接收', LOCATING: '正在查找', APPROVAL_REQUIRED: '待确认工程与帧号',
  AUTHORIZED: '已批准，等待派发', DISPATCHED: '已派发，等待电脑确认', ACKNOWLEDGED: '电脑已接收，等待执行回执',
  VERIFIED: '结果已核验', FAILED: '执行失败', UNKNOWN: '等待核对执行结果', CANCELLED: '已取消',
}
const cancellable = new Set<Status>(['CREATED', 'LOCATING', 'APPROVAL_REQUIRED', 'AUTHORIZED', 'DISPATCHED'])
const dateTime = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium' })
const number = new Intl.NumberFormat('zh-CN')

const session = ref(readIdentity())
const legacyEnabled = ref(false)
const displayName = ref('')
const accountCode = ref('')
const confirmSwitch = ref(false)
const pairing = ref<{ kind: string; value: Pairing } | null>(null)
const devices = ref<Device[]>([])
const tasks = ref<Task[]>([])
const deviceId = ref('')
const taskId = ref('')
const filename = ref('')
const sharedSize = ref<number | null>(null)
const candidateId = ref('')
const frame = ref('1')
const busy = ref(false)
const error = ref('')
const syncError = ref('')
const preview = ref('')
const previewTask = ref('')
const requestKey = ref('')
const pendingFile = computed(() => filename.value.trim())
const supports = (device: Device, name: string) => !device.revoked && device.capabilities?.actions.includes(name) === true
const available = computed(() => devices.value.filter(device => supports(device, 'blend.lookup')))
const task = computed(() => tasks.value.find(item => item.id === taskId.value))
const taskDevice = computed(() => devices.value.find(device => device.id === task.value?.device_id))
const canRender = computed(() => taskDevice.value?.online === true && supports(taskDevice.value, 'blend.render.preview'))
const selectedDevice = computed(() => available.value.find(item => item.id === deviceId.value))
const frameNumber = computed(() => /^\d+$/.test(frame.value) && Number(frame.value) <= 1048574 ? Number(frame.value) : null)
const formatSize = (size: number) => number.format(size) + ' 字节'
const status = (value: Status) => statuses[value]
const deviceName = (id: string) => devices.value.find(device => device.id === id)?.name ?? 'Windows 设备'

function saveSession(value: Session) {
  session.value = saveIdentity(value)
  pairing.value = null
  taskId.value = ''
  tasks.value = []
  devices.value = []
  deviceId.value = ''
  clearPreview()
}

async function action(operation: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await operation()
  } catch (failure) {
    error.value = failure instanceof Error && failure.message ? failure.message : '操作未完成，请刷新后重试。'
  } finally {
    busy.value = false
  }
}

let refreshing = false
async function refresh() {
  const account = session.value
  if (!account || refreshing) return
  refreshing = true
  try {
    const [nextDevices, nextTasks] = await Promise.all([
      request<Device[]>(route + '/devices', account),
      request<Task[]>(route + '/tasks', account),
    ])
    if (session.value?.token !== account.token) return
    devices.value = nextDevices
    tasks.value = nextTasks
    const initial = nextTasks.find(item => item.id === props.initialTask) ?? nextTasks[0]
    if (!taskId.value && initial) selectTask(initial)
    syncError.value = ''
  } catch (failure) {
    syncError.value = failure instanceof Error && failure.message ? failure.message : '与服务的连接暂不可用。'
  } finally {
    refreshing = false
  }
}

async function createIdentity() {
  if (!displayName.value.trim()) return
  await action(async () => {
    saveSession(await api.createSession(displayName.value.trim()))
    await refresh()
  })
}

async function connectIdentity() {
  if (!accountCode.value.trim() || (session.value && !confirmSwitch.value)) return
  await action(async () => {
    saveSession(await request<Session>(route + '/account/pair', undefined, { code: accountCode.value.trim() }))
    accountCode.value = ''
    confirmSwitch.value = false
    await refresh()
  })
}

async function createCode(kind: 'windows' | 'account') {
  const account = session.value
  if (!account) return
  await action(async () => {
    pairing.value = { kind, value: await request<Pairing>(route + '/pairings', account, { kind }) }
  })
}

async function revoke(device: Device) {
  const account = session.value
  if (!account || !confirm('撤销「' + device.name + '」的设备访问并停止尚未执行的任务？')) return
  await action(async () => {
    await request(route + '/devices/' + device.id + '/revoke', account, {})
    await refresh()
  })
}

function readFile(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  if (!file) return
  filename.value = file.name
  sharedSize.value = file.size
  requestKey.value = ''
}

function clearPreview() {
  if (preview.value) URL.revokeObjectURL(preview.value)
  preview.value = ''
  previewTask.value = ''
}

function selectTask(item: Task) {
  if (taskId.value !== item.id) clearPreview()
  taskId.value = item.id
  candidateId.value = item.selected?.id ?? ''
  frame.value = String(item.frame ?? 1)
}

function mergeTask(item: Task) {
  const existing = tasks.value.findIndex(row => row.id === item.id)
  if (existing < 0) tasks.value.unshift(item)
  else if (tasks.value[existing]!.revision <= item.revision) tasks.value[existing] = item
}

async function submit() {
  const account = session.value
  if (!account || !selectedDevice.value || !pendingFile.value) return
  await action(async () => {
    requestKey.value ||= crypto.randomUUID()
    const added = await request<Task>(route + '/tasks', account, {
      filename: pendingFile.value, size_bytes: sharedSize.value, device_id: deviceId.value, request_id: requestKey.value,
    })
    requestKey.value = ''
    mergeTask(added)
    selectTask(added)
  })
}

async function command(item: Task, kind: 'approve' | 'cancel' | 'retry-lookup') {
  const account = session.value
  if (!account || (kind === 'approve' && !canRender.value)) return
  await action(async () => {
    try {
      const data = kind === 'approve' ? { candidate_id: candidateId.value, frame: frameNumber.value } : {}
      mergeTask(await request<Task>(route + '/tasks/' + item.id + '/' + kind, account, {
        expected_revision: item.revision, ...data,
      }))
    } finally {
      await refresh()
    }
  })
}

async function openPreview(item: Task) {
  const account = session.value
  if (!account || item.status !== 'VERIFIED' || !item.receipt) return
  await action(async () => {
    const response = await authorizedFetch(route + '/tasks/' + item.id + '/artifact', {}, account)
    if (!response.ok) throw new Error('读取预览失败。')
    const bytes = await response.arrayBuffer()
    const hash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)),
      byte => byte.toString(16).padStart(2, '0')).join('')
    if (hash !== item.receipt?.output.sha256) throw new Error('预览校验失败，请重新读取。')
    if (taskId.value !== item.id || session.value?.token !== account.token) return
    clearPreview()
    preview.value = URL.createObjectURL(new Blob([bytes], { type: 'image/png' }))
    previewTask.value = item.id
  })
}

let poll: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  void accountRequest<{ legacy_sessions_enabled: boolean }>('/config', 'GET')
    .then(config => { legacyEnabled.value = config.legacy_sessions_enabled }).catch(() => {})
  void refresh()
  poll = setInterval(() => { if (!busy.value) void refresh() }, 4000)
})
onUnmounted(() => {
  clearInterval(poll)
  clearPreview()
})
</script>

<template>
  <main class="workspace bridge">
    <header class="workspace-header">
      <div><h1>涟桥 · 原位渲染</h1><p class="muted">在已授权的 Windows 电脑上预览 Blender 工程。</p></div>
      <div class="bridge-actions">
        <button type="button" class="button" @click="emit('account')">账号与会话</button>
        <button type="button" class="button" @click="emit('back')">{{ twinBack ? '返回生活孪生' : '返回助手' }}</button>
      </div>
    </header>
    <p v-if="error" class="bridge-error" role="alert">{{ error }}</p>
    <p v-if="syncError" class="bridge-error" role="status">{{ syncError }} 当前显示上次读取的状态。</p>
    <section v-if="!session" class="panel bridge-panel">
      <h2>连接账号</h2>
      <button type="button" class="button primary" @click="emit('account')">登录或注册账号</button>
      <form v-if="legacyEnabled" class="bridge-row" @submit.prevent="createIdentity">
        <label>新账号名称<input v-model="displayName" maxlength="80" required></label>
        <button class="button" :disabled="busy">创建开发临时身份</button>
      </form>
      <form class="bridge-row" @submit.prevent="connectIdentity">
        <label>另一端的账号接续码<input v-model="accountCode" maxlength="40" required autocomplete="off"></label>
        <button class="button" :disabled="busy">连接已有账号</button>
      </form>
    </section>
    <template v-else>
      <section class="panel bridge-panel">
        <div class="bridge-heading"><h2>已连接设备</h2><span class="muted">{{ session.display_name }}</span></div>
        <ul v-if="devices.length" class="bridge-devices">
          <li v-for="device in devices" :key="device.id">
            <strong>{{ device.name }}</strong>
            <span>{{ device.revoked ? '已撤销' : device.online ? (device.active_tasks ? '忙碌' : '在线') : '离线' }}</span>
            <small v-if="device.capabilities" class="muted">
              {{ device.capabilities.blender_version ?? '当前未检测到 Blender' }}
            </small>
            <small v-if="device.execution?.['blend.lookup']?.reason && !device.revoked">{{ device.execution['blend.lookup'].reason }}</small>
            <button v-if="!device.revoked" type="button" class="button" :disabled="busy" @click="revoke(device)">撤销</button>
          </li>
        </ul>
        <p v-else class="muted">用 Windows 代理输入设备配对码以添加电脑。</p>
        <div class="bridge-actions">
          <button type="button" class="button" :disabled="busy" @click="createCode('windows')">生成设备配对码</button>
          <button type="button" class="button" :disabled="busy" @click="createCode('account')">生成账号接续码</button>
          <button type="button" class="button" :disabled="busy" @click="refresh">刷新</button>
        </div>
        <p v-if="pairing" role="status" class="bridge-code">
          {{ pairing.kind === 'windows' ? '设备配对码' : '账号接续码' }}
          <code>{{ pairing.value.code }}</code> · {{ dateTime.format(new Date(pairing.value.expires_at)) }} 到期
        </p>
        <details>
          <summary>连接另一账号</summary>
          <form class="bridge-stack" @submit.prevent="connectIdentity">
            <label>账号接续码<input v-model="accountCode" maxlength="40" required autocomplete="off"></label>
            <label class="bridge-check"><input v-model="confirmSwitch" type="checkbox">切换账号后显示新账号有权访问的任务</label>
            <button class="button" :disabled="busy || !confirmSwitch">切换账号</button>
          </form>
        </details>
      </section>
      <section class="panel bridge-panel">
        <h2>查找 Blender 工程</h2>
        <p v-if="!available.length" class="muted">当前没有可查找工程的电脑。配对 Windows 代理并启动它以登记能力。</p>
        <form class="bridge-stack" @submit.prevent="submit">
          <div class="bridge-row">
            <label>目标电脑
              <select v-model="deviceId" required @change="requestKey = ''">
                <option value="" disabled>选择已配对的电脑</option>
                <option v-for="device in available" :key="device.id" :value="device.id">
                  {{ device.name }} · {{ device.online ? '在线' : '离线，任务将排队' }}
                </option>
              </select>
            </label>
            <label>工程名称
              <input v-model="filename" maxlength="255" placeholder="输入 .blend 文件名" required
                @input="sharedSize = null; requestKey = ''">
            </label>
            <button class="button button-primary" :disabled="busy || !selectedDevice || !/\.blend$/i.test(pendingFile)">查找同名工程</button>
          </div>
          <label class="bridge-file">从本机文件提取文件名和大小<input type="file" accept=".blend" @change="readFile"></label>
          <p v-if="sharedSize !== null" class="muted">文件线索 · {{ formatSize(sharedSize) }}。原工程留在电脑。</p>
        </form>
      </section>
      <div class="bridge-grid">
        <section class="panel bridge-panel" aria-label="任务列表">
          <h2>执行记录</h2>
          <p v-if="!tasks.length" class="muted">查找工程后将在这里显示任务。</p>
          <button v-for="item in tasks" :key="item.id" class="goal-button" type="button" :aria-current="taskId === item.id"
            @click="selectTask(item)">
            <strong>{{ item.filename }}</strong><small>{{ deviceName(item.device_id) }} · {{ status(item.status) }}</small>
          </button>
        </section>
        <section v-if="task" class="panel bridge-panel" aria-label="当前任务">
          <div class="bridge-heading"><h2>{{ task.filename }}</h2><span role="status">{{ status(task.status) }}</span></div>
          <p class="muted">{{ deviceName(task.device_id) }} · {{ dateTime.format(new Date(task.updated_at)) }}</p>
          <p v-if="task.error" role="status" class="bridge-error">{{ task.error }}</p>
          <div v-if="task.can_retry_lookup" class="bridge-stack">
            <p>将原件复制到所选 Windows 电脑的授权目录后，可重新查找。</p>
            <button type="button" class="button" :disabled="busy" @click="command(task, 'retry-lookup')">已复制，重新查找</button>
          </div>
          <form v-if="task.status === 'APPROVAL_REQUIRED'" class="bridge-stack" @submit.prevent="command(task, 'approve')">
            <fieldset class="bridge-stack">
              <legend>确认授权目录中的目标工程</legend>
              <p v-if="task.size_bytes != null" class="muted">分享线索的文件大小为 {{ formatSize(task.size_bytes) }}。</p>
              <label v-for="candidate in task.candidates" :key="candidate.id" class="bridge-candidate">
                <input v-model="candidateId" type="radio" name="candidate" :value="candidate.id" required>
                <span><strong>{{ candidate.path }}</strong>
                  <span>{{ formatSize(candidate.size_bytes) }}</span>
                  <code>{{ candidate.sha256 }}</code>
                </span>
              </label>
            </fieldset>
            <label>预览帧号
              <input v-model="frame" inputmode="numeric" required>
            </label>
            <p v-if="!canRender" class="muted">当前电脑未登记 Blender 渲染能力。请安装 Blender，并用 Blender 路径重新启动 Windows 代理。</p>
            <button class="button button-primary" :disabled="busy || !canRender || !candidateId || frameNumber === null">批准渲染并回传一张 PNG</button>
          </form>
          <p v-if="task.selected" class="muted">已选择 {{ task.selected.path }} · 第 {{ task.frame }} 帧</p>
          <button v-if="cancellable.has(task.status)" class="button" type="button" :disabled="busy" @click="command(task, 'cancel')">取消任务</button>
          <div v-if="task.status === 'VERIFIED' && task.receipt" class="bridge-stack">
            <p>{{ task.receipt.output.width }} × {{ task.receipt.output.height }} · {{ formatSize(task.receipt.output.size_bytes) }}</p>
            <p class="muted">产物 SHA-256 <code>{{ task.receipt.output.sha256 }}</code></p>
            <div class="bridge-actions">
              <button class="button button-primary" type="button" :disabled="busy" @click="openPreview(task)">查看预览</button>
              <a v-if="preview && previewTask === task.id" class="button" :href="preview" :download="task.filename + '.png'">保存 PNG</a>
            </div>
            <img v-if="preview && previewTask === task.id" class="bridge-preview" :src="preview" :alt="task.filename + ' 的 Blender 渲染预览'">
          </div>
          <details v-if="task.events?.length">
            <summary>状态记录</summary>
            <ol class="bridge-events">
              <li v-for="event in task.events" :key="event.revision">
                {{ dateTime.format(new Date(event.at)) }} · {{ status(event.status) }}
              </li>
            </ol>
          </details>
        </section>
      </div>
    </template>
  </main>
</template>

<style scoped>
.bridge { display: grid; gap: 16px; max-width: 1080px; }
.bridge .workspace-header { margin: 0; }
.bridge-grid { display: grid; grid-template-columns: minmax(220px, .7fr) minmax(0, 1.7fr); gap: 16px; align-items: start; }
.bridge-panel { display: grid; gap: 12px; min-width: 0; padding: clamp(14px, 3vw, 22px); overflow-wrap: anywhere; }
.bridge-heading, .bridge-actions, .bridge-devices li { display: flex; gap: 8px 12px; align-items: center; flex-wrap: wrap; }
.bridge-heading { justify-content: space-between; }
.bridge-stack { display: grid; gap: 9px; min-width: 0; }
.bridge-stack button { justify-self: start; }
.bridge label { display: grid; gap: 4px; min-width: 0; font-size: .875rem; }
.bridge input:not([type=radio], [type=checkbox], [type=file]), .bridge select {
  width: 100%; min-width: 0; padding: 8px 10px; border: 1px solid #bacdc6; border-radius: 8px;
  color: inherit; background: var(--surface); font: inherit;
}
.bridge-row { display: flex; flex-wrap: wrap; gap: 10px; align-items: end; }
.bridge-row label { flex: 1; min-width: min(180px, 100%); }
.bridge .bridge-check, .bridge .bridge-candidate { display: flex; align-items: flex-start; gap: 8px; }
.bridge fieldset { min-width: 0; padding: 12px; margin: 0; border: 1px solid var(--border); border-radius: 9px; }
.bridge-candidate { padding: 8px; background: var(--accent-light); border-radius: 7px; }
.bridge-candidate span > * { display: block; }
.bridge-devices { list-style: none; display: grid; gap: 7px; padding: 0; }
.bridge-devices li { border-block-end: 1px solid var(--border); padding-block: 5px; }
.bridge-devices li button { margin-inline-start: auto; }
.bridge-error { color: var(--issue); }
.bridge-code { padding: 9px; border-radius: 8px; background: var(--accent-light); }
.bridge-code code { font-size: 1.12rem; user-select: all; }
.bridge-preview { width: 100%; height: auto; border-radius: 8px; }
.bridge-events { padding-inline-start: 1.6rem; }
.bridge details summary { cursor: pointer; color: var(--accent-strong); }
.bridge a.button { text-decoration: none; }
@media (max-width: 680px) { .bridge-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
