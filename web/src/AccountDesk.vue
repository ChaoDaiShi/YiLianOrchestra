<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { accountRequest, clearIdentity, readIdentity, saveIdentity, type AccountEnrollment } from './identity'

type Mode = 'login' | 'register' | 'recover'
type DeviceSession = { id: string; name: string; created_at: string; expires_at: string; active: boolean }
type SessionList = { handle: string; current_session_id: string | null; sessions: DeviceSession[] }
const emit = defineEmits<{ back: [] }>()
const mode = ref<Mode>('login')
const identity = ref(readIdentity())
const details = ref<SessionList | null>(null)
const handle = ref('')
const name = ref('')
const password = ref('')
const recovery = ref('')
const recoveryCode = ref('')
const adopt = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const showDelete = ref(false)
const deletionPassword = ref('')
const titles: Record<Mode, string> = { login: '登录', register: '注册', recover: '恢复账号' }

async function run(operation: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try { await operation() }
  catch (failure) { error.value = failure instanceof Error ? failure.message : '请求未完成。' }
  finally { busy.value = false }
}

async function loadSessions() {
  if (!identity.value?.session_id) return
  details.value = await accountRequest<SessionList>('/sessions', 'GET', undefined, identity.value)
  identity.value = readIdentity()
}

async function submit() {
  await run(async () => {
    const operation = mode.value
    const input = { handle: handle.value.trim(), password: password.value, device_name: 'Web 浏览器' }
    if (!/^[A-Za-z0-9][A-Za-z0-9_.-]{2,39}$/.test(input.handle)) {
      throw new Error('账号名须为 3–40 位英文字母、数字、下划线、点或连字符，并以字母或数字开头。中文可以填写在显示名称。')
    }
    if (operation === 'register' && !name.value.trim()) throw new Error('请填写显示名称。')
    if (operation !== 'login' && Array.from(input.password).length < 12) throw new Error('新密码至少需要 12 位。')
    const body = operation === 'register' ? { ...input, display_name: name.value.trim(), adopt_trial: adopt.value }
      : operation === 'recover' ? { ...input, recovery_code: recovery.value.trim() } : input
    const result = await accountRequest<AccountEnrollment>('/' + operation, 'POST', body,
      operation === 'register' && adopt.value ? identity.value : null)
    identity.value = saveIdentity(result)
    recoveryCode.value = result.recovery_code ?? ''
    password.value = ''
    recovery.value = ''
    await loadSessions()
  })
}

function disconnect() {
  clearIdentity()
  identity.value = null
  details.value = null
  recoveryCode.value = ''
  showDelete.value = false
}

async function revoke(id: string) {
  await run(async () => {
    await accountRequest<void>('/sessions/' + id, 'DELETE', undefined, identity.value)
    if (id === identity.value?.session_id) disconnect()
    else await loadSessions()
  })
}

async function exportData() {
  await run(async () => {
    const data = await accountRequest<unknown>('/export', 'GET', undefined, identity.value)
    const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
    const link = document.createElement('a')
    link.href = url
    link.download = 'orchestra-account-data.json'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  })
}

async function deleteAccount() {
  await run(async () => {
    await accountRequest<void>('/me', 'DELETE', { password: deletionPassword.value, confirm: true }, identity.value)
    deletionPassword.value = ''
    disconnect()
    notice.value = '账号和服务器上的私人数据已删除。'
  })
}

onMounted(() => { if (identity.value?.session_id) void run(loadSessions) })
</script>

