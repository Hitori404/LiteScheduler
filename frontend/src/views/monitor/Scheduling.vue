<script setup lang="ts">
import { Activity, CircleCheck, CircleAlert, Timer } from 'lucide-vue-next'
import { formatTime } from '@/utils/time'
import Metric from '../dashboard/Metric.vue'
import ExecutionTrend from '../dashboard/ExecutionTrend.vue'
import { useOverview, total } from '../dashboard/overview'

const { data, error, refresh, included, executions } = useOverview('minute')
</script>

<template>
  <div class="page">
    <div class="toolbar">
      <h2>调度监控</h2>
      <span class="muted">上海时间 · 最近一小时 · 每 5 秒</span>
      <el-switch v-model="included" active-text="包含压测数据" />
    </div>
    <el-alert v-if="error" type="error" :closable="false" show-icon>
      {{ data ? '数据已过期 · ' : '' }}{{ error }} <el-button link @click="refresh()">重新加载</el-button>
    </el-alert>
    <template v-if="data">
      <div class="metrics">
        <Metric :icon="Activity" label="执行数" :value="total(data)" color="var(--accent)" :to="executions()">最近一小时</Metric>
        <Metric :icon="CircleCheck" label="成功" :value="data.statusCounts.SUCCESS" color="var(--green)" :to="executions('SUCCESS')">最近一小时</Metric>
        <Metric :icon="CircleAlert" label="最终失败" :value="data.statusCounts.FAILED" color="var(--red)" :to="executions('FAILED')">最近一小时</Metric>
        <Metric :icon="Timer" label="等待重试" :value="data.retryWaiting" color="var(--yellow)"
          :to="{ path:'/executions', query:{ status:'RETRY_WAIT', includeBenchmarks:String(included) } }">当前存量 · 不限时间</Metric>
      </div>
      <span class="muted">{{ formatTime(data.from) }} 至 {{ formatTime(data.to) }} · 采样于 {{ formatTime(data.sampledAt) }}</span>
      <ExecutionTrend :data="data" minute :target="executions" />
    </template>
    <p v-else-if="!error">正在加载…</p>
  </div>
</template>

<style scoped>
.metrics { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,195px),1fr)); gap:16px }
.el-switch { margin-left:auto }
.muted { font-size:13px }
</style>
