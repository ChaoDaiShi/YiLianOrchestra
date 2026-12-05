<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, api, type Goal, type Session } from './api'
import { statusLabel } from './presentation'
import GoalDetail from './GoalDetail.vue'
import FabricDesk from './FabricDesk.vue'
const fabricOpen = ref(false)

const sessionKey = 'yilian-orchestra-participant'
const saved = sessionStorage.getItem(sessionKey) ?? localStorage.getItem(sessionKey)
const session = ref<Session | null>(saved ? JSON.parse(saved) : null)
if (session.value && saved) {
  sessionStorage.setItem(sessionKey, saved)
  if (!localStorage.getItem(sessionKey)) localStorage.setItem(sessionKey, saved)
}
const displayName = ref('')
const goalId = ref('')
const inviteCode = ref('')
const goals = ref<Goal[]>([])
const selectedId = ref('')
const currentGoal = computed(() => goals.value.find(goal => goal.id === selectedId.value))
const busy = ref(false)
const message = ref('')
const errorMessage = ref('')

function endSession() {
  const remembered = localStorage.getItem(sessionKey)
  if (remembered && JSON.parse(remembered)?.user_id === session.value?.user_id) {
    localStorage.setItem(sessionKey, 'null')
  }
  sessionStorage.setItem(sessionKey, 'null')
  session.value = null
  fabricOpen.value = false
  goals.value = []
  selectedId.value = ''
  displayName.value = ''
  goalId.value = ''
  inviteCode.value = ''
  message.value = ''
  errorMessage.value = ''
}

function reportError(error: unknown, operation: string) {
  if (error instanceof ApiError) {
    if (error.status === 401) {
      endSession()
      errorMessage.value = '协作身份已失效，请重新建立会话。'
      return
    }
    const explanations: Record<number, string> = {
      403: '没有执行此操作的权限，请检查邀请码或参与身份。',
      404: '未找到此活动，请核对目标 ID 和邀请码。',
      409: operation === '加入活动'
        ? '暂时无法加入。活动开始收集反馈后，参与名单将锁定。'
        : '当前协作状态已变化，请刷新后查看。',
      422: '请检查输入内容和目标 ID 格式。',
    }
    errorMessage.value = error.message || explanations[error.status] || operation + '失败，请稍后再试。'
    return
  }

  errorMessage.value = operation + '失败，暂时无法连接到协作服务。'
}

async function run(operation: string, action: () => Promise<void>) {
  busy.value = true
  message.value = ''
  errorMessage.value = ''
  try {
    await action()
  } catch (error) {
    reportError(error, operation)
  } finally {
    busy.value = false
  }
}

function applyGoal(goal: Goal) {
  const index = goals.value.findIndex(item => item.id === goal.id)
  if (index < 0) goals.value.unshift(goal)
  else goals.value[index] = goal
  selectedId.value = goal.id
}

async function loadGoals(identity: Session) {
  goals.value = await api.list(identity)
  if (!currentGoal.value) selectedId.value = goals.value[0]?.id ?? ''
}

function startSession() {
  const name = displayName.value.trim()
  if (!name) return
  return run('建立会话', async () => {
    const identity = await api.createSession(name)
    const profile = JSON.stringify(identity)
    sessionStorage.setItem(sessionKey, profile)
    localStorage.setItem(sessionKey, profile)
    session.value = identity
    await loadGoals(identity)
  })
}

function refresh() {
  const identity = session.value
  if (identity) return run('刷新活动', () => loadGoals(identity))
}

function selectGoal(id: string) {
  const identity = session.value
  if (identity) return run('读取活动', async () => applyGoal(await api.read(identity, id)))
}

function join() {
  const identity = session.value
  const id = goalId.value.trim()
  const code = inviteCode.value.trim()
  if (!identity || !id || !code) return
  return run('加入活动', async () => {
    applyGoal(await api.join(identity, id, code))
    goalId.value = ''
    inviteCode.value = ''
    message.value = '已加入活动。'
  })
}

