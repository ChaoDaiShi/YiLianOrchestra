<script setup lang="ts">
import { computed, ref } from 'vue'
import { ApiError, readIdentity } from './identity'
import type { LifeModel } from './lifeModel'
import { compareModels, mergeModels, openModel, sealModel, syncExchange, type ModelChoice, type SyncVersion } from './personalSync'

const props = defineProps<{ model: LifeModel }>()
const emit = defineEmits<{ apply: [model: LifeModel] }>()
const identity = readIdentity()
const passphrase = ref('')
const version = ref<SyncVersion | null>(null)
const inspected = ref('')
const local = ref<LifeModel | null>(null)
const remote = ref<LifeModel | null>(null)
const choices = ref<Record<string, ModelChoice>>({})
const cinema = ref<ModelChoice>()
const policy = ref<'merge' | ModelChoice>('merge')
const busy = ref(false)
const note = ref('')
const error = ref('')
const review = computed(() => local.value && remote.value ? compareModels(local.value, remote.value) : null)
const ready = computed(() => local.value !== null && (
  !remote.value || policy.value !== 'merge' || (
    review.value!.differences.every(item => choices.value[item.id]) && (!review.value!.cinemaDiffers || cinema.value)
  )))

function clearReview() {
  local.value = null
  remote.value = null
  inspected.value = ''
  choices.value = {}
  cinema.value = undefined
}

async function work(operation: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  note.value = ''
  error.value = ''
  try { await operation() }
  catch (cause) {
    if (cause instanceof ApiError && cause.status === 409) {
      clearReview()
      version.value = null
      error.value = '云端版本已变化。本机记录已保留，请重新读取并核对。'
    } else error.value = cause instanceof Error ? cause.message : '同步请求失败。'
  } finally { busy.value = false }
}

async function inspect() {
  if (!identity?.session_id || passphrase.value.length < 12) return
  await work(async () => {
    clearReview()
    version.value = await syncExchange(identity, 'GET')
    remote.value = version.value.envelope ? await openModel(version.value.envelope, passphrase.value) : null
    inspected.value = JSON.stringify(props.model)
    local.value = JSON.parse(inspected.value) as LifeModel
    policy.value = remote.value ? 'merge' : 'local'
  })
}

async function synchronize() {
  if (!identity?.session_id || !version.value || !local.value || !ready.value) return
  await work(async () => {
    if (JSON.stringify(props.model) !== inspected.value) {
      clearReview()
      throw new Error('本机记录已改动，请重新核对后同步。')
    }
    const original = inspected.value
    const destination = !remote.value || policy.value === 'local' ? local.value!
      : policy.value === 'remote' ? remote.value : mergeModels(local.value!, remote.value, choices.value, cinema.value)
    const encrypted = await sealModel(destination, passphrase.value)
    if (JSON.stringify(props.model) !== original) {
      clearReview()
      throw new Error('本机记录已改动，请重新核对。')
    }
    version.value = await syncExchange(identity, 'PUT', { expected_revision: version.value!.revision, envelope: encrypted })
    const unchanged = JSON.stringify(props.model) === original
    if (unchanged) emit('apply', destination)
    note.value = unchanged ? '已同步核对后的个人模型。' : '密文已保存，本机有更新的编辑，请重新核对。'
    passphrase.value = ''
    clearReview()
  })
}

async function removeRemote() {
  if (!identity?.session_id || !confirm('删除云端保存的加密快照？本机记录依然可用。')) return
  await work(async () => {
    const current = await syncExchange(identity, 'GET')
    if (current.envelope) version.value = await syncExchange(identity, 'DELETE', { expected_revision: current.revision })
    else version.value = current
    clearReview()
    passphrase.value = ''
    note.value = '云端没有加密快照。'
  })
}
</script>

<template>
  <section class="panel rail-panel personal-sync" aria-labelledby="sync-title">
    <h2 id="sync-title">加密同步</h2>
    <p v-if="!identity?.session_id" class="muted">登录正式账号后可手动同步个人模型。</p>
    <template v-else>
      <p class="muted">同步范围为此账号的个人模型记录与影院偏好。在本机使用同步口令加密后上传。</p>
      <form class="fields" @submit.prevent="inspect">
        <label for="model-sync-code">同步口令</label>
        <input id="model-sync-code" v-model="passphrase" type="password" autocomplete="off" minlength="12"
          maxlength="256" @input="clearReview" required>
        <div class="sync-actions">
          <button class="button" :disabled="busy || passphrase.length < 12">读取并核对</button>
          <button class="button" type="button" :disabled="busy" @click="removeRemote">删除云端快照</button>
        </div>
      </form>
      <template v-if="local && version">
        <p v-if="!remote" class="muted">当前没有云端快照，可上传本机模型。</p>
        <template v-else>
          <p>本机 {{ local.records.length }} 条，云端第 {{ version.revision }} 版 {{ remote.records.length }} 条。</p>
          <label for="model-sync-policy">这次同步采用的版本</label>
          <select id="model-sync-policy" v-model="policy" class="sync-choice">
            <option value="merge">合并两端，并逐项处理冲突</option>
            <option value="local">以本机整份模型为准</option>
            <option value="remote">以云端整份模型为准</option>
          </select>
          <div v-if="policy === 'merge' && review" class="sync-review">
            <p class="muted">各端独有的记录都会保留。本机独有 {{ review.localOnly }} 条，云端独有 {{ review.remoteOnly }} 条。</p>
            <label v-for="item in review.differences" :key="item.id">
              <span>记录冲突 · {{ item.local.kind }}</span>
              <select v-model="choices[item.id]" class="sync-choice">
                <option :value="undefined" disabled>请选择</option>
                <option value="local">本机 · {{ item.local.content }}（{{ item.local.active ? '启用' : '停用' }}）</option>
                <option value="remote">云端 · {{ item.remote.content }}（{{ item.remote.active ? '启用' : '停用' }}）</option>
              </select>
            </label>
            <label v-if="review.cinemaDiffers">
              <span>影院偏好</span>
              <select v-model="cinema" class="sync-choice">
                <option :value="undefined" disabled>请选择</option>
                <option value="local">本机偏好</option>
                <option value="remote">云端偏好</option>
              </select>
            </label>
          </div>
        </template>
        <button type="button" class="button primary" :disabled="busy || !ready" @click="synchronize">同步核对后的版本</button>
      </template>
      <p v-if="error" class="notice error" role="alert">{{ error }}</p>
      <p v-if="note" class="muted" role="status">{{ note }}</p>
    </template>
  </section>
</template>

<style scoped>
.personal-sync{display:grid;gap:10px;margin-top:16px}
.sync-actions{display:flex;flex-wrap:wrap;gap:8px}
.sync-review{display:grid;gap:8px;min-width:0}
.sync-choice{display:block;width:100%;min-width:0;max-width:100%;padding:8px 10px;border:1px solid var(--border);border-radius:8px;font:inherit}
</style>
