<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { readIdentity } from './identity'
import { readLifeModel, type LifeRecord } from './lifeModel'
import { currentZone, type Proposal } from './lifeTwin'
import { defaultPolicy, planNotices } from './lifeTwinPolicy'
import { storageMessage, updateStoredTwin } from './lifeTwinStore'
import {
  addGoal, configureGoal, deleteGoal, dismissPrompt, eventSources, microRippleKey, offerPrompt,
  readMicroRipple, recordEvent, recordFeedback, saveMicroRipple, summarizeGoal,
  type Feedback, type GoalSettings, type MicroRipple,
} from './microRipple'

const emit = defineEmits<{ back: []; socialmirror: [] }>()
defineProps<{ twinBack?: boolean }>()
const account = () => readIdentity()?.user_id ?? null
const actorId = ref(account())
const model = ref(readMicroRipple(localStorage, actorId.value))
const goalId = ref(model.value.goals[0]?.id ?? '')
const editing = ref(!model.value.goals.length)
const editingId = ref('')
const linkedGoals = ref<LifeRecord[]>([])
const currentPrompt = ref('')
const message = ref('')
const error = ref('')
const feedbackLabels = { helpful: '有帮助', not_helpful: '没有帮助' } as const
const format = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })

const newSettings = (): GoalSettings => ({ title: '', sources: [], prompts: false, cooldownHours: 48 })
const draft = ref<GoalSettings>(newSettings())
const goal = computed(() => model.value.goals.find(item => item.id === goalId.value))
const summary = computed(() => goal.value ? summarizeGoal(goal.value) : null)
const recent = computed(() => [...(goal.value?.events ?? [])].sort((left, right) => right.at - left.at).slice(0, 8))
const prompt = computed(() => goal.value?.reminders.find(item => item.id === currentPrompt.value && item.status === 'open'))

function localTime() {
  const now = new Date()
  return new Date(now.getTime() - now.getTimezoneOffset() * 60000).toISOString().slice(0, 16)
}

const eventTime = ref(localTime())

function refreshLinks() {
  const identity = readIdentity()
  linkedGoals.value = !identity || identity.session_id
    ? readLifeModel().records.filter(record => record.active && record.kind === 'goal') : []
}

function resetOnAccountChange() {
  const current = account()
  if (current === actorId.value) return false
  actorId.value = current
  model.value = readMicroRipple(localStorage, current)
  goalId.value = model.value.goals[0]?.id ?? ''
  currentPrompt.value = ''
  editingId.value = ''
  editing.value = !goalId.value
  message.value = ''
  error.value = ''
  draft.value = newSettings()
  refreshLinks()
  return true
}

function change(action: (next: MicroRipple) => boolean | void) {
  if (resetOnAccountChange()) return false
  message.value = ''
  error.value = ''
  try {
    const next = readMicroRipple(localStorage, actorId.value)
    if (action(next) !== false) saveMicroRipple(localStorage, actorId.value, next)
    model.value = next
    return true
  } catch (failure) {
    error.value = failure instanceof Error && failure.message ? failure.message : '无法保存本机记录。'
    return false
  }
}

async function present() {
  const selected = goal.value
  if (!selected || editing.value || !selected.prompts) return
  const actor = actorId.value
  try {
    const stored = readMicroRipple(localStorage, actor).goals.find(item => item.id === selected.id)
    const observed = stored && offerPrompt(stored)
    currentPrompt.value = ''
    if (!observed) return
    const now = new Date().toISOString()
    const candidate: Proposal = {
      key: JSON.stringify(['micro', selected.id, observed.eventIds]), kind: 'duration_shift',
      domains: [observed.source === 'manual' ? 'D03' : 'D08'], evidenceIds: observed.eventIds,
      title: selected.title, why: '以本人登记的多个独立日期为依据', uncertainty: '初步行为基线',
    }
    let allowed = false
    await updateStoredTwin(actor, current => {
      if (current.paused || actor !== account() || selected.id !== goalId.value || editing.value) return current
      const planned = planNotices([candidate], current.policy ?? defaultPolicy(), now, currentZone(), current.notices ?? [])
      allowed = planned.displayed.length > 0
      return allowed && planned.notices.length !== (current.notices?.length ?? 0) ? { ...current, notices: planned.notices } : current
    })
    if (!allowed || actor !== account() || selected.id !== goalId.value || editing.value) return
    const next = readMicroRipple(localStorage, actor)
    const fresh = next.goals.find(item => item.id === selected.id)
    if (!fresh) return
    const before = fresh.reminders.length
    const available = offerPrompt(fresh)
    if (!available || JSON.stringify(available.eventIds) !== JSON.stringify(observed.eventIds)) return
    if (fresh.reminders.length !== before) saveMicroRipple(localStorage, actor, next)
    model.value = next
    currentPrompt.value = available.id
  } catch (failure) {
    error.value = storageMessage(failure)
  }
}