function updateCandidate(candidateId: string, acceptable?: boolean) {
  const identity = session.value
  const goal = currentGoal.value
  if (!identity || !goal) return
  return run(acceptable === undefined ? '确认时段' : '提交反馈', async () => {
    try {
      const updated = acceptable === undefined
        ? await api.approve(identity, goal, candidateId)
        : await api.evaluate(identity, goal, candidateId, acceptable)
      applyGoal(updated)
      message.value = acceptable === undefined ? '已确认此时段。' : '已提交反馈。'
    } catch (error) {
      if (!(error instanceof ApiError) || error.status !== 409) throw error
      const latest = await api.read(identity, goal.id)
      applyGoal(latest)
      errorMessage.value = latest.revision === goal.revision
        ? '当前时段暂时无法提交此操作，已刷新活动。'
        : '活动已更新，刚才的操作未提交。已载入最新版本，请核对后再操作。'
    }
  })
}

onMounted(refresh)
</script>

<template>
  <header class="topbar">
    <div class="topbar-inner">
      <div class="brand">
        <span class="brand-mark" aria-hidden="true"><i></i><i></i><i></i></span>
        <span>忆涟<span class="brand-dot">·</span>万象序</span>
        <span class="brand-section">共享活动</span>
      </div>
      <div v-if="session" class="session">
        <span class="avatar" aria-hidden="true">{{ Array.from(session.display_name)[0] }}</span>
        <span class="session-name">{{ session.display_name }}</span>
        <button type="button" class="button quiet" @click="fabricOpen = !fabricOpen">{{ fabricOpen ? '活动协作' : '工作流' }}</button>
        <button class="button quiet" type="button" :disabled="busy" @click="endSession">退出</button>
      </div>
    </div>
  </header>

  <main v-if="!session" class="sign-in">
    <section class="panel welcome">
      <h1>加入活动协作</h1>
      <p class="muted">填写显示名称，使用发起人提供的目标 ID 和邀请码加入活动。活动成员可以看到你的显示名称。此浏览器会记住你的临时身份。</p>
      <form class="fields" @submit.prevent="startSession">
        <label for="display-name">显示名称</label>
        <input id="display-name" v-model.trim="displayName" name="display-name" autocomplete="nickname" required>
        <button class="button primary" :disabled="busy || !displayName">{{ busy ? '正在进入…' : '进入协作' }}</button>
      </form>
      <p v-if="errorMessage" class="notice error" role="alert">{{ errorMessage }}</p>
    </section>
  </main>

  <FabricDesk v-else-if="fabricOpen" :actor="session" :goals="goals" @created="applyGoal" />
  <main v-else class="workspace">
    <div class="workspace-header">
      <h1>我的协作</h1>
      <button class="button" type="button" :disabled="busy" @click="refresh">刷新活动</button>
    </div>
    <p v-if="errorMessage" class="notice error" role="alert">{{ errorMessage }}</p>
    <p v-else-if="message" class="notice success" role="status">{{ message }}</p>
    <div class="workspace-grid">
      <aside class="rail">
        <section class="panel rail-panel">
          <h2>活动列表</h2>
          <p v-if="!goals.length" class="muted">{{ busy ? '正在读取活动…' : '还没有加入活动。' }}</p>
          <ul v-else class="goal-list">
            <li v-for="goal in goals" :key="goal.id">
              <button class="goal-button" :aria-current="selectedId === goal.id ? 'true' : undefined"
                :disabled="busy" type="button" @click="selectGoal(goal.id)">
                <strong>{{ goal.title }}</strong>
                <small>{{ statusLabel[goal.status] }}</small>
              </button>
            </li>
          </ul>
        </section>
        <section class="panel rail-panel">
          <h2>加入活动</h2>
          <form class="fields" @submit.prevent="join">
            <label for="goal-id">目标 ID</label>
            <input id="goal-id" v-model.trim="goalId" name="goal-id" autocapitalize="off" spellcheck="false" required>
            <label for="invite-code">邀请码</label>
            <input id="invite-code" v-model.trim="inviteCode" name="invite-code" autocapitalize="off" spellcheck="false" required>
            <button class="button primary" :disabled="busy || !goalId || !inviteCode">加入活动</button>
          </form>
        </section>
      </aside>

      <GoalDetail v-if="currentGoal" :goal="currentGoal" :busy="busy" @update-candidate="updateCandidate" />
      <section v-else class="panel empty">
        <h2>活动详情</h2>
        <p class="muted">加入活动后，可在这里查看候选时间并提交反馈。</p>
      </section>
    </div>
  </main>
</template>
