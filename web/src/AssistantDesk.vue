<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, ApiError, request, type Goal, type Session } from './api'
import { authorizedFetch, readIdentity, responseData } from './identity'
import CinemaDecision from './CinemaDecision.vue'
import AssistantPlanCard from './AssistantPlanCard.vue'
import DailyExchange from './DailyExchange.vue'
import type { DailyExchangeRow } from './dailyExchange'
import { lifeProposals, twinActor } from './lifeTwin'
import { updateStoredTwin } from './lifeTwinStore'
import { readLifeModel, searchMemories } from './lifeModel'
import type { CinemaCatalog } from './cinema'
import { receiptKindLabel, workflowProvenanceLabel } from './presentation'

type Values = Record<string, unknown>
type Action = {kind:string; label?:string; data:Values}
type Draft = {kind:string; data:Values}
type Link = {label:string; url:string}
type Turn = {text:string; draft:Draft|null; action:Action|null; links:Link[]; source?:string; cinema?:CinemaCatalog; plan_id?:string}
type Entry = Values & {id:string; type:string; title:string; start_at?:string; end_at?:string; done?:boolean; canceled?:boolean; notified?:boolean;
  provenance?:'USER_CREATED'|'UNKNOWN_PROVENANCE'|'USER_CONFIRMED_IMPORT'}
type Purchase = {id:string; title:string; merchant:string; quantity:number; unit_minor:number; shipping_minor:number;
    total_minor:number; checkout_url?:string|null; status:'awaiting_merchant'|'merchant_reported'}
type Invitation = { goal:Goal; schedule:Values; started?:boolean }
type Step = { node_id:string; can_vote?:boolean; can_evaluate?:boolean; summary?:string; approval_id?:string; effect_digest?:string; receipt_kind?:string }
type Run = { run_id:string; title:string; state:string; receipt_kind?:string; provenance?:keyof typeof workflowProvenanceLabel; run_revision:number; graph_revision:number; owner:boolean; nodes:Step[]; signals:{kind:string; correlation:string}[] }
type Message = { id:string; role:'user'|'assistant'; text:string; action?:Action; links?:Link[]; entries?:string[]; invite?:Invitation; source?:string; purchase?:Purchase; cinema?:CinemaCatalog; planId?:string }
const emit = defineEmits<{ workspace:[]; taskbridge:[]; lifeatlas:[]; socialmirror:[]; lifemodel:[]; capabilities:[]; microripple:[]; account:[]; about:[]; plans:[]; bridge:[task:string] }>()
const ownerId = readIdentity()?.user_id
const assistantKey = (key:string) => 'yilian-assistant-' + (ownerId ? `${ownerId}-` : '') + key
function load<T>(key:string, fallback:T):T {
  const item = localStorage.getItem(assistantKey(key))
  try { return item ? JSON.parse(item) as T : fallback } catch { return fallback }
}

const history = ref<Message[]>(load('transcript', []))
const entries = ref<Entry[]>(load<Entry[]>('entries', []).map(row => ({ ...row, provenance: row.provenance ?? 'UNKNOWN_PROVENANCE' })))
const draft = ref<Draft|null>(load('draft', null))
const buffer = ref<number>(load('buffer', 10))
const editing = ref<string|null>(load('editing', null))
const writing = ref('')
const dailyExchangeOpen = ref(false)
const busy = ref(false)
const utcDay = ref(new Date().toISOString().slice(0, 10))
const error = ref('')
const signInRequired = ref(false)
const runs = ref<Run[]>([])
const changeTarget = ref('')
const changeType = ref('venue.availability.changed')
const repairs = ref<Record<string,{ preview_id:string; affected:string[]; retained:string[]; blocked_nodes:string[] }>>({})
const scrollAnchor = ref<HTMLElement|null>(null)
const composer = ref<HTMLTextAreaElement|null>(null)

