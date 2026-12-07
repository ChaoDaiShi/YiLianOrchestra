<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { authorizedFetch, readIdentity } from './identity'
import { readMicroRipple, saveMicroRipple, submitSocialFeedback, type Feedback } from './microRipple'

const emit = defineEmits<{ back: []; microripple: [] }>()
defineProps<{ twinBack?: boolean }>()
const styles = { clear_firm: '清晰坚定', collaborative: '协作沟通' } as const
type Suggestions = {
  original: string
  status: 'available' | 'unavailable'
  suggestions: { style: keyof typeof styles; text: string }[]
  message: string | null
}

const enabledKey = 'yilian-socialmirror-enabled'
const goalKey = 'yilian-socialmirror-goal'
const enabled = ref(localStorage.getItem(enabledKey) === 'true')
const goal = ref(localStorage.getItem(goalKey) ?? '')
const draft = ref('')
const consent = ref(false)
const pending = ref(false)
const result = ref<Suggestions | null>(null)
const error = ref('')
const clipboardStatus = ref('')
const feedbackOpen = ref(false)
const feedbackGoal = ref('')
const feedbackStatus = ref('')
const feedbackSaved = ref(false)
const feedbackGoals = ref<{ id: string; title: string }[]>([])
let feedbackResponse = ''
let feedbackActor: string | null = null
const canGenerate = computed(() => enabled.value && consent.value && !!goal.value.trim() && !!draft.value.trim() && !pending.value)

function resetFeedback() {
  feedbackOpen.value = false
  feedbackGoal.value = ''
  feedbackStatus.value = ''
  feedbackSaved.value = false
  feedbackGoals.value = []
  feedbackResponse = ''
}

function clearResult() {
  consent.value = false
  result.value = null
  error.value = ''
  clipboardStatus.value = ''
  resetFeedback()
}

watch(enabled, value => {
  localStorage.setItem(enabledKey, String(value))
  clearResult()
})
watch(goal, value => {
  localStorage.setItem(goalKey, value)
  clearResult()
})
watch(draft, clearResult)

async function generate() {
  if (!canGenerate.value) return
  const requestBody = { goal: goal.value, draft: draft.value, consent: true }
  const actor = readIdentity()
  pending.value = true
  consent.value = false
  result.value = null
  error.value = ''
  clipboardStatus.value = ''
  resetFeedback()
  try {
    const response = await authorizedFetch('/socialmirror/suggestions', {
      method: 'POST',
      cache: 'no-store',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(requestBody),
    }, actor)
    if (!response.ok) {
      const failure = await response.json().catch(() => null)
      throw new Error(typeof failure?.detail === 'string' ? failure.detail : '暂时无法生成建议。你仍可编辑或复制原文。')
    }
    const answer: Suggestions = await response.json()
    if (enabled.value && goal.value === requestBody.goal && draft.value === requestBody.draft) {
      result.value = answer
      if (answer.status === 'available' && answer.suggestions.length) {
        feedbackResponse = crypto.randomUUID()
        feedbackActor = actor?.user_id ?? null
      }
    }
  } catch (cause) {
    if (enabled.value) {
      error.value = cause instanceof Error && cause.message ? cause.message : '暂时无法生成建议。你仍可编辑或复制原文。'
    }
  } finally {
    pending.value = false
  }
}

function openFeedback() {
  feedbackOpen.value = true
  const actor = readIdentity()?.user_id ?? null
  if (actor !== feedbackActor) {
    feedbackStatus.value = '账号已切换，请在当前账号下重新完成本次表达辅助。'
    return
  }
  feedbackGoals.value = readMicroRipple(localStorage, actor).goals.filter(item =>
    !item.paused && item.sources.includes('social_feedback')).map(({ id, title }) => ({ id, title }))
}

function saveFeedback(value: Feedback) {
  const actor = readIdentity()?.user_id ?? null
  if (!feedbackGoal.value || !feedbackResponse || feedbackSaved.value || actor !== feedbackActor) return
  try {
    const model = readMicroRipple(localStorage, actor)
    if (!submitSocialFeedback(model, feedbackGoal.value, feedbackResponse, value)) {
      feedbackStatus.value = '本次反馈没有新增记录。请检查微涟目标是否仍可登记。'
      return
    }
    saveMicroRipple(localStorage, actor, model)
    feedbackSaved.value = true
    feedbackStatus.value = '本次反馈已记到微涟。'
  } catch (failure) {
    feedbackStatus.value = failure instanceof Error && failure.message ? failure.message : '未能保存本机反馈。'
  }
}

async function copy(text: string, label: string) {
  clipboardStatus.value = ''
  try {
    await navigator.clipboard.writeText(text)
    clipboardStatus.value = `已复制${label}`
  } catch {
    clipboardStatus.value = '未能写入剪贴板，可选中文本手动复制。'
  }
}
</script>

