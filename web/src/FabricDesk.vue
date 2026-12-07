<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { request, type Goal, type Session } from './api'
import { receiptKindLabel, workflowProvenanceLabel } from './presentation'

type Availability = { status: 'available' | 'limited' | 'unavailable'; reason?: string }
interface Template {
  id: string; title: string; authority: string; definition_version: number
  inputs: Record<string, { type: string }>; availability?: Availability
}
interface NodeView {
  node_id: string; kind: string; status: string; detail?: string
  receipt_kind?: string
  summary?: string; can_vote?: boolean; approval_id?: string; effect_digest?: string
  votes?: number; required?: number; can_evaluate?: boolean
  window?: { start_at: string; end_at: string }; outputs?: Record<string, unknown>
}
interface Run {
  run_id: string; goal_id: string; title: string; state: string; owner: boolean; definition: string
  receipt_kind?: string
  provenance?: keyof typeof workflowProvenanceLabel
  graph_revision: number; run_revision: number; nodes: NodeView[]; outputs: Record<string, unknown>
  signals: { kind: string; correlation: string }[]
}
interface Event { event_seq: number; kind: string; occurred_at: string; payload: Record<string, unknown> }
interface Repair { preview_id: string; status: string; affected: string[]; retained: string[]; blocked_nodes: string[] }
interface RankedOffer { name: string; price_minor: number; currency: string; within_budget: boolean }

const props = defineProps<{ actor: Session; goals: Goal[] }>()
const emit = defineEmits<{ created: [goal: Goal] }>()
const templates = ref<Template[]>([])
const runs = ref<Run[]>([])
const events = ref<Event[]>([])
const selected = ref('')
const goalId = ref('')
const goalTitle = ref('')
const templateId = ref('')
const intent = ref('')
const draftMessage = ref('')
const values = ref<Record<string, string>>({})
const run = computed(() => runs.value.find(item => item.run_id === selected.value))
const rankedOffers = computed(() => Array.isArray(run.value?.outputs.ranking)
  ? run.value.outputs.ranking as RankedOffer[] : [])
const template = computed(() => templates.value.find(item => item.id === templateId.value))
const launchable = (item: Template) => item.availability?.status === 'available' || item.availability?.status === 'limited'
const canLaunch = computed(() => template.value !== undefined && launchable(template.value) && Boolean(goalId.value))
const eligible = computed(() => props.goals.filter(goal =>
  goal.participants.some(member => member.id === props.actor.user_id && member.role === 'owner')
  && !runs.value.some(item => item.goal_id === goal.id)))
const goal = computed(() => props.goals.find(item => item.id === goalId.value))
const failure = ref('')
const busy = ref(false)
const impact = ref('')
const repair = ref<Repair>()
const labels: Record<string, string> = {
  READY: '准备中', RUNNING: '运行中', WAITING: '等待参与', REPAIR_PENDING: '等待修复',
  BLOCKED: '待处理', SUCCEEDED: '已结束', FAILED: '失败', PAUSED: '已暂停',
  CANCELLED: '已取消', PENDING: '等待依赖', DISPATCHED: '等待设备', ACKNOWLEDGED: '设备已接收',
  SKIPPED: '未激活', UNKNOWN: '结果待核验', UNAVAILABLE: '不可用',
}
const fieldLabels: Record<string, string> = {
  origin: '起点经纬度', destination: '终点经纬度', budget_minor: '预算（分）', currency: '币种',
  intent: '候选名称与到手价', window_start: '活动开始时间', duration_min: '活动时长（分钟）',
  arrival_at: '最晚到达时间', journey_min: '预计路程用时（分钟）', buffer_min: '预留缓冲（分钟）',
  activity_ref: '活动标识', deadline_at: '截止时间', route_ref: '路线标识',
}
const nodeLabels: Record<string, string> = {
  plan: '生成候选', assess: '成员可行性', check: '可行判断', approve: '共同确认', share: '确定活动',
  wait_report: '等待履约报告', verify: '记录履约证据', route: '估算路线', recheck: '重新估算',
  prepare: '读取选项', offers: '整理选项', merge: '汇总信息', rank: '比较候选',
  wait_time: '等待出发时点', wait_change: '等待路线更新', remind: '设备提醒',
  depart: '计算出发时间',
  build: '组装行程', done: '汇合结果', stop: '记录待协调', decline: '汇合未通过路径',
}
const statusFor = (key: string) => labels[key] ?? key
const nodeLabel = (id: string) => nodeLabels[id] ?? id
const workflowLabel = (id: string, fallback: string) => ({
  'travel.weekend': '整理行程', 'collaboration.activity': '协调活动',
} as Record<string, string>)[id] ?? fallback
const taskTitle = (item: Run) => props.goals.find(value => value.id === item.goal_id)?.title ?? workflowLabel(item.definition, item.title)
const taskStatus = (item: Run) => item.state === 'WAITING'
  && item.nodes.some(node => node.node_id === 'wait_time' && node.status === 'WAITING')
  ? '等待出发时点' : statusFor(item.state)