const canAskModel = computed(() => history.value.at(-1)?.text.startsWith("你想安排什么？"))
const active = computed(() => [...history.value].reverse().find(row => row.action)?.id)
const recentPlanId = computed(() => history.value.filter(row=>row.planId).at(-1)?.planId)
const stateLabel:Record<string,string> = {READY:'准备中',WAITING:'等待参与',RUNNING:'进行中',PAUSED:'已暂停',BLOCKED:'待处理',SUCCEEDED:'工作流已结束',CANCELLED:'已取消'}

watch(history, value => {
  localStorage.setItem(assistantKey('transcript'), JSON.stringify(value))
  const last = value.at(-1)
  void nextTick(() => {
    if (last?.cinema) document.getElementById('assistant-message-' + last.id)?.scrollIntoView({block:'start'})
    else scrollAnchor.value?.scrollIntoView({block:'end'})
  })
}, {deep:true})
watch(draft, value => localStorage.setItem(assistantKey('draft'), JSON.stringify(value)), {deep:true})
watch(editing, value => localStorage.setItem(assistantKey('editing'), JSON.stringify(value)))

const uid = () => globalThis.crypto.randomUUID()
function append(role:Message['role'], text:string, rest:Partial<Message> = {}) {
  history.value.push({id:uid(), role, text, ...rest})
}
const actor = readIdentity
function requireActor() {
  const current = actor()
  if (!current) throw new ApiError(401, '请登录后再使用这项服务。')
  return current
}
function saveEntries(next: Entry[]) {
  localStorage.setItem(assistantKey('entries'), JSON.stringify(next))
  entries.value = next
}
function importDailyRows(rows: DailyExchangeRow[]) {
  const saved = new Set(entries.value.map(row=>row.id))
  const added = rows.filter(row=>!saved.has(row.id))
  saveEntries([...entries.value,...added])
  dailyExchangeOpen.value=false
  append('assistant',added.length ? '已导入 '+added.length+' 条所选本机事务。' : '所选事务已在此浏览器。', {entries:rows.map(row=>row.id)})
}
function markEntry(item: Entry, change: { done?: boolean; canceled?: boolean; notified?: boolean }) {
  saveEntries(entries.value.map(row => row.id === item.id ? {...row, ...change} : row))
}
function updateEntry(item: Entry, change: { done?: boolean; canceled?: boolean }) {
  void work(async () => markEntry(item, change))
}
function dateLine(value?:string) {
  if (!value) return ''
  return new Intl.DateTimeFormat('zh-CN', {month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit',hour12:false}).format(new Date(value))
}
function localDay(value:string) {
  const date = new Date(value)
  return [date.getFullYear(), String(date.getMonth()+1).padStart(2,'0'), String(date.getDate()).padStart(2,'0')].join('-')
}
function now() {
  const date = new Date()
  const offset = -date.getTimezoneOffset()
  const signed = (offset >= 0 ? '+' : '-') + String(Math.floor(Math.abs(offset)/60)).padStart(2,'0') + ':' + String(Math.abs(offset)%60).padStart(2,'0')
  return new Date(date.getTime() + offset*60000).toISOString().slice(0,19)+signed
}
function clearCards() { for(const row of history.value) delete row.action }
async function work(action:()=>Promise<void>) {
  if(busy.value) return
  busy.value = true
  error.value = ''
  signInRequired.value = false
  try { await action() }
  catch(e) {
    signInRequired.value = e instanceof ApiError && e.status === 401
    error.value = signInRequired.value ? '请登录后再使用这项服务。'
      : e instanceof Error && e.message ? e.message : '服务暂不可用，请稍后重试。'
  }
  finally { busy.value = false }
}
async function refreshRuns() {
  const identity = actor()
  runs.value = identity ? await request<Run[]>('/workflow-runs', identity) : []
}
function review(day:string) {
  const visible = entries.value.filter(item => !item.canceled && !item.done &&
    (item.start_at ? localDay(item.start_at) === day : item.type === 'task'))
  visible.sort((a,b) => (a.start_at ?? 'z').localeCompare(b.start_at ?? 'z'))
  const timed = visible.filter(item => item.start_at && item.end_at && item.type === 'agenda')
  const minutes = timed.reduce((n,item) => n + (Date.parse(item.end_at!) - Date.parse(item.start_at!))/60000,0)
  const hint = minutes >= 240 ? ' 已安排较多，可留出转场或休息时间。'
    : minutes ? ' 还可以为临时事项留一点余量。' : ''
  append('assistant', visible.length ? day+' 有 '+visible.length+' 项安排。'+hint : day+' 暂无安排。', {entries:visible.map(item=>item.id)})
}
function pendingTasks(day?: string) {
  const visible=entries.value.filter(item=>item.type==='task' && !item.done && !item.canceled &&
    (!day || !item.start_at || localDay(item.start_at)===day))
  append('assistant',visible.length ? '本机有 '+visible.length+' 项未完成的待办。' : '本机没有未完成的待办。',
    {entries:visible.map(item=>item.id)})
}
type PendingTurn = { text: string; useModel: boolean; id: string }
let pendingTurn = load<PendingTurn | undefined>('pending-turn', undefined)

async function replyFromLocalContext(text: string) {
  if (/^(?:帮我)?(?:查询?|检索|搜索)本机记忆/.test(text)) {
    const query=text.replace(/^.*?本机记忆[：: ]*/, '')
    if (!query) return '请告诉我想查找的记忆关键词。'
    const hits=searchMemories(readLifeModel(),query)
    return hits.length ? '来源 · 本浏览器的私人记忆\n'+hits.slice(0,5).map(hit=>hit.record.content).join('\n') : '没有找到匹配的本机记忆。'
  }
  if (/^(?:帮我)?检查.*(?:近期|生活|我的)?安排.*(?:问题|冲突)?/.test(text)) {
    const state=await updateStoredTwin(twinActor())
    const proposals=lifeProposals(state,new Date().toISOString()).filter(item=>item.kind==='schedule_overlap')
    if(proposals.length)return '来源 · 本浏览器生活孪生\n'+proposals.map(item=>[item.title,item.why,
      item.revision ? '可选时间 '+dateLine(item.revision.start)+' 至 '+dateLine(item.revision.end)+'，可在生活孪生核对并确认。' : undefined,
    ].filter(Boolean).join('\n')).join('\n')
    const windows=entries.value.filter(row=>row.type==='agenda' && !row.canceled && row.start_at && row.end_at && Date.parse(row.end_at)>Date.now())
    const conflicts=windows.flatMap((a,i)=>windows.slice(i+1).filter(b=>Date.parse(a.start_at!)<Date.parse(b.end_at!) && Date.parse(b.start_at!)<Date.parse(a.end_at!)).map(b=>`${a.title} 与 ${b.title} 的时段重叠`))
    if(conflicts.length)return '来源 · 本浏览器安排\n'+conflicts.join('\n')
    return windows.length?'当前本机安排没有查到时段重叠。未登记的安排无法核对。':'本机没有足够的时段证据。可以先在这里记下安排，或启用生活孪生来源。'
  }
  return undefined
}

async function send(value = writing.value, useModel = false) {
  const text = value.trim()
  if (!text || busy.value) return
  await work(async () => {
    const local=await replyFromLocalContext(text)
    if(local!==undefined){writing.value='';clearCards();draft.value=null;append('user',text);append('assistant',local);return}
    const current = pendingTurn?.text===text && pendingTurn.useModel===useModel ? pendingTurn : {text,useModel,id:uid()}
    pendingTurn=current
    localStorage.setItem(assistantKey('pending-turn'),JSON.stringify(current))
    const out = await responseData<Turn>(await authorizedFetch('/assistant/turn', {
      method: 'POST', cache: 'no-store', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text, draft: draft.value, now: now(), buffer: buffer.value, use_model: useModel, plan_tools: true, request_id:current.id }),
    }, actor()))
    pendingTurn=undefined
    localStorage.removeItem(assistantKey('pending-turn'))
    writing.value = ''
    append('user', text)
    clearCards()
    draft.value=out.draft
    if (!out.draft) editing.value=null
    if (out.action?.kind === 'review') return review(String(out.action.data.day))
    if (out.action?.kind === 'pending') return pendingTasks(typeof out.action.data.day==='string' ? out.action.data.day : undefined)
    if (out.action?.kind === 'done') {
      const item=entries.value.find(row=>row.type==='task' && !row.done && !row.canceled && row.title.includes(String(out.action?.data.title)))
      if (item) {
        markEntry(item, {done: true})
        append('assistant','已将「'+item.title+'」标记为完成。')
      }
      else append('assistant','没有找到这项未完成的待办。你可以说「查看待办」。')
      return
    }
    if (out.action?.kind === 'orders') {
      const identity = actor()
      if (!identity) { append('assistant','还没有确认过订单。'); return }
      const saved = await request<Purchase[]>('/assistant/orders', identity)
      if (!saved.length) append('assistant','还没有确认过订单。')
      else for(const purchase of saved.slice(0,8)) append('assistant','订单复核记录', {purchase})
      return
    }
    if (out.action?.kind === 'collaboration') {
      await refreshRuns()
      append('assistant',runs.value.length ? '已读取你的协作进度。' : '还没有协作记录。')
      return
    }
    append('assistant',out.text,{action:out.action??undefined,links:out.links,source:out.source,cinema:out.cinema,planId:out.plan_id})
  })
}
function save(data:Values) {
  const previous = entries.value.find(row => row.id === editing.value)
  const item = {...data, id:previous?.id || uid(), type:String(data.type), title:String(data.title),
    provenance:previous?.provenance ?? 'USER_CREATED'} as Entry
  if (item.type==='agenda' && item.start_at && item.end_at) {
    const clash=entries.value.find(other=>other.id!==item.id && !other.canceled && other.type==='agenda' && other.start_at && other.end_at &&
      Date.parse(other.start_at)<Date.parse(item.end_at!) && Date.parse(item.start_at!)<Date.parse(other.end_at))
    if(clash) {
      append('assistant', '这段时间和「'+clash.title+'」重叠。换个时间，我再帮你检查。')
      return false
    }
  }
  saveEntries(entries.value.some(row => row.id === item.id)
    ? entries.value.map(row => row.id === item.id ? item : row) : [...entries.value, item])
  editing.value=null
  append('assistant','已保存「'+item.title+'」'+(item.start_at?'，'+dateLine(item.start_at):'')+'。'+
    (item.type==='reminder'?' 此网页打开时会显示到期提醒。':''),{entries:[item.id]})
  return true
}

