<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { amountInCents } from './cinema'
import { blocksTarget, nextSteps, type LifeModel, type LifeTarget } from './lifeModel'
import {
  budgetState, currentZone, dateInZone, dimensionState, dimensions, domainNames, emptyTwin, eventDate,
  importSpending, kinds, knowledgeStates, lifeProposals, maturityLabels, money, parseSpendingCsv,
  readTwin, recordOutcome, removeEvent, respondToProposal, saveEvent, saveTwin, setConsent, sources,
  timeInZone, twinActor, twinExport, type Domain, type EventDraft, type EventKind, type LifeEvent, type LifeTwin, type Source,
} from './lifeTwin'
import LifeTwinSummaryPanel from './LifeTwinSummaryPanel.vue'

const props = defineProps<{ model: LifeModel }>()
const emit = defineEmits<{ open: [target: LifeTarget | 'microripple' | 'cinema']; model: [] }>()
const tabs = { focus: '当前关注', timeline: '证据时间线', privacy: '数据控制' } as const
const routeName = { lifeatlas: '知涟百科', taskbridge: '涟桥设备任务', socialmirror: '言涟' } as const
const proposalName = { schedule_overlap: '时间冲突', budget_limit: '预算提醒',
  duration_shift: '规律变化', schedule_opportunity: '可用时间' } as const
const sourceEvidence = { user_reported: '本人确认', planned: '计划', outcome: '已核对结果' } as const
const localActor = twinActor()
const state = ref(readTwin(localStorage, localActor))
const now = ref(new Date().toISOString())
const tab = ref<keyof typeof tabs>('focus')
const dimension = ref<Domain>(state.value.focus ?? 'D01')
const filter = ref<Domain | ''>('')
const formTitle = ref<HTMLElement>()
const timelinePanel = ref<HTMLElement>()
const budgetPanel = ref<HTMLElement>()
const detailPanel = ref<HTMLElement>()
const editorMode = ref(false)
const editing = ref<LifeEvent | null>(null)
const deleteTarget = ref('')
const confirmClear = ref(false)
const success = ref('')
const error = ref('')
const budgetInput = ref(state.value.monthlyBudget === null ? '' : (state.value.monthlyBudget / 100).toFixed(2))
const csv = ref('')
const preview = ref<EventDraft[]>([])
const sourceFile = ref<HTMLInputElement>()
const evidenceFilter = ref<string[]>([])
const zone = currentZone()
const activeGoals = computed(() => props.model.records.filter(record => record.kind === 'goal' && record.active))
const goal = computed(() => activeGoals.value.find(record => record.id === state.value.goalId))
const capabilityRoutes = computed(() => {
  const routes = new Set<LifeTarget>()
  if (goal.value?.target && goal.value.target !== 'all') routes.add(goal.value.target)
  for (const step of nextSteps(props.model)) routes.add(step.target)
  if (dimension.value === 'D04' || dimension.value === 'D14') routes.add('lifeatlas')
  if (dimension.value === 'D10') routes.add('taskbridge')
  if (dimension.value === 'D08') routes.add('socialmirror')
  return [...routes].filter(target => !blocksTarget(props.model, target))
})
const restricted = computed(() => props.model.records.some(record => record.kind === 'rule' && record.active && record.target === 'all'))
const proposals = computed(() => restricted.value ? [] : lifeProposals(state.value, now.value, zone))
const budget = computed(() => budgetState(state.value, now.value, zone))
const overview = computed(() => dimensionState(state.value, dimension.value, now.value))
const summaries = computed(() => dimensions.map(([domain, title]) => ({
  domain, title, ...dimensionState(state.value, domain, now.value),
})))
const timeline = computed(() => state.value.events
  .filter(event => (!filter.value || event.domain === filter.value) &&
    (!evidenceFilter.value.length || evidenceFilter.value.includes(event.id)))
  .sort((a, b) => eventDate(b).localeCompare(eventDate(a)) || b.occurredAt.localeCompare(a.occurredAt)))
