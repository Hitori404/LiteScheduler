<script setup lang="ts">
import { computed } from 'vue'
import { RefreshCw, CircleAlert } from 'lucide-vue-next'
import { activeQueries } from '@/composables/useQuery'
import { formatTime } from '@/utils/time'

const queries = computed(() => [...activeQueries])
const failed = computed(() => queries.value.find(q => q.error.value))
const loading = computed(() => queries.value.some(q => q.loading.value))
const latest = computed(() => failed.value?.updatedAt.value ?? queries.value.map(q => q.updatedAt.value).sort().at(-1))
const status = computed(() => {
  if (failed.value) return latest.value ? '数据过期' : '刷新失败'
  if (loading.value) return '刷新中'
  return latest.value ? '已更新' : '待刷新'
})
function refresh() {
  queries.value.forEach(q => { if (!q.loading.value) void q.refresh() })
}
</script>

<template>
  <button v-if="queries.length" type="button" class="refresh" aria-label="刷新数据" :disabled="loading"
    :title="failed?.error.value || '刷新当前页数据'" :class="{ stale: failed }" @click="refresh">
    <CircleAlert v-if="failed" :size="15" />
    <span>{{ status }}</span>
    <time v-if="latest" :datetime="latest">{{ formatTime(latest).slice(11) }}</time>
    <RefreshCw :size="15" :class="{ spinning: loading }" />
  </button>
  <span v-else>无自动刷新</span>
</template>