function modify(item:Entry) {
  clearCards()
  if(item.type==='trip') {
    append('assistant','可以重新告诉我旅行的地点和日期，我会生成一份可保存的新草案。')
    draft.value=null
    return
  }
  editing.value=item.id
  draft.value={kind:item.type,data:{title:item.title,type:item.type,
    ...(item.end_at && item.start_at ? {minutes:(Date.parse(item.end_at)-Date.parse(item.start_at))/60000}:{})}}
  append('assistant','「'+item.title+'」改到什么时候？')
  void nextTick(()=>composer.value?.focus())
}
async function confirm(row:Message) {
  const action=row.action
  if(!action) return
  if(action.kind==='traffic_refresh') {
    await send(String(action.data.query))
    return
  }
  await work(async ()=>{
    if(action.kind==='save'||action.kind==='departure') {
      if(!save(action.data)){delete row.action;return}
    } else if(action.kind==='preference') {
      const next = Number(action.data.buffer)
      localStorage.setItem(assistantKey('buffer'), JSON.stringify(next))
      buffer.value = next
      append('assistant','已保存出发缓冲 '+buffer.value+' 分钟。')
    } else if(action.kind==='order') {
      const identity=requireActor()
      const purchase=await request<Purchase>('/assistant/orders',identity,action.data)
      append('assistant','已记录你的确认。接下来可到商家页面核对金额、填写配送信息并下单。',{purchase})
    } else if(action.kind==='share'||action.kind==='join') {
      const identity=requireActor()
      if(action.kind==='share') {
        const goal=await request<Goal>('/goals',identity,{title:String(action.data.title)})
        append('assistant','邀请已生成。发给参与者，等他们加入后再开始协调。',{invite:{goal,schedule:action.data}})
      } else {
        const goal=await api.join(identity,String(action.data.goal_id),String(action.data.invite_code))
        append('assistant','你已加入「'+goal.title+'」。可以说「查看协作进度」。')
      }
    }
    delete row.action
    draft.value=null
  })
}
const money = (minor:number) => '¥' + (minor/100).toFixed(2)
async function reportMerchant(item:Purchase) {
  const identity=actor()
  if (!identity) return
  await work(async()=>{
    const updated=await request<Purchase>('/assistant/orders/'+item.id+'/report',identity,{})
    for (const row of history.value) if(row.purchase?.id===item.id) row.purchase=updated
    append('assistant','已登记你报告的商家下单结果。')
  })
}

