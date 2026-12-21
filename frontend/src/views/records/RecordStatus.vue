<script setup lang="ts">
import { computed } from 'vue'
import { messageStatuses, statuses } from './records'

const props = defineProps<{ code: string; message?: boolean }>()
const status = computed(() => {
  const labels = props.message ? messageStatuses : statuses
  return Object.hasOwn(labels, props.code) ? labels[props.code] : ['未知状态 ' + props.code, 'muted']
})
</script>

<template>
  <span :style="{ color: 'var(--' + status[1] + ')' }">{{ status[0] }}</span>
</template>

<style scoped>
span { display:inline-flex; align-items:center; gap:7px; font-size:13px; white-space:nowrap }
span::before { content:''; background:currentColor; border-radius:50%; width:6px; height:6px; box-shadow:0 0 0 3px color-mix(in srgb,currentColor 10%,transparent) }
</style>
