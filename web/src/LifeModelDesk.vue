<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { readIdentity } from './identity'
import PersonalSyncPanel from './PersonalSyncPanel.vue'
import LifeTwinWorkbench from './LifeTwinWorkbench.vue'
import {
  blocksTarget, lifeTargets, nextSteps, readLegacyLifeModel, readLifeModel, removeRecord, saveLifeModel, searchMemories,
  setRecordActive, splitKeywords, upsertRecord, validCinemaBudget,
  type LifeModel, type LifeRecord, type LifeRecordDraft, type LifeRecordKind, type LifeTarget,
} from './lifeModel'

const emit = defineEmits<{ back: []; open: [target: LifeTarget | 'microripple' | 'cinema'] }>()
const personalModelOpen = ref(false)
const destinations = { lifeatlas: '知涟', taskbridge: '涟桥', socialmirror: '言涟' } as const
const actionTitles = { lifeatlas: '打开知涟查资料', taskbridge: '打开涟桥找本机资源', socialmirror: '打开言涟整理表达' } as const
const recordTypes: Record<LifeRecordKind, { title: string; source: string; empty: string }> = {
  goal: { title: '目标', source: '我设定的目标', empty: '可以从这次想完成的事开始。' },
  rule: { title: '准则', source: '我确认的硬约束', empty: '保存并启用准则后，符合范围的建议会被屏蔽。' },
  preference: { title: '偏好', source: '我明确的偏好', empty: '按需要记录某个情境下更看重的事。' },
  observation: { title: '观察', source: '我手工记录的观察', empty: '观察只用于这里的条目统计。' },
  memory: { title: '私有记忆', source: '我保存的私有记忆', empty: '给要留存的信息加上关键词，便于主动检索。' },
}

const model = ref(readLifeModel())
const formal = readIdentity()?.session_id != null
const legacy = formal ? readLegacyLifeModel() : null
const importable = computed(() => legacy?.records.filter(row => !model.value.records.some(current => current.id === row.id)) ?? [])
const kind = ref<LifeRecordKind>('goal')
const editingId = ref<string | undefined>()
const content = ref('')
const target = ref<LifeRecordDraft['target']>(null)
const keywords = ref('')
const editor = ref<HTMLTextAreaElement>()
const status = ref('')
const error = ref('')

const records = computed(() => model.value.records.filter(record => record.kind === kind.value))
const suggestions = computed(() => nextSteps(model.value))
const canSave = computed(() => !!content.value.trim() && (kind.value !== 'rule' || target.value !== null) &&
  (kind.value !== 'memory' || splitKeywords(keywords.value).length > 0))

const searchText = ref('')
const submittedQuery = ref('')
const matches = computed(() => searchMemories(model.value, submittedQuery.value))
const cinema = ref({ ...model.value.cinema })
const cinemaBlocked = computed(() => blocksTarget(model.value, 'lifeatlas'))
const budgetInvalid = computed(() => !validCinemaBudget(cinema.value.budget))
const cinemaCanSave = computed(() => !cinema.value.enabled || (!budgetInvalid.value && cinema.value.preference !== null))

function persist(value: LifeModel, message: string) {
  status.value = ''
  error.value = ''
  try {
    saveLifeModel(value)
  } catch {
    error.value = '当前浏览器无法保存本机记录。'
    return false
  }
  model.value = value
  status.value = message
  return true
}

function clearEditor() {
  editingId.value = undefined
  content.value = ''
  target.value = null
  keywords.value = ''
}

function chooseKind(value: LifeRecordKind) {
  if (kind.value === value) return
  kind.value = value
  clearEditor()
}

function edit(record: LifeRecord) {
  kind.value = record.kind
  editingId.value = record.id
  content.value = record.content
  target.value = record.target
  keywords.value = record.keywords.join('、')
  void nextTick(() => editor.value?.focus())
}

function saveRecord() {
  if (!canSave.value) return
  const updated = upsertRecord(model.value, {
    kind: kind.value, content: content.value, target: target.value, keywords: splitKeywords(keywords.value),
  }, editingId.value)
  if (persist(updated, editingId.value ? '修改已保存到本机。' : '记录已保存到本机。')) clearEditor()
}

function toggle(record: LifeRecord) {
  persist(setRecordActive(model.value, record.id, !record.active), record.active ? '记录已停用。' : '记录已启用。')
}

function discard(record: LifeRecord) {
  if (persist(removeRecord(model.value, record.id), '记录已删除。') && editingId.value === record.id) clearEditor()
}

function saveCinema() {
  if (!cinemaCanSave.value) return
  const value = { ...cinema.value, budget: budgetInvalid.value ? '' : cinema.value.budget.trim() }
  if (persist({ ...model.value, cinema: value }, value.enabled ? '影院预填已保存到本机。' : '影院预填已关闭。')) {
    cinema.value = value
  }
}

function applySyncedModel(updated: LifeModel) {
  if (persist(updated, '已更新当前账号的本机模型。')) {
    cinema.value = { ...updated.cinema }
    clearEditor()
  }
}

