<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { amountInCents, chooseCinema, isCurrentOffer, refreshCinemaQuote, type CinemaCatalog, type CinemaOffer,
  type CinemaFormat, type CinemaPreference, type ImportedCinemaQuote } from './cinema'
import CinemaLive from './CinemaLive.vue'
import { readCinemaPreferences } from './lifeModel'

const props = defineProps<{ catalog: CinemaCatalog; today: string }>()
const options = computed(() => props.catalog.options.filter(option => option.claim.review_due >= props.today))
const offers = reactive(new Map<string, CinemaOffer>())
const now = ref(Date.now())
const saved = readCinemaPreferences()
const budget = ref(saved?.budget ?? '')
const preference = ref<CinemaPreference>(saved?.preference ?? 'cost')
const manual = reactive({ label: '', format: '' as CinemaFormat | '', ticket: '', travel: '' })
const manualError = ref('')
let serial = 0
let clock: number
const money = (cents: number) => new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' }).format(cents / 100)
const invalidBudget = computed(() => !!budget.value.trim() && amountInCents(budget.value) === null)
const rows = computed(() => Array.from(offers.values()))
const formatName = (format: CinemaFormat) => options.value.find(option => option.id === format)?.label ?? '影厅资料待复核'
const decision = computed(() => chooseCinema(rows.value, amountInCents(budget.value), preference.value, now.value))
const benefitName = computed(() => preference.value === 'frame' ? '扩展画幅' : '空间音效')

function putQuote(quote: ImportedCinemaQuote) {
  offers.set(quote.id, refreshCinemaQuote(quote, offers.get(quote.id)))
  now.value = Date.now()
}
function addManual() {
  const ticket = amountInCents(manual.ticket)
  const travel = amountInCents(manual.travel)
  if (!manual.label.trim() || !options.value.some(option => option.id === manual.format)
      || ticket === null || travel === null) {
    manualError.value = '请填场次名称、影厅、票价和交通费；不花交通费请填 0。'
    return
  }
  const id = 'manual:' + ++serial
  offers.set(id, { id, label: manual.label.trim(), format: manual.format as CinemaFormat,
    total: ticket + travel, origin: 'manual', validUntil: null, evidence: {} })
  Object.assign(manual, { label: '', format: '', ticket: '', travel: '' })
  manualError.value = ''
}
function tick() { now.value = Date.now() }
onMounted(() => { clock = window.setInterval(tick, 1000); document.addEventListener('visibilitychange', tick) })
onUnmounted(() => { window.clearInterval(clock); document.removeEventListener('visibilitychange', tick) })
const conclusion = computed(() => {
  if (invalidBudget.value) return '请输入有效的预算金额。'
  const result = decision.value
  if (result.status === 'over_budget') return '有报价的当前场次均超出每人预算。'
  if (result.status === 'no_quote') return '请加入至少一场有有效报价的放映。'
  if (result.status === 'no_confirmed_match') {
    return `预算内没有证实具备${benefitName.value}的场次。${result.fallback.label}（${money(result.fallback.total)}/人）是价格备选，不代表具备该体验。`
  }
  if (result.status === 'recommended') {
    const cost = `${result.offer.label} · ${money(result.offer.total)}/人`
    if (preference.value === 'cost') return `${cost}。这是预算内的最低总价。`
    const premium = result.premium ? `比预算内最低价多 ${money(result.premium)}/人。` : '也是预算内最低价。'
    return `${cost}。按你提供的本场依据，具备${benefitName.value}。${premium}`
  }
  return ''
})
</script>

