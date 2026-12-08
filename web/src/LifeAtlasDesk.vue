<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { request } from './api'
import { readIdentity } from './identity'
import { recordKnowledge, removeEvent, twinActor } from './lifeTwin'
import { updateStoredTwin } from './lifeTwinStore'
import CinemaDecision from './CinemaDecision.vue'
import type { CinemaCatalog } from './cinema'

const emit = defineEmits<{ back: [] }>()
defineProps<{ twinBack?: boolean }>()
const topics = {
  cinema: '影院与观影', traffic: '交通与出行', digital: '数字生活', public_service: '公共服务',
  home_life: '居家生活与安全', learning_work: '学习与工作', social: '社交沟通', health: '健康生活常识',
} as const
const statuses = {
  unknown: '未知', unfamiliar: '表示陌生', learned: '已学习', verified: '经练习验证',
} as const
const versionLabels = {
  draft: '草拟', in_review: '等待人工复核', published: '已发布', deprecated: '已废止', withdrawn: '已撤回',
} as const
const correctionCategories = { fact: '事实错误', source: '来源问题', scope: '适用范围', other: '其他' } as const
const correctionStatuses = { pending: '等待维护者处理', resolved: '已处理', dismissed: '未采纳' } as const
type Topic = keyof typeof topics
type StudyStatus = keyof typeof statuses
type Knowledge = {
  id: string
  title: string
  topic: Topic
  region: string
  risk: 'low' | 'high'
  review_due: string
  availability: 'available' | 'needs_review'
  summary: string | null
  details: string | null
  applies_when: string | null
  steps: { title: string; description: string }[]
  interactive_spec: { question: string; choices: string[]; answer: number; explanation: string } | null
  version: { revision: number; status: keyof typeof versionLabels; reviewer: string | null; change_reason: string }
  sources: { publisher: string; url: string; accessed_at: string; validity: string; license: string }[]
}
type Correction = {
  id: string
  revision: number
  description: string
  status: keyof typeof correctionStatuses
  decision_reason: string | null
  resolution_revision: number | null
}

const studyKey = 'yilian-lifeatlas-study'
function savedStudy(): Record<string, StudyStatus> {
  try { return JSON.parse(localStorage.getItem(studyKey) ?? '{}') }
  catch { return {} }
}

type Situation = {
  id: string
  title: string
  topic: Topic
  region: string
  prompt: string
  action: 'compare_cinema' | null
  articles: Pick<Knowledge, 'id' | 'title' | 'availability'>[]
}

const situations = ref<Situation[]>([])
const chosenSituation = ref('')
const scene = computed(() => situations.value.find(item => item.id === chosenSituation.value))
const cinema = ref<CinemaCatalog | null>(null)
const cinemaOpen = ref(false)
const scenarioError = ref('')
const scenarioBusy = ref(false)

async function loadSituations() {
  scenarioError.value = ''
  try {
    situations.value = (await request<{ items: Situation[] }>('/lifeatlas/situations')).items
  } catch {
    scenarioError.value = '暂时无法读取生活场景，仍可按关键词查资料。'
  }
}

async function toggleCinema() {
  if (cinemaOpen.value) { cinemaOpen.value = false; return }
  if (scenarioBusy.value) return
  scenarioBusy.value = true
  scenarioError.value = ''
  try {
    updateDate()
    cinema.value = await request<CinemaCatalog>('/lifeatlas/cinema')
    cinemaOpen.value = true
  } catch {
    scenarioError.value = '暂时无法打开观影比较。'
  } finally {
    scenarioBusy.value = false
  }
}

