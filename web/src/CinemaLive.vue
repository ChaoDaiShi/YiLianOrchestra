<script setup lang="ts">
import { computed, ref } from 'vue'
import { request } from './api'
import { readIdentity } from './identity'
import { amountInCents, showingId, type CinemaFormat, type ImportedCinemaQuote } from './cinema'

type Cinema = { cinema_id: string; name: string; city: string; address: string | null }
type Showtime = { showtime_id: string; film: string; starts_at: string; hall_name: string; format: string | null; price_minor: number | null; book_url: string | null }
type Live<T> = {
  status: 'unconfigured' | 'unavailable' | 'fresh' | 'no_matches'
  provider: string; provider_name: string; source_url: string; updated_at: string | null; fetched_at: string | null
  valid_until: string | null; items: T[]; message: string | null
}

const props = defineProps<{ formats: { id: CinemaFormat; label: string }[] }>()
const emit = defineEmits<{ quote: [ImportedCinemaQuote] }>()
const city = ref('')
const film = ref('')
const cinemaId = ref('')
const cinemas = ref<Live<Cinema> | null>(null)
const schedules = ref<Live<Showtime> | null>(null)
const selected = ref<Showtime | null>(null)
const format = ref<CinemaFormat | ''>('')
const travel = ref('')
const busy = ref(false)
const error = ref('')
const money = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' })
const dates = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'short' })
const cinema = computed(() => cinemas.value?.items.find(item => item.cinema_id === cinemaId.value))
const cinemaMap = computed(() => {
  if (!cinema.value) return ''
  return 'https://uri.amap.com/search?' + new URLSearchParams({
    keyword: cinema.value.name, city: cinema.value.city, src: 'yilian-orchestra',
  })
})
const travelMinor = computed(() => amountInCents(travel.value))

async function load(operation: () => Promise<void>) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    await operation()
  } catch (failure) {
    error.value = failure instanceof Error && failure.message ? failure.message : '实时场次查询失败。'
  } finally {
    busy.value = false
  }
}

async function findCinemas() {
  cinemas.value = null
  cinemaId.value = ''
  schedules.value = null
  selected.value = null
  await load(async () => {
    cinemas.value = await request<Live<Cinema>>('/cinema-live/cinemas?' + new URLSearchParams({ city: city.value.trim() }), readIdentity() ?? undefined)
  })
}

async function findShowtimes() {
  schedules.value = null
  selected.value = null
  await load(async () => {
    schedules.value = await request<Live<Showtime>>('/cinema-live/showtimes?' +
      new URLSearchParams({ cinema_id: cinemaId.value, film: film.value.trim() }), readIdentity() ?? undefined)
  })
}

function useShowtime(item: Showtime) {
  selected.value = item
  format.value = ''
  travel.value = ''
  error.value = ''
}

function apply() {
  const item = selected.value
  const validUntil = schedules.value?.valid_until
  const amount = travelMinor.value
  if (!item || item.price_minor === null || !validUntil || !format.value || amount === null) return
  if (Date.parse(validUntil) <= Date.now()) {
    error.value = '这份场次报价已到期，请重新查询。'
    return
  }
  const feed = schedules.value
  if (!feed || !cinemaId.value) return
  emit('quote', {
    id: showingId(feed.provider, cinemaId.value, item.showtime_id, item.starts_at),
    format: format.value, label: item.film + ' · ' + (cinema.value?.name ?? '') + ' · ' + dates.format(new Date(item.starts_at)),
    hall: item.hall_name, providerFormat: item.format, quoteSource: feed.provider_name,
    total: item.price_minor + amount, validUntil,
  })
  selected.value = null
}
</script>