const historyLabel = (item: Run) => item.provenance === 'LEGACY_TEMPLATE_FIELDS' ? '旧版预填字段'
  : item.provenance === 'RETIRED_ROUTE_ESTIMATE' ? '旧版路线估算' : ''
const runPath = (id: string) => '/workflow-runs/' + id
const uuid = () => globalThis.crypto.randomUUID()

async function refresh() {
  runs.value = await request<Run[]>('/workflow-runs', props.actor)
  if (!runs.value.some(item => item.run_id === selected.value)) selected.value = runs.value[0]?.run_id ?? ''
  if (selected.value) {
    const data = await request<{ events: Event[] }>(runPath(selected.value) + '/events', props.actor)
    events.value = data.events
  } else events.value = []
}

async function refreshDefinitions() {
  const latest = new Map<string, Template>()
  for (const item of await request<Template[]>('/workflow-definitions', props.actor)) {
    if (item.authority !== 'shared' || item.id === 'travel.routes') continue
    const previous = latest.get(item.id)
    if (!previous || previous.definition_version < item.definition_version) latest.set(item.id, item)
  }
  templates.value = [...latest.values()]
}

async function refreshAll() {
  await refreshDefinitions()
  await refresh()
}

async function work(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  failure.value = ''
  try { await action() }
  catch (error) { failure.value = error instanceof Error && error.message ? error.message : '服务暂不可用，请刷新后再试。' }
  finally { busy.value = false }
}

function suggest() {
  if (!intent.value.trim()) return
  return work(async () => {
    const draft = await request<{definition:{id:string}; inputs:Record<string,unknown>; missing:string[]; source:string}>(
      "/workflow-drafts", props.actor, {intent: intent.value.trim()},
    )
    await refreshDefinitions()
    const matched = templates.value.find(item => item.id === draft.definition.id)
    if (!matched || !launchable(matched)) {
      templateId.value = ''
      await nextTick()
      draftMessage.value = matched?.availability?.reason ?? '当前工作台无法执行这个目标。'
      return
    }
    templateId.value = draft.definition.id
    await nextTick()
    values.value = Object.fromEntries(Object.entries(draft.inputs).map(([key, value]) => {
      if (template.value?.inputs[key]?.type === 'timestamp') {
        const date = new Date(String(value))
        return [key, new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16)]
      }
      return [key, String(value)]
    }))
    const source = draft.source === 'model' ? '模型' : '本机服务规则'
    draftMessage.value = source + '已匹配工作流，请核对已填写的信息和待补字段。'
  })
}

watch(templateId, () => { values.value = {}; draftMessage.value = '' })
watch(selected, () => { repair.value = undefined; void work(refresh) })

function createGoal() {
  if (!goalTitle.value.trim()) return
  return work(async () => {
    const item = await request<Goal>('/goals', props.actor, {title: goalTitle.value.trim()})
    emit('created', item)
    goalId.value = item.id
    goalTitle.value = ''
  })
}

