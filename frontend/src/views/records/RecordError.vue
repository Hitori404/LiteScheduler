<script setup lang="ts">
defineProps<{ text?: string | null }>()
</script>

<template>
  <details v-if="text && text.length > 14">
    <summary>{{ text.slice(0, 14) }}…</summary>
    {{ text }}
  </details>
  <span v-else>{{ text || '—' }}</span>
</template>

<style scoped>
details { width:230px; white-space:pre-wrap; overflow-wrap:anywhere }
summary { cursor:pointer; color:var(--accent) }
</style>
