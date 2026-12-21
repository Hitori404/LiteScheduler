<script setup lang="ts">
import { computed } from 'vue'
import { inspectCron } from '@/utils/cron'
import { Clock3, CircleAlert } from 'lucide-vue-next'

const value = defineModel<string>({ required: true })
const props = defineProps<{ error?: string, disabled?: boolean }>()
const result = computed(() => inspectCron(value.value))
const issue = computed(() => props.error || result.value.error)
</script>

<template>
  <div class="cron-field">
    <el-input v-model="value" aria-label="Cron 表达式" placeholder="0 * * * * *"
              :aria-invalid="!!issue" :disabled="disabled" spellcheck="false" />
    <div aria-live="polite" :style="{color: issue ? 'var(--red)' : 'var(--text)'}">
      <component :is="issue ? CircleAlert : Clock3" :size="16" />
      {{ issue || result.description }}
    </div>
  </div>
</template>

<style scoped>
.cron-field :deep(input) { font: 16px ui-monospace, Consolas, monospace; letter-spacing: .05em }
.cron-field > div:last-child { display: flex; align-items: center; gap: 7px; font-size: 13px; line-height: 1.6; margin-top: 10px; overflow-wrap: anywhere }
.cron-field svg { flex-shrink: 0 }
</style>