function importLegacy() {
  if (importable.value.length) persist({ ...model.value, records: [...model.value.records, ...importable.value] },
    '已导入此前本机记录。当前模型仍保存在本机。')
}
</script>

<template>
  <main class="workspace life-model">
    <header class="workspace-header life-title">
      <div>
        <h1>{{ personalModelOpen ? '目标与个人模型' : '生活孪生' }}</h1>
        <p class="muted">{{ personalModelOpen ? '本机目标、准则和私有记忆' : '从你提供的生活证据了解规律与变化' }}</p>
      </div>
      <button v-if="personalModelOpen" type="button" class="button" @click="personalModelOpen = false">回到生活孪生</button>
      <button v-else type="button" class="button" @click="emit('back')">返回助手</button>
    </header>
    <LifeTwinWorkbench v-if="!personalModelOpen" :model="model" @open="emit('open', $event)" @model="personalModelOpen = true" />
    <template v-else>
    <button v-if="importable.length" class="button" type="button" @click="importLegacy">
      导入此前的 {{ importable.length }} 条本机记录
    </button>

    <div class="life-grid">
      <section class="panel life-panel" aria-labelledby="life-entries">
        <h2 id="life-entries">我的记录</h2>
        <div class="life-tabs" role="group" aria-label="记录类型">
          <button v-for="(info, value) in recordTypes" :key="value" type="button" class="button"
            :aria-pressed="kind === value" @click="chooseKind(value)">{{ info.title }}</button>
        </div>

        <form class="life-form life-editor" @submit.prevent="saveRecord">
          <label for="life-content">{{ editingId ? '编辑' : '添加' }}{{ recordTypes[kind].title }}</label>
          <textarea id="life-content" ref="editor" v-model="content" rows="3" maxlength="600" required />
          <template v-if="kind === 'goal' || kind === 'preference' || kind === 'rule'">
            <label for="life-target">{{ kind === 'rule' ? '限制范围' : '用于建议的功能' }}</label>
            <select id="life-target" v-model="target">
              <option :value="null" :disabled="kind === 'rule'">{{ kind === 'rule' ? '选择限制范围' : '仅记录' }}</option>
              <option v-if="kind === 'rule'" value="all">所有功能</option>
              <option v-for="value in lifeTargets" :key="value" :value="value">{{ destinations[value] }}</option>
            </select>
            <p v-if="kind === 'rule'" class="muted">启用后屏蔽这个范围的下一步建议。知涟准则也会停用影院预填。</p>
          </template>
          <template v-if="kind === 'memory'">
            <label for="life-keywords">关键词</label>
            <input id="life-keywords" v-model="keywords" maxlength="180" placeholder="用空格或顿号分隔" required>
          </template>
          <div class="life-actions">
            <button type="submit" class="button primary" :disabled="!canSave">{{ editingId ? '保存修改' : '添加记录' }}</button>
            <button v-if="editingId" type="button" class="button" @click="clearEditor">取消编辑</button>
          </div>
        </form>

        <p v-if="kind === 'observation'" class="muted">共 {{ records.length }} 条手工观察，{{ records.filter(item => item.active).length }} 条已启用。</p>
        <ul v-if="records.length" class="life-list" aria-label="已保存的记录">
          <li v-for="record in records" :key="record.id" class="life-row">
            <div class="life-record">
              <p>{{ record.content }}</p>
              <small class="muted">
                {{ recordTypes[record.kind].source }} · {{ record.active ? '已启用' : '已停用' }}
                <template v-if="record.target"> · {{ record.target === 'all' ? '所有功能' : destinations[record.target] }}</template>
              </small>
              <p v-if="record.keywords.length" class="muted">关键词 {{ record.keywords.join('、') }}</p>
            </div>
            <div class="life-actions">
              <button type="button" class="button" @click="edit(record)">编辑</button>
              <button type="button" class="button" @click="toggle(record)">{{ record.active ? '停用' : '启用' }}</button>
              <button type="button" class="button life-delete" @click="discard(record)">删除</button>
            </div>
          </li>
        </ul>
        <p v-else class="muted">{{ recordTypes[kind].empty }}</p>
        <p v-if="error" class="life-error" role="alert">{{ error }}</p>
        <p v-else-if="status" class="life-status" role="status">{{ status }}</p>
      </section>

      <aside class="life-panes" aria-label="本机记录工具">
        <section class="panel life-panel" aria-labelledby="life-next">
          <h2 id="life-next">可能需要的下一步</h2>
          <p v-if="!suggestions.length" class="muted">为目标或偏好选定功能后，这里会显示符合准则的建议。</p>
          <ul v-else class="life-list">
            <li v-for="suggestion in suggestions" :key="suggestion.target" class="life-row life-step">
              <div class="life-record">
                <h3>{{ actionTitles[suggestion.target] }}</h3>
                <ul class="life-reasons muted">
                  <li v-for="reason in suggestion.reasons" :key="reason.id">
                    {{ recordTypes[reason.kind].title }} · {{ reason.content }}
                  </li>
                </ul>
              </div>
              <button type="button" class="button" @click="emit('open', suggestion.target)">打开{{ destinations[suggestion.target] }}</button>
            </li>
          </ul>
        </section>

        <section class="panel life-panel" aria-labelledby="life-search-title">
          <h2 id="life-search-title">检索私有记忆</h2>
          <form class="life-search" @submit.prevent="submittedQuery = searchText.trim()">
            <label class="life-form">关键词
              <input v-model="searchText" maxlength="180" type="search" placeholder="输入与记忆有关的关键词">
            </label>
            <button type="submit" class="button" :disabled="!searchText.trim()">检索</button>
          </form>
          <div v-if="submittedQuery" aria-live="polite">
            <p v-if="!matches.length" class="muted">没有匹配的已启用记忆。</p>
            <ul v-else class="life-list">
              <li v-for="match in matches" :key="match.record.id" class="life-record">
                <p>{{ match.record.content }}</p>
                <small v-if="match.keywords.length" class="muted">匹配关键词 · {{ match.keywords.join('、') }}</small>
                <small v-if="match.contentTerms.length" class="muted">匹配正文 · {{ match.contentTerms.join('、') }}</small>
              </li>
            </ul>
          </div>
        </section>

        <section class="panel life-panel" aria-labelledby="life-cinema-title">
          <h2 id="life-cinema-title">影院预填偏好</h2>
          <form class="life-form" @submit.prevent="saveCinema">
            <label class="life-switch"><input v-model="cinema.enabled" type="checkbox">允许知涟预填影院比较</label>
            <div class="life-cinema-fields">
              <label for="life-budget">每人预算（元）
                <input id="life-budget" v-model="cinema.budget" inputmode="decimal" maxlength="12"
                  placeholder="可留空" :aria-invalid="budgetInvalid">
              </label>
              <label for="life-weight">更看重
                <select id="life-weight" v-model="cinema.preference">
                  <option :value="null">请选择</option>
                  <option value="cost">省钱</option>
                  <option value="frame">扩展画幅</option>
                  <option value="sound">空间音效</option>
                </select>
              </label>
            </div>
            <p v-if="budgetInvalid" class="life-error">请输入最多两位小数的非负预算。</p>
            <p v-if="cinemaBlocked" class="muted">当前准则已停用影院预填。</p>
            <div class="life-actions">
              <button type="submit" class="button" :disabled="!cinemaCanSave">保存影院偏好</button>
            </div>
          </form>
        </section>
      </aside>
    </div>
    <PersonalSyncPanel :model="model" @apply="applySyncedModel" />
    </template>
  </main>