function start() {
  const chosen = template.value
  if (!chosen || !canLaunch.value) return
  return work(async () => {
    const inputs = Object.fromEntries(Object.entries(chosen.inputs).map(([name, port]) => {
      const value = name === 'activity_ref' ? goalId.value : values.value[name] ?? ''
      return [name, port.type === 'integer' ? Number(value) : port.type === 'timestamp' ? new Date(value).toISOString() : value]
    }))
    const created = await request<Run>('/workflow-runs', props.actor, {goal_id: goalId.value,
      definition: {id: chosen.id, version: chosen.definition_version}, inputs})
    selected.value = created.run_id
    goalId.value = ''
    await refresh()
  })
}

function submit(suffix: string, payload: object) {
  const current = run.value
  if (!current) return
  return work(async () => {
    try { await request(runPath(current.run_id) + suffix, props.actor, { expected_revision: current.run_revision, ...payload }) }
    finally { await refresh() }
  })
}

function signal(kind: string, correlation: string) {
  return submit('/signals', { signal_id: uuid(), kind, correlation, impact_keys: [], evidence_refs: [] })
}

function preview() {
  const current = run.value
  if (!current || !impact.value.trim()) return
  return work(async () => {
    const path = runPath(current.run_id)
    const signalId = uuid()
    await request(path + '/signals', props.actor, { expected_revision: current.run_revision, signal_id: signalId,
      kind: impact.value.trim(), correlation: current.goal_id, impact_keys: [impact.value.trim()] })
    const latest = await request<Run>(path, props.actor)
    const accepted = await request<{preview_id: string}>(path + '/repair-previews', props.actor, {expected_revision: latest.run_revision,
      base_graph_revision: latest.graph_revision, signal_id: signalId})
    repair.value = await request<Repair>(path + '/repair-previews/' + accepted.preview_id, props.actor)
    await refresh()
  })
}

function commitRepair() {
  const item = repair.value
  const current = run.value
  if (!item || !current) return
  return work(async () => {
    await request(runPath(current.run_id) + '/repairs', props.actor, {
      expected_revision: current.run_revision, preview_id: item.preview_id, base_graph_revision: current.graph_revision,
    })
    repair.value = undefined
    await refresh()
  })
}