const plannedSupport = computed(() => proposals.value.some(item => item.revision))

function localInputTime(at: string) {
  return dateInZone(at, zone) + 'T' + timeInZone(at, zone)
}

function freshDraft(domain: Domain) {
  return { dimension: domain, kind: 'observation' as EventKind, title: '',
    start: localInputTime(new Date().toISOString()), end: '', minutes: '', travel: '', amount: '' }
}

const draft = ref(freshDraft(dimension.value))
const plan = computed(() => draft.value.kind === 'appointment' || draft.value.kind === 'task')
const canRecord = computed(() => state.value.consent[editing.value?.sourceType ?? 'manual'])
const manualKinds = ['observation', 'expense', 'appointment', 'task'] as const

function update(action: (current: LifeTwin, at: string) => LifeTwin, message = '') {
  success.value = ''
  error.value = ''
  try {
    const current = readTwin(localStorage, localActor)
    const at = new Date().toISOString()
    const next = action(current, at)
    saveTwin(localStorage, localActor, next)
    state.value = next
    now.value = at
    success.value = message
    return true
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '无法保存本机生活孪生。'
    return false
  }
}

function selectTab(value: keyof typeof tabs) {
  now.value = new Date().toISOString()
  tab.value = value
  success.value = ''
  error.value = ''
  if (value === 'timeline') evidenceFilter.value = []
}

function editor(event?: LifeEvent) {
  editing.value = event ?? null
  draft.value = event ? {
    dimension: event.domain, kind: event.kind, title: event.title,
    start: event.day ? event.day + 'T00:00' : localInputTime(event.occurredAt),
    end: event.endedAt ? localInputTime(event.endedAt) : '',
    minutes: event.minutes?.toString() ?? '', travel: event.travelMinutes?.toString() ?? '',
    amount: event.cents === undefined ? '' : (event.cents / 100).toFixed(2),
  } : freshDraft(dimension.value)
  editorMode.value = true
  void nextTick(() => formTitle.value?.focus())
}

function clearEditor() {
  editorMode.value = false
  editing.value = null
}

function submitEvent() {
  const value = draft.value
  const updated = update((current, at) => {
    const dateTime = (input: string) => {
      const parsed = new Date(input)
      if (!Number.isFinite(parsed.getTime()) || localInputTime(parsed.toISOString()) !== input) {
        throw new Error('请选择当前时区下有效的日期与时间。')
      }
      return parsed.toISOString()
    }
    const existing = editing.value
    const dayOnly = existing?.day !== undefined
    const event: EventDraft = {
      dimension: value.dimension, kind: value.kind, title: value.title,
      timezone: zone, start: dateTime(value.start), end: plan.value ? dateTime(value.end) : undefined,
      minutes: value.minutes === '' ? undefined : Number(value.minutes),
      travelMinutes: value.travel === '' ? undefined : Number(value.travel),
      cents: value.kind === 'expense' ? amountInCents(value.amount) ?? undefined : undefined,
      day: dayOnly ? value.start.slice(0, 10) : undefined, knowledge: existing?.knowledge,
    }
    if (dayOnly && event.day! > dateInZone(at, zone)) throw new Error('消费记录须为已经发生的日期。')
    return saveEvent(current, event, at, existing?.id)
  }, editing.value ? '已保存更正。' : '已保存至本机。')
  if (updated) {
    filter.value = ''
    evidenceFilter.value = []
    tab.value = 'timeline'
    clearEditor()
  }
}

function showEvidence(ids: string[], domain: Domain | '' = '') {
  tab.value = 'timeline'
  evidenceFilter.value = ids
  filter.value = domain
  void nextTick(() => timelinePanel.value?.focus())
}

function changeFocus(domain: Domain | null) {
  if (update(current => ({ ...current, focus: domain }))) {
    if (domain) dimension.value = domain
  }
}