<template>
  <section class="assistant-card cinema-card" aria-label="知涟观影比较">
    <h2>知涟 · 观影比较</h2>
    <p v-if="!options.length">影厅知识待复核，请稍后重新查询。</p>
    <template v-else>
      <p>同一电影可加入多个场次。平台标注及影厅名称不会自动证明这场的画幅或音轨。</p>
      <p v-if="saved">已填入本机观影偏好；此处修改只影响本次比较。</p>
      <CinemaLive :formats="options" @quote="putQuote" />
      <details class="cinema-entry">
        <summary>手动加入场次</summary>
        <form class="cinema-controls" @submit.prevent="addManual">
          <label>场次名称<input v-model="manual.label" maxlength="120" placeholder="电影 · 影厅 · 时间"></label>
          <label>影厅<select v-model="manual.format"><option value="">选择影厅</option>
            <option v-for="option in options" :key="option.id" :value="option.id">{{ option.label }}</option></select>
          </label>
          <label>每人票价（元）<input v-model="manual.ticket" inputmode="decimal"></label>
          <label>每人交通费（元）<input v-model="manual.travel" inputmode="decimal" placeholder="没有则填 0"></label>
          <button type="submit" class="button">加入比较</button>
        </form>
        <p v-if="manualError" role="alert">{{ manualError }}</p>
      </details>
      <div class="cinema-controls">
        <label>每人预算（元）<input v-model="budget" inputmode="decimal" placeholder="不限" :aria-invalid="invalidBudget"></label>
        <label>这次更看重<select v-model="preference">
          <option value="cost">省钱</option>
          <option value="frame">扩展画幅</option>
          <option value="sound">空间音效</option>
        </select></label>
      </div>
      <output class="cinema-choice" aria-live="polite">{{ conclusion }}</output>
      <div v-if="rows.length" class="cinema-options">
        <article v-for="row in rows" :key="row.id" class="cinema-option">
          <h3>{{ row.label }}</h3>
          <p>{{ formatName(row.format) }} · {{ row.hall || '手填影厅' }} · {{ money(row.total) }}/人</p>
          <p v-if="row.origin === 'provider'">{{ row.quoteSource }}参考报价 · 平台标注：{{ row.providerFormat || '未提供' }}</p>
          <p v-if="!isCurrentOffer(row, now)" class="cinema-input-error">报价过期，未计入比较。</p>
          <template v-else>
            <p>只有此场的影院说明或场次信息能作为依据；不知道就留空。</p>
            <label>扩展画幅的场次依据<input v-model="row.evidence.frame" maxlength="240" placeholder="如影院客服对本场的确认"></label>
            <label>空间音效的场次依据<input v-model="row.evidence.sound" maxlength="240" placeholder="如购票页标明本场 Atmos 音轨"></label>
          </template>
          <button type="button" class="button" @click="offers.delete(row.id)">移除</button>
        </article>
      </div>
      <details class="cinema-entry">
        <summary>影厅知识与来源</summary>
        <div class="cinema-options">
          <article v-for="option in options" :key="option.id" class="cinema-option">
            <h3>{{ option.label }}</h3><p>{{ option.claim.summary }}</p><p>{{ option.claim.applies_when }}</p>
            <div class="assistant-links">
              <a v-for="source in option.claim.sources" :key="source.url" :href="source.url"
                target="_blank" rel="noopener noreferrer">{{ source.publisher }} 官方资料</a>
            </div>
          </article>
        </div>
      </details>
    </template>
  </section>
</template>

<style scoped>
.cinema-card { min-width: 0; }
.cinema-controls, .cinema-options { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin-top: 12px; }
.cinema-card label { display: grid; gap: 3px; font-size: .875rem; }
.cinema-card input, .cinema-card select {
  width: 100%;
  min-width: 0;
  border: 1px solid #bacdc6;
  border-radius: 8px;
  padding: 7px 9px;
  background: var(--surface);
  color: inherit;
  font: inherit;
}
.cinema-card input[aria-invalid="true"] { border-color: #943a33; }
.cinema-card .cinema-input-error { color: var(--issue); }
.cinema-choice {
  display: block;
  margin-top: 12px;
  background: #edf3e9;
  padding: 9px 12px;
  border-radius: 9px;
}
.cinema-option { border: 1px solid #e1e6db; border-radius: 10px; padding: 10px; }
.cinema-option details { margin-top: 8px; font-size: .875rem; }
.cinema-option summary { cursor: pointer; color: #245e46; }
@media (max-width: 560px) {
  .cinema-options { grid-template-columns: minmax(0, 1fr); }
}
.cinema-option button, .cinema-entry { margin-top: 10px; }
.cinema-entry summary { cursor: pointer; color: #245e46; }
@media (max-width: 560px) { .cinema-options, .cinema-controls { grid-template-columns: minmax(0, 1fr); } }
</style>