function openGoal(id: string) {
  if (resetOnAccountChange()) return
  goalId.value = id
  editing.value = false
  eventTime.value = localTime()
  present()
}

function setupGoal(useCurrent = false) {
  if (resetOnAccountChange()) return
  const current = useCurrent ? goal.value : undefined
  editingId.value = current?.id ?? ''
  draft.value = current ? { title: current.title, sources: [...current.sources], prompts: current.prompts,
    cooldownHours: current.cooldownHours, linkedGoalId: current.linkedGoalId, paused: current.paused } : newSettings()
  refreshLinks()
  editing.value = true
  message.value = ''
  error.value = ''
}

function linkGoal() {
  const linked = linkedGoals.value.find(record => record.id === draft.value.linkedGoalId)
  if (linked && !draft.value.title.trim()) draft.value.title = linked.content.slice(0, 160)
}

function saveGoal() {
  const success = change(next => {
    const settings = { ...draft.value, linkedGoalId: draft.value.linkedGoalId || undefined }
    if (editingId.value) {
      const current = next.goals.find(item => item.id === editingId.value)
      if (!current) throw new Error('这个目标已删除。')
      configureGoal(current, settings)
      goalId.value = current.id
    } else {
      goalId.value = addGoal(next, settings).id
    }
  })
  if (success) {
    editing.value = false
    present()
    if (!error.value) message.value = '目标已保存到本机。'
  }
}

function withGoal(action: (item: NonNullable<typeof goal.value>) => void) {
  return change(next => {
    const item = next.goals.find(entry => entry.id === goalId.value)
    if (!item) throw new Error('这个目标已删除。')
    action(item)
  })
}

function changePause() {
  if (withGoal(item => configureGoal(item, { ...item, paused: !item.paused }))) present()
}

function removeGoal() {
  if (!goal.value || !window.confirm('删除这个目标及其本机事件和反馈？')) return
  if (change(next => deleteGoal(next, goalId.value))) {
    goalId.value = model.value.goals[0]?.id ?? ''
    currentPrompt.value = ''
    if (goalId.value) present()
    else setupGoal()
  }
}

function addManualEvent() {
  let recorded = false
  if (withGoal(item => { recorded = recordEvent(item, { source: 'manual', at: new Date(eventTime.value).getTime() }) })) {
    present()
    if (!error.value) message.value = recorded ? '已记录这次行为。' : '这个时间已有一条本人登记。'
  }
}

function reply(feedback?: Feedback) {
  const id = currentPrompt.value
  if (withGoal(item => { if (feedback) recordFeedback(item, id, feedback); else dismissPrompt(item, id) })) {
    currentPrompt.value = ''
    message.value = feedback ? '已记录你的反馈。' : '已忽略本次提示。'
  }
}

function refreshOnStorage(event: StorageEvent) {
  if (resetOnAccountChange() || event.key !== microRippleKey(actorId.value)) return
  model.value = readMicroRipple(localStorage, actorId.value)
  if (!goal.value) currentPrompt.value = ''
}

onMounted(() => {
  refreshLinks()
  present()
  window.addEventListener('storage', refreshOnStorage)
  document.addEventListener('visibilitychange', resetOnAccountChange)
})
onUnmounted(() => {
  window.removeEventListener('storage', refreshOnStorage)
  document.removeEventListener('visibilitychange', resetOnAccountChange)
})
</script>

