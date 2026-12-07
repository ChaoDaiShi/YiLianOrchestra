<script setup lang="ts">
import { ref } from 'vue'
import AssistantDesk from './AssistantDesk.vue'
import WorkspaceDesk from './WorkspaceDesk.vue'
import TaskBridgeDesk from './TaskBridgeDesk.vue'
import LifeAtlasDesk from './LifeAtlasDesk.vue'
import SocialMirrorDesk from './SocialMirrorDesk.vue'
import LifeModelDesk from './LifeModelDesk.vue'
import AccountDesk from './AccountDesk.vue'

const initialView = new URLSearchParams(location.search).get('view')
const view = ref(initialView === 'workspace' || initialView === 'taskbridge' || initialView === 'lifeatlas'
  || initialView === 'socialmirror' || initialView === 'lifemodel' || initialView === 'account'
  ? initialView : 'assistant')
const accountBack = ref<typeof view.value>('assistant')
function openAccount() { accountBack.value = view.value; view.value = 'account' }
</script>

<template>
  <AssistantDesk v-if="view === 'assistant'" @workspace="view = 'workspace'" @taskbridge="view = 'taskbridge'"
    @lifeatlas="view = 'lifeatlas'" @socialmirror="view = 'socialmirror'" @lifemodel="view = 'lifemodel'" @account="openAccount" />
  <TaskBridgeDesk v-else-if="view === 'taskbridge'" @back="view = 'assistant'" @account="openAccount" />
  <LifeAtlasDesk v-else-if="view === 'lifeatlas'" @back="view = 'assistant'" />
  <SocialMirrorDesk v-else-if="view === 'socialmirror'" @back="view = 'assistant'" />
  <LifeModelDesk v-else-if="view === 'lifemodel'" @back="view = 'assistant'" @open="view = $event" />
  <AccountDesk v-else-if="view === 'account'" @back="view = accountBack" />
  <template v-else>
    <div class="assistant-back"><button type="button" class="button" @click="view = 'assistant'">返回助手</button></div>
    <WorkspaceDesk @account="openAccount" />
  </template>
</template>
