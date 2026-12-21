<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Clock3, Inbox, RefreshCw } from 'lucide-vue-next'
import { ApiError, get } from '@/api/http'
import { formatTime } from '@/utils/time'
import { useQuery } from '@/composables/useQuery'
import { first, validId, statuses, values, type Execution, type Page } from './records'
import RecordFilters from './RecordFilters.vue'

const props = defineProps<{ kind: 'executions' }>()
const route = useRoute()
const router = useRouter()
const size = 20
const page = computed(() => Math.max(1, parseInt(first(route.query, 'page')) || 1))
const params = computed(() => {
  const q = route.query
  const filters = Object.fromEntries(['jobId', 'executionId', 'from', 'to', 'executorId', 'batchId']
    .filter(k => first(q, k)).map(k => [k, first(q, k)]))
  return { ...filters, status: values(q, 'status'), page: page.value, size,
    includeBenchmarks: first(q, 'includeBenchmarks') === 'true' }
})
const cluster = useQuery(signal => get<{ writable: boolean }>('/api/cluster', {}, signal), 3000)
const writable = computed(() => cluster.data.value?.writable === true && !cluster.error.value)
const cursors = computed(() => values(route.query, 'cursor'))
async function list(signal: AbortSignal): Promise<Page<Execution>> {
  const q = params.value
  const jobId = first(route.query, 'jobId')
  if (validId(jobId) && !q.status.length && !q.includeBenchmarks && Object.keys(q).length === 5 &&
      cursors.value.length === page.value - 1 && cluster.data.value?.writable !== false) {
    try {
      const items = await get<Execution[]>('/api/scheduler/jobs/' + jobId + '/executions',
        { limit: size, beforeExecutionId: cursors.value.at(-1) }, signal)
      return { items }
    } catch (err) {
      if (signal.aborted || (err instanceof ApiError && [400, 404].includes(err.status))) throw err
    }
  }
  return get('/api/executions', q, signal)
}
const { data, loading, error, updatedAt, refresh } = useQuery(list, 3000, () => JSON.stringify([params.value, cursors.value]))
const lastPage = computed(() => !data.value || (data.value.total == null
  ? data.value.items.length < size : page.value * size >= data.value.total))

function flip(step: number) {
  const cursor = [...cursors.value]
  if (step < 0) cursor.pop()
  else if (data.value && data.value.total == null) cursor.push(data.value.items.at(-1)!.executionId)
  router.push({ query: { ...route.query, cursor: cursor.length ? cursor : undefined, page: String(page.value + step) } })
}
</script>

<template>
  <div class="page record-page">
    <RecordFilters :kind="kind" />
    <section class="panel">
      <div class="panel-head">
        <h2>执行记录</h2>
        <div class="toolbar">
          <span class="muted"><Clock3 :size="13" /> 上海时间 · {{ updatedAt ? formatTime(updatedAt) : '—' }} · 每 3 秒</span>
          <el-button :icon="RefreshCw" :disabled="loading" @click="refresh()">刷新</el-button>
        </div>
      </div>
      <div v-if="error" role="alert">{{ data ? '数据已过期 · ' : '' }}{{ error }}
        <el-button link type="primary" @click="refresh()">重新加载</el-button>
      </div>
      <div v-if="!data && !error" class="record-empty">正在加载记录…</div>
      <div v-if="data" class="record-scroll">
        <table>
          <thead><tr>
            <th>执行编号</th><th>任务快照</th><th>原定触发时间</th><th>状态</th><th>当前尝试</th><th>下次重试时间</th>
          </tr></thead>
          <tbody>
            <tr v-for="row in data.items" :key="row.executionId">
              <td class="record-id">{{ row.executionId }}</td>
              <td><strong>{{ row.jobName }}</strong><small>计划 #{{ row.jobId }}</small></td>
              <td>{{ formatTime(row.scheduledTime) }}</td>
              <td><span :style="{ color: 'var(--' + (statuses[row.status]?.[1] || 'muted') + ')' }">● {{ statuses[row.status]?.[0] || '未知状态 ' + row.status }}</span></td>
              <td>第 {{ row.currentAttempt }} 次</td>
              <td>{{ formatTime(row.nextRetryTime) }}</td>
            </tr>
          </tbody>
        </table>
        <div v-if="!data.items.length" class="record-empty">
          <Inbox :size="30" /> 无匹配记录
          <el-button link type="primary" @click="router.push({ query: {} })">重置筛选</el-button>
        </div>
      </div>
      <footer v-if="data" class="toolbar">
        <span v-if="data.total != null" class="muted">共 {{ data.total }} 条</span>
        <el-button :disabled="page === 1" @click="flip(-1)">上一页</el-button>
        第 {{ page }} 页
        <el-button :disabled="lastPage" @click="flip(1)">下一页</el-button>
      </footer>
    </section>
  </div>
</template>

<style scoped>
.record-page .panel-head { display:flex; align-items:center; justify-content:space-between; gap:10px; flex-wrap:wrap }
.record-page .panel-head h2 { font-size:15px; margin:0 }
.record-scroll { overflow:auto }
table { width:100%; border-collapse:collapse; font-size:13px; white-space:nowrap; font-variant-numeric:tabular-nums }
th, td { text-align:left; padding:13px 15px; border-bottom:1px solid var(--line) }
th { font-size:12px; font-weight:500; color:var(--muted); background:#8298b50d }
tbody tr:hover { background:#6f9bf50c }
.record-id { user-select:all; font:13px ui-monospace,Consolas,monospace }
td strong { display:block; max-width:240px; white-space:normal; overflow-wrap:anywhere; font-weight:500 }
small { display:block; color:var(--muted); margin-top:4px; font-size:12px }
.record-empty { display:grid; justify-items:center; gap:10px; color:var(--muted); padding:56px 12px }
footer { justify-content:end; padding:14px 16px; font-size:13px; font-variant-numeric:tabular-nums }
footer .muted { margin-right:auto }
.muted svg { vertical-align:-2px; margin-right:3px }
@media (max-width:680px) {
  .record-page .panel-head .toolbar { width:100%; justify-content:space-between; font-size:11px }
  footer .muted { width:100% }
}
[role=alert] { padding:12px 16px; color:var(--red); overflow-wrap:anywhere }
</style>