function invitationText(item:Invitation) { return '加入活动 '+item.goal.id+' '+(item.goal.invite_code??'') }
function shareLink(item:Invitation) {
  return location.origin+location.pathname+'?invite='+encodeURIComponent(item.goal.id+'.'+(item.goal.invite_code??''))
}
async function copyInvite(item:Invitation) {
  await work(async()=>{await navigator.clipboard.writeText(shareLink(item)); append('assistant','已复制邀请链接。')})
}
async function begin(item:Invitation) {
  await work(async()=>{
    const identity=requireActor()
    const goal=await api.read(identity,item.goal.id)
    if(goal.participants.length<2){append('assistant','目前只有你。至少有一位参与者加入后，再开始协调。');return}
    const start=new Date(String(item.schedule.start_at))
    await request<Run>('/workflow-runs',identity,{goal_id:goal.id,definition:{id:'collaboration.activity',version:1},
      inputs:{window_start:start.toISOString(),duration_min:Number(item.schedule.duration_min||60),activity_ref:goal.id,
        deadline_at:new Date(start.getTime()+86400000).toISOString()}})
    item.started=true
    await refreshRuns()
    append('assistant','已开始收集 '+goal.participants.length+' 位成员的可行性反馈。')
  })
}
async function runAction(run:Run, path:string, data:object) {
  const identity=actor()
  if(!identity) return
  await work(async()=>{
    try {
      await request('/workflow-runs/'+run.run_id+path,identity,{expected_revision:run.run_revision,...data})
      await refreshRuns()
      append('assistant', path === '/signals' ? '已保存参与者的报告。' : '已提交，当前进度已刷新。')
    } catch (failure) {
      if (!(failure instanceof ApiError) || failure.status !== 409) throw failure
      await refreshRuns()
      append('assistant','当前进度已刷新，请核对后再提交。')
    }
  })
}
async function previewRepair(run:Run) {
  const identity=actor()
  if (!identity) return
  await work(async()=>{
    const path='/workflow-runs/'+run.run_id
    const latest=await request<Run>(path,identity)
    const signal=uid()
    await request(path+'/signals',identity,{expected_revision:latest.run_revision,signal_id:signal,
      kind:changeType.value,correlation:run.run_id,impact_keys:[changeType.value]})
    const updated=await request<Run>(path,identity)
    const accepted=await request<{preview_id:string}>(path+'/repair-previews',identity,{
      expected_revision:updated.run_revision,base_graph_revision:updated.graph_revision,signal_id:signal,
    })
    repairs.value[run.run_id]=await request(path+'/repair-previews/'+accepted.preview_id,identity)
    await refreshRuns()
  })
}
async function applyRepair(run:Run) {
  const identity=actor()
  const preview=repairs.value[run.run_id]
  if (!identity || !preview) return
  await work(async()=>{
    await request('/workflow-runs/'+run.run_id+'/repairs',identity,{
      expected_revision:run.run_revision,base_graph_revision:run.graph_revision,preview_id:preview.preview_id,
    })
    delete repairs.value[run.run_id]
    changeTarget.value=''
    await refreshRuns()
    append('assistant','已应用新的安排，未受影响的步骤已保留。')
  })
}
function resolveEntry(id:string){return entries.value.find(item=>item.id===id)}
function tick(){
  utcDay.value = new Date().toISOString().slice(0, 10)
  for(const item of entries.value) {
    if(item.type==='reminder' && !item.canceled && !item.notified && item.start_at && Date.parse(item.start_at)<=Date.now()){
      try {
        markEntry(item, {notified: true})
        append('assistant','到提醒时间了：'+item.title+'。',{entries:[item.id]})
      } catch {
        error.value = '无法保存浏览器提醒状态。'
      }
    }
  }
}
let interval:ReturnType<typeof setInterval>|undefined
onMounted(()=>{
  const invite=new URLSearchParams(location.search).get('invite')
  if(invite && /^([a-f0-9-]{36})\.[\w-]{5,}$/i.test(invite)){
    const [goal,code]=invite.split('.')
    writing.value = '加入活动 '+goal+' '+code
    void nextTick(() => composer.value?.focus())
  }
  tick()
  interval=setInterval(tick,1500)
})
onUnmounted(()=>clearInterval(interval))
function keydown(event:KeyboardEvent) {
  if(event.key==='Enter' && !event.shiftKey && !event.isComposing){event.preventDefault();void send()}
}
</script>