</template>

<style scoped>
.life-model { max-width: 1110px; }
.life-title p { margin-top: 5px; }
.life-grid { display: grid; grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr); gap: 18px; align-items: start; }
.life-panes { display: grid; gap: 14px; min-width: 0; }
.life-panel { display: grid; gap: 11px; min-width: 0; padding: clamp(14px, 3vw, 22px); }
.life-tabs, .life-actions { display: flex; flex-wrap: wrap; gap: 6px; }
.life-form { display: grid; gap: 6px; min-width: 0; font-size: .875rem; }
.life-editor { padding-block: 10px 12px; border-block: 1px solid var(--border); }
.life-form label { font-weight: 630; }
.life-form input:not([type="checkbox"]), .life-form select, .life-form textarea {
  width: 100%; min-width: 0; min-height: 38px; padding: 7px 9px; border: 1px solid #bacdc6;
  border-radius: 8px; color: inherit; background: var(--surface); font: inherit;
}
.life-form textarea { resize: vertical; }
.life-form input[aria-invalid="true"] { border-color: #943a33; }
.life-list { list-style: none; padding: 0; display: grid; gap: 8px; }
.life-row { display: flex; justify-content: space-between; align-items: flex-start; flex-wrap: wrap; gap: 8px; }
.life-row + .life-row { border-top: 1px solid var(--border); padding-top: 8px; }
.life-record { display: grid; gap: 2px; min-width: 0; overflow-wrap: anywhere; }
.life-record p { white-space: pre-wrap; }
.life-step { padding: 9px 10px; background: var(--accent-light); border-radius: 8px; }
.life-reasons { padding-inline-start: 18px; }
.life-search { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: 8px; }
.life-search .button { min-height: 38px; }
.life-cinema-fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
.life-cinema-fields label { display: grid; gap: 4px; }
.life-switch { display: flex; gap: 6px; align-items: center; }
.life-delete, .life-error { color: var(--issue); }
.life-status { color: var(--accent-strong); font-size: .875rem; }
@media (max-width: 760px) { .life-grid { grid-template-columns: minmax(0, 1fr); } }
@media (max-width: 390px) { .life-cinema-fields { grid-template-columns: minmax(0, 1fr); } }
</style>