function changeConsent(source: Source, enabled: boolean) {
  if (update(current => setConsent(current, source, enabled), enabled ? '已授权在本机使用该来源。' : '已撤回使用权限。')) {
    if (!enabled && source === 'spending_import') { csv.value = ''; preview.value = [] }
    if (!enabled && editing.value?.sourceType === source) clearEditor()
  }
}

function saveBudget() {
  const input = budgetInput.value.trim()
  update(current => {
    const amount = input ? amountInCents(input) : null
    if (input && amount === null) throw new Error('请输入非负且最多含两位小数的人民币金额。')
    return { ...current, monthlyBudget: amount }
  }, input ? '已保存月预算。' : '已清除月预算。')
}

async function readCsv() {
  const file = sourceFile.value?.files?.[0]
  if (!file) return
  csv.value = await file.text()
  readPreview()
}

function readPreview() {
  error.value = ''
  try { preview.value = parseSpendingCsv(csv.value, zone) }
  catch (cause) {
    preview.value = []
    error.value = cause instanceof Error ? cause.message : '无法读取账目。'
  }
}

function commitImport() {
  let added = 0
  if (update((current, at) => {
    const next = importSpending(current, preview.value, at)
    added = next.events.length - current.events.length
    return next
  })) {
    csv.value = ''
    preview.value = []
    if (sourceFile.value) sourceFile.value.value = ''
    success.value = added ? '已保存 ' + added + ' 笔支出。' : '没有新增账目。'
  }
}

function decide(proposal: (typeof proposals.value)[number], status: 'applied' | 'declined') {
  update((current, at) => {
    const latest = lifeProposals(current, at, zone).find(item => item.key === proposal.key)
    if (!latest) throw new Error('相关证据已更新，请重新核对方案。')
    return respondToProposal(current, latest, status, at)
  }, status === 'applied' ? '已调整本机时间线，回执保存在干预记录。' : '已记录你的选择。')
}

function exportData() {
  const file = new Blob([JSON.stringify(twinExport(state.value, new Date().toISOString()), null, 2)], { type: 'application/json' })
  const url = URL.createObjectURL(file)
  const link = document.createElement('a')
  link.href = url
  link.download = 'life-twin-' + dateInZone(now.value, zone) + '.json'
  link.click()
  URL.revokeObjectURL(url)
}

function clearData() {
  if (update(emptyTwin, '已清除本机生活孪生。')) {
    confirmClear.value = false
    csv.value = ''
    preview.value = []
    budgetInput.value = ''
    clearEditor()
  }
}

const changeSelect = (event: Event) => (event.target as HTMLSelectElement).value
</script>