<template>
  <main class="ripple">
    <header class="ripple-head">
      <div><h1>微涟行为辅助</h1><p class="muted">{{ actorId ? '当前账号 · 仅保存在此浏览器' : '未登录 · 仅保存在此浏览器' }}</p></div>
      <button type="button" class="button" @click="emit('back')">{{ twinBack ? '返回生活孪生' : '返回助手' }}</button>
    </header>
    <div class="ripple-grid">
      <aside class="panel ripple-panel" aria-label="我的行为目标">
        <div class="ripple-actions ripple-between">
          <h2>我的目标</h2>
          <button type="button" class="button" @click="setupGoal()">新建目标</button>
        </div>
        <ul v-if="model.goals.length" class="ripple-goals">
          <li v-for="item in model.goals" :key="item.id">
            <button type="button" :aria-current="item.id === goalId && !editing ? 'true' : undefined" @click="openGoal(item.id)">
              <span>{{ item.title }}</span><small>{{ item.paused ? '已暂停' : item.prompts ? '依据基线提示' : '仅记录' }}</small>
            </button>
          </li>
        </ul>
        <p v-else class="muted">暂无目标。</p>
      </aside>

      <div class="ripple-content">
        <p v-if="error" class="ripple-alert" role="alert">{{ error }}</p>
        <p v-if="message" class="ripple-status" role="status">{{ message }}</p>
        <form v-if="editing" class="panel ripple-panel" @submit.prevent="saveGoal">
          <h2>{{ editingId ? '目标设置' : '新建目标' }}</h2>
          <label v-if="linkedGoals.length || draft.linkedGoalId" class="ripple-label">引用个人模型目标（选填）
            <select v-model="draft.linkedGoalId" @change="linkGoal">
              <option :value="undefined">不引用</option>
              <option v-if="draft.linkedGoalId && !linkedGoals.some(item => item.id === draft.linkedGoalId)" :value="draft.linkedGoalId">引用目标已停用或删除</option>
              <option v-for="entry in linkedGoals" :key="entry.id" :value="entry.id">{{ entry.content }}</option>
            </select>
          </label>
          <label class="ripple-label">我想做的事
            <input v-model="draft.title" type="text" required maxlength="160">
          </label>
          <fieldset class="ripple-fieldset">
            <legend>记录哪些事件</legend>
            <label v-for="(label, source) in eventSources" :key="source">
              <input v-model="draft.sources" type="checkbox" :value="source"> {{ label }}
            </label>
          </fieldset>
          <p v-if="draft.sources.includes('social_feedback')" class="muted">只记录你在言涟主动提交的反馈和时间。原稿及改写留在言涟页面。</p>
          <label class="ripple-check"><input v-model="draft.prompts" type="checkbox"> 同一来源形成初步基线时提示</label>
          <template v-if="draft.prompts">
            <label class="ripple-label ripple-narrow">提示冷却（小时）
              <input v-model.number="draft.cooldownHours" type="number" required min="1" max="720" step="1">
            </label>
            <p class="muted">过去 7 天的记录按独立日期建立基线。证据不足时仅保存记录。反馈「没有帮助」后，下次提示的冷却时长翻倍。</p>
          </template>
          <div class="ripple-actions">
            <button type="submit" class="button primary" :disabled="!draft.title.trim() || !draft.sources.length">保存目标</button>
            <button v-if="goal" type="button" class="button" @click="openGoal(goal.id)">取消</button>
          </div>
        </form>

        <template v-else-if="goal && summary">
          <section class="panel ripple-panel" aria-label="目标详情">
            <h2>{{ goal.title }}</h2>
            <p class="muted">{{ goal.paused ? '已暂停' : goal.prompts ? `提示冷却 ${goal.cooldownHours} 小时` : '仅记录，关闭提示' }}</p>
            <div class="ripple-actions">
              <button type="button" class="button" @click="setupGoal(true)">编辑设置</button>
              <button type="button" class="button" @click="changePause">{{ goal.paused ? '恢复目标' : '暂停目标' }}</button>
              <button type="button" class="button ripple-delete" @click="removeGoal">删除目标</button>
            </div>
            <form v-if="!goal.paused && goal.sources.includes('manual')" class="ripple-actions ripple-log" @submit.prevent="addManualEvent">
              <label class="ripple-label">发生时间
                <input v-model="eventTime" type="datetime-local" required :max="localTime()">
              </label>
              <button type="submit" class="button primary">登记这次行为</button>
            </form>
            <div v-if="!goal.paused && goal.sources.includes('social_feedback')" class="ripple-actions">
              <button type="button" class="button" @click="emit('socialmirror')">打开言涟</button>
            </div>
          </section>

          <section v-if="prompt" class="panel ripple-panel ripple-prompt" aria-labelledby="ripple-prompt-title">
            <h2 id="ripple-prompt-title">要给下一次行动留个时间吗？</h2>
            <p>本次提示引用 {{ prompt.eventIds.length }} 条「{{ eventSources[prompt.source] }}」记录<span v-if="prompt.basis">，覆盖 {{ prompt.basis.independentDays }} 个独立日期</span>。</p>
            <div class="ripple-actions">
              <button type="button" class="button" @click="reply()">忽略</button>
              <button type="button" class="button" @click="reply('helpful')">提示有帮助</button>
              <button type="button" class="button" @click="reply('not_helpful')">提示没有帮助</button>
            </div>
          </section>

          <section class="panel ripple-panel" aria-label="记录小结">
            <h2>记录小结</h2>
            <dl class="ripple-stats">
              <div><dt>本人登记</dt><dd>{{ summary.events.manual }} 条</dd></div>
              <div><dt>言涟自愿反馈</dt><dd>{{ summary.events.social_feedback }} 条</dd></div>
              <div><dt>提示已显示</dt><dd>{{ summary.shown }} 次</dd></div>
              <div><dt>忽略提示</dt><dd>{{ summary.ignored }} 次</dd></div>
              <div><dt>提示自愿反馈</dt><dd>有帮助 {{ summary.feedback.helpful }} 次，没帮助 {{ summary.feedback.not_helpful }} 次</dd></div>
            </dl>
            <ul v-if="recent.length" class="ripple-evidence" aria-label="最近事件">
              <li v-for="item in recent" :key="item.id">
                <time :datetime="new Date(item.at).toISOString()">{{ format.format(new Date(item.at)) }}</time>
                <span>{{ eventSources[item.source] }}<template v-if="item.feedback"> · {{ feedbackLabels[item.feedback] }}</template></span>
              </li>
            </ul>
            <p v-else class="muted">还没有事件记录。</p>
          </section>
        </template>
      </div>
    </div>
  </main>