<template>
  <div class="assistant-shell">
    <header class="assistant-top">
      <a class="assistant-wordmark" href="./" aria-label="忆涟·万象序首页"><span class="assistant-mark" aria-hidden="true">涟</span>忆涟·万象序</a>
      <nav class="assistant-tools" aria-label="助手工具">
        <button class="assistant-detail" type="button" @click="emit('lifeatlas')">知涟</button>
        <button class="assistant-detail" type="button" @click="emit('taskbridge')">涟桥</button>
        <button class="assistant-detail" type="button" @click="emit('capabilities')">能力枢纽</button>
        <button class="assistant-detail" type="button" @click="emit('plans')">工具计划</button>
        <button class="assistant-detail" type="button" @click="emit('socialmirror')">言涟</button>
        <button class="assistant-detail" type="button" @click="emit('microripple')">微涟</button>
        <button class="assistant-detail" type="button" @click="emit('lifemodel')">生活孪生</button>
        <button class="assistant-detail" type="button" @click="emit('account')">账号</button>
        <button class="assistant-detail" type="button" @click="emit('workspace')">活动详情</button>
        <button class="assistant-detail" type="button" @click="emit('about')">关于</button>
        <button class="assistant-detail" type="button" @click="dailyExchangeOpen = !dailyExchangeOpen">导入事务</button>
      </nav>
    </header>
    <main class="assistant-chat">
      <DailyExchange v-if="dailyExchangeOpen" @saved="importDailyRows" @close="dailyExchangeOpen=false" />
      <section v-if="!history.length" class="assistant-intro">
        <h1>你想完成什么？</h1>
        <p>描述你的目标，已知的条件也可以一起告诉我。</p>
      </section>
      <section class="assistant-history" aria-label="对话" aria-live="polite">
        <article v-for="row in history" :key="row.id" :id="'assistant-message-'+row.id" class="assistant-message" :class="row.role==='user'?'assistant-mine':'assistant-answer'">
          <p class="assistant-text">{{ row.text }}</p>
          <AssistantPlanCard v-if="row.planId && actor()" :plan-id="row.planId" :actor="actor()!" :eager="row.planId === recentPlanId"
            @bridge="task => emit('bridge',task)" @fabric="emit('workspace')" />
          <small v-if="row.source === 'deepseek'" class="assistant-source">DeepSeek 理解</small>
          <CinemaDecision v-if="row.cinema" :catalog="row.cinema" :today="utcDay" />
          <div v-if="row.links?.length" class="assistant-links">
            <a v-for="link in row.links" :key="link.url" :href="link.url" target="_blank" rel="noopener noreferrer">{{ link.label }}</a>
          </div>
          <div v-if="row.action && active===row.id" class="assistant-card">
            <strong>{{ row.action.label }}</strong>
            <p v-if="row.action.kind==='share'||row.action.kind==='join'">活动协作使用已登录的账号。</p>
            <div class="assistant-actions">
              <button class="assistant-primary" type="button" :disabled="busy" @click="confirm(row)">{{ row.action.kind==="traffic_refresh" ? row.action.label : "确认"+row.action.label }}</button>
              <button type="button" :disabled="busy" @click="composer?.focus()">继续修改</button>
            </div>
          </div>
          <div v-if="row.purchase" class="assistant-card">
            <strong>{{ row.purchase.title }} · {{ row.purchase.merchant }}</strong>
            <p>{{ row.purchase.quantity }} 件 × {{ money(row.purchase.unit_minor) }}，加运费 {{ money(row.purchase.shipping_minor) }}</p>
            <p>复核合计 {{ money(row.purchase.total_minor) }} · {{ row.purchase.status === 'merchant_reported' ? '你报告已向商家下单' : '系统内已确认，等待你报告商家结果' }}</p>
            <div v-if="row.purchase.status==='awaiting_merchant'" class="assistant-actions">
              <a v-if="row.purchase.checkout_url" :href="row.purchase.checkout_url" target="_blank" rel="noopener noreferrer" class="assistant-primary">在商家页面核对并下单</a>
              <button type="button" :disabled="busy" @click="reportMerchant(row.purchase)">标记我已在商家下单</button>
            </div>
          </div>
          <div v-if="row.invite" class="assistant-card">
            <strong>{{ row.invite.goal.title }}</strong>
            <p>{{ invitationText(row.invite) }}</p>
            <div class="assistant-actions">
              <button type="button" :disabled="busy" @click="copyInvite(row.invite)">复制邀请链接</button>
              <button v-if="!row.invite.started" class="assistant-primary" type="button" :disabled="busy" @click="begin(row.invite)">开始协调</button>
            </div>
          </div>
          <template v-for="id in row.entries" :key="id">
            <div v-if="resolveEntry(id)" class="assistant-card assistant-entry">
              <strong>{{ resolveEntry(id)?.title }}</strong>
              <p>{{ dateLine(resolveEntry(id)?.start_at) }}{{ resolveEntry(id)?.end_at ? ' 至 '+dateLine(resolveEntry(id)?.end_at) : '' }}</p>
              <div v-if="!resolveEntry(id)?.done&&!resolveEntry(id)?.canceled" class="assistant-actions">
                <button v-if="resolveEntry(id)?.type==='task'" type="button" :disabled="busy" @click="updateEntry(resolveEntry(id)!, { done: true })">完成待办</button>
                <button v-else type="button" :disabled="busy" @click="modify(resolveEntry(id)!)">修改</button>
                <button type="button" :disabled="busy" @click="updateEntry(resolveEntry(id)!, { canceled: true })">取消安排</button>
              </div>
              <p v-else>{{ resolveEntry(id)?.done?'已完成':'已取消' }}</p>
            </div>
          </template>
        </article>
      </section>
      <section v-if="runs.length" class="assistant-run-list" aria-label="协作进度">
        <article v-for="run in runs" :key="run.run_id" class="assistant-card">
          <strong>{{ run.title }}</strong><p>{{ stateLabel[run.state] ?? run.state }}<span v-if="run.receipt_kind && receiptKindLabel[run.receipt_kind]"> · {{ receiptKindLabel[run.receipt_kind] }}</span></p>
          <p v-if="run.provenance">{{ workflowProvenanceLabel[run.provenance] }}</p>
          <ul v-if="run.nodes.some(node => node.receipt_kind && receiptKindLabel[node.receipt_kind])">
            <li v-for="step in run.nodes.filter(node => node.receipt_kind && receiptKindLabel[node.receipt_kind])" :key="step.node_id">
              {{ receiptKindLabel[step.receipt_kind!] }}
            </li>
          </ul>
          <div class="assistant-actions" v-if="run.owner && run.state !== 'CANCELLED'">
            <button v-if="run.state === 'WAITING' || run.state === 'BLOCKED'" type="button" :disabled="busy" @click="runAction(run,'/commands',{command:'pause'})">暂停协调</button>
            <button v-if="run.state === 'PAUSED'" type="button" :disabled="busy" @click="runAction(run,'/commands',{command:'resume'})">继续协调</button>
            <button type="button" :disabled="busy" @click="changeTarget=changeTarget===run.run_id?'':run.run_id">报告变化</button>
          </div>
          <div v-if="changeTarget===run.run_id" class="assistant-actions">
            <label :for="'change-'+run.run_id">变化原因</label>
            <select :id="'change-'+run.run_id" v-model="changeType">
              <option value="venue.availability.changed">场地变化</option>
              <option value="member.availability.changed">成员时间变化</option>
              <option value="route.changed">路线变化</option>
              <option value="weather.changed">天气变化</option>
            </select>
            <button type="button" :disabled="busy" @click="previewRepair(run)">看看需要改什么</button>
          </div>
          <div v-if="repairs[run.run_id]" class="assistant-card">
            <p>涉及 {{ repairs[run.run_id]?.affected.length }} 步，保留 {{ repairs[run.run_id]?.retained.length }} 步。</p>
            <p v-if="repairs[run.run_id]?.blocked_nodes.length">已有动作需要先核验。</p>
            <button v-else-if="repairs[run.run_id]?.affected.length" type="button" class="assistant-primary" :disabled="busy" @click="applyRepair(run)">确认调整</button>
          </div>
          <div v-for="step in run.nodes.filter(n=>n.can_vote||n.can_evaluate)" :key="step.node_id">
            <p v-if="step.summary">{{ step.summary }}</p>
            <div class="assistant-actions">
              <template v-if="step.can_evaluate">
                <button type="button" :disabled="busy" @click="runAction(run,'/evaluations/'+step.node_id,{acceptable:true})">我可参加</button>
                <button type="button" :disabled="busy" @click="runAction(run,'/evaluations/'+step.node_id,{acceptable:false})">我无法参加</button>
              </template>
              <template v-if="step.can_vote">
                <button class="assistant-primary" type="button" :disabled="busy" @click="runAction(run,'/approvals/'+step.approval_id+'/votes',{decision:'approved',effect_digest:step.effect_digest})">批准安排</button>
                <button type="button" :disabled="busy" @click="runAction(run,'/approvals/'+step.approval_id+'/votes',{decision:'rejected',effect_digest:step.effect_digest})">拒绝</button>
              </template>
            </div>
          </div>
          <button v-for="signal in run.signals" :key="signal.kind" type="button" class="assistant-primary" :disabled="busy"
            @click="runAction(run,'/signals',{kind:signal.kind,correlation:signal.correlation,signal_id:uid(),impact_keys:[]})">{{ signal.kind==='activity.completed'?'报告活动已完成':'提交更新' }}</button>
        </article>
      </section>
      <div ref="scrollAnchor"></div>
    </main>
    <div class="assistant-compose">
      <div v-if="canAskModel" class="assistant-model">
        <button class="assistant-detail" type="button" :disabled="busy"
          @click="send([...history].reverse().find(row => row.role === 'user')?.text ?? '', true)">用 DeepSeek 理解这句话</button>
      </div>
      <form @submit.prevent="send()">
        <label class="assistant-sr" for="assistant-input">说说你想做的事</label>
        <textarea id="assistant-input" ref="composer" v-model="writing" placeholder="说说你想做的事…" rows="1" maxlength="1200" @keydown="keydown"></textarea>
        <button class="assistant-primary" type="submit" :disabled="busy||!writing.trim()">{{ busy?'处理中':'发送' }}</button>
      </form>
      <p v-if="error" class="assistant-error" role="alert">{{ error }}</p>
      <button v-if="signInRequired" type="button" class="assistant-detail" @click="emit('account')">登录或注册账号</button>
    </div>
  </div>
</template>
