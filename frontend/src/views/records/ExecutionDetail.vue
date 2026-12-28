<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ArrowUpRight, RefreshCw } from 'lucide-vue-next'
import { get, ApiError } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { formatTime } from '@/utils/time'
import { messagesFor, type Execution, type Attempt, type Page, type Message } from './records'
import AttemptFiles from './AttemptFiles.vue'
import type { AttemptOutput } from './records'
import RecordStatus from './RecordStatus.vue'

const props = defineProps<{ id: string; offline: boolean }>()
defineEmits<{ close: [] }>()
const route = useRoute()
type Snapshot = Execution & { attempts: Attempt[]; outputs?: AttemptOutput[] }

async function read(signal: AbortSignal) {
  const path = '/executions/' + props.id
  if (!props.offline) {
    try {
      const detail = await get<Snapshot>('/api/scheduler' + path, {}, signal)
      return { ...detail, source: '调度实例' }
    } catch (err) {
      if (signal.aborted || (err instanceof ApiError && err.status === 400)) throw err
    }
  }
  const detail = await get<Snapshot>('/api' + path, {}, signal)
  return { ...detail, source: '管理服务只读查询' }
}

const interval = ref(3000)
const { data, loading, updatedAt, error, refresh } = useQuery(read, () => interval.value)
watch(data, row => {
  const transferring = row?.outputs?.some(out => out.collecting || out.files.some(file => file.status === 'PENDING'))
  interval.value = row && ['SUCCESS', 'CANCELLED', 'FAILED'].includes(row.status) && !transferring ? 0 : 3000
})
const attempts = computed(() => [...(data.value?.attempts || [])].sort((a, b) => a.attemptNo - b.attemptNo))
const unclaimed = computed(() => data.value && !attempts.value.some(a => a.attemptNo === data.value?.currentAttempt)
  ? data.value.currentAttempt : undefined)
const pending = useQuery(async signal => {
  if (!unclaimed.value) return undefined
  const page = await get<Page<Message>>('/api/messages', { executionId: props.id, attemptNo: unclaimed.value, page: 1, size: 1 }, signal)
  return page.items[0]
}, () => unclaimed.value ? interval.value : 0, () => unclaimed.value)

defineExpose({ refresh })

function preciseTime(value?: string | null) {
  const fraction = value?.match(/\.\d+(?=Z$)/)?.[0] ?? ''
  return formatTime(value) + fraction
}
</script>