<template>
  <div class="twin-workbench">
    <div class="twin-bar">
      <nav class="twin-tabs" aria-label="生活孪生工作台">
        <button v-for="(label, value) in tabs" :key="value" class="button" type="button"
          :aria-pressed="tab === value" @click="selectTab(value)">{{ label }}</button>
        <button class="button quiet" type="button" @click="emit('model')">目标与个人模型</button>
      </nav>
      <button class="button primary" type="button" @click="editor()">记录事件</button>
    </div>

    <p v-if="error" class="notice error" role="alert">{{ error }}</p>
    <p v-else-if="success" class="notice success" role="status">{{ success }}</p>

    <section v-if="editorMode" class="panel twin-box" aria-labelledby="twin-editor">
      <h2 id="twin-editor" ref="formTitle" tabindex="-1">{{ editing ? '更正事件' : '记录生活事件' }}</h2>
      <p v-if="!canRecord" class="muted">此数据来源目前已撤权。可在数据控制中重新启用。</p>
      <form v-else class="twin-form" @submit.prevent="submitEvent">
        <div class="twin-fields">
          <label>事件类型
            <select v-model="draft.kind" aria-label="事件类型" :disabled="!!editing">
              <option v-for="kind in manualKinds" :key="kind" :value="kind">{{ kinds[kind] }}</option>
              <option v-if="editing?.kind === 'knowledge'" value="knowledge">{{ kinds.knowledge }}</option>
            </select>
          </label>
          <label v-if="draft.kind !== 'expense' && draft.kind !== 'appointment'">生活维度
            <select v-model="draft.dimension" aria-label="生活维度">
              <option v-for="[code, label] in dimensions" :key="code" :value="code">{{ label }}</option>
            </select>
          </label>
        </div>
        <label>{{ draft.kind === 'expense' ? '类别' : '名称' }}
          <input v-model.trim="draft.title" required maxlength="120"
            :placeholder="draft.kind === 'observation' ? '反复记录同一活动时可使用相同名称' : undefined">
        </label>
        <div class="twin-fields">
          <label>{{ plan ? '计划开始' : '发生时间' }}
            <input v-model="draft.start" type="datetime-local" required>
          </label>
          <label v-if="plan">计划结束
            <input v-model="draft.end" type="datetime-local" required>
          </label>
          <label v-else-if="draft.kind === 'observation'">实际时长（分钟，选填）
            <input v-model="draft.minutes" type="number" min="0" step="1">
          </label>
          <label v-else-if="draft.kind === 'expense'">金额（元）
            <input v-model.trim="draft.amount" inputmode="decimal" required>
          </label>
          <label v-if="draft.kind === 'appointment'">到达前预留出行时间（分钟，选填）
            <input v-model="draft.travel" type="number" min="0" step="1">
          </label>
        </div>
        <div class="twin-actions">
          <button type="submit" class="button primary">{{ editing ? '保存更正' : '保存事件' }}</button>
          <button type="button" class="button" @click="clearEditor">取消</button>
        </div>
      </form>
      <button v-if="!canRecord" type="button" class="button" @click="selectTab('privacy'); clearEditor()">打开数据控制</button>
    </section>

    <template v-if="tab === 'focus'">
      <div class="twin-grid">
        <section class="panel twin-box twin-main" aria-labelledby="twin-attention">
          <header class="twin-box-header">
            <div>
              <h2 id="twin-attention">现在值得留意</h2>
              <p class="muted">{{ goal ? '关注目标 · ' + goal.content : (state.focus ? '关注维度 · ' + domainNames[state.focus] : '根据本机已授权的证据更新') }}</p>
            </div>
            <button type="button" class="button quiet" :aria-pressed="state.paused"
              @click="update(current => ({ ...current, paused: !current.paused }))">{{ state.paused ? '恢复建议' : '暂停建议' }}</button>
          </header>
          <div v-if="state.paused || restricted || !proposals.length" class="twin-empty">
            <h3>{{ state.paused || restricted ? '建议已暂停' : '当前无需处理' }}</h3>
            <p class="muted">{{ state.paused ? '可以继续登记和查看证据。' : restricted ? '个人准则已限制建议。' :
              !state.events.length ? '添加真实的生活、支出或计划记录后可查看依据。' : '现有证据暂未触发建议。' }}</p>
          </div>
          <article v-for="item in proposals" :key="item.key" class="twin-proposal">
            <div class="twin-proposal-heading">
              <div>
                <small>{{ proposalName[item.kind] }}</small>
                <h3>{{ item.title }}</h3>
              </div>
              <button class="button quiet" type="button" @click="showEvidence(item.evidenceIds)">查看 {{ item.evidenceIds.length }} 条依据</button>
            </div>
            <p>{{ item.why }}</p>
            <p class="muted">{{ item.domains.map(domain => domainNames[domain]).join(' · ') }} · {{ item.uncertainty }}</p>
            <div class="twin-actions">
              <button v-if="item.revision" class="button primary" type="button" @click="decide(item, 'applied')">
                调整到 {{ localInputTime(item.revision.start).replace('T', ' ') }}
              </button>
              <button v-if="item.kind === 'budget_limit'" class="button" type="button" @click="budgetPanel?.focus()">查看预算</button>
              <button v-if="item.kind === 'duration_shift'" class="button" type="button"
                @click="dimension = item.domains[0]; detailPanel?.focus()">查看规律</button>
              <button class="button" type="button" @click="decide(item, 'declined')">保持现状</button>
            </div>
          </article>
          <p v-if="plannedSupport" class="muted">调整会写入本机时间线。</p>
        </section>

        <section class="panel twin-box" aria-labelledby="twin-focus">
          <h2 id="twin-focus">我的关注</h2>
          <div class="twin-form">
            <label>关注维度
              <select aria-label="关注维度" :value="state.focus ?? ''"
                @change="changeFocus((changeSelect($event) || null) as Domain | null)">
                <option value="">全部维度</option>
                <option v-for="[code, label] in dimensions" :key="code" :value="code">{{ label }}</option>
              </select>
            </label>
            <label>关联个人目标
              <select aria-label="关联个人目标" :value="goal?.id ?? ''"
                @change="update(current => ({ ...current, goalId: changeSelect($event) || null }))">
                <option value="">无关联目标</option>
                <option v-for="item in activeGoals" :key="item.id" :value="item.id">{{ item.content }}</option>
              </select>
            </label>
            <label class="twin-check"><input type="checkbox" :checked="state.opportunities"
              @change="update(current => ({ ...current, opportunities: ($event.target as HTMLInputElement).checked }))">
              提示可提前安排的待办
            </label>
          </div>
          <div v-if="!restricted && !state.paused" class="twin-actions">
            <button v-for="target in capabilityRoutes" :key="target" class="button quiet" type="button"
              @click="emit('open', target)">{{ routeName[target] }}</button>
            <button v-if="!blocksTarget(model, 'lifeatlas') && (dimension === 'D11' || dimension === 'D06' || goal?.target === 'lifeatlas')"
              class="button quiet" type="button" @click="emit('open', 'cinema')">观影比较</button>
            <button v-if="dimension === 'D09' || dimension === 'D03' || dimension === 'D01'"
              class="button quiet" type="button" @click="emit('open', 'microripple')">微涟行为辅助</button>
          </div>
        </section>
      </div>

      <div class="twin-grid">
        <section ref="detailPanel" class="panel twin-box" tabindex="-1" aria-labelledby="twin-detail">
          <header class="twin-box-header">
            <div><h2 id="twin-detail">维度详情</h2><p class="muted">规律和依据按维度独立查看</p></div>
            <select v-model="dimension" aria-label="查看生活维度">
              <option v-for="[code, label] in dimensions" :key="code" :value="code">{{ label }}</option>
            </select>
          </header>
          <div class="twin-detail">
            <div class="twin-box-header">
              <h3>{{ domainNames[dimension] }}</h3>
              <span class="twin-status">{{ maturityLabels[overview.maturity] }}</span>
            </div>
            <p class="muted">{{ overview.sampleCount ? overview.sampleCount + ' 条获准使用的已发生证据' : '尚无获准使用的已发生证据' }}</p>
            <template v-if="overview.baseline">
              <p>{{ overview.baseline.title }} · 时长中位数 {{ overview.baseline.medianMinutes }} 分钟</p>
              <p class="muted">
                {{ overview.baseline.start }} 至 {{ overview.baseline.end }} · {{ overview.baseline.samples }} 个有记录日期
                · 时长绝对偏差中位数 {{ overview.baseline.spreadMinutes }} 分钟
                <template v-if="overview.baseline.typicalTime"> · 典型发生时刻 {{ overview.baseline.typicalTime }}</template>
              </p>
              <p v-if="overview.baseline.trendMinutes !== null" class="muted">
                最近三天样本的时长中位数较此前{{ overview.baseline.trendMinutes === 0 ? '持平' :
                  (overview.baseline.trendMinutes > 0 ? '增加 ' : '减少 ') + Math.abs(overview.baseline.trendMinutes) + ' 分钟' }}。
              </p>
            </template>
            <button class="button quiet twin-start" type="button" @click="showEvidence([], dimension)">查看该维度的事件</button>
          </div>
          <details class="twin-disclosure">
            <summary>查看 16 个维度的成熟度</summary>
            <ul class="twin-dimensions">
              <li v-for="row in summaries" :key="row.domain">
                <button class="button" type="button" :aria-pressed="dimension === row.domain" @click="dimension = row.domain">
                  {{ row.title }} <small>{{ maturityLabels[row.maturity] }}</small>
                </button>
              </li>
            </ul>
          </details>
        </section>

        <section ref="budgetPanel" class="panel twin-box" tabindex="-1" aria-labelledby="twin-budget">
          <div class="twin-box-header"><h2 id="twin-budget">本月预算</h2><span class="muted">{{ budget.month }}</span></div>
          <dl class="twin-budget-data">
            <div><dt>已记录支出</dt><dd>{{ money(budget.spent) }}</dd></div>
            <div><dt>预算余量</dt><dd>{{ budget.remaining === null ? '未设置' : money(budget.remaining) }}</dd></div>
          </dl>
          <p class="muted">来自 {{ budget.events.length }} 笔当前已授权账目。</p>
          <ul v-if="budget.categories.length" class="twin-list twin-budget-list">
            <li v-for="[category, total] in budget.categories" :key="category"><span>{{ category }}</span><strong>{{ money(total) }}</strong></li>
          </ul>
          <form class="twin-budget-form" @submit.prevent="saveBudget">
            <label>每月预算（元） <input v-model="budgetInput" inputmode="decimal" placeholder="留空可清除预算"></label>
            <button class="button" type="submit">保存预算</button>
          </form>
          <div class="twin-actions">
            <button class="button quiet" type="button" @click="selectTab('privacy')">导入账目</button>
            <button v-if="budget.events.length" class="button quiet" type="button" @click="showEvidence(budget.events.map(row => row.id))">查看本月账目</button>
          </div>
        </section>
      </div>
    </template>

    <template v-else-if="tab === 'timeline'">
      <section ref="timelinePanel" class="panel twin-box" tabindex="-1" aria-labelledby="twin-timeline">
        <div class="twin-box-header">
          <div><h2 id="twin-timeline">证据时间线</h2><p class="muted">{{ evidenceFilter.length ? '当前显示方案所用依据。' : '包含实际记录、计划与已撤权记录。' }}</p></div>
          <button v-if="evidenceFilter.length" class="button" type="button" @click="evidenceFilter = []">查看全部事件</button>
          <select v-else v-model="filter" aria-label="筛选证据维度">
            <option value="">全部维度</option>
            <option v-for="[code, label] in dimensions" :key="code" :value="code">{{ label }}</option>
          </select>
        </div>
        <p v-if="!timeline.length" class="muted">这里还没有事件。</p>
        <ol v-else class="timeline twin-list">
          <li v-for="event in timeline" :key="event.id" class="twin-event">
            <time :datetime="event.occurredAt">{{ eventDate(event) }}<template v-if="!event.day"> {{ timeInZone(event.occurredAt, event.timezone) }}</template></time>
            <h3>{{ event.title }}<template v-if="event.cents !== undefined"> · {{ money(event.cents) }}</template></h3>
            <p class="muted">
              {{ domainNames[event.domain] }} · {{ kinds[event.kind] }} · {{ sources[event.sourceType] }} · {{ sourceEvidence[event.evidenceKind] }}
              <template v-if="event.knowledge"> · {{ knowledgeStates[event.knowledge] }}</template>
              <template v-if="event.endedAt"> · 至 {{ dateInZone(event.endedAt, event.timezone) }} {{ timeInZone(event.endedAt, event.timezone) }}</template>
              <template v-if="event.minutes !== undefined"> · {{ event.minutes }} 分钟</template>
              <template v-if="event.travelMinutes"> · 提前 {{ event.travelMinutes }} 分钟出行</template>
              <template v-if="!state.consent[event.consentScope]"> · 来源已撤权</template>
            </p>
            <details class="twin-disclosure">
              <summary>来源与操作</summary>
              <p class="muted">时区 {{ event.timezone }} · 登记时间 {{ localInputTime(event.observedAt).replace('T', ' ') }}</p>
              <p v-if="event.sourceType === 'learning_feedback' && event.sourceReference" class="muted">知涟版本 {{ event.sourceReference }}</p>
              <div v-if="deleteTarget !== event.id" class="twin-actions">
                <button v-if="event.kind !== 'knowledge'" class="button quiet" type="button" :disabled="!state.consent[event.sourceType]" @click="editor(event)">更正</button>
                <button class="button quiet" type="button" @click="deleteTarget = event.id">删除</button>
              </div>
              <div v-else class="twin-actions">
                <button class="button" type="button" @click="update(current => removeEvent(current, event.id), '已删除事件及关联干预记录。'); deleteTarget = ''">确认删除事件</button>
                <button class="button quiet" type="button" @click="deleteTarget = ''">取消</button>
              </div>
            </details>
          </li>
        </ol>
      </section>

      <section class="panel twin-box" aria-labelledby="twin-intervention">
        <h2 id="twin-intervention">干预记录</h2>
        <p v-if="!state.interventions.length" class="muted">你确认或保留的方案会在这里留下记录。</p>
        <ul v-else class="twin-list">
          <li v-for="item in state.interventions" :key="item.key" class="twin-receipt">
            <h3>{{ item.title }}</h3>
            <p class="muted">{{ localInputTime(item.at).replace('T', ' ') }} · {{ item.receipt }}</p>
            <p class="muted">{{ item.basis }}</p>
            <div v-if="item.status === 'applied'" class="twin-actions">
              <button class="button quiet" type="button" :aria-pressed="item.outcome === 'helpful'"
                @click="update(current => recordOutcome(current, item.key, 'helpful'), '已登记效果。')">有帮助</button>
              <button class="button quiet" type="button" :aria-pressed="item.outcome === 'not_helpful'"
                @click="update(current => recordOutcome(current, item.key, 'not_helpful'), '已登记效果。')">没有帮助</button>
            </div>
          </li>
        </ul>
      </section>
    </template>

    <template v-else>
      <section class="panel twin-box" aria-labelledby="twin-privacy">
        <h2 id="twin-privacy">本机数据权限</h2>
        <p class="muted">{{ localActor ? '当前身份' : '本机未登录身份' }} · 原始生活事件保存在当前浏览器。</p>
        <label v-for="(label, source) in sources" :key="source" class="twin-check">
          <input type="checkbox" :checked="state.consent[source]" @change="changeConsent(source, ($event.target as HTMLInputElement).checked)">
          允许使用{{ label }}
        </label>
        <p class="muted">撤权后，该来源的记录不再用于建议，仍可在时间线查看和删除。</p>
        <div class="twin-actions">
          <button class="button" type="button" @click="exportData">导出生活孪生数据</button>
          <button v-if="!confirmClear" class="button quiet" type="button" @click="confirmClear = true">清除本机生活孪生</button>
          <template v-else>
            <button class="button" type="button" @click="clearData">确认清除本机事件、设置与回执</button>
            <button class="button quiet" type="button" @click="confirmClear = false">取消</button>
          </template>
        </div>
      </section>

      <section class="panel twin-box" aria-labelledby="twin-import">
        <h2 id="twin-import">从 CSV 导入支出</h2>
        <p v-if="!state.consent.spending_import" class="muted">请先允许使用手动导入账目。</p>
        <template v-else>
          <p class="muted">首行写「日期,类别,金额」。每行使用 YYYY-MM-DD 和人民币元，类别内使用不含逗号的文字。</p>
          <label class="twin-form">选择 CSV 文件 <input ref="sourceFile" type="file" accept=".csv,text/csv" @change="readCsv"></label>
          <form class="twin-form" @submit.prevent="readPreview">
            <label>或粘贴 CSV 内容
              <textarea v-model="csv" rows="4" @input="preview = []" />
            </label>
            <button class="button twin-start" type="submit" :disabled="!csv.trim()">预览账目</button>
          </form>
          <template v-if="preview.length">
            <p>待确认 {{ preview.length }} 笔，共 {{ money(preview.reduce((sum, row) => sum + (row.cents ?? 0), 0)) }}</p>
            <ul class="twin-list twin-preview">
              <li v-for="(row, index) in preview" :key="index">{{ row.day }} · {{ row.title }} · {{ money(row.cents ?? 0) }}</li>
            </ul>
            <button class="button primary twin-start" type="button" @click="commitImport">确认导入</button>
          </template>
        </template>
      </section>
      <LifeTwinSummaryPanel :state="state" />
    </template>
  </div>