const query = ref('')
const topic = ref<Topic | ''>('')
const region = ref('')
const items = ref<Knowledge[]>([])
const selected = ref<Knowledge | null>(null)
const searched = ref(false)
const panel = ref<HTMLElement | null>(null)
const busy = ref(false)
const error = ref('')
const choice = ref<number | null>(null)
const checked = ref(false)
const study = ref(savedStudy())
const twinNotice = ref('')
const today = ref(new Date().toISOString().slice(0, 10))
const speaking = ref(false)
const correctionDescription = ref('')
const correctionSource = ref('')
const correctionCategory = ref<keyof typeof correctionCategories>('fact')
const correctionReports = ref<Correction[]>([])
const correctionBusy = ref(false)
const correctionError = ref('')
const correctionNotice = ref('')
const signedIn = ref(Boolean(readIdentity()))
const canSpeak = 'speechSynthesis' in window && 'SpeechSynthesisUtterance' in window
const regionLabel = (value: string) => ({ CN: '中国大陆', 'CN-ZJ': '浙江省', global: '全球' }[value] ?? value)
const isAvailable = (item: Knowledge) => item.availability === 'available' && item.review_due >= today.value
const exercise = computed(() => selected.value?.interactive_spec)
const studyItem = computed(() => selected.value ? `${selected.value.id}@${selected.value.version.revision}` : '')
const studyStatus = computed(() => study.value[studyItem.value] ?? 'unknown')

async function setStudy(status: StudyStatus) {
  if (!studyItem.value || !selected.value) return
  twinNotice.value = ''
  const next = { ...study.value, [studyItem.value]: status }
  try {
    localStorage.setItem(studyKey, JSON.stringify(next))
    study.value = next
  } catch {
    twinNotice.value = '当前浏览器未能保存学习状态。'
    return
  }
  const item = selected.value
  const reference = studyItem.value
  const at = new Date().toISOString()
  try {
    await updateStoredTwin(twinActor(), current => {
      if (!current.consent.learning_feedback) return current
      if (status !== 'unknown') return recordKnowledge(current, reference, item.title, status, at)
      for (const event of current.events.filter(event =>
        event.sourceType === 'learning_feedback' && event.sourceReference === reference)) {
        current = removeEvent(current, event.id)
      }
      return current
    })
  } catch {
    twinNotice.value = '当前浏览器未能更新生活孪生中的学习反馈。'
  }
}

function updateDate() {
  today.value = new Date().toISOString().slice(0, 10)
}

function stopSpeech() {
  if (speaking.value) window.speechSynthesis.cancel()
  speaking.value = false
}

function display(item: Knowledge | null) {
  stopSpeech()
  const unchanged = item && selected.value?.id === item.id && selected.value.version.revision === item.version.revision
  selected.value = item
  twinNotice.value = ''
  choice.value = null
  checked.value = false
  if (unchanged) return
  correctionDescription.value = ''
  correctionSource.value = ''
  correctionCategory.value = 'fact'
  correctionReports.value = []
  correctionError.value = ''
  correctionNotice.value = ''
  correctionBusy.value = false
}

function readAloud() {
  const item = selected.value
  if (!item || !canSpeak || !isAvailable(item)) return
  if (speaking.value) {
    stopSpeech()
    return
  }
  const narration = new SpeechSynthesisUtterance([item.title, item.summary, item.applies_when].join('。'))
  narration.lang = 'zh-CN'
  narration.onend = narration.onerror = () => { speaking.value = false }
  speaking.value = true
  window.speechSynthesis.speak(narration)
}

async function search() {
  if (busy.value) return
  const params = new URLSearchParams()
  if (query.value.trim()) params.set('query', query.value.trim())
  if (topic.value) params.set('topic', topic.value)
  if (region.value) params.set('region', region.value)
  updateDate()
  busy.value = true
  error.value = ''
  try {
    const result = await request<{ items: Knowledge[] }>(`/lifeatlas/knowledge?${params}`)
    searched.value = true
    items.value = result.items
    const previous = items.value.find(item => item.id === selected.value?.id)
    display(previous ?? null)
  } catch (cause) {
    error.value = cause instanceof Error && cause.message ? cause.message : '无法读取知识目录。请重试。'
  } finally {
    busy.value = false
  }
}

async function open(item: Pick<Knowledge, 'id'>) {
  if (busy.value) return
  updateDate()
  busy.value = true
  error.value = ''
  try {
    const latest = await request<Knowledge>(`/lifeatlas/knowledge/${encodeURIComponent(item.id)}`)
    items.value = items.value.map(row => row.id === latest.id ? latest : row)
    display(latest)
    await nextTick()
    panel.value?.focus({ preventScroll: true })
    if (window.matchMedia('(max-width: 720px)').matches) panel.value?.scrollIntoView({ block: 'start' })
  } catch (cause) {
    error.value = cause instanceof Error && cause.message ? cause.message : '无法读取所选知识。请重试。'
  } finally {
    busy.value = false
  }
}

