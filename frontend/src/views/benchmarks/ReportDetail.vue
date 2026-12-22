<script setup lang="ts">
import { computed } from 'vue'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { formatTime } from '@/utils/time'
import { outcome, drain, anomalies, target, metric, type Report } from './model'
import Cleanup from './Cleanup.vue'
import Rounds from './Rounds.vue'
import ClusterSamples from './ClusterSamples.vue'

const emit = defineEmits<{ refresh: [] }>()
const props = defineProps<{ ids: string[] }>()
const { data, error, loading, refresh, updatedAt } = useQuery(signal => Promise.all(props.ids.map(async id => {
  const report = await get<Report>('/api/reports/' + encodeURIComponent(id), {}, signal)
  if (report.reportId !== id) throw new Error('报告编号不匹配')
  return report
})), 0, () => props.ids)

function summary(r: Report) {
  const p = r.parameters
  const rounds = r.rounds || []
  const shapes = [...new Set(rounds.map(m => m.shape === 'burst' ? '同秒突发' : m.shape === 'uniform' ? '均匀到期' : m.shape))]
  const nodes = [...new Set(rounds.map(m => m.nodes).filter(Boolean))].sort()
  const counts = r.clusterSamples?.map(sample => sample.nodes).filter((n, i, all) => !i || n !== all[i - 1])
  const incomplete = r.mode === 'isolated' && r.phase !== 'COMPLETED'
  return {
    报告编号: r.reportId,
    对账结果: outcome(r),
    目标环境: target(r),
    运行环境: Object.entries(r.environment || {}).map(([key, value]) => key + ' · ' + value).join('  /  ') || '—',
    任务数: metric(p?.count),
    实例数: r.mode === 'cluster' ? counts?.join(' → ') || metric(r.nodes) : nodes.join(' / ') || '未采集',
    负载形态: p?.cronExpression || shapes.join(' / ') || '—',
    到期窗口: p?.seconds && p.seconds + ' 秒',
    正式轮数: p?.rounds,
    分发间隔: p?.intervals?.join(' / ') && p.intervals.join(' / ') + ' ms',
    观察超时: p?.timeout && p.timeout + ' 秒',
    开始时间: formatTime(r.startedAt),
    结束时间: formatTime(r.finishedAt),
    汇总方式: r.aggregation || (incomplete ? '结果不完整，请核对已完成轮次' : '—'),
    每秒成功完成数: incomplete ? '—' : metric(r.completedPerSecond),
    '业务启动延迟 P99': incomplete ? '—' : metric(r.startP99, ' ms'),
    峰值积压: incomplete ? '—' : metric(r.peakBacklog),
    排空耗时: incomplete ? '—' : drain(r),
    最终失败: metric(r.failed),
    已取消: metric(r.cancelled),
    缺失执行: metric(r.missingCount ?? r.missing?.length),
    重复执行: metric(r.duplicates?.length),
    异常编号: anomalies(r) || '—',
    失败原因: r.error || '—'
  }
}
const rows = computed(() => {
  const reports = data.value?.map(summary) || []
  if (!reports.length) return []
  return (Object.keys(reports[0]) as (keyof ReturnType<typeof summary>)[]).map(label => {
    const values = reports.map(r => r[label] ?? '—')
    return { label, values, different: new Set(values).size > 1 }
  })
})
const differs = computed(() => rows.value.some(r => r.different && ['目标环境','运行环境','任务数','实例数','负载形态','到期窗口','正式轮数','分发间隔','观察超时'].includes(r.label)))
</script>

<template>
  <div class="page">
    <div class="toolbar">
      <el-button :loading="loading" @click="refresh()">刷新报告</el-button>
      <span v-if="error" role="alert" class="warning">{{ data ? '数据已过期 · ' + formatTime(updatedAt) : '' }} {{ error }}</span>
      <span v-if="differs" class="warning">实验条件不同，请结合高亮项解读结果。</span>
    </div>
    <template v-if="data">
      <Cleanup v-if="data.length === 1 && data[0].mode === 'cluster'" :key="data[0].reportId" :report="data[0]"
        :stale="loading || !!error" @refresh="refresh(); emit('refresh')" />
      <div class="comparison">
        <table :class="{ pair: data.length > 1 }">
          <thead><tr><th>比较项</th><th v-for="(report, i) in data" :key="report.reportId">报告 {{ i + 1 }} · {{ target(report) }}</th></tr></thead>
          <tbody>
            <tr v-for="row in rows" :key="row.label" :class="{ changed: row.different }">
              <th>{{ row.label }}</th>
              <td v-for="(value, i) in row.values" :key="i" :style="row.label === '对账结果' ? { color: value === '对账通过' ? 'var(--green)' : 'var(--red)' } : {}">{{ value }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <template v-for="(r, i) in data" :key="r.reportId">
        <h3 v-if="r.rounds?.length || r.clusterSamples?.length">报告 {{ i + 1 }} · <code>{{ r.reportId }}</code></h3>
        <ClusterSamples :samples="r.clusterSamples" />
        <Rounds :rounds="r.rounds" />
      </template>
    </template>
  </div>
</template>

<style scoped>
.comparison { overflow-x: auto; }
table { width: 100%; min-width: 330px; border-spacing: 0; table-layout: fixed; }
.pair { min-width: 560px; }
th, td { text-align: left; overflow-wrap: anywhere; vertical-align: top; padding: 8px 12px; border-bottom: 1px solid var(--line); }
th { color: var(--muted); font-weight: 500; }
th:first-child { width: 148px; }
thead th { color: var(--text); background: #202530; }
.changed { background: #1b293d; }
.changed th { color: var(--accent); }
.warning { color: var(--yellow); }
</style>
