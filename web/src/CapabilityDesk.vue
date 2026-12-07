<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, request } from './api'
import { readIdentity } from './identity'

type Availability = 'available' | 'unconfigured' | 'unavailable'
type Source = { id: string; label: string }
type FieldSchema = { type?: string | string[]; description?: string }
type Tool = {
  name: string; title: string | null; description: string | null
  input_schema: { properties?: Record<string, FieldSchema>; required?: string[] }
}
type Receipt = { tool: string; server_name: string | null; protocol_version: string; observed_at: string; mcp_request_id: string }
type Reading = {
  status: Availability | 'tool_error'; message?: string; source?: Source; receipt?: Receipt
  result?: { structured_content: unknown; content: { type: string; text?: string }[] }
}

const emit = defineEmits<{ back: []; account: [] }>()
const catalog = '/capability-hub/sources'
const signedIn = ref(Boolean(readIdentity()))
const sources = ref<Source[]>([])
const sourceId = ref('')
const tools = ref<Tool[]>([])
const toolName = ref('')
const argumentsText = ref('{}')
const reviewed = ref<Record<string, unknown> | null>(null)
const reading = ref<Reading | null>(null)
const busy = ref<'sources' | 'tools' | 'call' | null>(null)
const catalogMessage = ref('')
const toolMessage = ref('')
const error = ref('')
const source = computed(() => sources.value.find(item => item.id === sourceId.value))
const tool = computed(() => tools.value.find(item => item.name === toolName.value))
const fields = computed(() => Object.entries(tool.value?.input_schema.properties ?? {}))
const sourcePath = computed(() => `${catalog}/${encodeURIComponent(sourceId.value)}`)
const dateTime = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'long' })

function statusMessage(status: Availability, message?: string) {
  return message || (status === 'unconfigured' ? '该来源尚未配置可用授权。' : '暂时无法读取所选来源。')
}

function describeField(schema: FieldSchema) {
  return Array.isArray(schema.type) ? schema.type.join(' / ') : schema.type
}

function resetTool() {
  argumentsText.value = '{}'
  reviewed.value = null
  reading.value = null
  error.value = ''
}

function resetSource() {
  tools.value = []
  toolName.value = ''
  toolMessage.value = ''
  resetTool()
}

async function work(phase: NonNullable<typeof busy.value>, action: (actor: NonNullable<ReturnType<typeof readIdentity>>) => Promise<void>) {
  const actor = readIdentity()
  signedIn.value = Boolean(actor)
  if (!actor || busy.value) return
  busy.value = phase
  error.value = ''
  try {
    await action(actor)
  } catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) signedIn.value = false
    error.value = failure instanceof Error && failure.message ? failure.message : '请求未完成，请重试。'
  } finally {
    busy.value = null
  }
}

function loadSources() {
  return work('sources', async actor => {
    resetSource()
    sourceId.value = ''
    sources.value = []
    catalogMessage.value = ''
    const result = await request<{ status: Availability; sources: Source[] }>(catalog, actor)
    sources.value = result.sources
    if (result.status === 'unconfigured') catalogMessage.value = 'MCP 来源不可用。请由服务管理员配置 ORCHESTRA_MCP_SOURCES_FILE 并授权当前账号。'
    else if (result.status === 'unavailable') catalogMessage.value = 'MCP 来源目录暂不可用。'
    else if (!sources.value.length) catalogMessage.value = '当前账号没有可用的 MCP 来源。'
  })
}

function loadTools() {
  resetSource()
  if (!sourceId.value) return
  return work('tools', async actor => {
    const result = await request<{ status: Availability; tools?: Tool[]; message?: string }>(sourcePath.value + '/tools', actor)
    tools.value = result.tools ?? []
    if (result.status !== 'available') toolMessage.value = statusMessage(result.status, result.message)
    else if (!tools.value.length) toolMessage.value = '此来源当前没有可用的只读工具。'
  })
}