function checkAnswer() {
  if (!exercise.value || choice.value === null) return
  checked.value = true
  if (choice.value === exercise.value.answer) setStudy('verified')
}

function correctionPath(item: Knowledge) {
  return `/lifeatlas/knowledge/${encodeURIComponent(item.id)}/corrections`
}

function sameCorrectionTarget(item: Knowledge) {
  return selected.value?.id === item.id && selected.value.version.revision === item.version.revision
}

async function readCorrections(event: Event) {
  if (!(event.currentTarget as HTMLDetailsElement).open || correctionBusy.value) return
  const item = selected.value
  const actor = readIdentity()
  signedIn.value = Boolean(actor)
  if (!item || !actor) return
  correctionBusy.value = true
  correctionError.value = ''
  try {
    const result = await request<{ items: Correction[] }>(correctionPath(item), actor)
    if (sameCorrectionTarget(item)) correctionReports.value = result.items
  } catch (cause) {
    if (sameCorrectionTarget(item)) correctionError.value = cause instanceof Error && cause.message ? cause.message : '无法读取我的纠错。'
  } finally {
    if (sameCorrectionTarget(item)) correctionBusy.value = false
  }
}

async function submitCorrection() {
  const item = selected.value
  const actor = readIdentity()
  signedIn.value = Boolean(actor)
  if (!actor || !item || correctionBusy.value || !correctionDescription.value.trim()) return
  correctionBusy.value = true
  correctionError.value = ''
  correctionNotice.value = ''
  try {
    const report = await request<Correction>(correctionPath(item), actor, {
      revision: item.version.revision, category: correctionCategory.value,
      description: correctionDescription.value.trim(), source_url: correctionSource.value.trim() || null,
    })
    if (sameCorrectionTarget(item)) {
      correctionReports.value.unshift(report)
      correctionDescription.value = ''
      correctionSource.value = ''
      correctionNotice.value = '已提交给维护者。'
    }
  } catch (cause) {
    if (sameCorrectionTarget(item)) correctionError.value = cause instanceof Error && cause.message ? cause.message : '纠错提交失败，请重试。'
  } finally {
    if (sameCorrectionTarget(item)) correctionBusy.value = false
  }
}

let clock: number
onMounted(() => {
  clock = window.setInterval(updateDate, 30_000)
  document.addEventListener('visibilitychange', updateDate)
})
onUnmounted(() => {
  window.clearInterval(clock)
  document.removeEventListener('visibilitychange', updateDate)
  stopSpeech()
})
</script>

