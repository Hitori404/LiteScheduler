<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Clock3, Inbox, RefreshCw } from 'lucide-vue-next'
import { ApiError, get } from '@/api/http'
import { formatTime } from '@/utils/time'
import { useQuery } from '@/composables/useQuery'
import { first, validId, values, messagesFor, type Execution, type Message, type Page } from './records'
import RecordFilters from './RecordFilters.vue'
import ExecutionDetail from './ExecutionDetail.vue'
import RecordStatus from './RecordStatus.vue'
import RecordError from './RecordError.vue'
import ExecutionConfirm from './ExecutionConfirm.vue'
import ExecutionActions from './ExecutionActions.vue'

const props = defineProps<{ kind: 'executions' | 'messages' | 'failures' }>()
const messages = props.kind === 'messages'
const failures = props.kind === 'failures'
const route = useRoute()
const router = useRouter()
const size = 20
const failureStatus = computed(() => first(route.query, 'status') === 'FAILED' ? 'FAILED' : 'RETRY_WAIT')
function switchFailure(status: string) {
  router.push({ query: { ...route.query, status, page: undefined, detail: 'closed' } })
}
const page = computed(() => Math.max(1, parseInt(first(route.query, 'page')) || 1))
const params = computed(() => {
  const q = route.query
  const keys = messages ? ['messageId', 'attemptNo'] : ['jobId', 'executorId']
  const filters = Object.fromEntries([...keys, 'executionId', 'from', 'to', 'batchId']
    .filter(k => first(q, k)).map(k => [k, first(q, k)]))
  return { ...filters, status: failures ? [failureStatus.value] : values(q, 'status'), page: page.value, size,
    includeBenchmarks: messages ? undefined : first(q, 'includeBenchmarks') === 'true' }
})
const cluster = messages ? undefined : useQuery(signal => get<{ writable: boolean }>('/api/cluster', {}, signal), 3000)
const writable = computed(() => cluster?.data.value?.writable === true && !cluster.error.value)
const offline = computed(() => cluster?.data.value?.writable === false)
const cursors = computed(() => values(route.query, 'cursor'))
async function list(signal: AbortSignal): Promise<Page<Execution | Message>> {
  const q = params.value
  if (messages) return get('/api/messages', q, signal)
  const jobId = first(route.query, 'jobId')
  const scoped = ['executionId', 'executorId', 'batchId', 'from', 'to'].some(k => first(route.query, k))
  if (validId(jobId) && !q.status.length && q.includeBenchmarks && !scoped &&
      cursors.value.length === page.value - 1 && !offline.value) {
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
const drawer = ref<InstanceType<typeof ExecutionDetail>>()
const dialog = ref<InstanceType<typeof ExecutionConfirm>>()
const notice = ref('')
const failed = ref(false)
watch(failureStatus, () => { notice.value = '' })
function result(text: string, isError: boolean) {
  notice.value = text
  failed.value = isError
  void refresh()
  void drawer.value?.refresh()
}
function confirm(row: Execution, action: string) {
  dialog.value?.confirm(row, action)
}
const executionRows = computed(() => (data.value?.items || []) as Execution[])
const messageRows = computed(() => (data.value?.items || []) as Message[])
const selectedId = computed(() => {
  const id = first(route.query, 'detail') || first(route.query, 'executionId')
  return !messages && validId(id) ? id : ''
})
function detail(id: string) {
  return { query: { ...route.query, detail: id || (route.query.executionId ? 'closed' : undefined) } }
}
function returnTo(id: string) {
  const origin = first(route.query, 'origin')
  if (/^\/(executions|failures)\?/.test(origin)) {
    const query = router.resolve(origin).query
    if ((first(query, 'detail') || first(query, 'executionId')) === id) return origin
  }
  return { path: '/executions', query: { executionId: id } }
}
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
    <div v-if="failures" class="toolbar">
      <el-button-group>
        <el-button v-for="(name, code) in { RETRY_WAIT: '等待重试', FAILED: '最终失败' }" :key="code"
          :aria-pressed="failureStatus === code" :type="failureStatus === code ? 'primary' : 'default'"
          @click="switchFailure(code)">{{ name }}</el-button>
      </el-button-group>
      <span class="muted">{{ failureStatus === 'FAILED' ? '已结束，仅可查看历史' : '按执行快照中的上限重试' }}</span>
    </div>
    <RecordFilters :kind="kind" />
    <el-alert v-if="notice" :title="notice" :type="failed ? 'error' : 'success'" show-icon @close="notice = ''" />
    <section class="panel">
      <div class="panel-head">
        <h2>{{ messages ? '消息分发记录' : failures ? '失败与重试' : '执行记录' }}</h2>
        <div class="toolbar">
          <span class="muted"><Clock3 :size="13" /> 上海时间 · {{ updatedAt ? formatTime(updatedAt) : '—' }} · 每 3 秒</span>
          <el-button :icon="RefreshCw" :disabled="loading" @click="refresh()">刷新</el-button>
        </div>
      </div>
      <p v-if="messages" class="note">发布确认仅表示消息系统已接收。消费确认与业务结果需另行核实。消息重发沿用原编号，业务重试会生成新消息。</p>
      <p v-else-if="offline || cluster?.error.value" class="note">{{ offline ? '无可写调度实例' : '实例状态未采集' }}，仅可查看历史记录。</p>
      <div v-if="error" role="alert">{{ data ? '数据已过期 · ' : '' }}{{ error }}
        <el-button link type="primary" @click="refresh()">重新加载</el-button>
      </div>
      <div v-if="!data && !error" class="record-empty">正在加载记录…</div>
      <div v-if="data" class="record-scroll">
        <table v-if="messages">
          <thead><tr>
            <th>消息编号</th><th>执行编号</th><th>尝试</th><th>发布状态</th><th>连续发布失败次数</th>
            <th>最近错误</th><th>创建时间</th><th>下次发送时间</th><th>发布确认时间</th><th>关联</th>
          </tr></thead>
          <tbody>
            <tr v-for="msg in messageRows" :key="msg.messageId">
              <td class="record-id">{{ msg.messageId }}</td>
              <td class="record-id">{{ msg.executionId }}</td>
              <td>第 {{ msg.attemptNo }} 次</td>
              <td><RecordStatus message :code="msg.status" /></td>
              <td>{{ msg.failureCount }}</td>
              <td><RecordError :text="msg.lastError" /></td>
              <td>{{ formatTime(msg.createdAt) }}</td>
              <td>{{ formatTime(msg.nextSendAt) }}</td>
              <td>{{ formatTime(msg.sentAt) }}</td>
              <td><router-link :to="returnTo(msg.executionId)">返回执行详情</router-link></td>
            </tr>
          </tbody>
        </table>
        <table v-else>
          <thead><tr>
            <th>执行编号</th><th>任务快照</th><th>触发方式 / 时间</th><th>状态</th><th>当前尝试</th>
            <th v-if="failures">失败原因</th><th>下次重试时间</th><th>操作</th>
          </tr></thead>
          <tbody>
            <tr v-for="row in executionRows" :key="row.executionId">
              <td class="record-id">{{ row.executionId }}</td>
              <td><strong>{{ row.jobName }}</strong><small>计划 #{{ row.jobId }}</small></td>
              <td>{{ row.triggerType === 'MANUAL' ? '手动' : '定时' }} · {{ formatTime(row.triggeredAt ?? row.scheduledTime) }}</td>
              <td><RecordStatus :code="row.status" /></td>
              <td>第 {{ row.currentAttempt }} 次</td>
              <td v-if="failures"><RecordError :text="row.lastError" /></td>
              <td>{{ formatTime(row.nextRetryTime) }}</td>
              <td>
                <router-link :to="detail(row.executionId)">详情</router-link>
                <router-link :to="messagesFor(row.executionId, row.currentAttempt, router.resolve(detail(row.executionId)).fullPath)">消息</router-link>
                <ExecutionActions :row="row" :disabled="!writable || !!error" @confirm="confirm" />
              </td>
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
    <ExecutionDetail v-if="selectedId" ref="drawer" :key="selectedId" :id="selectedId" :offline="offline"
      @close="router.replace(detail(''))">
      <template #default="{ row, stale }">
        <el-alert v-if="notice" :title="notice" :type="failed ? 'error' : 'success'" @close="notice = ''" />
        <ExecutionActions :row="row" :disabled="!writable || stale || !!error" @confirm="confirm" />
      </template>
    </ExecutionDetail>
    <ExecutionConfirm v-if="!messages" ref="dialog" :disabled="!writable || !!error" @result="result" />
  </div>
</template>

<style scoped>
.record-page .panel-head { display:flex; align-items:center; justify-content:space-between; gap:10px; flex-wrap:wrap }
.record-page .panel-head h2 { font-size:15px; margin:0 }
.record-scroll { overflow:auto }
.note { font-size:13px; margin:0; padding:12px 16px; line-height:1.7; color:var(--muted); border-top:1px solid var(--line) }
a { color:var(--accent); margin-right:12px }
@media(min-width:900px) {
  th:last-child,td:last-child { position:sticky; right:0; background:var(--panel); box-shadow:-1px 0 var(--line) }
}
table { width:100%; border-collapse:collapse; font-size:13px; white-space:nowrap; font-variant-numeric:tabular-nums }
th, td { text-align:left; padding:13px 15px; border-bottom:1px solid var(--line) }
@media(max-width:1360px) {
  th, td { padding-inline:8px }
}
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
