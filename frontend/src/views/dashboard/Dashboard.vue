<script setup lang="ts">
import { computed } from 'vue'
import { CalendarClock, Activity, CircleCheck, Clock3, Network } from 'lucide-vue-next'
import { formatTime } from '@/utils/time'
import { total, useOverview } from './overview'
import ExecutionTrend from './ExecutionTrend.vue'
import Distribution from './Distribution.vue'
import Metric from './Metric.vue'

import { useCluster, online } from '../cluster/cluster'
import ShardMap from '../cluster/ShardMap.vue'
import Snapshot from '../cluster/Snapshot.vue'
import RecordStatus from '../records/RecordStatus.vue'
import '../cluster/tables.css'

const { data:cluster, error:clusterError, refresh:check } = useCluster(5000)
const { data, error, refresh, included, executions } = useOverview('hour')
const rate = computed(() => {
  if (!data.value) return
  const { SUCCESS, FAILED } = data.value.statusCounts
  return SUCCESS + FAILED ? Number((100 * SUCCESS / (SUCCESS + FAILED)).toFixed(2)) + '%' : '暂无已完成结果'
})
</script>

<template>
  <div class="page">
    <div class="toolbar">
      <h2>数据概览</h2>
      <span class="muted"><Clock3 :size="13" /> 上海时间 · {{ data ? formatTime(data.sampledAt) : error ? '采集失败' : '正在加载' }} · 每 5 秒</span>
      <el-switch v-model="included" active-text="包含压测数据" />
    </div>
    <el-alert v-if="error" type="error" :closable="false" show-icon>
      {{ data ? '统计数据已过期 · ' : '' }}{{ error }} <el-button link @click="refresh()">重新加载</el-button>
    </el-alert>
    <div class="metrics">
      <Metric :icon="CalendarClock" label="任务总数" :value="data?.jobCount" color="var(--accent)"
        :to="{ path:'/jobs', query:{ includeBenchmarks:String(included) } }">含已暂停计划</Metric>
      <Metric :icon="Activity" label="今日执行数" :value="total(data)" color="#ba9aff"
        :to="data && executions()">按原定或手动受理时间</Metric>
      <Metric :icon="CircleCheck" label="执行成功率" :value="rate" color="var(--green)"
        :to="data && executions(['SUCCESS','FAILED'])">今日成功 ÷ 已完成结果</Metric>
      <Metric :icon="Network" label="在线调度节点" :value="cluster && online(cluster)" color="#52d8cc" to="/cluster/schedulers">
        集群全量 · {{ clusterError ? '快照异常' : '按有效心跳统计' }}
      </Metric>
    </div>
    <div v-if="data" class="charts">
      <ExecutionTrend :data="data" :target="executions" />
      <Distribution :data="data" :target="executions" />
    </div>
    <section class="panel">
      <div class="panel-head">
        <h3>集群与分片</h3>
        <Snapshot :data="cluster" :error="clusterError" dashboard @refresh="check" />
        <router-link to="/cluster">集群概览</router-link>
      </div>
      <ShardMap v-if="cluster" :data="cluster" />
    </section>
    <section v-if="data" class="panel">
      <div class="panel-head"><h3>最近执行 · 今日</h3><router-link :to="executions()">全部记录</router-link></div>
      <div class="snapshot-table">
        <table>
          <thead><tr><th>执行编号</th><th>任务快照</th><th>触发方式 / 时间</th><th>当前尝试</th><th>状态</th></tr></thead>
          <tbody><tr v-for="r in data.recentExecutions" :key="r.executionId">
            <td><code>{{ r.executionId }}</code></td>
            <td><router-link :to="executions(undefined,data,r.executionId)">{{ r.jobName }}</router-link></td>
            <td>{{ r.triggerType === 'MANUAL' ? '手动' : '定时' }} · {{ formatTime(r.triggeredAt ?? r.scheduledTime) }}</td><td>第 {{ r.currentAttempt }} 次</td><td><RecordStatus :code="r.status" /></td>
          </tr></tbody>
        </table>
        <p v-if="!data.recentExecutions.length">今日暂无执行</p>
      </div>
    </section>
  </div>
</template>

<style scoped>
.metrics, .charts { display:grid; gap:16px; grid-template-columns:repeat(4,minmax(0,1fr)) }
.charts { grid-template-columns:minmax(0,1.7fr) minmax(360px,1fr) }
.el-switch { margin-left:auto }
.muted { font-size:12px }
@media(max-width:1100px) { .metrics { grid-template-columns:1fr 1fr } .charts { grid-template-columns:100% } }
</style>