<template>
  <div class="mirror-shell">
    <header class="mirror-header">
      <div class="mirror-bar">
        <p>忆涟·万象序</p>
        <button class="button" type="button" @click="emit('back')">{{ twinBack ? '返回生活孪生' : '返回助手' }}</button>
      </div>
    </header>
    <main class="mirror-main">
      <div class="mirror-title">
        <h1>言涟表达辅助</h1>
        <label class="mirror-switch"><input v-model="enabled" type="checkbox" role="switch">启用表达辅助</label>
      </div>
      <p v-if="!enabled" class="mirror-off">设置你自己想改善的表达目标，按需要打开这项功能。</p>
      <div v-else class="mirror-workspace">
        <form class="panel mirror-editor" autocomplete="off" aria-label="表达建议表单" @submit.prevent="generate">
          <label for="mirror-goal">我的改善目标</label>
          <input id="mirror-goal" v-model="goal" maxlength="160" :disabled="pending">
          <p class="mirror-hint">启用状态和改善目标保存在当前浏览器。</p>
          <label for="mirror-draft">本次草稿</label>
          <textarea id="mirror-draft" v-model="draft" rows="7" maxlength="1500" placeholder="输入你正在斟酌的表达" :disabled="pending" />
          <p class="mirror-hint">草稿留在当前页面。勾选并生成时，本次草稿和目标会发送给 DeepSeek 获取改写建议。</p>

          <label class="mirror-consent" for="mirror-consent">
            <input id="mirror-consent" v-model="consent" type="checkbox" :disabled="pending">
            本次同意将草稿和目标发送给 DeepSeek
          </label>
          <div class="mirror-actions">
            <button class="button primary" type="submit" :disabled="!canGenerate">{{ pending ? '正在生成…' : '生成表达建议' }}</button>
            <button class="button" type="button" :disabled="!draft.trim()" @click="copy(draft, '原文')">复制原文</button>
          </div>
          <p v-if="error" class="mirror-error" role="alert">{{ error }}</p>
          <p v-if="clipboardStatus" class="mirror-hint" role="status">{{ clipboardStatus }}</p>
        </form>

        <section v-if="result" class="panel mirror-options" aria-label="可选表述" aria-live="polite">
          <h2>可选表述</h2>
          <p v-if="result.message" class="mirror-hint">{{ result.message }}</p>
          <div class="mirror-option">
            <h3>保留原文</h3>
            <p>{{ result.original }}</p>
          </div>
          <div v-for="suggestion in result.suggestions" :key="suggestion.style" class="mirror-option">
            <h3>{{ styles[suggestion.style] }}</h3>
            <p>{{ suggestion.text }}</p>
            <button class="button" type="button" @click="copy(suggestion.text, styles[suggestion.style] + '版')">复制{{ styles[suggestion.style] }}版</button>
          </div>
          <div v-if="result.status === 'available' && result.suggestions.length" class="mirror-feedback">
            <button v-if="!feedbackOpen" class="button" type="button" @click="openFeedback">记录本次效果到微涟</button>
            <template v-else-if="!feedbackSaved">
              <template v-if="feedbackGoals.length">
                <label for="mirror-feedback-goal">选择微涟目标</label>
                <select id="mirror-feedback-goal" v-model="feedbackGoal">
                  <option value="">选择目标</option>
                  <option v-for="item in feedbackGoals" :key="item.id" :value="item.id">{{ item.title }}</option>
                </select>
                <p class="mirror-hint">仅记录你选择的反馈和时间。</p>
                <div class="mirror-actions">
                  <button class="button" type="button" :disabled="!feedbackGoal" @click="saveFeedback('helpful')">这次有帮助</button>
                  <button class="button" type="button" :disabled="!feedbackGoal" @click="saveFeedback('not_helpful')">这次没有帮助</button>
                </div>
              </template>
              <template v-else-if="!feedbackStatus">
                <p class="mirror-hint">没有启用言涟反馈的微涟目标。</p>
                <button class="button" type="button" @click="emit('microripple')">打开微涟</button>
              </template>
            </template>
            <p v-if="feedbackStatus" class="mirror-hint" role="status">{{ feedbackStatus }}</p>
          </div>
        </section>
      </div>
    </main>
  </div>
</template>

<style scoped>
.mirror-header { background: var(--surface); border-bottom: 1px solid var(--border); }
.mirror-bar, .mirror-main { max-width: 1060px; margin-inline: auto; padding-inline: clamp(16px, 4vw, 40px); }
.mirror-bar { min-height: 62px; display: flex; align-items: center; justify-content: space-between; gap: 12px; font-weight: 700; }
.mirror-main { padding-block: 28px 55px; }
.mirror-title { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.mirror-switch, .mirror-consent { display: flex; align-items: center; gap: 7px; }
.mirror-off, .mirror-hint { color: var(--muted); }
.mirror-off { margin-top: 12px; }
.mirror-workspace { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); align-items: start; gap: 20px; margin-top: 20px; }
.mirror-editor, .mirror-options { padding: clamp(16px, 3vw, 25px); }
.mirror-editor { display: grid; gap: 8px; }
.mirror-editor label { font-weight: 650; }
.mirror-editor input:not([type="checkbox"]), .mirror-editor textarea { width: 100%; padding: 8px 10px; border: 1px solid #b6c9c2; border-radius: 8px; background: var(--surface); color: var(--ink); font: inherit; }
.mirror-editor textarea { resize: vertical; }
.mirror-hint { font-size: .875rem; }
.mirror-consent, .mirror-actions { margin-top: 5px; }
.mirror-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.mirror-option { background: var(--surface-soft); padding: 11px 13px; border-radius: 9px; margin-top: 12px; }
.mirror-option p { white-space: pre-wrap; overflow-wrap: anywhere; margin-block: 5px; }
.mirror-error { color: var(--issue); }
.mirror-feedback { display: grid; justify-items: start; gap: 6px; margin-top: 14px; }
.mirror-feedback select { width: 100%; min-height: 39px; border: 1px solid #b6c9c2; border-radius: 8px; background: var(--surface); padding: 7px 9px; color: var(--ink); font: inherit; }
@media (max-width: 760px) { .mirror-workspace { grid-template-columns: minmax(0, 1fr); } }
</style>
