<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { request } from './api'
import { readIdentity } from './identity'
import AssistantPlanCard from './AssistantPlanCard.vue'

type Tool = { id: string; label: string; availability: string; reason?: string }
type DraftStep = { tool: string; arguments: Record<string, never> }
type Plan = { id: string; revision: number; intent: string; cancelled: boolean; steps: unknown[] }
const emit = defineEmits<{back: []; account: []; bridge: [task: string]; fabric: []}>()
const actor = readIdentity()
const intent = ref('')
const consent = ref(false)
const tools = ref<Tool[]>([])
const plans = ref<Plan[]>([])
const selected = ref('')
const toolId = ref('')
const drafts = ref<DraftStep[]>([])
const pending = ref(false)
const error = ref('')
const generation = ref(0)
const path = '/assistant/plans'
const plan = computed(() => plans.value.find(row => row.id === selected.value))
const label = (id: string) => tools.value.find(item => item.id === id)?.label ?? id

async function work(run: () => Promise<void>) {
  if (!actor || pending.value) return
  pending.value = true
  error.value = ''
  try { await run() }
  catch (failure) { error.value = failure instanceof Error ? failure.message : '请求失败。' }
  finally { pending.value = false }
}
async function refresh() {
  await work(async () => { [tools.value, plans.value] = await Promise.all([
    request<Tool[]>('/assistant/tools', actor!), request<Plan[]>(path, actor!),
  ]) })
}
function remember(row: Plan) {
  plans.value = [row, ...plans.value.filter(previous => previous.id !== row.id)]
  selected.value = row.id
  generation.value++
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
function revise(mode: 'append' | 'replace_pending') {
  return work(async () => {
    const latest=await request<Plan>(`${path}/${selected.value}`,actor!)
    remember(await request<Plan>(`${path}/${latest.id}/revise`,actor!,{
      expected_revision:latest.revision,steps:drafts.value,mode,
    }))
    drafts.value=[]
  })
}
onMounted(refresh)
</script>

<template>
  <main class="workspace">
    <header class="workspace-header">
      <h1>任务管理</h1>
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
          <option v-for="entry in tools.filter(item=>item.id!=='bridge.render')" :key="entry.id" :value="entry.id" :disabled="entry.availability === 'unavailable'">{{ entry.label }}</option>
        </select></label>
        <p v-for="entry in tools.filter(item => item.reason && item.id!=='bridge.render')" :key="entry.id">{{ entry.label }} · {{ entry.reason }}</p>
        <button type="button" class="button" :disabled="!toolId || drafts.length >= 6 || pending" @click="appendStep">添加步骤</button>
        <ol v-if="drafts.length"><li v-for="(entry, index) in drafts" :key="index">{{ label(entry.tool) }}
          <button type="button" class="button" @click="drafts.splice(index, 1)">移除</button>
        </li></ol>
        <button type="button" class="button" :disabled="pending || !drafts.length || intent.trim().length < 2" @click="create(false)">保存待审计划</button>
      </section>
      <section class="panel rail-panel stack">
        <button type="button" class="button" :disabled="pending" @click="refresh">刷新计划列表</button>
        <p v-if="!plans.length">还没有工具计划。</p>
        <label v-else>计划记录<select v-model="selected"><option value="">选择计划</option>
          <option v-for="row in plans" :key="row.id" :value="row.id">{{ row.intent }}</option>
        </select></label>
        <AssistantPlanCard v-if="plan" :key="plan.id+'-'+generation" :plan-id="plan.id" :actor="actor"
          @bridge="task=>emit('bridge',task)" @fabric="emit('fabric')" />
        <template v-if="plan && drafts.length">
          <button type="button" class="button" :disabled="pending" @click="revise('append')">追加步骤</button>
          <button type="button" class="button" :disabled="pending" @click="revise('replace_pending')">替换尚未派发的步骤</button>
        </template>
      </section>
    </template>
  </main>
</template>