function reviewCall() {
  reviewed.value = null
  error.value = ''
  reading.value = null
  try {
    const result: unknown = JSON.parse(argumentsText.value)
    if (typeof result !== 'object' || !result || Array.isArray(result)) throw new Error()
    reviewed.value = result as Record<string, unknown>
  } catch {
    error.value = '参数必须是有效的 JSON 对象。'
  }
}

function runTool() {
  const args = reviewed.value
  const selected = tool.value
  if (!args || !selected) return
  return work('call', async actor => {
    reviewed.value = null
    reading.value = await request<Reading>(sourcePath.value + '/calls', actor, { tool: selected.name, arguments: args })
  })
}

onMounted(loadSources)
</script>

<template>
  <main class="capability">
    <header class="capability-header">
      <h1>能力枢纽</h1>
      <button class="button" type="button" @click="emit('back')">返回助手</button>
    </header>

    <section v-if="!signedIn" class="panel capability-panel" aria-label="账号">
      <p>登录后可查看账号获准使用的只读来源。</p>
      <button class="button primary" type="button" @click="emit('account')">前往账号</button>
    </section>

    <div v-else class="capability-grid">
      <aside class="panel capability-panel" aria-label="来源与工具" :aria-busy="busy === 'sources' || busy === 'tools'">
        <div class="capability-section-title">
          <h2>来源与工具</h2>
          <button class="button" type="button" :disabled="!!busy" @click="loadSources">刷新来源</button>
        </div>
        <p v-if="busy === 'sources'" role="status">正在读取来源…</p>
        <p v-if="catalogMessage" class="capability-note" role="status">{{ catalogMessage }}</p>
        <label v-if="sources.length" class="capability-label">来源
          <select v-model="sourceId" :disabled="!!busy" @change="loadTools">
            <option value="">选择来源</option>
            <option v-for="item in sources" :key="item.id" :value="item.id">{{ item.label }}</option>
          </select>
        </label>
        <p v-if="busy === 'tools'" role="status">正在读取只读工具…</p>
        <p v-if="toolMessage" class="capability-note" role="status">{{ toolMessage }}</p>
        <label v-if="tools.length" class="capability-label">只读工具
          <select v-model="toolName" :disabled="!!busy" @change="resetTool">
            <option value="">选择工具</option>
            <option v-for="item in tools" :key="item.name" :value="item.name">{{ item.title || item.name }}</option>
          </select>
        </label>
      </aside>

      <div class="capability-stack">
        <p v-if="error" class="capability-note capability-error" role="alert">{{ error }}</p>
        <section v-if="tool" class="panel capability-panel" aria-label="调用设置">
          <h2>{{ tool.title || tool.name }}</h2>
          <p v-if="tool.description">{{ tool.description }}</p>
          <dl v-if="fields.length" class="capability-fields" aria-label="参数定义">
            <div v-for="[name, schema] in fields" :key="name">
              <dt><code>{{ name }}</code><span v-if="tool.input_schema.required?.includes(name)">必填</span></dt>
              <dd>{{ [describeField(schema), schema.description].filter(Boolean).join(' · ') }}</dd>
            </div>
          </dl>
          <details>
            <summary>完整参数定义</summary>
            <pre>{{ JSON.stringify(tool.input_schema, null, 2) }}</pre>
          </details>
          <form class="capability-form" @submit.prevent="reviewCall">
            <label class="capability-label">调用参数（JSON）
              <textarea v-model="argumentsText" rows="5" spellcheck="false" :disabled="busy === 'call'" @input="reviewed = null" />
            </label>
            <button class="button" type="submit" :disabled="!!busy">核对参数</button>
          </form>
          <div v-if="reviewed" class="capability-review">
            <p>将以下参数发送给「{{ source?.label }}」的只读工具 <code>{{ tool.name }}</code>。</p>
            <pre>{{ JSON.stringify(reviewed, null, 2) }}</pre>
            <button class="button primary" type="button" :disabled="!!busy" @click="runTool">确认调用</button>
          </div>
          <p v-if="busy === 'call'" role="status">正在等待所选来源返回结果…</p>
        </section>
        <section v-if="reading" class="panel capability-panel" aria-label="调用结果">
          <h2 v-if="reading.status === 'available'" role="status">读取完成</h2>
          <h2 v-else-if="reading.status === 'tool_error'" role="status">来源返回工具错误</h2>
          <h2 v-else role="status">本次读取不可用</h2>
          <p v-if="reading.status === 'unavailable' || reading.status === 'unconfigured'" class="capability-note capability-error">
            {{ statusMessage(reading.status, reading.message) }}
          </p>
          <dl v-if="reading.receipt" class="capability-receipt">
            <div><dt>来源</dt><dd>{{ reading.source?.label }}<span v-if="reading.receipt.server_name"> · {{ reading.receipt.server_name }}</span></dd></div>
            <div><dt>响应时间</dt><dd><time :datetime="reading.receipt.observed_at">{{ dateTime.format(new Date(reading.receipt.observed_at)) }}</time></dd></div>
            <div><dt>工具</dt><dd><code>{{ reading.receipt.tool }}</code></dd></div>
            <div><dt>MCP 请求 ID</dt><dd><code>{{ reading.receipt.mcp_request_id }}</code></dd></div>
          </dl>
          <template v-if="reading.result">
            <pre v-if="reading.result.structured_content != null">{{ JSON.stringify(reading.result.structured_content, null, 2) }}</pre>
            <template v-else>
              <pre v-for="(item, index) in reading.result.content" :key="index">{{ item.text ?? JSON.stringify(item, null, 2) }}</pre>
              <p v-if="!reading.result.content.length">来源未返回内容。</p>
            </template>
            <details v-if="reading.result.structured_content != null && reading.result.content.length">
              <summary>原始内容</summary>
              <pre v-for="(item, index) in reading.result.content" :key="index">{{ item.text ?? JSON.stringify(item, null, 2) }}</pre>
            </details>
          </template>
        </section>
      </div>
    </div>
  </main>
