<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { request } from './api'
import { readIdentity } from './identity'

type Tool = { id: string; label: string; availability: string; reason?: string; verification: string;
  schema: { required?: string[]; properties: Record<string, {type?: string}> } }
type DraftStep = { tool: string; arguments: Record<string, unknown> }
type Step = DraftStep & { state: string; result: Record<string, unknown> | null; error: string | null }
type Plan = { id: string; revision: number; intent: string; cancelled: boolean; paused: boolean; steps: Step[] }
type Device = { id: string; name: string; online: boolean; revoked: boolean; capabilities?: { actions: string[] } | null }
const emit = defineEmits<{back: []; account: []; bridge: [task: string]; fabric: []}>()
const actor = readIdentity()
const intent = ref('')
const consent = ref(false)
const tools = ref<Tool[]>([])
const computers = ref<Device[]>([])
const plans = ref<Plan[]>([])
const selected = ref('')
const toolId = ref('')
const drafts = ref<DraftStep[]>([])
const editable = ref<Record<string, string>>({})
const pending = ref(false)
const error = ref('')
const path = '/assistant/plans'
const plan = computed(() => plans.value.find(row => row.id === selected.value))
const step = computed(() => plan.value?.steps.find(item => !['VERIFIED', 'INTERNAL_COMPLETED'].includes(item.state)))
const tool = computed(() => tools.value.find(item => item.id === step.value?.tool))
const label = (id: string) => tools.value.find(item => item.id === id)?.label ?? id
const states: Record<string, string> = { WAITING_APPROVAL: '等待批准', SUBMITTED: '已提交给执行器', VERIFIED: '结果已核验',
  INTERNAL_COMPLETED: '流程已结束', FAILED: '执行失败', CANCELLED: '已取消', UNKNOWN: '结果未知', BLOCKED: '待处理' }
const inputLabels: Record<string, string> = {query: '知识关键词', device_id: '执行电脑', filename: '工程文件名',
  size_bytes: '文件大小（字节，选填）', origin: '起点', destination: '终点', city: '城市（选填）'}

watch(step, current => {
  editable.value = Object.fromEntries(Object.entries(current?.arguments ?? {}).map(([key, value]) =>
    [key, typeof value === 'string' ? value : JSON.stringify(value)]))
})

async function work(run: () => Promise<void>) {
  if (!actor || pending.value) return
  pending.value = true
  error.value = ''
  try { await run() }
  catch (failure) { error.value = failure instanceof Error ? failure.message : '请求失败' }
  finally { pending.value = false }
}

async function refresh() {
  await work(async () => {
    const [catalog, history, devices] = await Promise.all([
      request<Tool[]>('/assistant/tools', actor!), request<Plan[]>(path, actor!), request<Device[]>('/taskbridge/devices', actor!),
    ])
    tools.value = catalog
    plans.value = history
    computers.value = devices.filter(device => device.online && !device.revoked && device.capabilities?.actions.includes('blend.lookup'))
  })
}

function remember(row: Plan) {
  plans.value = [row, ...plans.value.filter(previous => previous.id !== row.id)]
  selected.value = row.id
}

function appendStep() {
  if (toolId.value && drafts.value.length < 6) drafts.value.push({tool: toolId.value, arguments: {}})
}

function create(useModel: boolean) {
  return work(async () => {
    remember(await request<Plan>(path, actor!, {intent: intent.value,
      ...(useModel ? {model_consent: consent.value} : {steps: drafts.value})}))
    drafts.value = []
    consent.value = false
  })
}

function submit(operation: 'advance' | 'revise' | 'pause' | 'cancel', mode?: 'append' | 'replace_pending') {
  const current = plan.value
  if (!current) return
  return work(async () => {
    const body: Record<string, unknown> = {expected_revision: current.revision}
    if (operation === 'advance' && tool.value) {
      const inputs = Object.fromEntries(Object.entries(editable.value).filter(([, value]) => value.trim()).map(([key, value]) => {
        const type = tool.value?.schema.properties[key]?.type
        const isText = type === 'string'
        if (isText) return [key, value]
        try { return [key, JSON.parse(value)] }
        catch { throw new Error(`请使用有效格式填写 ${key}`) }
      }))
      Object.assign(body, {approve: true, arguments: inputs})
    } else if (operation === 'revise') Object.assign(body, { steps: drafts.value, mode })
    else if (operation === 'pause') body.paused = !current.paused
    remember(await request<Plan>(`${path}/${current.id}/${operation}`, actor!, body))
    if (operation === 'revise') drafts.value = []
  })
}
onMounted(refresh)
</script>