let timer: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  void work(refreshAll)
  timer = setInterval(() => {
    if (!busy.value && selected.value) void refresh().catch(() => {})
  }, 5000)
})
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <main class="workspace">
    <div class="workspace-header">
      <h1>涟序引擎</h1>
      <button type="button" class="button" @click="work(refreshAll)" :disabled="busy">刷新工作流</button>
    </div>
    <p v-if="failure" class="notice error" role="alert">{{ failure }}</p>
    <div class="workspace-grid fabric-grid">
      <aside class="rail">
        <section class="panel rail-panel">
          <h2>工作流列表</h2>
          <p v-if="!runs.length" class="muted">暂无运行记录</p>
          <ul v-else class="goal-list">
            <li v-for="item in runs" :key="item.run_id">
              <button class="goal-button" :aria-current="item.run_id === selected ? 'true' : undefined" :disabled="busy" @click="selected = item.run_id">
                <strong>{{ taskTitle(item) }}</strong>
                <small>{{ [taskStatus(item), historyLabel(item)].filter(Boolean).join(' · ') }}</small>
              </button>
            </li>
          </ul>
        </section>
        <section class="panel rail-panel">
          <h2>发起共享目标</h2>
          <form class="fields" @submit.prevent="createGoal">
            <label for="fabric-title">目标名称</label>
            <input id="fabric-title" v-model.trim="goalTitle" required>
            <button class="button" :disabled="busy || !goalTitle">创建共享目标</button>
          </form>
        </section>
      </aside>

      <div class="fabric-main">
        <section class="panel rail-panel">
          <h2>启动工作流</h2>
          <form class="fields" @submit.prevent="suggest">
            <label for="fabric-intent">用一句话描述要做的事</label>
            <input id="fabric-intent" v-model.trim="intent" maxlength="500">
            <button class="button quiet" :disabled="busy || intent.length < 2">生成草案</button>
            <p v-if="draftMessage" class="muted" role="status">{{ draftMessage }}</p>
          </form>
          <form class="fields" @submit.prevent="start">
            <label for="fabric-goal">共享目标</label>
            <select id="fabric-goal" v-model="goalId" required>
              <option value="">选择目标</option>
              <option v-for="item in eligible" :value="item.id" :key="item.id">{{ item.title }}</option>
            </select>
            <div v-if="goal?.invite_code" class="muted compact-text">
              <p>目标 ID <code>{{ goal.id }}</code></p>
              <p>邀请码 <code>{{ goal.invite_code }}</code></p>
              <p>邀请参与者在启动前加入。启动时确定参与名单。</p>
            </div>
            <label for="fabric-template">工作流</label>
            <select id="fabric-template" v-model="templateId" required>
              <option value="">选择工作流</option>
              <option v-for="item in templates" :value="item.id" :key="item.id" :disabled="!launchable(item)">
                {{ workflowLabel(item.id, item.title) }}{{ !launchable(item) ? '（不可用）' : item.availability?.status === 'limited' ? '（部分可用）' : '' }}
              </option>
            </select>
            <p class="muted compact-text">本机日程在 Android 工作流中办理。</p>
            <ul v-if="templates.some(item => !launchable(item))" class="muted compact-text">
              <li v-for="item in templates.filter(item => !launchable(item))" :key="item.id">
                {{ workflowLabel(item.id, item.title) }}不可用。{{ item.availability?.reason ?? '服务端未提供可执行状态。' }}
              </li>
            </ul>
            <p v-if="template?.availability?.status === 'limited'" class="muted compact-text">{{ template.availability.reason }}</p>
            <template v-for="(spec, name) in template?.inputs" :key="name">
              <template v-if="name !== 'activity_ref'">
                <label :for="'fabric-' + name">{{ fieldLabels[name] ?? name }}</label>
                <textarea v-if="name === 'intent'" :id="'fabric-' + name" v-model.trim="values[name]" rows="4" required />
                <input v-else :id="'fabric-' + name" v-model.trim="values[name]"
                  :type="spec.type === 'integer' ? 'number' : spec.type === 'timestamp' ? 'datetime-local' : 'text'" required>
                <p v-if="name === 'intent'" class="muted">请填入你实际拿到的报价。每行填写一个候选名称，金额带上「元」。</p>
              </template>
            </template>
            <button class="button primary" :disabled="busy || !canLaunch">启动</button>
          </form>
        </section>

        <section v-if="run" class="panel rail-panel">
          <h2>{{ taskTitle(run) }}</h2>
          <p>{{ taskStatus(run) }} · 图版本 {{ run.graph_revision }}</p>
          <p v-if="run.provenance" class="notice">{{ workflowProvenanceLabel[run.provenance] }}</p>
          <p v-if="run.receipt_kind && receiptKindLabel[run.receipt_kind]">{{ receiptKindLabel[run.receipt_kind] }}</p>
          <div v-if="run.owner" class="fabric-actions">
            <button v-if="run.state === 'WAITING' || run.state === 'BLOCKED'" class="button" :disabled="busy" @click="submit('/commands', {command:'pause'})">暂停</button>
            <button v-if="run.state === 'PAUSED'" class="button" :disabled="busy" @click="submit('/commands', {command:'resume'})">继续</button>
            <button v-if="run.state !== 'SUCCEEDED' && run.state !== 'CANCELLED'" class="button" :disabled="busy" @click="submit('/commands', {command:'cancel'})">取消运行</button>
            <button v-for="entry in run.signals" :key="entry.kind" class="button primary" :disabled="busy" @click="signal(entry.kind, entry.correlation)">{{ entry.kind === 'activity.completed' ? '报告活动已完成' : '提交路线更新' }}</button>
          </div>
          <ul class="fabric-nodes">
            <li v-for="node in run.nodes" :key="node.node_id">
              <div class="fabric-step">
                <strong>{{ nodeLabel(node.node_id) }}</strong>
                <span>{{ node.node_id === 'wait_time' && node.status === 'WAITING' ? '等待提醒' : statusFor(node.status) }}</span>
              </div>
              <p v-if="node.detail || node.summary" class="muted">{{ node.detail || node.summary }}</p>
              <p v-if="node.receipt_kind && receiptKindLabel[node.receipt_kind]" class="muted">{{ receiptKindLabel[node.receipt_kind] }}</p>
              <p v-if="node.node_id === 'depart' && typeof node.outputs?.depart_at === 'string'" class="muted">
                出发时间 {{ new Date(node.outputs.depart_at).toLocaleString() }}
              </p>
              <p v-if="node.window" class="muted">{{ new Date(node.window.start_at).toLocaleString() }} 至 {{ new Date(node.window.end_at).toLocaleString() }}</p>
              <div v-if="node.can_evaluate" class="fabric-actions">
                <button class="button" :disabled="busy" @click="submit('/evaluations/' + node.node_id, { acceptable: true })">我可参加</button>
                <button class="button" :disabled="busy" @click="submit('/evaluations/' + node.node_id, { acceptable: false })">我无法参加</button>
              </div>
              <p v-if="node.approval_id" class="muted">{{ node.votes }} / {{ node.required }} 已表决</p>
              <div v-if="node.can_vote" class="fabric-actions">
                <button class="button primary" :disabled="busy" @click="submit('/approvals/' + node.approval_id + '/votes', { decision:'approved', effect_digest:node.effect_digest })">批准安排</button>
                <button class="button" :disabled="busy" @click="submit('/approvals/' + node.approval_id + '/votes', { decision:'rejected', effect_digest:node.effect_digest })">拒绝安排</button>
              </div>
            </li>
          </ul>
          <section v-if="rankedOffers.length" aria-label="比较结果">
            <h3>比较结果</h3>
            <ul>
              <li v-for="(offer, index) in rankedOffers" :key="index">
                {{ offer.name }} · {{ (offer.price_minor / 100).toFixed(2) }} {{ offer.currency }}
                <span v-if="!offer.within_budget"> · 超预算</span>
              </li>
            </ul>
          </section>
          <details v-if="Object.keys(run.outputs).length">
            <summary>查看结果和证据</summary>
            <pre>{{ JSON.stringify(run.outputs, null, 2) }}</pre>
          </details>
          <details v-if="events.length">
            <summary>运行事件</summary>
            <ol><li v-for="event in events" :key="event.event_seq">{{ event.kind }} · {{ new Date(event.occurred_at).toLocaleTimeString() }}</li></ol>
          </details>
          <form v-if="run.owner && run.state !== 'CANCELLED'" class="fields" @submit.prevent="preview">
            <label for="fabric-impact">环境变化</label>
            <select id="fabric-impact" v-model="impact" required>
              <option value="">选择变化类型</option>
              <option value="venue.availability.changed">场地变化</option>
              <option value="member.availability.changed">成员可用性变化</option>
              <option value="route.changed">路线变化</option>
              <option value="weather.changed">天气变化</option>
              <option value="offer.price.changed">价格变化</option>
            </select>
            <button class="button" :disabled="busy || !impact">预览修复</button>
          </form>
          <div v-if="repair" class="notice">
            <p>影响 {{ repair.affected.length }} 个节点，保留 {{ repair.retained.length }} 个节点。</p>
            <p v-if="repair.blocked_nodes.length">已有动作需要先核验。</p>
            <button v-else-if="repair.affected.length && repair.status === 'ready'" class="button" :disabled="busy" @click="commitRepair">应用修复</button>
          </div>
        </section>
      </div>
    </div>
  </main>
</template>