</template>

<style scoped>
.capability { max-width: 1100px; margin-inline: auto; padding: 24px clamp(12px, 4vw, 36px) 48px; }
.capability-header, .capability-section-title { display: flex; gap: 12px; align-items: center; justify-content: space-between; flex-wrap: wrap; }
.capability-header { margin-bottom: 18px; }
.capability-grid { display: grid; grid-template-columns: minmax(220px, 300px) minmax(0, 1fr); gap: 16px; align-items: start; }
.capability-stack, .capability-panel, .capability-form { display: grid; gap: 12px; min-width: 0; }
.capability-panel { padding: 18px; }
.capability-panel h2 { font-size: 1.12rem; }
.capability-label { display: grid; gap: 5px; color: var(--muted); font-size: .9rem; font-weight: 600; }
select, textarea { width: 100%; min-width: 0; padding: 9px 10px; border: 1px solid var(--border); border-radius: 8px; color: var(--ink); background: var(--surface); font: inherit; }
textarea { resize: vertical; }
textarea, pre, code { font-family: ui-monospace, Consolas, monospace; }
.capability-form > button, .capability-panel > .button { justify-self: start; }
pre, .capability-note, .capability-review { border-radius: 8px; background: var(--surface-soft); padding: 10px 12px; }
pre { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; font-size: .85rem; }
.capability-review { display: grid; justify-items: start; gap: 8px; }
.capability-review pre { width: 100%; background: var(--surface); }
.capability-error { color: var(--issue); background: #fcefeb; }
.capability-fields, .capability-receipt { display: grid; gap: 8px; margin: 0; }
.capability-fields div, .capability-receipt div { padding: 8px 0; border-bottom: 1px solid var(--border); }
.capability-fields dt, .capability-receipt dt { color: var(--muted); font-size: .82rem; }
.capability-fields dt span { margin-inline-start: 8px; }
dd { margin: 2px 0 0; overflow-wrap: anywhere; }
summary { color: var(--accent-strong); cursor: pointer; }
details pre { margin-top: 8px; }
@media (max-width: 720px) { .capability-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
