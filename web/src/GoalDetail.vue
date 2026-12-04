<script setup lang="ts">
import { computed } from 'vue'
import type { Goal } from './api'
import { dateTime, day, statusLabel, timeRange, weekday } from './presentation'

const props = defineProps<{ goal: Goal; busy: boolean }>()
const emit = defineEmits<{ updateCandidate: [id: string, acceptable?: boolean] }>()

const active = computed(() => props.goal.candidates.find(item => item.id === props.goal.active_candidate_id))
const receipt = computed(() => props.goal.receipt)
const events = computed(() => [...props.goal.events].reverse())
const receiptAuthor = computed(() => props.goal.participants.find(person => person.id === receipt.value?.actor_id))
const timeZone = new Intl.DateTimeFormat().resolvedOptions().timeZone
</script>

<template>
  <section class="goal-detail" aria-labelledby="goal-title">
    <header class="panel goal-heading">
      <div>
        <h2 id="goal-title">{{ goal.title }}</h2>
        <p class="muted">{{ goal.participants.length }} 位参与者<span v-if="goal.plan_revision"> · 方案第 {{ goal.plan_revision }} 版</span></p>
      </div>
      <span class="status" :data-status="goal.status">{{ statusLabel[goal.status] }}</span>
    </header>
    <div v-if="active" class="notice success active-slot">
      <strong>最终安排</strong>
      <span>{{ day(active.start_at) }} {{ weekday(active.start_at) }} · {{ timeRange(active) }}</span>
    </div>
    <section v-if="receipt" class="panel receipt">
      <h3>活动回执</h3>
      <p>{{ receipt.note }}</p>
      <div class="muted">
        参与者报告<span v-if="receiptAuthor"> · {{ receiptAuthor.display_name }}</span>
        · <time :datetime="receipt.recorded_at">{{ dateTime(receipt.recorded_at) }}</time>
      </div>
    </section>
    <div class="detail-grid">
      <section class="candidates" aria-labelledby="candidates-title">
        <div class="section-header">
          <h3 id="candidates-title">候选时段</h3>
          <span v-if="goal.candidates.length" class="muted">{{ timeZone }}</span>
        </div>
        <p v-if="!goal.candidates.length" class="empty panel muted">
          {{ goal.status === 'REPLANNING' ? '等待发起人更新候选时段。' : '等待发起人发布候选时段。' }}
        </p>
        <p v-else-if="goal.status === 'PROPOSED'" class="muted section-note">标记你是否有空。全员标记可行后，即可确认该时段。</p>
        <p v-else-if="goal.status === 'REPLANNING'" class="muted section-note">发起人正在更新候选时段。</p>
        <article v-for="(candidate, index) in goal.candidates" :key="candidate.id" class="panel candidate"
          :class="{ invalidated: candidate.invalidated, chosen: candidate.id === goal.active_candidate_id }"
          :aria-labelledby="'candidate-' + candidate.id">
          <div class="candidate-heading">
            <div>
              <div class="candidate-date">
                <h4 :id="'candidate-' + candidate.id">{{ day(candidate.start_at) }}</h4>
                <span class="muted">{{ weekday(candidate.start_at) }}</span>
              </div>
              <div class="candidate-time">{{ timeRange(candidate) }}</div>
            </div>
            <span v-if="candidate.invalidated" class="status" data-status="REPLANNING">已失效</span>
          </div>
          <dl class="counts">
            <div><dt>可行</dt><dd>{{ candidate.accepted_count }}</dd></div>
            <div><dt>不可行</dt><dd>{{ candidate.rejected_count }}</dd></div>
            <div><dt>已确认</dt><dd>{{ candidate.approval_count }} / {{ goal.participants.length }}</dd></div>
          </dl>
          <p class="own-feedback">
            我的反馈<span class="feedback-text">{{ candidate.my_evaluation === null ? '未提交' : candidate.my_evaluation ? '可行' : '不可行' }}</span>
            <span v-if="candidate.my_approved" class="confirmed">已确认</span>
          </p>
          <div v-if="goal.status === 'PROPOSED' && !candidate.invalidated" class="candidate-actions">
            <button class="button" type="button" :disabled="busy" :aria-pressed="candidate.my_evaluation === true"
              :aria-label="'候选时段 ' + (index + 1) + ' 标记可行'"
              @click="emit('updateCandidate', candidate.id, true)">可行</button>
            <button class="button" type="button" :disabled="busy" :aria-pressed="candidate.my_evaluation === false"
              :aria-label="'候选时段 ' + (index + 1) + ' 标记不可行'"
              @click="emit('updateCandidate', candidate.id, false)">不可行</button>
            <button class="button primary approve" type="button"
              :disabled="busy || candidate.my_approved || candidate.accepted_count !== goal.participants.length"
              :aria-label="'确认候选时段 ' + (index + 1)"
              @click="emit('updateCandidate', candidate.id)">确认此时段</button>
          </div>
        </article>
      </section>
      <aside class="context">
        <section class="panel context-panel">
          <h3>协作进展</h3>
          <p v-if="!events.length" class="muted">暂无活动记录。</p>
          <ol v-else class="timeline">
            <li v-for="(event, index) in events" :key="index">
              <p>{{ event.description }}</p>
              <time class="muted" :datetime="event.created_at">{{ dateTime(event.created_at) }}</time>
            </li>
          </ol>
        </section>
        <section class="panel context-panel">
          <h3>参与者</h3>
          <ul class="people">
            <li v-for="person in goal.participants" :key="person.id">
              <span class="avatar" aria-hidden="true">{{ Array.from(person.display_name)[0] }}</span>
              <span>{{ person.display_name }}</span>
              <small v-if="person.role === 'owner'" class="muted">发起人</small>
            </li>
          </ul>
        </section>
      </aside>
    </div>
  </section>
</template>
