<script setup lang="ts">
import { ref, watch, computed } from 'vue'
import { Inbox, Send, Layers } from 'lucide-vue-next'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { formatTime } from '@/utils/time'
import Metric from '../dashboard/Metric.vue'
import Trend from '../dashboard/Trend.vue'

interface Sample {
  sampledAt:string
  queue:string
  pending:number|null
  claimed:number|null
  readyMessages:number|null
  databaseAvailable:boolean
  queueAvailable:boolean
}

const { data, error, refresh } = useQuery(signal => get<Sample>('/api/monitor/queue', {}, signal),5000)
const history = ref<(Sample | null)[]>([])
watch(data, sample => {
  if (!sample) return
  const last = history.value.at(-1)
  if (last?.sampledAt === sample.sampledAt) return
  if (last && Date.parse(sample.sampledAt) - Date.parse(last.sampledAt) > 8500) history.value.push(null)
  history.value.push(sample)
  if (history.value.length > 120) history.value.splice(0,history.value.length - 120)
  if (history.value[0] == null) history.value.shift()
})
const labels = computed(() => history.value.map(s => s ? formatTime(s.sampledAt).slice(11) : '缺测'))
const series = computed(() => [
  { name:'待发', color:'#edbe65', values:history.value.map(s => s?.pending ?? null) },
  { name:'领取中', color:'#70acff', values:history.value.map(s => s?.claimed ?? null) },
  { name:'待消费', color:'#54cc97', values:history.value.map(s => s?.readyMessages ?? null) }
])
</script>
<template>
  <div class="page">
    <div class="toolbar">
      <h2>消息队列监控</h2>
      <span class="muted">集群全量 · 上海时间 · {{ data ? formatTime(data.sampledAt) : error ? '采集失败' : '正在加载…' }} · 每 5 秒</span>
    </div>
    <el-alert v-if="error" type="error" :closable="false" show-icon>
      {{ data ? '数据已过期 · ' : '' }}{{ error }} <el-button link @click="refresh()">重新加载</el-button>
    </el-alert>
    <template v-if="data">
      <div class="metrics">
        <Metric :icon="Inbox" label="数据库待发" :value="data.pending" color="var(--yellow)" :to="{ path:'/messages', query:{ status:'PENDING' } }">
          {{ data.databaseAvailable ? 'MySQL · 待发消息' : 'MySQL 缺测' }}
        </Metric>
        <Metric :icon="Send" label="数据库领取中" :value="data.claimed" color="var(--accent)" :to="{ path:'/messages', query:{ status:'CLAIMED' } }">
          {{ data.databaseAvailable ? 'MySQL · 发布处理中' : 'MySQL 缺测' }}
        </Metric>
        <Metric :icon="Layers" label="RabbitMQ 待消费" :value="data.readyMessages" color="var(--green)">
          {{ data.queueAvailable ? 'RabbitMQ · 就绪消息' : 'RabbitMQ 缺测' }}
        </Metric>
      </div>
      <section class="panel">
        <div class="panel-head">
          <h3>积压趋势 · 条</h3>
          <span class="muted">本页采样 · {{ formatTime(history[0]?.sampledAt) }} 起</span>
        </div>
        <Trend :series="series" :labels="labels" unit="条" />
        <div class="panel-head">
          <span class="muted">共享队列 <code>{{ data.queue }}</code> 只计就绪消息，缺测时留空。</span>
          <router-link to="/cluster/executors">查看消费者状态</router-link>
        </div>
      </section>
    </template>
  </div>
</template>
<style scoped>
.metrics { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,215px),1fr)); gap:16px }
.muted { font-size:13px; overflow-wrap:anywhere }
</style>