</template>

<style scoped>
.twin-workbench, .twin-box, .twin-detail, .twin-form { display: grid; gap: 12px; min-width: 0; }
.twin-workbench { gap: 16px; }
.twin-bar, .twin-box-header, .twin-proposal-heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 9px; }
.twin-tabs, .twin-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.twin-grid { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(0, 1fr); gap: 16px; align-items: start; }
.twin-box { align-content: start; padding: clamp(14px, 3vw, 23px); overflow-wrap: anywhere; }
.twin-main { border-top: 3px solid var(--accent); }
.twin-empty { padding: clamp(14px, 3vw, 24px); background: var(--surface-soft); border-radius: 9px; }
.twin-proposal { display: grid; gap: 8px; padding: 12px; border: 1px solid var(--border); border-radius: 9px; }
.twin-proposal small { color: var(--accent-strong); font-weight: 650; }
.twin-form { font-size: .875rem; }
.twin-workbench :is(label:not(.twin-check), .twin-fields) { display: grid; gap: 5px; min-width: 0; }
.twin-form .twin-fields { grid-template-columns: repeat(auto-fit, minmax(min(100%, 200px), 1fr)); gap: 8px; }
.twin-workbench :is(input:not([type="checkbox"]), select, textarea) { min-height: 37px; min-width: 0; max-width: 100%;
  padding: 6px 8px; border-radius: 7px; border: 1px solid var(--border); color: var(--ink); background: var(--surface); font: inherit; }
