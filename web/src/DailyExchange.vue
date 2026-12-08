<script setup lang="ts">
import { ref } from 'vue'
import { readDailyExchange, type DailyExchangeRow } from './dailyExchange'

const emit = defineEmits<{ saved:[rows:DailyExchangeRow[]]; close:[] }>()
const rows = ref<DailyExchangeRow[]>([])
const selected = ref<string[]>([])
const error = ref('')
async function read(event: Event) {
  const element = event.target as HTMLInputElement
  const file = element.files?.[0]
  if (!file) return
  rows.value = []; selected.value = []; error.value = ''
  try {
    if (file.size > 6 * 1024 * 1024) throw new Error('单次事务导入限 6 MB。')
    rows.value = readDailyExchange(await file.text())
    if (!rows.value.length) error.value = '该文件中没有已确认事务。'
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '无法读取此文件。' }
  element.value = ''
}
</script>

<template>
  <section class="panel daily-exchange" aria-label="导入事务">
    <header><h2>导入本机事务</h2><button class="button" type="button" @click="emit('close')">关闭</button></header>
    <p>选择要保存到此浏览器的任务和日程。通知原文、应用授权和个人习惯留在 Android。</p>
    <label>Android 事务文件 <input type="file" accept=".json,application/json" @change="read"></label>
    <p v-if="error" role="alert">{{error}}</p>
    <template v-if="rows.length">
      <fieldset>
        <legend>选择这次要读取的事务</legend>
        <label v-for="row in rows" :key="row.id">
          <input v-model="selected" type="checkbox" :value="row.id">
          <span>{{row.title}} · {{row.type==='task'?'任务':'日程'}}<template v-if="row.start_at"> · {{new Date(row.start_at).toLocaleString()}}</template></span>
        </label>
      </fieldset>
      <button type="button" class="button primary" :disabled="!selected.length" @click="emit('saved',rows.filter(row=>selected.includes(row.id)))">确认导入所选事务</button>
    </template>
  </section>
</template>

<style scoped>
.daily-exchange{width:100%;padding:16px;margin-block:12px;display:grid;gap:10px}.daily-exchange header{display:flex;justify-content:space-between;align-items:center;gap:12px}.daily-exchange h2,.daily-exchange p{margin:0}.daily-exchange fieldset{min-width:0;max-height:22rem;overflow:auto;border:1px solid var(--border);border-radius:8px}.daily-exchange fieldset label{display:flex;align-items:flex-start;gap:8px;padding:6px}.daily-exchange>button{justify-self:start}
</style>
