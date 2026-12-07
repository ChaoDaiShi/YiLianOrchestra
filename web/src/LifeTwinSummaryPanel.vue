<script setup lang="ts">
import { computed, ref } from 'vue'
import { ApiError, readIdentity } from './identity'
import { dimensionState, dimensions, domainNames, type Domain, type LifeTwin } from './lifeTwin'
import { makeSummary, openSummary, sealSummary, summaryExchange, summaryMaturity, type LifeTwinSummary } from './lifeTwinSummary'
import type { SyncVersion } from './personalSync'

const props = defineProps<{ state: LifeTwin }>()
const actor = readIdentity()
const passphrase = ref('')
const selected = ref<Domain[]>([])
const current = ref<SyncVersion | null>(null)
const remote = ref<LifeTwinSummary | null>(null)
const busy = ref(false)
const confirm = ref<'publish' | 'delete' | null>(null)
const note = ref('')
const error = ref('')
const available = computed(() => {
  const now = new Date().toISOString()
  return dimensions.filter(([domain]) => dimensionState(props.state, domain, now).maturity !== 'unknown')
})
const formPreview = computed(() => makeSummary(props.state, selected.value, new Date().toISOString()))

async function run(action: () => Promise<void>) {
  busy.value = true
  note.value = ''
  error.value = ''
  try { await action() }
  catch (cause) {
    if (cause instanceof ApiError && cause.status === 409) {
      current.value = null
      remote.value = null
      error.value = '云端摘要已更新，请重新获取版本。'
    } else error.value = cause instanceof Error ? cause.message : '同步请求失败。'
  } finally { busy.value = false }
}

function inspect() {
  if (!actor?.session_id) return
  remote.value = null
  confirm.value = null
  void run(async () => {
    current.value = await summaryExchange(actor, 'GET')
    if (!current.value.envelope) {
      note.value = '账号当前没有云端生活孪生摘要。'
    } else if (passphrase.value) {
      remote.value = await openSummary(current.value.envelope, passphrase.value)
      note.value = '已在本机解密云端摘要。'
    } else note.value = '已获取云端版本。填写同步口令后可查看摘要内容。'
  })
}

function mutate() {
  const snapshot = current.value
  const target = confirm.value
  confirm.value = null
  if (!actor?.session_id || !snapshot || !target) return
  void run(async () => {
    if (target === 'delete') {
      current.value = await summaryExchange(actor, 'DELETE', { expected_revision: snapshot.revision })
      remote.value = null
      note.value = '云端摘要已删除。'
      return
    }
    const value = makeSummary(props.state, selected.value, new Date().toISOString())
    if (!value.domains.length) throw new Error('请至少选择一个有证据的维度。')
    const envelope = await sealSummary(value, passphrase.value)
    current.value = await summaryExchange(actor, 'PUT', { expected_revision: snapshot.revision, envelope })
    remote.value = value
    note.value = '已发布加密摘要。'
  })
}
</script>

<template>
  <section class="panel twin-summary-panel" aria-labelledby="twin-summary">
    <h2 id="twin-summary">加密摘要同步</h2>
    <p v-if="!actor?.session_id" class="muted">登录正式账号后，可手动选择生活维度同步摘要。</p>
    <template v-else>
      <p class="muted">发布内容仅含所选维度、成熟度、有效记录数和生成时间。云端摘要单独展示。</p>
      <label class="summary-field">同步口令 <input v-model="passphrase" :disabled="busy" type="password" autocomplete="off"></label>
      <div class="summary-actions">
        <button class="button" type="button" :disabled="busy" @click="inspect">获取云端摘要版本</button>
        <span v-if="current" class="muted">云端版本 {{ current.revision }}</span>
      </div>
      <fieldset v-if="available.length" :disabled="busy">
        <legend>选择要发布的维度</legend>
        <label v-for="[domain, title] in available" :key="domain" class="summary-check">
          <input v-model="selected" type="checkbox" :value="domain"> {{ title }}
        </label>
      </fieldset>
      <div class="summary-actions">
        <button type="button" class="button" :disabled="busy || !current || !passphrase || !formPreview.domains.length"
          @click="confirm = 'publish'">发布所选摘要</button>
        <button v-if="current?.envelope" type="button" class="button quiet" :disabled="busy" @click="confirm = 'delete'">删除云端摘要</button>
      </div>
      <div v-if="confirm" class="summary-actions">
        <p class="muted">{{ confirm === 'publish' ? '确认上传所选维度的摘要，替换当前云端版本？' : '确认撤销这份云端摘要？' }}</p>
        <button class="button" type="button" @click="mutate">确认{{ confirm === 'publish' ? '发布' : '删除' }}</button>
        <button class="button quiet" type="button" @click="confirm = null">取消</button>
      </div>
      <p v-if="remote" class="muted">云端摘要生成于 {{ new Date(remote.generated_at).toLocaleString('zh-CN') }}</p>
      <ul v-if="remote" class="summary-readback">
        <li v-for="row in remote.domains" :key="row.domain">{{ domainNames[row.domain] }} · {{ summaryMaturity[row.maturity] }} · {{ row.sample_count }} 条</li>
      </ul>
      <p v-if="error" class="notice error" role="alert">{{ error }}</p>
      <p v-else-if="note" class="muted" role="status">{{ note }}</p>
    </template>
  </section>
</template>

<style scoped>
.twin-summary-panel { display: grid; gap: 10px; padding: clamp(14px, 3vw, 23px); }
.summary-field, .summary-actions, .summary-check { display: flex; align-items: center; flex-wrap: wrap; gap: 7px; }
.summary-field input { width: min(100%, 25ch); }
.twin-summary-panel fieldset { border: 1px solid var(--border); border-radius: 7px; }
.summary-readback { padding-left: 20px; }
</style>