.twin-workbench textarea { resize: vertical; }
.twin-start { justify-self: start; }
.twin-status { font-size: .8rem; font-weight: 650; color: var(--accent-strong); background: var(--accent-light); padding: 3px 8px; border-radius: 6px; }
.twin-disclosure > summary { cursor: pointer; font-size: .875rem; color: var(--accent-strong); width: fit-content; }
.twin-dimensions { list-style: none; padding: 8px 0 0; display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 156px), 1fr)); gap: 6px; }
.twin-dimensions button { display: flex; align-items: center; flex-wrap: wrap; justify-content: space-between; gap: 4px; width: 100%; }
.twin-dimensions small { color: var(--muted); }
.twin-budget-data { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
.twin-budget-data dt { color: var(--muted); font-size: .8rem; }
.twin-budget-data dd { font-weight: 700; font-size: 1.25rem; }
.twin-budget-list li { display: flex; justify-content: space-between; gap: 8px; }
.twin-budget-form { display: flex; flex-wrap: wrap; align-items: end; font-size: .875rem; gap: 7px; }
.twin-budget-form label { flex: 1 1 150px; }
.twin-list { list-style: none; margin: 0; padding: 0; }
.twin-receipt + .twin-receipt { border-top: 1px solid var(--border); padding-top: 8px; margin-top: 8px; }
.twin-preview { max-height: 235px; overflow-y: auto; }
.twin-check { display: flex; gap: 7px; align-items: center; font-size: .925rem; width: fit-content; }
.twin-event time { color: var(--accent-strong); }
@media (max-width: 730px) { .twin-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
