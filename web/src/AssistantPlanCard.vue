<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { request, type Session } from './api'
import { authorizedFetch } from './identity'

type Schema = { type?: string; enum?: string[]; anyOf?: Schema[] }
type Field = { name: string; label: string; required: boolean; schema: Schema }
type Option = { value: string; label: string; sha256?: string; size_bytes?: number }
type Form = { fields: Field[]; defaults: Record<string, unknown>; choices: Record<string, Option[]>; verification: string }
type PlanStep = { tool: string; label: string; state: string; arguments: Record<string, unknown>; result?: Record<string, any>;
  error?: string; form?: Form; depends_on?: number[] }
type Plan = { id: string; intent: string; revision: number; steps: PlanStep[]; paused: boolean; cancelled: boolean }
type Device = { id: string; name: string; online: boolean; revoked: boolean; capabilities?: { actions: string[] } | null }
type Quote = { name: string; price: number | string; minutes?: number | string | null }
const props = withDefaults(defineProps<{ planId: string; actor: Session; eager?: boolean }>(), {eager: true})
const emit = defineEmits<{bridge: [task: string]; fabric: []; changed: []}>()
const plan = ref<Plan>()
const devices = ref<Device[]>([])
const busy = ref(false)
const error = ref('')
const selected = ref<number>()
const text = ref<Record<string, string>>({})
const quotes = ref<Quote[]>([])
const imageUrl = ref('')
const imageTask = ref('')
const ready = new Set(['WAITING_APPROVAL','WAITING_PARAMETERS','FAILED'])
const stateName: Record<string,string> = {
  WAITING_APPROVAL:'等待批准',WAITING_PARAMETERS:'等待参数',WAITING_DEPENDENCIES:'等待前置步骤',SUBMITTED:'已提交给执行器',
  VERIFIED:'结果已核验',INTERNAL_COMPLETED:'本次计算已完成',FAILED:'执行失败',BLOCKED:'待处理',CANCELLED:'已取消',UNKNOWN:'结果未知',
}
const executorLabel: Record<string,string> = { LOCATING:'查找工程中',APPROVAL_REQUIRED:'待选择工程',AUTHORIZED:'已批准渲染',
  DISPATCHED:'已派发',ACKNOWLEDGED:'设备已接收',CREATED:'等待代理接收',VERIFIED:'PNG 已核验',FAILED:'失败',UNKNOWN:'结果未知' }
const currentStep = computed(() => selected.value == null ? undefined : plan.value?.steps[selected.value])
const openDevices = computed(() => devices.value.filter(d => d.online && !d.revoked && d.capabilities?.actions.includes('blend.lookup')))
const path = computed(() => '/assistant/plans/' + props.planId)
const shouldPoll = computed(() => props.eager && plan.value?.steps.some(step=>step.state==='SUBMITTED'))
const unknownFields = computed(() => currentStep.value?.form?.fields.some(field => field.name !== 'offers' &&
  !['string','integer','number','boolean'].includes(valueType(field.schema))) ?? false)