<template>
  <div class="atlas-shell">
    <header class="atlas-header">
      <div class="atlas-bar">
        <p>忆涟·万象序</p>
        <button type="button" class="button" @click="emit('back')">{{ twinBack ? '返回生活孪生' : '返回助手' }}</button>
      </div>
    </header>
    <main class="atlas-main">
      <h1>知涟 · 日常百科</h1>
      <button v-if="!situations.length" class="button" type="button" @click="loadSituations">按问题查知识</button>
      <section v-if="situations.length || scenarioError" class="atlas-entry panel" aria-label="生活场景">
        <h2>你现在遇到了什么？</h2>
        <div class="atlas-scene-buttons">
          <button v-for="item in situations" :key="item.id" type="button" class="button"
            :aria-pressed="item.id === chosenSituation"
            @click="chosenSituation = item.id">{{ item.title }}</button>
        </div>
        <section v-if="scene" class="atlas-scene" :aria-label="scene.title">
          <p>{{ scene.prompt }}</p>
          <div class="atlas-scene-buttons">
            <button v-for="article in scene.articles" :key="article.id" type="button" class="button"
              :disabled="busy" @click="open(article)">{{ article.title }}{{ article.availability === 'needs_review' ? '（待复核）' : '' }}</button>
            <button v-if="scene.action === 'compare_cinema'" type="button" class="button primary"
              :disabled="scenarioBusy" :aria-expanded="cinemaOpen" @click="toggleCinema">{{ cinemaOpen ? '收起观影比较' : '打开观影比较' }}</button>
          </div>
        </section>
        <!-- Keep the unfinished comparison mounted only within this desk session. -->
        <CinemaDecision v-if="cinema" v-show="cinemaOpen && scene?.action === 'compare_cinema'"
          :catalog="cinema" :today="today" />
        <p v-if="scenarioError" role="status">{{ scenarioError }}</p>
      </section>
      <form class="atlas-search" aria-label="知识检索" @submit.prevent="search">
        <label>关键词 <input v-model="query" type="search" maxlength="120"></label>
        <label><span id="atlas-topic-label">主题</span> <select v-model="topic" aria-labelledby="atlas-topic-label">
          <option value="">全部主题</option>
          <option v-for="(label, id) in topics" :key="id" :value="id">{{ label }}</option>
        </select></label>
        <label><span id="atlas-region-label">适用地区</span> <select v-model="region" aria-labelledby="atlas-region-label">
          <option value="">全部地区</option>
          <option value="CN">中国大陆及全球资料</option>
          <option value="CN-ZJ">浙江省及上级地区资料</option>
          <option value="global">仅全球资料</option>
        </select></label>
        <button class="button primary" type="submit" :disabled="busy">搜索</button>
      </form>

      <p v-if="error" class="atlas-error" role="alert">{{ error }}</p>
      <div :aria-busy="busy" class="atlas-grid">
        <aside class="atlas-results" aria-label="知识条目">
          <p v-if="busy || searched" class="atlas-count" role="status">{{ busy ? '正在读取知识…' : `${items.length} 条知识` }}</p>
          <ul v-if="items.length">
            <li v-for="item in items" :key="item.id">
              <button type="button" :aria-current="item.id === selected?.id ? 'true' : undefined" :disabled="busy" @click="open(item)">
                <span>{{ item.title }}</span>
                <small>{{ topics[item.topic] }} · {{ isAvailable(item) ? regionLabel(item.region) : '待核验' }}</small>
              </button>
            </li>
          </ul>
          <p v-else-if="!busy && !error" class="atlas-empty">{{ searched ? '没有匹配的资料，可换关键词或调整筛选。' : '输入关键词或选择筛选条件后搜索知识。' }}</p>
        </aside>

        <article v-if="selected" ref="panel" class="atlas-card panel" tabindex="-1">
          <div class="atlas-meta">
            <span>{{ topics[selected.topic] }}</span>
            <span>{{ regionLabel(selected.region) }}</span>
            <span>{{ selected.risk === 'high' ? '高风险' : '低风险' }}</span>
            <span>{{ versionLabels[selected.version.status] }} · 第 {{ selected.version.revision }} 版</span>
          </div>
          <h2>{{ selected.title }}</h2>
          <template v-if="isAvailable(selected)">
            <p class="atlas-summary">{{ selected.summary }}</p>
            <p>{{ selected.details }}</p>
            <p v-if="selected.applies_when" class="atlas-conditions"><strong>适用条件</strong> {{ selected.applies_when }}</p>
            <button v-if="canSpeak" type="button" class="button atlas-speak" @click="readAloud">{{ speaking ? '停止朗读' : '朗读要点' }}</button>

            <section v-if="selected.steps.length" class="atlas-section" aria-label="分步理解">
              <h3>分步理解</h3>
              <ol class="atlas-steps">
                <li v-for="step in selected.steps" :key="step.title">
                  <strong>{{ step.title }}</strong><p>{{ step.description }}</p>
                </li>
              </ol>
            </section>
            <details v-if="exercise" class="atlas-section">
              <summary>做一道练习</summary>
              <form class="atlas-quiz" @submit.prevent="checkAnswer">
                <fieldset>
                  <legend>{{ exercise.question }}</legend>
                  <label v-for="(answer, index) in exercise.choices" :key="answer">
                    <input v-model="choice" type="radio" name="knowledge-answer" :value="index" @change="checked = false">
                    {{ answer }}
                  </label>
                </fieldset>
                <button class="button primary" type="submit" :disabled="choice === null">查看结果</button>
                <p v-if="checked" class="atlas-feedback" role="status">
                  <strong>{{ choice === exercise.answer ? '回答正确。' : '再看看解释。' }}</strong>{{ exercise.explanation }}
                </p>
              </form>
            </details>
            <div class="atlas-section atlas-study">
              <label><span id="atlas-study-label">学习状态（仅此浏览器）</span>
                <select :value="studyStatus" aria-labelledby="atlas-study-label" @change="setStudy(($event.target as HTMLSelectElement).value as StudyStatus)">
                  <option v-for="(label, id) in statuses" :key="id" :value="id" :disabled="id === 'verified' && studyStatus !== 'verified'">{{ label }}</option>
                </select>
              </label>
              <p v-if="twinNotice" class="atlas-error" role="status">{{ twinNotice }}</p>
            </div>
          </template>
          <p v-else class="atlas-conditions">该条目需要重新核验。可查看原始出处和版本记录。</p>

          <details class="atlas-section atlas-sources" :open="!isAvailable(selected)">
            <summary>来源及版本</summary>
            <p>复核截止 {{ selected.review_due }}（UTC）</p>
            <p>{{ selected.version.change_reason }}</p>
            <p v-if="selected.version.reviewer">审校登记 {{ selected.version.reviewer }}</p>
            <ul>
              <li v-for="source in selected.sources" :key="source.url">
                <a :href="source.url" target="_blank" rel="noopener noreferrer">{{ source.publisher }}</a>
                <p>{{ source.validity }}</p>
                <small>核验日期 {{ source.accessed_at }}。{{ source.license }}。</small>
              </li>
            </ul>
          </details>

          <details :key="studyItem" class="atlas-section atlas-corrections" @toggle="readCorrections">
            <summary>纠错与处理结果</summary>
            <template v-if="signedIn">
              <form class="atlas-correction-form" @submit.prevent="submitCorrection">
                <label>问题类型
                  <select v-model="correctionCategory">
                    <option v-for="(label, category) in correctionCategories" :key="category" :value="category">{{ label }}</option>
                  </select>
                </label>
                <label>问题说明
                  <textarea v-model="correctionDescription" required rows="3" maxlength="1000" placeholder="指出第几段有问题，并说明应该怎样核对。" />
                </label>
                <label>公开出处（选填） <input v-model="correctionSource" type="url" placeholder="https://"></label>
                <button class="button primary" type="submit" :disabled="correctionBusy || !correctionDescription.trim()">提交纠错</button>
              </form>
              <p v-if="correctionNotice" role="status">{{ correctionNotice }}</p>
              <p v-if="correctionError" class="atlas-error" role="alert">{{ correctionError }}</p>
              <ul v-if="correctionReports.length" class="atlas-correction-reports" aria-label="我的纠错">
                <li v-for="report in correctionReports" :key="report.id">
                  <strong>第 {{ report.revision }} 版 · {{ correctionStatuses[report.status] }}</strong>
                  <p>{{ report.description }}</p>
                  <p v-if="report.decision_reason">{{ report.decision_reason }}</p>
                  <small v-if="report.resolution_revision !== null">处理关联第 {{ report.resolution_revision }} 版</small>
                </li>
              </ul>
            </template>
            <p v-else><a href="?view=account">登录</a>后可提交纠错和查看处理结果。</p>
          </details>
        </article>
      </div>
    </main>
  </div>
