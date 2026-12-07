<script setup lang="ts">
import { computed, onUnmounted, reactive, ref } from 'vue'
import { amountInCents, type CinemaCatalog, type ImportedCinemaQuote } from './cinema'
import CinemaLive from './CinemaLive.vue'
import { readCinemaPreferences } from './lifeModel'

const props = defineProps<{ catalog: CinemaCatalog; today: string }>()
const options = computed(() => props.catalog.options.filter(option => option.claim.review_due >= props.today))
const prices = reactive<Record<string, string>>({})
const quotes = reactive<Record<string, ImportedCinemaQuote>>({})
const expiration = reactive(new Set<string>())
const timeouts = new Map<string, ReturnType<typeof setTimeout>>()
const savedPreferences = readCinemaPreferences()
const budget = ref(savedPreferences?.budget ?? '')
const preference = ref<'cost' | 'frame' | 'sound'>(savedPreferences?.preference ?? 'cost')
const price = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' })
const money = (cents: number) => price.format(cents / 100)
const invalid = (value = '') => !!value.trim() && amountInCents(value) === null

function editPrice(id: string) {
  clearTimeout(timeouts.get(id))
  timeouts.delete(id)
  delete quotes[id]
  expiration.delete(id)
}

function putQuote(quote: ImportedCinemaQuote) {
  editPrice(quote.format)
  prices[quote.format] = (quote.total / 100).toFixed(2)
  quotes[quote.format] = quote
  timeouts.set(quote.format, setTimeout(
    () => expiration.add(quote.format), Math.max(0, Date.parse(quote.validUntil) - Date.now()),
  ))
}

onUnmounted(() => timeouts.forEach(timer => clearTimeout(timer)))

const conclusion = computed(() => {
  if (invalid(budget.value)) return '请输入有效的预算金额。'
  const priced = options.value.flatMap(option => {
    if (expiration.has(option.id)) return []
    const total = amountInCents(prices[option.id] ?? '')
    return total === null ? [] : [{ ...option, total }]
  })
  if (!priced.length) return '录入至少一个场次的总价后可查看建议。'
  const limit = amountInCents(budget.value)
  const affordable = priced.filter(option => limit === null || option.total <= limit)
    .sort((a, b) => a.total - b.total)
  const cheapest = affordable[0]
  if (!cheapest) return '已录入的场次均超预算。'
  const preferred = affordable.find(option => preference.value === 'frame'
    ? option.id === 'imax'
    : preference.value === 'sound' && ['dolby_cinema', 'dolby_atmos'].includes(option.id))
  const best = preferred ?? cheapest
  const cost = `${best.label} · ${money(best.total)}/人`
  const difference = best.total - cheapest.total
  const premium = difference > 0 ? `，比最低价多 ${money(difference)}/人` : ''
  if (preferred && preference.value === 'frame') return `${cost}。优先核对扩展画幅${premium}。`
  if (preferred) return `${cost}。优先核对 Dolby Atmos 音轨${premium}。`
  if (preference.value !== 'cost') return `${cost}。当前可选场次缺少偏好的影厅，先看最低价。`
  return `${cost}。这是当前可选场次的最低价。`
})
</script>

<template>
  <section class="assistant-card cinema-card" aria-label="知涟观影比较">
    <h2>知涟 · 观影比较</h2>
    <p v-if="options.length === 0">这份观影资料需要重新核验。请重新查询。</p>
    <template v-else>
      <p>可选取实时场次，也可自行填写每人的票价与交通合计。留空表示价格未知。</p>
      <p v-if="savedPreferences">已填入你启用的本机观影偏好，可按本次情况修改。</p>
      <CinemaLive :formats="options" @quote="putQuote" />
      <div class="cinema-controls">
        <label>每人预算（元）
          <input v-model="budget" inputmode="decimal" placeholder="不限" :aria-invalid="invalid(budget)">
        </label>
        <label>这次更看重
          <select v-model="preference">
            <option value="cost">省钱</option>
            <option value="frame">扩展画幅</option>
            <option value="sound">空间音效</option>
          </select>
        </label>
      </div>
      <output class="cinema-choice" aria-live="polite">{{ conclusion }}</output>
      <div class="cinema-options">
        <article v-for="option in options" :key="option.id" class="cinema-option">
          <h3>{{ option.label }}</h3>
          <p>{{ option.claim.summary }}</p>
          <label>{{ option.label }}每人总价（元）
            <input v-model="prices[option.id]" inputmode="decimal" placeholder="待填写" :aria-invalid="invalid(prices[option.id])"
              @input="editPrice(option.id)">
          </label>
          <p v-if="expiration.has(option.id)" class="cinema-input-error">场次报价已过有效期，请重新查询或填写新报价。</p>
          <p v-else-if="quotes[option.id]">{{ quotes[option.id]?.label }}</p>
          <p v-if="invalid(prices[option.id])" class="cinema-input-error">请输入非负金额，最多两位小数。</p>
          <details>
            <summary>适用条件与来源</summary>
            <p>{{ option.claim.details }}</p>
            <p>{{ option.claim.applies_when }}</p>
            <p>版本 {{ option.claim.version }} · 复核日期 {{ option.claim.review_due }}</p>
            <div class="assistant-links">
              <a v-for="source in option.claim.sources" :key="source.url" :href="source.url"
                target="_blank" rel="noopener noreferrer">{{ source.publisher }} 官方资料</a>
            </div>
          </details>
        </article>
      </div>
    </template>
  </section>
</template>

<style scoped>
.cinema-card { min-width: 0; }
.cinema-controls, .cinema-options {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin-top: 12px;
}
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
</style>