<template>
  <el-drawer :model-value="true" title="执行详情" size="min(570px, 100%)" @close="$emit('close')">
    <div class="detail">
      <div class="toolbar">
        <strong>执行 #{{ id }}</strong>
        <RecordStatus v-if="data" :code="data.status" />
        <el-button :icon="RefreshCw" :disabled="loading" @click="refresh()">刷新详情</el-button>
      </div>
      <p v-if="error" role="alert">{{ data ? '数据已过期 · ' : '' }}{{ error }}</p>
      <p v-if="offline" class="muted">无可写调度实例，仅可查看历史记录。</p>
      <p v-if="!data && loading" class="muted">正在加载详情…</p>
      <template v-if="data">
        <section class="panel snapshot">
          <div class="muted">执行快照 · 计划 #{{ data.jobId }}</div>
          <h3>{{ data.jobName }}</h3>
          <dl>
            <dt>{{ data.triggerType === 'MANUAL' ? '手动受理时间' : '原定触发时间' }}</dt>
            <dd>{{ preciseTime(data.triggeredAt ?? data.scheduledTime) }}</dd>
            <dt>执行方式</dt><dd>{{ data.resourceId ? 'Python 脚本 #' + data.resourceId : '模拟执行' }}</dd>
            <template v-if="data.resourceId">
              <dt>固定参数</dt><dd class="arguments">{{ JSON.stringify(data.arguments) }}</dd>
              <dt>最长运行时间</dt><dd>{{ data.timeoutSeconds }} 秒</dd>
              <dt>尝试上限</dt><dd>最多 {{ data.maxAttempts }} 次（含首次）</dd>
            </template>
            <dt>当前尝试</dt><dd>第 {{ data.currentAttempt }} 次</dd>
            <dt>下次重试时间</dt><dd>{{ formatTime(data.nextRetryTime) }}</dd>
          </dl>
        </section>
        <div class="muted">{{ data.source }} · 上海时间 {{ formatTime(updatedAt) }}</div>
        <h3>执行尝试 <span class="muted">已领取 {{ attempts.length }} 次</span></h3>
        <article v-for="item in attempts" :key="item.attemptNo">
          <div class="toolbar">
            <b>第 {{ item.attemptNo }} 次</b>
            <router-link :to="messagesFor(id, item.attemptNo, route.fullPath)">查看第 {{ item.attemptNo }} 次消息<ArrowUpRight :size="14" /></router-link>
          </div>
          <dl>
            <dt>领取时间</dt><dd>{{ preciseTime(item.claimedAt) }}</dd>
            <dt>结束时间</dt><dd>{{ preciseTime(item.finishedAt) }}</dd>
            <template v-if="item.nodeId"><dt>节点</dt><dd>{{ item.nodeId }}</dd></template>
            <template v-if="data.resourceId">
              <dt>尝试总耗时</dt><dd>{{ item.attemptDurationMillis == null ? '—' : item.attemptDurationMillis + ' 毫秒' }}</dd>
              <dt>程序开始</dt><dd>{{ preciseTime(item.startedAt) }}</dd>
              <dt>程序结束</dt><dd>{{ preciseTime(item.endedAt) }}</dd>
              <dt>运行耗时</dt><dd>{{ item.durationMillis == null ? '—' : item.durationMillis + ' 毫秒' }}</dd>
              <dt>退出码</dt><dd>{{ item.exitCode ?? '—' }}</dd>
            </template>
            <dt>结果</dt><dd>{{ item.result === 'FAILED' ? '失败' : item.result === 'SUCCESS' ? '成功' : item.result ? '未知状态 ' + item.result : '—' }}</dd>
            <template v-if="item.executorId"><dt>执行器</dt><dd>{{ item.executorId }}</dd></template>
            <template v-if="item.messageId"><dt>消息编号</dt><dd>{{ item.messageId }}</dd></template>
          </dl>
          <p v-if="item.errorMessage" role="alert">{{ item.errorMessage }}</p>
          <AttemptFiles v-for="output in data.outputs?.filter(o => o.attemptNo === item.attemptNo)"
            :key="output.attemptNo" :execution="id" :output="output" :offline="offline || !!error" />
        </article>
        <article v-if="unclaimed">
          <b>第 {{ unclaimed }} 次</b>
          <p>{{ pending.data.value ? '已有消息，暂无领取记录' : '暂无领取记录' }}</p>
          <p v-if="pending.error.value" role="alert">消息未核实 · {{ pending.error.value }}</p>
          <router-link :to="messagesFor(id, unclaimed, route.fullPath)">查看第 {{ unclaimed }} 次消息<ArrowUpRight :size="14" /></router-link>
        </article>
      </template>
    </div>
    <template #footer>
      <slot v-if="data" :row="data" :stale="!!error" />
      <el-button @click="$emit('close')">返回列表</el-button>
    </template>
  </el-drawer>
</template>

<style scoped>
.detail { display:grid; gap:15px; overflow-wrap:anywhere; font-size:13px; font-variant-numeric:tabular-nums }
.detail > .toolbar { justify-content:space-between }
.snapshot { padding:18px; background:color-mix(in srgb,var(--accent) 5%,var(--panel)) }
h3 { margin:8px 0; font-size:16px }
.muted { font-size:12px; font-weight:400 }
dl { display:grid; grid-template-columns:110px minmax(0,1fr); gap:10px; margin:16px 0 0 }
dt { color:var(--muted) }
dd { margin:0 }
.arguments { white-space:pre-wrap }
article { position:relative; padding:0 0 20px 22px; margin-left:6px; border-left:1px solid var(--line) }
article::before { content:''; position:absolute; left:-5px; top:4px; width:9px; height:9px; border-radius:50%; background:var(--accent) }
[role=alert] { color:var(--red); white-space:pre-wrap }
a { color:var(--accent); display:inline-flex; align-items:center; gap:3px }
</style>
