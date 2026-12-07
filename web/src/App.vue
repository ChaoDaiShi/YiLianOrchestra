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

const initialView = new URLSearchParams(location.search).get('view')
const view = ref(initialView === 'workspace' || initialView === 'taskbridge' || initialView === 'lifeatlas'
  || initialView === 'socialmirror' || initialView === 'lifemodel' || initialView === 'account' || initialView === 'capability-hub'
  || initialView === 'microripple'
  ? initialView : 'assistant')
const accountBack = ref<typeof view.value>('assistant')
function openAccount() { accountBack.value = view.value; view.value = 'account' }
</script>

<template>
  <AssistantDesk v-if="view === 'assistant'" @workspace="view = 'workspace'" @taskbridge="view = 'taskbridge'"
    @lifeatlas="view = 'lifeatlas'" @socialmirror="view = 'socialmirror'" @lifemodel="view = 'lifemodel'"
    @capabilities="view = 'capability-hub'" @microripple="view = 'microripple'" @account="openAccount" />
  <TaskBridgeDesk v-else-if="view === 'taskbridge'" @back="view = 'assistant'" @account="openAccount" />
  <LifeAtlasDesk v-else-if="view === 'lifeatlas'" @back="view = 'assistant'" />
  <SocialMirrorDesk v-else-if="view === 'socialmirror'" @back="view = 'assistant'" @microripple="view = 'microripple'" />
  <MicroRippleDesk v-else-if="view === 'microripple'" @back="view = 'assistant'" @socialmirror="view = 'socialmirror'" />
  <LifeModelDesk v-else-if="view === 'lifemodel'" @back="view = 'assistant'" @open="view = $event" />
  <CapabilityDesk v-else-if="view === 'capability-hub'" @back="view = 'assistant'" @account="openAccount" />
  <AccountDesk v-else-if="view === 'account'" @back="view = accountBack" />
  <template v-else>
    <div class="assistant-back"><button type="button" class="button" @click="view = 'assistant'">返回助手</button></div>
    <WorkspaceDesk @account="openAccount" />
  </template>
</template>
