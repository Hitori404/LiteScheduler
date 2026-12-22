<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { formatTime } from '@/utils/time'
import { outcome, target, metric, type Report } from './model'
import ReportDetail from './ReportDetail.vue'

const route = useRoute()
const router = useRouter()
const selected = ref<string[]>([])
const ids = computed(() => [route.query.reportId, route.query.compare].filter((id): id is string => typeof id === 'string' && !!id))
const filters = computed(() => {
  const { mode, ok, from, to, page } = route.query
  return { mode, ok, from, to, page: Number(page) || 1, size: 20 }
})
const draft = reactive({ mode: '', ok: '', from: '', to: '' })
const boundaryError = ref('')
const local = (iso: unknown) => iso ? formatTime(String(iso)).replace(' ', 'T') : ''
watch(filters, f => {
  Object.assign(draft, { mode: f.mode || '', ok: f.ok || '', from: local(f.from), to: local(f.to) })
  boundaryError.value = ''
}, { immediate: true })
const { data, error, loading, refresh, updatedAt } = useQuery(signal =>
  get<{ items: Report[], total: number }>('/api/reports', filters.value, signal), 0, () => JSON.stringify(filters.value))

function submit() {
  const utc = (s: string) => s ? new Date(s + '+08:00').toISOString() : undefined
  const from = utc(draft.from), to = utc(draft.to)
  if (from && to && from >= to) {
    boundaryError.value = '结束时间须晚于开始时间'
    return
  }
  boundaryError.value = ''
  void router.push({ query: { mode: draft.mode || undefined, ok: draft.ok || undefined, from, to } })
}
function open(reportId?: string, compare?: string) {
  void router.push({ query: { ...route.query, reportId, compare } })
}
function reset() {
  Object.assign(draft, { mode: '', ok: '', from: '', to: '' })
  boundaryError.value = ''
  void router.push({ query: {} })
}
</script>

<template>
  <div class="page">
    <form class="panel toolbar" @submit.prevent="submit">
      <el-select v-model="draft.mode" aria-label="环境" placeholder="全部环境" clearable>
        <el-option value="isolated" label="隔离环境" /><el-option value="cluster" label="当前集群" />
      </el-select>
      <el-select v-model="draft.ok" aria-label="对账结果" placeholder="全部结果" clearable>
        <el-option value="true" label="对账通过" /><el-option value="false" label="对账未通过" />
      </el-select>
      <label>开始时间（上海） <input type="datetime-local" v-model="draft.from" step="1" /></label>
      <label>至（不含） <input type="datetime-local" v-model="draft.to" step="1" /></label>
      <el-button type="primary" native-type="submit">查询</el-button>
      <el-button @click="reset">重置</el-button>
      <span v-if="boundaryError" role="alert" class="warning">{{ boundaryError }}</span>
    </form>
    <section class="panel">
      <div class="panel-head">
        <h2>压测报告 <span v-if="data" class="muted">· {{ data.total }}</span></h2>
        <div class="toolbar">
          <span class="muted">已选 {{ selected.length }} / 2</span>
          <el-button v-if="selected.length" @click="selected = []">清空选择</el-button>
          <el-button type="primary" :disabled="selected.length !== 2" @click="open(...selected)">对比报告</el-button>
          <el-button :loading="loading" @click="refresh()">刷新</el-button>
        </div>
      </div>
      <p v-if="error" role="alert" class="warning">{{ data ? '数据已过期 · ' + formatTime(updatedAt) : '' }} {{ error }}</p>
      <template v-if="data">
        <el-table :data="data.items" empty-text="无匹配记录" row-key="reportId">
          <el-table-column width="58" label="对比">
            <template #default="{ row }">
              <input type="checkbox" v-model="selected" :aria-label="'选择 ' + row.reportId" :value="row.reportId" :disabled="selected.length >= 2 && !selected.includes(row.reportId)" />
            </template>
          </el-table-column>
          <el-table-column label="开始时间 / 报告编号" min-width="235">
            <template #default="{ row }">{{ formatTime(row.startedAt) }}<br /><code class="muted">{{ row.reportId }}</code></template>
          </el-table-column>
          <el-table-column label="目标环境" width="115"><template #default="{ row }">{{ target(row) }}</template></el-table-column>
          <el-table-column label="任务数" width="80"><template #default="{ row }">{{ metric(row.parameters?.count) }}</template></el-table-column>
          <el-table-column label="每秒成功" width="105"><template #default="{ row }">{{ row.phase === 'COMPLETED' ? metric(row.completedPerSecond) : '—' }}</template></el-table-column>
          <el-table-column label="峰值积压" width="98"><template #default="{ row }">{{ row.phase === 'COMPLETED' ? metric(row.peakBacklog) : '—' }}</template></el-table-column>
          <el-table-column label="对账结果" width="128"><template #default="{ row }"><span :style="{color: outcome(row) === '对账通过' ? 'var(--green)' : 'var(--red)'}">{{ outcome(row) }}</span></template></el-table-column>
          <el-table-column label="压测明细" width="134"><template #default="{ row }">{{ row.mode !== 'cluster' ? '—' : row.cleaned ? '明细已清理' : '查看批次' }}</template></el-table-column>
          <el-table-column label="操作" width="76" fixed="right"><template #default="{ row }"><el-button link type="primary" @click="open(row.reportId)">详情</el-button></template></el-table-column>
        </el-table>
        <el-pagination layout="prev, pager, next" :pager-count="5" :current-page="filters.page" :page-size="filters.size" :total="data.total"
          @current-change="(page: number) => router.push({ query: { ...route.query, page } })" />
      </template>
    </section>
    <el-drawer :model-value="!!ids.length" :title="ids.length > 1 ? '对比报告' : '报告详情'" size="min(1050px, 94vw)" destroy-on-close @close="open()">
      <ReportDetail v-if="ids.length" :ids="ids" @refresh="refresh()" />
    </el-drawer>
  </div>
</template>

<style scoped>
input { color: var(--text); background: var(--panel); border: 1px solid #39414e; border-radius: 4px; font: inherit; padding: 5px; max-width: 100%; }
input[type=checkbox] { width: 17px; height: 17px; vertical-align: middle; accent-color: var(--accent); }
.warning { color: var(--yellow); }
.el-pagination { justify-content: flex-end; margin-top: 16px; overflow-x: auto; }
code { font-size: 12px; }
</style>
