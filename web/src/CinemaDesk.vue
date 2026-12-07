<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { request } from './api'
import CinemaDecision from './CinemaDecision.vue'
import type { CinemaCatalog } from './cinema'

const emit = defineEmits<{ back: [] }>()
const catalog = ref<CinemaCatalog | null>(null)
const today = ref('')
const error = ref('')

async function load() {
  error.value = ''
  try {
    today.value = new Date().toISOString().slice(0, 10)
    catalog.value = await request<CinemaCatalog>('/lifeatlas/cinema')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '无法读取知涟观影资料。'
  }
}

onMounted(load)
</script>

<template>
  <main class="workspace cinema-desk">
    <header class="workspace-header">
      <h1>观影比较</h1>
      <button class="button" type="button" @click="emit('back')">返回</button>
    </header>
    <CinemaDecision v-if="catalog" :catalog="catalog" :today="today" />
    <div v-else-if="error" class="notice error" role="alert">
      <p>{{ error }}</p>
      <button class="button" type="button" @click="load">重新获取资料</button>
    </div>
    <p v-else class="muted" role="status">正在获取知涟观影资料。</p>
  </main>
</template>

<style scoped>
.cinema-desk { max-width: 900px; }
</style>