</template>

<style scoped>
.atlas-entry { padding: 14px; margin-bottom: 14px; }
.atlas-entry h2 { font-size: 1rem; margin: 0 0 10px; }
.atlas-scene-buttons { display: flex; flex-wrap: wrap; gap: 8px; }
.atlas-scene-buttons button { max-width: 100%; overflow-wrap: anywhere; text-align: start; white-space: normal; }
.atlas-scene-buttons button[aria-pressed="true"] { background: #def1e9; border-color: #649b87; }
.atlas-scene { margin-top: 12px; }

.atlas-header { background: var(--surface); border-bottom: 1px solid var(--border); }
.atlas-bar, .atlas-main { max-width: 1180px; margin-inline: auto; padding-inline: clamp(16px, 4vw, 40px); }
.atlas-bar { min-height: 62px; display: flex; align-items: center; justify-content: space-between; gap: 12px; font-weight: 700; }
.atlas-main { padding-block: 26px 54px; }
.atlas-search { display: grid; grid-template-columns: minmax(180px, 2fr) repeat(2, minmax(128px, 1fr)) auto; align-items: end; gap: 12px; margin: 20px 0 25px; }
.atlas-search label, .atlas-study label, .atlas-correction-form label { display: grid; gap: 4px; color: var(--muted); font-size: .85rem; font-weight: 650; }
.atlas-search input, select, .atlas-correction-form input, .atlas-correction-form textarea { width: 100%; min-height: 40px; padding: 6px 9px; border: 1px solid #b6c9c2; border-radius: 8px; background: var(--surface); color: var(--ink); font: inherit; }
.atlas-search .button { min-height: 40px; }
.atlas-grid { display: grid; grid-template-columns: minmax(220px, 285px) minmax(0, 1fr); gap: 20px; align-items: start; }
.atlas-results { background: var(--surface-soft); border-radius: var(--radius); padding: 12px; }
.atlas-count, .atlas-empty { padding: 4px 8px; color: var(--muted); font-size: .85rem; }
.atlas-results ul, .atlas-sources ul { list-style: none; padding: 0; display: grid; gap: 5px; }
.atlas-results button { text-align: left; padding: 9px 11px; width: 100%; display: grid; border: 1px solid transparent; border-radius: 8px; background: transparent; color: var(--ink); cursor: pointer; }
.atlas-results button:hover, .atlas-results button[aria-current] { background: var(--surface); border-color: #c7d8cd; }
.atlas-results button[aria-current] { box-shadow: inset 3px 0 var(--accent); font-weight: 650; }
.atlas-results small { font-weight: 400; color: var(--muted); }
.atlas-card { padding: clamp(16px, 3vw, 30px); }
.atlas-card:focus { outline: 2px solid var(--accent); outline-offset: 3px; }
.atlas-card h2 { font-size: clamp(1.3rem, 3vw, 1.75rem); margin: 6px 0 12px; }
.atlas-meta { display: flex; gap: 6px 14px; flex-wrap: wrap; color: var(--muted); font-size: .82rem; }
.atlas-summary { font-weight: 650; font-size: 1.08rem; margin-bottom: 8px; }
.atlas-conditions, .atlas-feedback { border-radius: 9px; background: var(--surface-soft); padding: 10px 12px; margin-top: 12px; }
.atlas-speak { margin-top: 10px; }
.atlas-section { border-top: 1px solid var(--border); margin-top: 18px; padding-top: 14px; }
.atlas-section summary { color: var(--accent-strong); cursor: pointer; font-weight: 650; }
.atlas-steps { display: grid; padding-inline-start: 22px; gap: 8px; margin-top: 8px; }
.atlas-steps li { padding: 8px 11px; border-radius: 8px; background: var(--surface-soft); }
.atlas-steps li::marker { color: var(--accent); font-weight: 700; }
.atlas-quiz { margin-top: 9px; }
.atlas-quiz fieldset { margin: 0 0 9px; padding: 8px 12px; min-inline-size: 0; border: 1px solid var(--border); border-radius: 8px; }
.atlas-quiz label { display: flex; align-items: baseline; gap: 8px; margin-block: 4px; }
.atlas-study label { width: min(230px, 100%); }
.atlas-sources p { margin-top: 6px; }
.atlas-sources li { margin-top: 8px; }
.atlas-sources a { color: var(--accent-strong); }
.atlas-sources small { color: var(--muted); }
.atlas-correction-form { display: grid; gap: 10px; margin: 12px 0; }
.atlas-correction-form button { justify-self: start; }
.atlas-correction-reports { list-style: none; padding: 0; display: grid; gap: 6px; }
.atlas-correction-reports li { border-radius: 8px; background: var(--surface-soft); padding: 8px 10px; overflow-wrap: anywhere; }
.atlas-error { color: var(--issue); margin-bottom: 12px; }
@media (max-width: 720px) {
  .atlas-search { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .atlas-search label:first-child, .atlas-search .button { grid-column: 1 / -1; }
  .atlas-grid { grid-template-columns: 1fr; }
  .atlas-results ul { max-height: 238px; overflow-y: auto; }
}
</style>