<template>
  <main class="workspace">
    <header class="workspace-header">
      <h1>助手工具计划</h1>
      <button type="button" class="button" @click="emit('back')">返回助手</button>
    </header>
    <section v-if="!actor" class="panel rail-panel">
      <button type="button" class="button" @click="emit('account')">登录以保存和执行计划</button>
    </section>
    <template v-else>
      <p v-if="error" role="alert">{{ error }}</p>
      <section class="panel rail-panel stack">
        <label>本次目标<textarea v-model="intent" maxlength="1000" rows="3" /></label>
        <label><input v-model="consent" type="checkbox"> 允许把本次描述发给 DeepSeek 生成待确认步骤</label>
        <button type="button" class="button" :disabled="pending || !consent || intent.trim().length < 2" @click="create(true)">生成待审计划</button>
        <label>添加工具<select v-model="toolId">
          <option value="">选择工具</option>
          <option v-for="entry in tools" :key="entry.id" :value="entry.id" :disabled="entry.availability === 'unavailable'">{{ entry.label }}</option>
        </select></label>
        <p v-for="entry in tools.filter(item => item.reason)" :key="entry.id">{{ entry.label }} · {{ entry.reason }}</p>
        <button type="button" class="button" :disabled="!toolId || drafts.length >= 6 || pending" @click="appendStep">添加步骤</button>
        <ol v-if="drafts.length"><li v-for="(entry, index) in drafts" :key="index">{{ label(entry.tool) }}
          <button type="button" class="button" @click="drafts.splice(index, 1)">移除</button>
        </li></ol>
        <button type="button" class="button" :disabled="pending || !drafts.length || intent.trim().length < 2" @click="create(false)">保存待审计划</button>
      </section>
      <section class="panel rail-panel stack">
        <button type="button" class="button" :disabled="pending" @click="refresh">刷新执行状态</button>
        <p v-if="!plans.length">还没有工具计划。</p>
        <label v-else>计划记录<select v-model="selected"><option value="">选择计划</option>
          <option v-for="row in plans" :key="row.id" :value="row.id">{{ row.intent }}</option>
        </select></label>
        <template v-if="plan">
          <ol>
            <li v-for="(item, index) in plan.steps" :key="index">
              <h3>{{ label(item.tool) }} · {{ states[item.state] ?? item.state }}</h3>
              <p v-if="item.error">{{ item.error }}</p>
              <ul v-if="item.tool === 'knowledge.search' && Array.isArray(item.result?.items)">
                <li v-for="article in item.result.items" :key="article.id"><strong>{{ article.title }}</strong> · {{ article.summary }}</li>
                <li v-if="!item.result.items.length">未找到当前有效的知识条目。</li>
              </ul>
              <p v-else-if="item.result?.executor_state">执行器状态 {{ item.result.executor_state }}</p>
              <pre v-else-if="item.result">{{ JSON.stringify(item.result, null, 2) }}</pre>
              <button v-if="item.result?.task_id" type="button" class="button" @click="emit('bridge', String(item.result.task_id))">打开涟桥任务</button>
              <button v-if="item.result?.run_id" type="button" class="button" @click="emit('fabric')">打开共享工作流</button>
            </li>
          </ol>
          <template v-if="!plan.cancelled">
            <form v-if="!plan.paused && step && tool && (step.state === 'WAITING_APPROVAL' || step.state === 'FAILED')" class="stack" @submit.prevent="submit('advance')">
              <p>{{ tool.verification }}</p>
              <label v-for="(field, key) in tool.schema.properties" :key="key">{{ inputLabels[key] ?? key }}
                <select v-if="key === 'device_id'" v-model="editable[key]" required>
                  <option value="">选择在线的 Windows 电脑</option>
                  <option v-for="device in computers" :key="device.id" :value="device.id">{{ device.name }}</option>
                </select>
                <input v-else v-model="editable[key]" :required="tool.schema.required?.includes(key)" :placeholder="field.type === 'object' ? 'JSON 对象' : undefined">
              </label>
              <button type="submit" class="button" :disabled="pending">批准并执行此步</button>
            </form>
            <button v-if="drafts.length" type="button" class="button" :disabled="pending" @click="submit('revise', 'append')">追加步骤</button>
            <button v-if="drafts.length" type="button" class="button" :disabled="pending" @click="submit('revise', 'replace_pending')">替换计划尚未派发的步骤</button>
            <button type="button" class="button" :disabled="pending" @click="submit('pause')">{{ plan.paused ? '恢复后续步骤' : '暂停后续步骤' }}</button>
            <button type="button" class="button" :disabled="pending" @click="submit('cancel')">停止未派发的步骤</button>
          </template>
        </template>
      </section>
    </template>
  </main>
</template>
