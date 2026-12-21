<script setup lang="ts">
import { computed } from 'vue'
import { CalendarClock, Activity, CircleCheck, Clock3 } from 'lucide-vue-next'
import { formatTime } from '@/utils/time'
import { total, useOverview } from './overview'
import ExecutionTrend from './ExecutionTrend.vue'
import Distribution from './Distribution.vue'
import Metric from './Metric.vue'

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
      <span class="muted"><Clock3 :size="13" /> 上海时间 · {{ data ? formatTime(data.sampledAt) : '正在加载' }} · 每 5 秒</span>
      <el-switch v-model="included" active-text="包含压测数据" />
    </div>
    <el-alert v-if="error" type="error" :closable="false" show-icon>
      {{ data ? '统计数据已过期 · ' : '' }}{{ error }} <el-button link @click="refresh()">重新加载</el-button>
    </el-alert>
    <div class="metrics">
      <Metric :icon="CalendarClock" label="任务总数" :value="data?.jobCount" color="var(--accent)"
        :to="{ path:'/jobs', query:{ includeBenchmarks:String(included) } }">含已暂停计划</Metric>
      <Metric :icon="Activity" label="今日执行数" :value="total(data)" color="#ba9aff"
        :to="data && executions()">按原定触发时间</Metric>
      <Metric :icon="CircleCheck" label="执行成功率" :value="rate" color="var(--green)"
        :to="data && executions(['SUCCESS','FAILED'])">今日成功 ÷ 已完成结果</Metric>
    </div>
    <div v-if="data" class="charts">
      <ExecutionTrend :data="data" :target="executions" />
      <Distribution :data="data" :target="executions" />
    </div>
  </div>
</template>

<style scoped>
.metrics, .charts { display:grid; gap:16px; grid-template-columns:repeat(4,minmax(0,1fr)) }
.charts { grid-template-columns:minmax(0,1.7fr) minmax(360px,1fr) }
.el-switch { margin-left:auto }
.muted { font-size:12px }
@media(max-width:1100px) { .metrics { grid-template-columns:1fr 1fr } .charts { grid-template-columns:100% } }
</style>