</template>

<style scoped>
.ripple { max-width: 1080px; margin-inline: auto; padding: 24px clamp(14px, 4vw, 35px) 45px; }
.ripple-head, .ripple-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.ripple-head, .ripple-between { justify-content: space-between; }
.ripple-head { margin-bottom: 18px; }
.ripple-grid { display: grid; grid-template-columns: minmax(216px, 290px) minmax(0, 1fr); align-items: start; gap: 16px; }
.ripple-content, .ripple-panel { display: grid; gap: 12px; min-width: 0; }
.ripple-panel { padding: 17px; }
.ripple-panel h2 { font-size: 1.15rem; overflow-wrap: anywhere; }
.ripple-goals, .ripple-evidence { display: grid; gap: 6px; list-style: none; padding: 0; margin: 0; }
.ripple-goals button { width: 100%; display: grid; text-align: left; font: inherit; color: inherit; background: var(--surface); cursor: pointer; border: 1px solid var(--border); border-radius: 8px; padding: 8px; overflow-wrap: anywhere; }
.ripple-goals button[aria-current] { border-color: var(--accent-strong); background: #edf5ef; }
.ripple-goals small { color: var(--muted); }
.ripple-label { display: grid; gap: 5px; font-weight: 650; }
.ripple-label input, .ripple-label select { min-height: 39px; min-width: 0; width: 100%; border: 1px solid var(--border); border-radius: 8px; padding: 7px 9px; color: inherit; background: var(--surface); font: inherit; }
.ripple-fieldset { border: 1px solid var(--border); border-radius: 8px; padding: 9px 12px; min-width: 0; display: flex; flex-wrap: wrap; gap: 12px; }
.ripple-fieldset legend { padding: 0 4px; font-weight: 650; }
.ripple-narrow { max-width: 170px; }
.ripple-delete { color: var(--issue); }
.ripple-log { align-items: end; }
.ripple-prompt, .ripple-status { background: #edf5ef; }
.ripple-alert, .ripple-status { border-radius: 8px; padding: 10px 12px; }
.ripple-alert { color: var(--issue); background: #fcefeb; }
.ripple-stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(125px, 1fr)); gap: 8px; margin: 0; }
.ripple-stats div { background: #f4f7f4; border-radius: 8px; padding: 8px; }
.ripple-stats dt, .ripple-evidence time { color: var(--muted); font-size: .83rem; }
.ripple-stats dd { margin: 2px 0 0; }
.ripple-evidence li { display: flex; flex-wrap: wrap; gap: 3px 10px; padding: 6px 0; border-bottom: 1px solid var(--border); }
@media (max-width: 720px) { .ripple-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