function valueType(schema: Schema): string {
  return schema.type ?? schema.anyOf?.find(choice => choice.type !== 'null')?.type ?? ''
}
function enumeration(schema: Schema) { return schema.enum ?? schema.anyOf?.find(choice => choice.enum)?.enum }
function edit(index: number | undefined) {
  selected.value = index
  const args = currentStep.value?.arguments ?? {}
  text.value = Object.fromEntries(Object.entries(args).filter(([,v]) => typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean')
    .map(([name,value]) => [name,String(value)]))
  if (typeof args.budget_minor === 'number') text.value.budget_minor = (args.budget_minor / 100).toFixed(2)
  quotes.value = Array.isArray(args.offers) ? args.offers.map(q=>({name:q.name,price:q.price_minor / 100,minutes:q.minutes})) : []
  if (currentStep.value?.tool === 'choices.compare' && !quotes.value.length) quotes.value = [{name:'',price:''},{name:'',price:''}]
}
function accept(row: Plan, preserve = false) {
  const index = selected.value
  const old = plan.value
  plan.value = row
  const retained = index != null && ready.has(row.steps[index]?.state ?? '') && row.steps[index]?.form
  if (preserve && retained && old?.revision === row.revision) return
  const next = row.steps.findIndex(step=>ready.has(step.state) && step.form)
  edit(retained ? index : next < 0 ? undefined : next)
}
async function action(run:()=>Promise<void>) {
  if (busy.value) return
  busy.value = true; error.value = ''
  try { await run() } catch (failure) { error.value = failure instanceof Error ? failure.message : '服务请求失败。' }
  finally { busy.value = false }
}
function refresh() { return action(async () => {
  const row = await request<Plan>(path.value, props.actor)
  accept(row, true)
  if (row.steps.some(step=>step.tool==='bridge.lookup' && step.form)) devices.value = await request<Device[]>('/taskbridge/devices',props.actor)
}) }
function advance() {
  const step = currentStep.value, graph = plan.value
  if (!step?.form || !graph || selected.value == null) return
  const fields = {...step.form.defaults}
  for (const field of step.form.fields) {
    const value=String(text.value[field.name] ?? '').trim()
    if (field.name === 'offers') fields.offers = quotes.value.map(({name,price,minutes})=>({
      name,price_minor:Math.round(Number(price)*100),minutes:minutes==null||minutes===''?null:Number(minutes),
    }))
    else if (field.name === 'budget_minor' && value) fields.budget_minor = Math.round(Number(value)*100)
    else if (value) {
      const type=valueType(field.schema)
      fields[field.name]=type==='integer'||type==='number' ? Number(value) : type==='boolean' ? value==='true' : value
    }
  }
  const body = {expected_revision:graph.revision,step_index:selected.value,approve:true,arguments:fields}
  const key = 'yilian-plan-approval:' + props.actor.user_id + ':' + graph.id
  const fingerprint = JSON.stringify(body)
  return action(async()=>{
    const saved = JSON.parse(localStorage.getItem(key) ?? 'null')
    const requestId = saved?.fingerprint === fingerprint ? saved.requestId : crypto.randomUUID()
    localStorage.setItem(key,JSON.stringify({fingerprint,requestId}))
    accept(await request<Plan>(path.value+'/advance',props.actor,{...body,request_id:requestId}))
    localStorage.removeItem(key)
    emit('changed')
  })
}
function change(op:'pause'|'cancel') {
  const graph=plan.value
  if(!graph)return
  return action(async()=>{
    accept(await request<Plan>(path.value+'/'+op,props.actor,{expected_revision:graph.revision,...(op==='pause'?{paused:!graph.paused}:{})}))
    emit('changed')
  })
}
function recalculate(step:PlanStep,index:number) {
  const graph = plan.value
  if (!graph) return
  return action(async()=>{
    accept(await request<Plan>(path.value+'/revise',props.actor,{
      expected_revision:graph.revision,mode:'append',steps:[{tool:step.tool,arguments:step.arguments,depends_on:[index]}],
    }))
    edit(graph.steps.length)
    emit('changed')
  })
}
function loadPng(step:PlanStep) { return action(async()=>{
  const task=step.result?.task_id, proof=step.result?.receipt?.output
  if(!task || !proof) return
  const response=await authorizedFetch('/taskbridge/tasks/'+task+'/artifact',{},props.actor)
  if(!response.ok) throw new Error('当前无法读取核验产物。')
  const bytes=await response.arrayBuffer()
  const hash=Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',bytes)), byte=>byte.toString(16).padStart(2,'0')).join('')
  if(hash!==proof.sha256 || bytes.byteLength!==proof.size_bytes || response.headers.get('Content-Type')?.split(';')[0]!=='image/png') {
    throw new Error('下载内容与执行回执不一致。')
  }
  if(imageUrl.value)URL.revokeObjectURL(imageUrl.value)
  imageUrl.value=URL.createObjectURL(new Blob([bytes],{type:'image/png'})); imageTask.value=task
}) }
onMounted(()=>{if(props.eager)void refresh()})
watch(()=>[props.planId,props.actor.user_id],()=>{plan.value=undefined; edit(undefined); if(props.eager)void refresh()})
watch(shouldPoll,(active,_old,onCleanup)=>{
  if (!active) return
  const timer = window.setInterval(()=>void refresh(),5000)
  onCleanup(()=>window.clearInterval(timer))
})
onUnmounted(()=>{if(imageUrl.value)URL.revokeObjectURL(imageUrl.value)})
</script>

<template>
  <section class="plan-card panel" aria-label="任务执行卡">
    <p v-if="error" role="alert">{{ error }}</p>
    <button v-if="!plan" type="button" class="button" :disabled="busy" @click="refresh">查看任务状态</button>
    <template v-else>
      <header class="plan-head">
        <h3>{{ plan.intent }}</h3>
        <button type="button" class="button" :disabled="busy" @click="refresh">刷新执行状态</button>
      </header>
      <p v-if="plan.cancelled">已停止未派发步骤。可以继续查看执行器回执。</p>
      <p v-else-if="plan.paused">后续批准已暂停。</p>
      <ol class="plan-steps">
        <li v-for="(step,index) in plan.steps" :key="index">
          <strong>{{ step.label }} · {{ stateName[step.state] ?? step.state }}</strong>
          <p v-if="step.error">{{ step.error }}</p>
          <p v-if="step.result?.executor_state">{{ executorLabel[step.result.executor_state] ?? step.result.executor_state }}</p>
          <ul v-if="Array.isArray(step.result?.items)">
            <li v-for="item in step.result.items" :key="item.id">
              <strong>{{ item.title }}</strong><p v-if="item.summary || item.prompt">{{ item.summary ?? item.prompt }}</p>
              <a v-for="source in (item.sources ?? [])" :key="source.url" :href="source.url" target="_blank" rel="noopener noreferrer">{{ source.publisher }}</a>
              <p v-for="article in (item.articles ?? [])" :key="article.id">{{article.title}} · {{article.availability === 'available' ? '可用' : '待核验'}}</p>
            </li>
            <li v-if="!step.result.items.length">没有匹配当前条件的记录。</li>
          </ul>
          <ul v-if="Array.isArray(step.result?.ranking)">
            <li v-for="item in step.result.ranking" :key="item.name">{{item.name}} · ¥{{(item.price_minor/100).toFixed(2)}} · {{item.within_budget ? '满足预算' : '超过预算'}}<span v-if="item.minutes != null"> · {{item.minutes}} 分钟</span></li>
          </ul>
          <button v-if="step.tool==='choices.compare' && step.state==='INTERNAL_COMPLETED' && !plan.paused && !plan.cancelled && plan.steps.length<6"
            type="button" class="button" :disabled="busy" @click="recalculate(step,index)">调整预算或报价</button>
          <p v-if="step.result?.distance_meters">{{step.result.provider}} · {{step.result.distance_meters}} 米 · {{step.result.minutes}} 分钟</p>
          <button v-if="step.result?.receipt?.output" class="button" type="button" :disabled="busy" @click="loadPng(step)">读取并核验 PNG</button>
          <img v-if="imageUrl && imageTask === step.result?.task_id && step.result?.receipt?.output" class="plan-art" :src="imageUrl" alt="已核验的 PNG 预览">
          <a v-if="imageUrl && imageTask === step.result?.task_id && step.result?.receipt?.output" class="button" :href="imageUrl" download="orchestra-preview.png">保存已核验 PNG</a>
          <button v-if="step.result?.task_id" class="button" type="button" @click="emit('bridge',step.result.task_id)">查看关联的电脑任务</button>
          <button v-if="step.result?.run_id" class="button" type="button" @click="emit('fabric')">查看共享工作流</button>
          <button v-if="!plan.cancelled && !plan.paused && step.form && selected !== index" class="button" type="button" @click="edit(index)">审阅此步</button>
          <form v-if="!plan.paused && !plan.cancelled && step.form && selected === index" class="plan-form" @submit.prevent="advance">
            <p>{{ step.form.verification }}</p>
            <template v-for="field in step.form.fields" :key="field.name">
              <fieldset v-if="field.name==='offers'" class="plan-offers">
                <legend>{{field.label}}</legend>
                <div v-for="(quote,q) in quotes" :key="q" class="plan-quote">
                  <label>候选名称<input v-model="quote.name" required maxlength="80"></label>
                  <label>到手价（元）<input v-model="quote.price" type="number" min="0" step="0.01" required></label>
                  <label>耗时（分钟，选填）<input v-model="quote.minutes" type="number" min="0" step="1"></label>
                  <button v-if="quotes.length>2" class="button" type="button" @click="quotes.splice(q,1)">移除候选</button>
                </div>
                <button v-if="quotes.length<12" class="button" type="button" @click="quotes.push({name:'',price:''})">添加候选报价</button>
              </fieldset>
              <label v-else-if="field.name==='device_id'">{{field.label}}
                <select v-model="text[field.name]" :required="field.required"><option value="">选择在线电脑</option>
                  <option v-for="device in openDevices" :key="device.id" :value="device.id">{{device.name}}</option>
                </select>
                <span v-if="!openDevices.length">请配对并启动支持工程查找的 Windows 代理，再刷新状态。</span>
              </label>
              <label v-else-if="step.form.choices[field.name]">{{field.label}}
                <select v-model="text[field.name]" :required="field.required"><option value="">选择已查找到的文件</option>
                  <option v-for="choice in step.form.choices[field.name]" :key="choice.value" :value="choice.value">{{choice.label}} · {{choice.size_bytes}} 字节 · {{choice.sha256?.slice(0,12)}}</option>
                </select>
              </label>
              <label v-else-if="enumeration(field.schema)">{{field.label}}
                <select v-model="text[field.name]" :required="field.required"><option value="">请选择</option>
                  <option v-for="value in enumeration(field.schema)" :key="value" :value="value">{{value}}</option>
                </select>
              </label>
              <label v-else-if="['integer','number','string'].includes(valueType(field.schema))">{{field.label}}
                <input v-model="text[field.name]" :required="field.required" :type="valueType(field.schema)==='string'?'text':'number'"
                  :step="field.name==='budget_minor'?'0.01':valueType(field.schema)==='integer'?'1':'any'">
              </label>
            </template>
            <p v-if="unknownFields">此工具的复杂参数需要在对应的工作台核对。</p>
            <button type="submit" class="button primary" :disabled="busy || unknownFields ||
              (step.tool==='bridge.lookup' && !openDevices.length) ||
              (step.tool==='bridge.render' && !step.form.choices.candidate_id?.length)">批准并执行此步</button>
          </form>
        </li>
      </ol>
      <div v-if="!plan.cancelled" class="plan-buttons">
        <button type="button" class="button" :disabled="busy" @click="change('pause')">{{plan.paused?'恢复后续步骤':'暂停后续步骤'}}</button>
        <button type="button" class="button" :disabled="busy" @click="change('cancel')">停止未派发步骤</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.plan-card{padding:14px;margin-top:8px;min-width:0;overflow-wrap:anywhere}.plan-head{display:flex;justify-content:space-between;align-items:flex-start;gap:10px;flex-wrap:wrap}.plan-head h3{margin:0;min-width:0;font-size:1rem}.plan-steps{display:grid;gap:12px;margin-block:12px;padding-inline-start:22px}.plan-steps>li+li{border-top:1px solid var(--border);padding-top:10px}.plan-steps p{margin:6px 0}.plan-steps a{margin-inline-end:8px}.plan-form,.plan-form label{display:grid;gap:5px}.plan-form{margin-top:10px;gap:9px}.plan-form .button{justify-self:start}.plan-form input,.plan-form select{width:100%;min-height:36px;padding:6px 8px;border:1px solid var(--border);border-radius:7px;background:var(--surface);color:var(--ink)}.plan-offers{min-width:0;border:1px solid var(--border);border-radius:8px}.plan-quote{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;margin-bottom:8px}.plan-buttons{display:flex;flex-wrap:wrap;gap:6px}.plan-art{display:block;max-width:100%;height:auto;margin:8px 0;border-radius:8px}
</style>
