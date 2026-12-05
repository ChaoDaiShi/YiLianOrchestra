<script setup lang="ts">
import { ref } from 'vue'
import AssistantDesk from './AssistantDesk.vue'
import WorkspaceDesk from './WorkspaceDesk.vue'

const workspace = ref(new URLSearchParams(location.search).get('view') === 'workspace')
</script>

<template>
  <AssistantDesk v-if="!workspace" @workspace="workspace = true" />
  <template v-else>
    <div class="assistant-back"><button type="button" class="button" @click="workspace = false">返回助手</button></div>
    <WorkspaceDesk />
  </template>
</template>
