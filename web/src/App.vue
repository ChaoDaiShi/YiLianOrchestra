<script setup lang="ts">
import { ref } from 'vue'
import AssistantDesk from './AssistantDesk.vue'
import WorkspaceDesk from './WorkspaceDesk.vue'
import TaskBridgeDesk from './TaskBridgeDesk.vue'
import LifeAtlasDesk from './LifeAtlasDesk.vue'
import SocialMirrorDesk from './SocialMirrorDesk.vue'
import LifeModelDesk from './LifeModelDesk.vue'
import AccountDesk from './AccountDesk.vue'
import CapabilityDesk from './CapabilityDesk.vue'
import MicroRippleDesk from './MicroRippleDesk.vue'
import CinemaDesk from './CinemaDesk.vue'
import BuildInfo from './BuildInfo.vue'
import AssistantPlans from './AssistantPlans.vue'

const initialView = new URLSearchParams(location.search).get('view')
const view = ref(initialView === 'workspace' || initialView === 'taskbridge' || initialView === 'lifeatlas'
  || initialView === 'socialmirror' || initialView === 'lifemodel' || initialView === 'account' || initialView === 'capability-hub'
  || initialView === 'microripple' || initialView === 'cinema' || initialView === 'about' || initialView === 'plans'
  ? initialView : 'assistant')
const accountBack = ref<typeof view.value>('assistant')
function openAccount() { accountBack.value = view.value; view.value = 'account' }
const twinBack = ref(false)
const bridgeTask = ref('')
function openBridgeTask(task: string) { bridgeTask.value = task; view.value = 'taskbridge' }
function openFromTwin(target: 'lifeatlas' | 'taskbridge' | 'socialmirror' | 'microripple' | 'cinema') {
  twinBack.value = true
  view.value = target
}
function backFromCapability() {
  view.value = twinBack.value ? 'lifemodel' : 'assistant'
  twinBack.value = false
  bridgeTask.value = ''
}
</script>

<template>
  <AssistantDesk v-if="view === 'assistant'" @workspace="view = 'workspace'" @taskbridge="view = 'taskbridge'" @bridge="openBridgeTask"
    @lifeatlas="view = 'lifeatlas'" @socialmirror="view = 'socialmirror'" @lifemodel="view = 'lifemodel'"
    @capabilities="view = 'capability-hub'" @microripple="view = 'microripple'" @account="openAccount" @about="view = 'about'" @plans="view = 'plans'" />
  <TaskBridgeDesk v-else-if="view === 'taskbridge'" :twin-back="twinBack" :initial-task="bridgeTask" @back="backFromCapability" @account="openAccount" />
  <AssistantPlans v-else-if="view === 'plans'" @back="view = 'assistant'" @account="openAccount" @bridge="openBridgeTask" @fabric="view = 'workspace'" />
  <LifeAtlasDesk v-else-if="view === 'lifeatlas'" :twin-back="twinBack" @back="backFromCapability" />
  <SocialMirrorDesk v-else-if="view === 'socialmirror'" :twin-back="twinBack" @back="backFromCapability" @microripple="view = 'microripple'" />
  <MicroRippleDesk v-else-if="view === 'microripple'" :twin-back="twinBack" @back="backFromCapability" @socialmirror="view = 'socialmirror'" />
  <CinemaDesk v-else-if="view === 'cinema'" @back="backFromCapability" />
  <LifeModelDesk v-else-if="view === 'lifemodel'" @back="view = 'assistant'" @open="openFromTwin" />
  <CapabilityDesk v-else-if="view === 'capability-hub'" @back="view = 'assistant'" @account="openAccount" />
  <AccountDesk v-else-if="view === 'account'" @back="view = accountBack" />
  <BuildInfo v-else-if="view === 'about'" @back="view = 'assistant'" />
  <template v-else>
    <div class="assistant-back"><button type="button" class="button" @click="view = 'assistant'">返回助手</button></div>
    <WorkspaceDesk @account="openAccount" />
  </template>
</template>