<template>
  <details class="cinema-live">
    <summary>查询真实影院和场次</summary>
    <form class="live-fields" @submit.prevent="findCinemas">
      <label>城市<input v-model.trim="city" maxlength="40" required></label>
      <button type="submit" :disabled="busy">查影院</button>
    </form>
    <p v-if="cinemas?.message" role="status">{{ cinemas.message }}</p>
    <p v-if="cinemas?.status === 'unconfigured'" class="live-context">
      实时影院和场次不可用。请由服务管理员配置 YINGLEXING_APP_ID 和 YINGLEXING_APP_SECRET。
    </p>
    <p v-if="cinemas?.status === 'no_matches'" role="status">票务平台未返回该城市的影院。</p>
    <form v-if="cinemas?.items.length" class="live-fields" @submit.prevent="findShowtimes">
      <label>影院
        <select v-model="cinemaId" required @change="schedules = null; selected = null">
          <option value="" disabled>选择影院</option>
          <option v-for="item in cinemas.items" :key="item.cinema_id" :value="item.cinema_id">{{ item.name }}</option>
        </select>
      </label>
      <label>影片（选填）<input v-model="film" maxlength="100" placeholder="全部影片"></label>
      <button type="submit" :disabled="busy || !cinemaId">查场次</button>
    </form>
    <p v-if="cinema?.address" class="live-context">{{ cinema.address }}
      <a :href="cinemaMap" target="_blank" rel="noopener noreferrer">在地图查看</a>
    </p>
    <p v-if="schedules?.message" role="status">{{ schedules.message }}</p>
    <p v-if="schedules?.status === 'no_matches'" role="status">票务平台未返回符合条件的场次。</p>
    <p v-if="schedules?.items.length" class="live-context">
      <a :href="schedules.source_url" target="_blank" rel="noopener noreferrer">{{ schedules.provider_name }}场次来源</a>
      <span v-if="schedules.updated_at"> · 更新于 {{ dates.format(new Date(schedules.updated_at)) }}</span>
      <span v-if="schedules.valid_until"> · 有效至 {{ dates.format(new Date(schedules.valid_until)) }}</span>
    </p>
    <ul v-if="schedules?.items.length" class="live-results">
      <li v-for="item in schedules.items" :key="item.showtime_id">
        <strong>{{ item.film }}</strong><span>{{ dates.format(new Date(item.starts_at)) }} · {{ item.hall_name }}</span>
        <span>{{ item.format || '放映配置待核对' }} · {{ item.price_minor === null ? '票价待核对' : money.format(item.price_minor / 100) }}</span>
        <button v-if="item.price_minor !== null" type="button" @click="useShowtime(item)">加入比较</button>
        <a v-if="item.book_url" :href="item.book_url" target="_blank" rel="noopener noreferrer">在票务平台核对</a>
      </li>
    </ul>
    <form v-if="selected" class="live-fields" @submit.prevent="apply">
      <label>为「{{ selected.film }}」核对影厅类型
        <select v-model="format" required>
          <option value="" disabled>确认类型</option>
          <option v-for="item in props.formats" :key="item.id" :value="item.id">{{ item.label }}</option>
        </select>
      </label>
      <label>每人交通费（元）<input v-model="travel" inputmode="decimal" placeholder="免费可填 0" required></label>
      <button type="submit" :disabled="!format || travelMinor === null">使用此场次</button>
    </form>
    <p v-if="error" class="live-error" role="alert">{{ error }}</p>
  </details>
</template>

<style scoped>
.cinema-live { margin-top: 12px; border: 1px solid var(--border); border-radius: 8px; padding: 8px 10px; }
.cinema-live summary { color: var(--accent-strong); cursor: pointer; }
.cinema-live button {
  border: 1px solid #bacdc6; border-radius: 8px; padding: 7px 9px; color: var(--accent-strong);
  background: var(--accent-light); font: inherit; cursor: pointer;
}
.cinema-live button:disabled { opacity: .55; cursor: default; }
.live-fields { display: flex; flex-wrap: wrap; align-items: end; gap: 8px; margin-top: 8px; }
.live-fields label { flex: 1 1 140px; min-width: 0; display: grid; gap: 3px; }
.live-fields input, .live-fields select { width: 100%; min-width: 0; max-width: 100%; }
.live-results { list-style: none; display: grid; gap: 6px; padding: 0; margin-top: 8px; }
.live-results li { display: grid; gap: 2px; padding: 8px 0; border-top: 1px solid var(--border); font-size: .875rem; }
.live-results button { justify-self: start; }
.live-context { overflow-wrap: anywhere; }
.cinema-live .live-error { color: var(--issue); }
</style>