<template>
  <main class="workspace accounts">
    <header class="workspace-header">
      <h1>账号与会话</h1>
      <button type="button" class="button" @click="emit('back')">返回</button>
    </header>
    <p v-if="error" role="alert" class="notice error">{{ error }}</p>
    <p v-if="notice" role="status" class="notice success">{{ notice }}</p>
    <section v-if="recoveryCode" class="panel rail-panel recovery">
      <h2>保存恢复码</h2>
      <p>恢复码用于重设密码。离开本页前请把它保存在只有你能访问的位置。</p>
      <code>{{ recoveryCode }}</code>
      <button class="button" type="button" @click="recoveryCode = ''">已保存</button>
    </section>
    <section v-if="!identity?.session_id" class="panel rail-panel">
      <div class="account-actions" role="group" aria-label="账号操作">
        <button v-for="(label, option) in titles" :key="option" type="button" class="button" :aria-pressed="mode === option"
          :disabled="busy" @click="mode = option; error = ''">{{ label }}</button>
      </div>
      <form class="fields" @submit.prevent="submit">
        <label for="account-handle">账号名</label>
        <input id="account-handle" v-model="handle" autocomplete="username" maxlength="40" required>
        <small v-if="mode === 'register'" class="muted">用字母或数字开头。中文可以填写在显示名称。</small>
        <template v-if="mode === 'register'">
          <label for="account-name">显示名称</label>
          <input id="account-name" v-model="name" maxlength="80" autocomplete="nickname" required>
          <label v-if="identity" class="account-check">
            <input v-model="adopt" type="checkbox">沿用现有临时身份的共享目标与设备
          </label>
        </template>
        <template v-if="mode === 'recover'">
          <label for="account-recovery">恢复码</label>
          <input id="account-recovery" v-model="recovery" type="password" autocomplete="off" required>
        </template>
        <label for="account-password">{{ mode === 'recover' ? '新密码' : '密码' }}</label>
        <input id="account-password" v-model="password" type="password" :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
          :minlength="mode === 'login' ? 1 : 12" maxlength="256" required>
        <button class="button primary" :disabled="busy">{{ titles[mode] }}</button>
      </form>
    </section>
    <template v-else>
      <section class="panel rail-panel">
        <h2>{{ identity.display_name }}</h2>
        <p v-if="details" class="muted">{{ details.handle }}</p>
        <ul v-if="details?.sessions.length" class="goal-list account-sessions">
          <li v-for="entry in details.sessions" :key="entry.id">
            <div>
              <strong>{{ entry.name }}</strong>
              <p class="muted">{{ entry.id === identity.session_id ? '当前会话' : entry.active ? '有效' : '已失效' }}</p>
            </div>
            <button v-if="entry.active" class="button" type="button" :disabled="busy" @click="revoke(entry.id)">
              {{ entry.id === identity.session_id ? '退出并撤销' : '撤销' }}
            </button>
          </li>
        </ul>
        <button v-else class="button" type="button" :disabled="busy" @click="disconnect">清除本机登录</button>
      </section>
      <section class="panel rail-panel">
        <h2>数据管理</h2>
        <div class="account-actions">
          <button class="button" type="button" :disabled="busy" @click="exportData">导出账号数据</button>
          <button class="button" type="button" :disabled="busy" @click="showDelete = !showDelete">删除账号</button>
        </div>
        <form v-if="showDelete" class="fields" @submit.prevent="deleteAccount">
          <p>删除本人账号、设备绑定、订单复核和涟桥服务端记录。其他参与者继续保留已共享的协作记录。</p>
          <label for="account-delete-password">输入密码确认删除</label>
          <input id="account-delete-password" v-model="deletionPassword" type="password" autocomplete="current-password" required>
          <button class="button" :disabled="busy || !deletionPassword">永久删除账号</button>
        </form>
      </section>
    </template>
  </main>
</template>

<style scoped>
.accounts{max-width:650px}
.accounts section+section{margin-top:14px}
.account-actions{display:flex;gap:8px;flex-wrap:wrap;margin:12px 0}
.account-sessions{margin-top:13px;list-style:none;padding:0}
.account-sessions li{display:flex;justify-content:space-between;gap:10px;align-items:center;padding:9px 0;border-bottom:1px solid var(--border)}
.account-check{display:flex;gap:7px;align-items:center}
.account-check input{width:auto}
.recovery code{display:block;padding:8px 0;overflow-wrap:anywhere}
</style>
