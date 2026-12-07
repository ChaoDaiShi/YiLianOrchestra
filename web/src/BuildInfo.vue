<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { version } from '../package.json'
import { request } from './api'

type Build = { commit_sha: string | null; environment: string; version: string }
const emit = defineEmits<{ back: [] }>()
const commit = import.meta.env.VITE_BUILD_SHA
const environment = import.meta.env.VITE_APP_ENV || import.meta.env.MODE
const service = ref<Build>()
const error = ref('')

onMounted(async () => {
  try { service.value = await request<Build>('/build-info') }
  catch { error.value = '暂时无法读取服务端构建信息。' }
})
</script>

<template>
  <main class="workspace">
    <header class="workspace-header">
      <h1>关于忆涟·万象序</h1>
      <button type="button" class="button" @click="emit('back')">返回助手</button>
    </header>
    <section class="panel rail-panel">
      <h2>Web 构建</h2>
      <dl class="fields">
        <dt>版本</dt><dd>{{ version }}</dd>
        <dt>环境</dt><dd>{{ environment }}</dd>
        <dt>提交 SHA</dt><dd><code>{{ commit || '构建时未记录' }}</code></dd>
      </dl>
    </section>
    <section class="panel rail-panel">
      <h2>服务端构建</h2>
      <p v-if="error" role="alert">{{ error }}</p>
      <dl v-else-if="service" class="fields">
        <dt>版本</dt><dd>{{ service.version }}</dd>
        <dt>环境</dt><dd>{{ service.environment }}</dd>
        <dt>提交 SHA</dt><dd><code>{{ service.commit_sha || '构建时未记录' }}</code></dd>
      </dl>
      <p v-else role="status">正在读取服务端构建信息。</p>
    </section>
  </main>
</template>
